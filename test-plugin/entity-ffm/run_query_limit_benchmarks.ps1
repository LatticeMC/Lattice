#Requires -Version 7.0
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$RuntimeJar,
    [Parameter(Mandatory)][string]$Harness,
    [Parameter(Mandatory)][ValidatePattern('^[a-fA-F0-9]{64}$')][string]$HarnessSha256,
    [string]$Java = 'C:\Program Files\Zulu\zulu-25\bin\java.exe',
    [string]$Libraries = 'build/reports/leaf-lattice-java25-20261212/baseline/jfr/block-01-B/libraries',
    [string]$EvidenceRoot = 'build/reports/leaf-lattice-java25-20261212'
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $false
$javaPath = (Resolve-Path -LiteralPath $Java).ProviderPath
$runtime = (Resolve-Path -LiteralPath $RuntimeJar).ProviderPath
$harnessPath = (Resolve-Path -LiteralPath $Harness).ProviderPath
$librariesPath = (Resolve-Path -LiteralPath $Libraries).ProviderPath
$outputRoot = (Resolve-Path -LiteralPath $EvidenceRoot).ProviderPath
[string[]]$runtimeLibraries = @(Get-ChildItem -LiteralPath $librariesPath -Recurse -File -Filter '*.jar' |
    Sort-Object FullName | ForEach-Object FullName)
[string[]]$harnessClasses = @(Get-ChildItem -LiteralPath $harnessPath -Recurse -File -Filter 'EntityQueryLimitBenchmark*.class' |
    Sort-Object FullName | ForEach-Object FullName)
if ($runtimeLibraries.Length -eq 0 -or $harnessClasses.Length -eq 0) { throw 'Missing runtime dependencies or harness bytecode' }
$artifacts = @(foreach ($path in (@($javaPath, $runtime) + $harnessClasses + $runtimeLibraries)) {
    Get-FileHash -LiteralPath $path
})
$classpath = (@($runtime, $harnessPath) + $runtimeLibraries) -join [IO.Path]::PathSeparator
$plan = @(
    @{ group = 'sorted'; widths = '32'; limits = '17,32' }
    @{ group = 'sorted'; widths = '256,257'; limits = '1,16,17,32,0' }
    @{ group = 'sorted'; widths = '384,512,642,643,1024'; limits = '0' }
    @{ group = 'unsorted'; widths = '32,257,1024'; limits = '1,0' }
)
$run = Join-Path $outputRoot ('query-limit-' + [DateTime]::UtcNow.ToString('yyyyMMddTHHmmssfffZ') + '-' + [guid]::NewGuid().ToString('N'))
$null = New-Item -ItemType Directory -Path $run
function Write-NewJson([string]$Name, $Value) {
    $stream = [IO.File]::Open((Join-Path $run $Name), [IO.FileMode]::CreateNew)
    try {
        $bytes = [Text.Encoding]::UTF8.GetBytes((ConvertTo-Json -InputObject $Value -Depth 8))
        $stream.Write($bytes)
    } finally { $stream.Dispose() }
}
function Assert-Inputs {
    foreach ($artifact in $artifacts) {
        if ((Get-FileHash -LiteralPath $artifact.Path).Hash -cne $artifact.Hash) {
            throw "Input changed: $($artifact.Path)"
        }
    }
}
$jvm = @('--enable-native-access=ALL-UNNAMED', '--illegal-native-access=deny', '-Xms512m', '-Xmx512m',
    '-Dterminal.ansi=false', '-Dterminal.jline=false', '-Dlattice.native.download=false',
    "-Dlattice.entityQueryLimitBenchmark.productionJar=$runtime",
    "-Dlattice.entityQueryLimitBenchmark.harnessSha256=$HarnessSha256")
$entry = 'com.latticemc.lattice.nativelib.EntityQueryLimitBenchmark'
Write-NewJson 'inputs.json' @{ artifacts = $artifacts; harnessSha256 = $HarnessSha256; classpath = $classpath;
    jvm = $jvm; entry = $entry; plan = $plan; expectedProcesses = 2 * $plan.Length; expectedFormalWindows = 1242 }
$results = @()
$failure = $null
try {
    foreach ($reverse in @('false', 'true')) {
        foreach ($case in $plan) {
            Assert-Inputs
            $name = "$($case.group)-$($case.widths.Replace(',', '_'))-$reverse"
            $log = Join-Path $run "$name.log"
            $arguments = @($case.group, $case.widths, $case.limits, $reverse)
            $result = [ordered]@{ arguments = $arguments; log = "$name.log"; startedUtc = [DateTime]::UtcNow.ToString('O');
                finishedUtc = $null; exitCode = $null; logSha256 = $null; launchError = $null }
            try {
                & $javaPath @jvm -cp $classpath $entry @arguments *> $log
                $result.exitCode = $LASTEXITCODE
            } catch {
                $result.launchError = $_.ToString()
            } finally {
                $result.finishedUtc = [DateTime]::UtcNow.ToString('O')
                if (Test-Path -LiteralPath $log -PathType Leaf) { $result.logSha256 = (Get-FileHash -LiteralPath $log).Hash }
                Write-NewJson "$name.result.json" $result
                $results += $result
            }
            if ($null -eq $result.exitCode -or $result.exitCode -ne 0 -or $null -eq $result.logSha256 -or
                (Get-Content -LiteralPath $log -Tail 1) -notmatch '^complete,blackhole=-?\d+$') {
                throw "Query benchmark failed: $log (exit $($result.exitCode); $($result.launchError))"
            }
            Write-Output "PASS $name"
        }
    }
    Assert-Inputs
} catch {
    $failure = $_.ToString()
    throw
} finally {
    Write-NewJson 'completion.json' @{ success = $null -eq $failure; failure = $failure; results = $results }
    Write-Output "Evidence: $run"
}
