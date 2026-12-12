#Requires -Version 7.0
<#
Run the entire 28-JVM / 4464-window boundary matrix sequentially.
Each invocation creates a new evidence directory. A failed child stops the run;
its log and observed exit code remain available. Never resume by selecting windows.
#>
[CmdletBinding()]
param(
    [string]$RepoRoot = (Join-Path $PSScriptRoot '../..'),
    [string]$Java = 'C:\Program Files\Zulu\zulu-25\bin\java.exe',
    [string]$RuntimeJar = 'lattice-server/build/libs/lattice-server-1.21.11-R0.1-SNAPSHOT.jar',
    [string]$NativeDll = 'build/lattice-native/lattice.dll',
    [string]$Harness = 'lattice-server/build/classes/java/test',
    [string]$Libraries = 'build/reports/leaf-lattice-java25-20261212/baseline/jfr/block-01-B/libraries',
    [string]$EvidenceRoot = 'build/reports/leaf-lattice-java25-20261212',
    [ValidatePattern('^[a-z0-9-]+$')][string]$Prefix = 'remaining-ffm-02'
)
Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
$repo = (Resolve-Path -LiteralPath $RepoRoot).ProviderPath
function Resolve-Input([string]$Path) {
    if (-not [IO.Path]::IsPathRooted($Path)) { $Path = Join-Path $repo $Path }
    return (Resolve-Path -LiteralPath $Path).ProviderPath
}
function Write-NewJson([string]$Path, $Value) {
    $bytes = [Text.UTF8Encoding]::new($false).GetBytes((ConvertTo-Json -InputObject $Value -Depth 12))
    $stream = [IO.File]::Open($Path, [IO.FileMode]::CreateNew, [IO.FileAccess]::Write, [IO.FileShare]::Read)
    try { $stream.Write($bytes, 0, $bytes.Length) } finally { $stream.Dispose() }
}
$javaPath = Resolve-Input $Java
$runtime = Resolve-Input $RuntimeJar
$native = Resolve-Input $NativeDll
$harnessPath = Resolve-Input $Harness
$librariesPath = Resolve-Input $Libraries
if (-not [IO.Path]::IsPathRooted($EvidenceRoot)) { $EvidenceRoot = Join-Path $repo $EvidenceRoot }
$run = Join-Path $EvidenceRoot (
    $Prefix + '-' + [DateTime]::UtcNow.ToString('yyyyMMddTHHmmssfffZ') + '-' + [guid]::NewGuid().ToString('N'))
if (Test-Path -LiteralPath $run) { throw "Existing evidence: $run" }
$null = New-Item -ItemType Directory -Path $run
$runtimeLibraries = @(Get-ChildItem -LiteralPath $librariesPath -Recurse -File -Filter '*.jar' |
    Sort-Object FullName | ForEach-Object FullName)
if ($runtimeLibraries.Count -eq 0) { throw "No runtime libraries: $librariesPath" }
$classpath = (@($harnessPath, $runtime) + $runtimeLibraries) -join ';'
function Get-ArtifactPaths {
    @($javaPath, $runtime, $native) + @(
        Get-ChildItem -LiteralPath $harnessPath -Recurse -File -Filter '*.class' |
            ForEach-Object FullName
    ) + @(Get-ChildItem -LiteralPath $librariesPath -Recurse -File -Filter '*.jar' |
        ForEach-Object FullName) | Sort-Object -Unique
}
$artifacts = @(Get-ArtifactPaths)
$identity = @($artifacts | ForEach-Object {
    [pscustomobject]@{ path = $_; sha256 = (Get-FileHash -LiteralPath $_ -Algorithm SHA256).Hash }
})
Write-NewJson (Join-Path $run 'inputs.json') ([ordered]@{
    prefix = $Prefix; startedUtc = [DateTime]::UtcNow.ToString('O')
    artifacts = $identity; libraries = $runtimeLibraries
    expectedProcesses = 28; expectedFormalWindows = 4464
    minimumCpuNs = 100000000; maximumWallNs = 5000000000
})
$completion = [ordered]@{}
$package = 'com.latticemc.lattice.nativelib'
function Assert-Inputs {
    $current = @(Get-ArtifactPaths)
    if (@(Compare-Object $artifacts $current -CaseSensitive).Count -ne 0) {
        throw 'Input file inventory changed during the matrix'
    }
    foreach ($artifact in $identity) {
        if ((Get-FileHash -LiteralPath $artifact.path -Algorithm SHA256).Hash -cne $artifact.sha256) {
            throw "Input changed during the matrix: $($artifact.path)"
        }
    }
}
function Invoke-Benchmark([string]$Name, [string]$Entry, [string[]]$Arguments,
    [string[]]$ExtraJvm = @(), [string]$Reverse = 'false') {
    Assert-Inputs
    $stem = "$Prefix-$Name"
    $log = Join-Path $run ($stem + '.log')
    if (Test-Path -LiteralPath $log) { throw "Existing output: $log" }
    $jvm = @('--enable-native-access=ALL-UNNAMED', '--illegal-native-access=deny',
        '-Xms512m', '-Xmx512m', '-Dterminal.ansi=false', '-Dterminal.jline=false',
        "-Dlattice.native.path=$native", '-Dlattice.native.download=false',
        "-Dlattice.entityFfmBenchmark.reverse=$Reverse",
        "-Dlattice.entityQueryProductionBenchmark.reverse=$Reverse") + $ExtraJvm
    $started = [DateTime]::UtcNow.ToString('O')
    $code = $null
    $launchError = $null
    try {
        & $javaPath @jvm -cp $classpath $Entry @Arguments *> $log
        $code = $LASTEXITCODE
    } catch {
        $launchError = $_.ToString()
    }
    $logHash = if (Test-Path -LiteralPath $log -PathType Leaf) {
        (Get-FileHash -LiteralPath $log -Algorithm SHA256).Hash
    } else { $null }
    Write-NewJson (Join-Path $run ($stem + '.result.json')) ([ordered]@{
        name = $stem; entry = $Entry; jvm = $jvm; arguments = $Arguments
        startedUtc = $started; finishedUtc = [DateTime]::UtcNow.ToString('O')
        exitCode = $code; logSha256 = $logHash; launchError = $launchError
    })
    if ($null -ne $launchError) { throw $launchError }
    if ($null -eq $code -or $null -eq $logHash) { throw "Missing execution evidence: $stem" }
    $completion[$stem] = $code
    if ($code -ne 0) {
        Get-Content -LiteralPath $log -Tail 12
        throw "$stem exited $code; evidence: $log"
    }
    Write-Output "PASS $stem"
}
$success = $false
$failure = $null
try {
    foreach ($width in @(68, 69, 108, 109)) {
        foreach ($direction in @('AB', 'BA')) {
            $backends = if ($direction -eq 'AB') { @('jni', 'ffm') } else { @('ffm', 'jni') }
            foreach ($backend in $backends) {
                $disable = if ($backend -eq 'jni') { 'true' } else { 'false' }
                Invoke-Benchmark "path-$width-$direction-$backend" "$package.PathfinderFfmBenchmark" `
                    @($backend, $runtime, '5', '9', '64', "$width") @("-Dlattice.disableEntityFfm=$disable")
            }
        }
    }
    foreach ($reverse in @('false', 'true')) {
        Invoke-Benchmark "water-$reverse" "$package.EntityTargetSamplerBenchmark" `
            @('water', '157,158', '0', 'both', 'both') -Reverse $reverse
        Invoke-Benchmark "land-zero-$reverse" "$package.EntityTargetSamplerBenchmark" `
            @('approach,flee,home', '170,171', '0', 'both', 'both') -Reverse $reverse
        Invoke-Benchmark "land-eight-$reverse" "$package.EntityTargetSamplerBenchmark" `
            @('approach,flee,home', '154,155', '8', 'both', 'both') -Reverse $reverse
        Invoke-Benchmark "query-sorted-$reverse" "$package.EntityQueryProductionBenchmark" `
            @('sorted', '256,257', 'both') -Reverse $reverse
        Invoke-Benchmark "query-unsorted-$reverse" "$package.EntityQueryProductionBenchmark" `
            @('unsorted', '32,1024', 'both') -Reverse $reverse
        $order = if ($reverse -eq 'true') { '--reverse' } else { '--forward' }
        Invoke-Benchmark "spawn-$reverse" "$package.NativeSpawnFilterBenchmark" `
            @('--warmup=5', '--samples=9', '--iterations=64', '--widths=159,160,169,170', $order)
    }
    if ($completion.Count -ne 28) { throw "Expected 28 children, found $($completion.Count)" }
    Assert-Inputs
    $success = $true
} catch {
    $failure = $_.ToString()
    throw
} finally {
    Write-NewJson (Join-Path $run 'observed-exits.json') $completion
    Write-NewJson (Join-Path $run 'run-result.json') ([ordered]@{
        success = $success; failure = $failure; completedChildren = $completion.Count
        finishedUtc = [DateTime]::UtcNow.ToString('O')
    })
    if ($success) { Write-NewJson (Join-Path $run 'completion.json') $completion }
    Write-Output "EVIDENCE $run"
}
