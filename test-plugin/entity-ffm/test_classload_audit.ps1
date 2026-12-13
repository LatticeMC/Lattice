#Requires -Version 7.0
<#
No JVM, Gradle, native library, or external test framework is used.
Only the two audit function definitions are imported through the PowerShell AST;
the runner's top-level build/probe flow is never executed or dot-sourced.
Fixtures use a fresh temporary directory outside the repository and are removed.
Run: pwsh -NoProfile -File test-plugin/entity-ffm/test_classload_audit.ps1
#>
[CmdletBinding()]
param(
    [string]$Runner = (Join-Path $PSScriptRoot 'run_java21_compatibility.ps1')
)
Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

$tokens = $null
$parseErrors = $null
$ast = [Management.Automation.Language.Parser]::ParseFile(
    (Resolve-Path -LiteralPath $Runner).ProviderPath, [ref]$tokens, [ref]$parseErrors)
if ($parseErrors.Count -ne 0) { throw "Runner parse errors: $($parseErrors -join '; ')" }
foreach ($name in @('Assert-ClassLoads', 'Assert-ProbeOutput')) {
    $definitions = @($ast.EndBlock.Statements | Where-Object {
        $_ -is [Management.Automation.Language.FunctionDefinitionAst] -and $_.Name -ceq $name
    })
    if ($definitions.Count -ne 1) { throw "Expected exactly one top-level audit function: $name" }
    . ([scriptblock]::Create($definitions[0].Extent.Text))
}

$tempParent = [IO.Path]::GetFullPath([IO.Path]::GetTempPath())
$fixtureRoot = Join-Path $tempParent ('lattice-classload-fixtures-' + [guid]::NewGuid().ToString('N'))
if (Test-Path -LiteralPath $fixtureRoot) { throw "Refusing existing fixture directory: $fixtureRoot" }
$null = New-Item -ItemType Directory -Path $fixtureRoot
$script:fixtureIndex = 0
$script:cases = 0

function Write-Fixture([string[]]$Lines) {
    $script:fixtureIndex++
    $path = Join-Path $fixtureRoot ("fixture-$script:fixtureIndex.log")
    $stream = [IO.File]::Open($path, [IO.FileMode]::CreateNew, [IO.FileAccess]::Write, [IO.FileShare]::Read)
    $writer = [IO.StreamWriter]::new($stream, [Text.UTF8Encoding]::new($false))
    try { foreach ($line in $Lines) { $writer.WriteLine($line) } } finally { $writer.Dispose() }
    return $path
}
function Assert-Equal($Expected, $Actual, [string]$Label) {
    if ($Actual -cne $Expected) { throw "${Label}: expected [$Expected], actual [$Actual]" }
}
function Test-Rejected([string]$Label, [scriptblock]$Action, [string]$MessagePattern) {
    $caught = $null
    try { $null = & $Action } catch { $caught = $_.Exception.Message }
    if ($null -eq $caught) { throw "${Label}: invalid fixture accepted" }
    if ($caught -cnotmatch $MessagePattern) { throw "${Label}: unexpected rejection: $caught" }
    $script:cases++
}
function New-ClassRecord([string]$ClassName, [string]$Source) {
    return "[0.017s][info][class,load] $ClassName source: $Source"
}
function Test-ClassAccepted([string]$Label, [string[]]$Lines, [int]$JavaCount, [int]$JdkCount,
        [int]$LatticeCount = 7) {
    $result = Assert-ClassLoads (Write-Fixture $Lines) $server $probeClasses
    Assert-Equal $Lines.Count $result.records "$Label records"
    Assert-Equal $LatticeCount $result.latticeClasses "$Label Lattice"
    Assert-Equal $JavaCount $result.javaLangForeignClasses "$Label java.lang.foreign"
    Assert-Equal $JdkCount $result.jdkInternalForeignClasses "$Label jdk.internal.foreign"
    Assert-Equal 0 $result.forbiddenLatticeFfmClasses "$Label forbidden project classes"
    Assert-Equal $true $result.codeSourcesVerified "$Label sources verified"
    $script:cases++
}

try {
    $server = Join-Path $fixtureRoot 'server.jar'
    $probeClasses = Join-Path $fixtureRoot 'probe-classes'
    $dll = Join-Path $fixtureRoot 'lattice.dll'
    $serverUri = ([uri]$server).AbsoluteUri
    $probeUri = ([uri]$probeClasses).AbsoluteUri
    $baseLines = @(
        New-ClassRecord 'java.lang.Object' 'shared objects file'
        foreach ($name in @('LatticeNative', 'EntityForeign', 'NativeAabbQuery', 'NativeBrainEligibility',
                'NativePathfinder', 'NativeSpawnFilter')) {
            New-ClassRecord "com.latticemc.lattice.nativelib.$name" $serverUri
        }
        New-ClassRecord 'com.latticemc.lattice.nativelib.EntityBackendProbe' $probeUri
    )
    # Independent fixture data: neither the allowlist nor protocol expectations
    # are obtained from the runner's source or its returned statistics.
    $allowed = @(
        @('jdk.internal.foreign.abi.NativeEntryPoint', 'shared objects file'),
        @('jdk.internal.foreign.abi.ABIDescriptor', 'shared objects file'),
        @('jdk.internal.foreign.abi.VMStorage', 'shared objects file'),
        @('jdk.internal.foreign.abi.UpcallLinker$CallRegs', 'shared objects file'),
        @('java.lang.foreign.MemorySegment$Scope', 'jrt:/java.base'),
        @('jdk.internal.foreign.MemorySessionImpl', 'jrt:/java.base')
    )
    $allowedLines = @($allowed | ForEach-Object { New-ClassRecord $_[0] $_[1] })
    Test-ClassAccepted 'no foreign types required' $baseLines 0 0
    Test-ClassAccepted 'six exact exceptions' ($baseLines + $allowedLines) 1 5
    foreach ($entry in $allowed) {
        $className = $entry[0]
        $source = $entry[1]
        $javaCount = if ($className.StartsWith('java.', [StringComparison]::Ordinal)) { 1 } else { 0 }
        Test-ClassAccepted "single exception $className" ($baseLines + (New-ClassRecord $className $source)) `
            $javaCount (1 - $javaCount)
        foreach ($badSource in @('file:/tmp/injected.jar', $source.ToUpperInvariant(), "$source extra", "$source ")) {
            $lines = $baseLines + (New-ClassRecord $className $badSource)
            Test-Rejected "wrong source $className [$badSource]" {
                Assert-ClassLoads (Write-Fixture $lines) $server $probeClasses
            } '^Forbidden foreign class or source:'
        }
        foreach ($badName in @("${className}Extra", "${className}`$Child", $className.ToUpperInvariant().Replace(
                    'JDK.INTERNAL.FOREIGN.', 'jdk.internal.foreign.').Replace('JAVA.LANG.FOREIGN.', 'java.lang.foreign.'))) {
            $lines = $baseLines + (New-ClassRecord $badName $source)
            Test-Rejected "non-exact class $badName" {
                Assert-ClassLoads (Write-Fixture $lines) $server $probeClasses
            } '^Forbidden foreign class or source:'
        }
        $lines = $baseLines + (New-ClassRecord $className.Replace('.', '/') $source)
        Test-Rejected "slash alias $className" {
            Assert-ClassLoads (Write-Fixture $lines) $server $probeClasses
        } '^Forbidden foreign class or source:'
    }
    foreach ($name in @('java.lang.foreign.Arena', 'java.lang.foreign.Linker', 'java.lang.foreign.MemorySegment',
            'jdk.internal.foreign.abi.UpcallLinker', 'jdk.internal.foreign.Unknown')) {
        foreach ($source in @('shared objects file', 'jrt:/java.base')) {
            $lines = $baseLines + (New-ClassRecord $name $source)
            Test-Rejected "unlisted foreign $name [$source]" {
                Assert-ClassLoads (Write-Fixture $lines) $server $probeClasses
            } '^Forbidden foreign class or source:'
        }
    }
    foreach ($name in @('AabbFfm', 'LineOfSightFfm', 'SpawnFilterFfm', 'EntityDowncalls', 'AabbFfm$Hidden')) {
        foreach ($source in @($serverUri, 'shared objects file', 'jrt:/java.base')) {
            $lines = $baseLines + (New-ClassRecord "com.latticemc.lattice.nativelib.$name" $source)
            Test-Rejected "project FFM $name [$source]" {
                Assert-ClassLoads (Write-Fixture $lines) $server $probeClasses
            } '^Forbidden class loaded:'
        }
    }
    $hostName = 'com.latticemc.lattice.nativelib.EntityBackendProbe'
    $lambda = $hostName + '$$Lambda$1/0x00000001'
    Test-ClassAccepted 'verified hidden lambda' ($baseLines + (New-ClassRecord $lambda $hostName)) 0 0 8
    $lines = $baseLines + (New-ClassRecord $lambda $serverUri)
    Test-Rejected 'wrong lambda host source' {
        Assert-ClassLoads (Write-Fixture $lines) $server $probeClasses
    } '^Lambda host is not a previously verified'
    $lines = @((New-ClassRecord $lambda $hostName)) + $baseLines
    Test-Rejected 'lambda before host' {
        Assert-ClassLoads (Write-Fixture $lines) $server $probeClasses
    } '^Lambda host is not a previously verified'
    $lines = $baseLines + $baseLines[1]
    Test-Rejected 'duplicate project class' {
        Assert-ClassLoads (Write-Fixture $lines) $server $probeClasses
    } '^Duplicate Lattice class load:'
    foreach ($record in @((New-ClassRecord 'com.latticemc.lattice.nativelib.NativeAabbQuery' $probeUri),
            (New-ClassRecord $hostName $serverUri))) {
        $lines = @($baseLines | Where-Object { $_ -cnotmatch ' (?:com\.latticemc\.lattice\.nativelib\.(?:NativeAabbQuery|EntityBackendProbe)) source:' }) + $record
        Test-Rejected 'wrong production/probe code source' {
            Assert-ClassLoads (Write-Fixture $lines) $server $probeClasses
        } '^Production/probe class came from unexpected input:'
    }
    $lines = @($baseLines | Where-Object { $_ -cnotmatch ' NativeSpawnFilter source:|\.NativeSpawnFilter source:' })
    Test-Rejected 'missing required class' {
        Assert-ClassLoads (Write-Fixture $lines) $server $probeClasses
    } '^Class-load evidence missing: NativeSpawnFilter$'
    Test-Rejected 'missing class-load file' {
        Assert-ClassLoads (Join-Path $fixtureRoot 'absent.log') $server $probeClasses
    } '^Missing class-load log:'
    Test-Rejected 'malformed class-load record' {
        Assert-ClassLoads (Write-Fixture ($baseLines + 'unparsed output')) $server $probeClasses
    } '^Unrecognized class-load record:'

    $ffm = @('aabb', 'visibility', 'query', 'collision-offset', 'collision-aos', 'collision-soa',
        'collision-gather', 'los-single', 'los-batch', 'brain-csr', 'brain-packed',
        'approach', 'flee', 'home', 'water', 'biological', 'pathfinder', 'spawn')
    $jni = @('brain-jni', 'query-counted-jni', 'biological-jni', 'pathfinder-jni', 'spawn-jni')
    $probeLines = @(
        "probe java=21.0.12 expectedLoaded=true expectedFfm=false ffmAllowedBeforeLoad=false disable=false disableEntityFfm=false nativePath=$dll"
        'load loaded=true unavailable=false reason=null cpu=fixture'
        foreach ($name in $ffm) { "capability $name expected=false actual=false PASS" }
        foreach ($name in $jni) { "capability $name expected=true actual=true PASS" }
        foreach ($name in ($ffm + @('query-counted'))) { "verified $name dispatch=JNI parity=PASS detail=fixture" }
        'PASS backend=JNI loaded=true ffmCapabilities=0/18 checks=183 checksum=-2516907604658026567'
    )
    $result = Assert-ProbeOutput (Write-Fixture $probeLines) $dll
    foreach ($entry in @(@('capabilities', 23), @('ffmFalse', 18), @('jniTrue', 5), @('productionRecords', 19),
            @('checks', 183), @('checksum', [long]-2516907604658026567))) {
        Assert-Equal $entry[1] $result[$entry[0]] "protocol $($entry[0])"
    }
    Assert-Equal $probeLines[-1] $result.terminalPass 'protocol unique terminal PASS'
    $script:cases++
    $badProtocols = @(
        @{ label = 'wrong Java'; lines = @($probeLines -creplace 'probe java=21', 'probe java=25'); error = '^Probe runtime/header' }
        @{ label = 'forced FFM disable'; lines = @($probeLines -creplace 'disableEntityFfm=false', 'disableEntityFfm=true'); error = '^Probe runtime/header' }
        @{ label = 'wrong DLL'; lines = $probeLines; dll = $dll + '.wrong'; error = '^Probe runtime/header' }
        @{ label = 'duplicate header'; lines = $probeLines + $probeLines[0]; error = '^Probe runtime/header' }
        @{ label = 'missing native load'; lines = @($probeLines | Where-Object { $_ -cnotmatch '^load ' }); error = '^Expected one successful real native load' }
        @{ label = 'failed native load'; lines = @($probeLines -creplace 'load loaded=true', 'load loaded=false'); error = '^Expected one successful real native load' }
        @{ label = 'missing capability'; lines = @($probeLines | Where-Object { $_ -cnotmatch '^capability aabb ' }); error = '^Expected all 23 unique capabilities' }
        @{ label = 'duplicate capability'; lines = $probeLines + 'capability aabb expected=false actual=false PASS'; error = '^Unknown or duplicate capability:' }
        @{ label = 'unknown capability'; lines = $probeLines + 'capability unknown expected=false actual=false PASS'; error = '^Unknown or duplicate capability:' }
        @{ label = 'FFM enabled'; lines = @($probeLines -creplace 'aabb expected=false actual=false', 'aabb expected=false actual=true'); error = '^Wrong capability:' }
        @{ label = 'JNI unavailable'; lines = @($probeLines -creplace 'brain-jni expected=true actual=true', 'brain-jni expected=true actual=false'); error = '^Wrong capability:' }
        @{ label = 'missing production parity'; lines = @($probeLines | Where-Object { $_ -cnotmatch '^verified aabb ' }); error = '^Expected 19 JNI production/parity records' }
        @{ label = 'duplicate production parity'; lines = $probeLines + 'verified aabb dispatch=JNI parity=PASS detail=fixture'; error = '^Unknown or duplicate production record:' }
        @{ label = 'wrong dispatch'; lines = @($probeLines -creplace 'dispatch=JNI', 'dispatch=FFM'); error = '^Non-JNI, missing parity, or malformed production record:' }
        @{ label = 'failed parity'; lines = @($probeLines -creplace 'parity=PASS', 'parity=FAIL'); error = '^Non-JNI, missing parity, or malformed production record:' }
        @{ label = 'missing PASS'; lines = @($probeLines | Where-Object { $_ -cnotmatch '^PASS ' }); error = '^Expected one exact terminal PASS' }
        @{ label = 'duplicate PASS'; lines = $probeLines + $probeLines[-1]; error = '^Expected one exact terminal PASS' }
        @{ label = 'zero checks'; lines = @($probeLines -creplace 'checks=183', 'checks=0'); error = '^Expected one exact terminal PASS' }
        @{ label = 'checksum overflow'; lines = @($probeLines -creplace 'checksum=-2516907604658026567', 'checksum=9223372036854775808'); error = 'overflow|too large or too small' }
        @{ label = 'FAIL with PASS'; lines = $probeLines + 'FAIL fixture'; error = '^Failure, native-only limitation, or absent JNI entry' }
        @{ label = 'limits with PASS'; lines = $probeLines + 'limits fixture'; error = '^Failure, native-only limitation, or absent JNI entry' }
        @{ label = 'missing JNI entry with PASS'; lines = $probeLines + 'JNI entry absent: fixture'; error = '^Failure, native-only limitation, or absent JNI entry' }
    )
    foreach ($fixture in $badProtocols) {
        $expectedDll = if ($fixture.ContainsKey('dll')) { $fixture.dll } else { $dll }
        Test-Rejected "protocol $($fixture.label)" {
            Assert-ProbeOutput (Write-Fixture $fixture.lines) $expectedDll
        } $fixture.error
    }
    Write-Host "PASS $script:cases audit fixture cases; no JVM/build/native executed."
} finally {
    $resolvedFixture = [IO.Path]::GetFullPath($fixtureRoot)
    if ([IO.Path]::GetDirectoryName($resolvedFixture) -ine $tempParent.TrimEnd('\', '/') -or
            [IO.Path]::GetFileName($resolvedFixture) -cnotmatch '^lattice-classload-fixtures-[0-9a-f]{32}$') {
        throw "Refusing cleanup outside the owned fixture directory: $resolvedFixture"
    }
    Remove-Item -LiteralPath $resolvedFixture -Recurse -Force
}
