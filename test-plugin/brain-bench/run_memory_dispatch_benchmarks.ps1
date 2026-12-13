#Requires -Version 7.0
<#
Freeze inputs, calibrate both jars, then run each case in before/after/after/before order.
Only the selected production jar changes between children. Stdout and stderr are
preserved separately as raw bytes; a failed batch never publishes completion.json.
This script is a synthetic dispatch comparison, not a whole-server CPU measurement.
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory)][ValidateNotNullOrEmpty()][string]$BeforeJar,
    [Parameter(Mandatory)][ValidateNotNullOrEmpty()][string]$AfterJar,
    [string]$RepoRoot = (Join-Path $PSScriptRoot '../..'),
    [string]$Java = 'C:\Program Files\Zulu\zulu-25\bin\java.exe',
    [string]$NativeDll = 'build/lattice-native/lattice.dll',
    [string]$Harness = 'lattice-server/build/classes/java/test',
    [string]$Libraries = 'build/reports/leaf-lattice-java25-20261212/baseline/jfr/block-01-B/libraries',
    [string]$EvidenceRoot = 'build/reports/leaf-lattice-java25-20261212',
    [ValidateSet(32, 64)][int]$Phase = 64,
    [ValidatePattern('^[a-z0-9-]+$')][string]$Prefix = 'brain-memory-dispatch'
)
Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
$repositoryDirectory = (Resolve-Path -LiteralPath $RepoRoot).ProviderPath

function Resolve-Input([string]$InputName, [bool]$IsDirectory = $false) {
    if (-not [IO.Path]::IsPathRooted($InputName)) {
        $InputName = Join-Path $repositoryDirectory $InputName
    }
    $resolvedName = (Resolve-Path -LiteralPath $InputName).ProviderPath
    $expectedKind = if ($IsDirectory) { 'Container' } else { 'Leaf' }
    if (-not (Test-Path -LiteralPath $resolvedName -PathType $expectedKind)) {
        throw "Wrong input kind: $resolvedName"
    }
    return $resolvedName
}

function Write-NewJson([string]$OutputName, $Value) {
    $encoded = [Text.UTF8Encoding]::new($false).GetBytes(
        (ConvertTo-Json -InputObject $Value -Depth 16))
    $outputStream = [IO.File]::Open(
        $OutputName, [IO.FileMode]::CreateNew, [IO.FileAccess]::Write, [IO.FileShare]::Read)
    try { $outputStream.Write($encoded, 0, $encoded.Length) } finally { $outputStream.Dispose() }
}

$javaExecutable = Resolve-Input $Java
$beforeProductionJar = Resolve-Input $BeforeJar
$afterProductionJar = Resolve-Input $AfterJar
$nativeLibrary = Resolve-Input $NativeDll
$harnessDirectory = Resolve-Input $Harness $true
$dependencyDirectory = Resolve-Input $Libraries $true
$jdkBinDirectory = Split-Path -Parent $javaExecutable
$jdkDirectory = Split-Path -Parent $jdkBinDirectory
$jdkReleaseFile = Resolve-Input (Join-Path $jdkDirectory 'release')
$jdkModulesFile = Resolve-Input (Join-Path $jdkDirectory 'lib/modules')
$jdkVmFile = Resolve-Input (Join-Path $jdkBinDirectory 'server/jvm.dll')
$jdkReleaseText = [IO.File]::ReadAllText($jdkReleaseFile)
if ([IO.Path]::GetFileName($javaExecutable) -ine 'java.exe' -or
    $jdkReleaseText -cnotmatch '(?m)^JAVA_VERSION="25(?:[.+"-]|")') {
    throw 'A Java 25 java.exe and its matching JDK release file are required'
}
foreach ($optionVariable in @('JAVA_TOOL_OPTIONS', '_JAVA_OPTIONS', 'JDK_JAVA_OPTIONS')) {
    if (-not [string]::IsNullOrEmpty([Environment]::GetEnvironmentVariable($optionVariable))) {
        throw "Unset $optionVariable before running the frozen comparison"
    }
}
$entryClass = 'net.minecraft.world.entity.ai.BrainMemoryDispatchBenchmark'
$benchmarkDirectory = Join-Path $harnessDirectory 'net/minecraft/world/entity/ai'
$benchmarkMainClass = Resolve-Input (Join-Path $benchmarkDirectory 'BrainMemoryDispatchBenchmark.class')
$dependencyJars = @(Get-ChildItem -LiteralPath $dependencyDirectory -Recurse -File -Filter '*.jar' |
    Sort-Object FullName | ForEach-Object FullName)
if ($dependencyJars.Count -eq 0) { throw "No dependency jars: $dependencyDirectory" }
$caseNames = @('pure-single', 'pure-multi', 'mixed', 'brain')
$jarByLabel = [ordered]@{ before = $beforeProductionJar; after = $afterProductionJar }
$commonJvmOptions = @(
    '--enable-native-access=ALL-UNNAMED', '--illegal-native-access=deny',
    '-Xms512m', '-Xmx512m', '-Dterminal.ansi=false', '-Dterminal.jline=false',
    "-Dlattice.native.path=$nativeLibrary", '-Dlattice.native.download=false'
)

function Get-ArtifactPaths {
    @($PSCommandPath, $javaExecutable, $beforeProductionJar, $afterProductionJar,
        $nativeLibrary, $jdkReleaseFile, $jdkModulesFile, $jdkVmFile) + @(
        Get-ChildItem -LiteralPath $harnessDirectory -Recurse -File -Filter '*.class' |
            ForEach-Object FullName
    ) + @(
        Get-ChildItem -LiteralPath $dependencyDirectory -Recurse -File -Filter '*.jar' |
            ForEach-Object FullName
    ) + @(
        Get-ChildItem -LiteralPath $jdkBinDirectory -Recurse -File |
            Where-Object Extension -In @('.dll', '.jsa', '.cfg') | ForEach-Object FullName
    ) + @(
        Get-ChildItem -LiteralPath (Join-Path $jdkDirectory 'lib') -Recurse -File |
            Where-Object Extension -In @('.jsa', '.cfg', '.dat') | ForEach-Object FullName
    ) + @(
        Get-ChildItem -LiteralPath (Join-Path $jdkDirectory 'conf') -Recurse -File |
            ForEach-Object FullName
    ) + @(
        Get-ChildItem -LiteralPath (Split-Path -Parent $nativeLibrary) -File -Filter '*.dll' |
            ForEach-Object FullName
    ) | Sort-Object -Unique
}

function Assert-Inputs {
    $currentInventory = @(Get-ArtifactPaths)
    if (@(Compare-Object $artifactPaths $currentInventory -CaseSensitive).Count -ne 0) {
        throw 'Input file inventory changed during the comparison'
    }
    foreach ($frozenArtifact in $artifactIdentity) {
        if ((Get-FileHash -LiteralPath $frozenArtifact.path -Algorithm SHA256).Hash -cne
            $frozenArtifact.sha256) {
            throw "Input changed during the comparison: $($frozenArtifact.path)"
        }
    }
}

if (-not [IO.Path]::IsPathRooted($EvidenceRoot)) {
    $evidenceBase = Join-Path $repositoryDirectory $EvidenceRoot
} else {
    $evidenceBase = $EvidenceRoot
}
$runDirectory = Join-Path $evidenceBase (
    $Prefix + '-' + [DateTime]::UtcNow.ToString('yyyyMMddTHHmmssfffZ') + '-' +
    [guid]::NewGuid().ToString('N'))
if (Test-Path -LiteralPath $runDirectory) { throw "Existing evidence: $runDirectory" }
$null = New-Item -ItemType Directory -Path $runDirectory
$observedExitCodes = [ordered]@{}
$formalWindowCounts = [ordered]@{}
$formalWindowEvidence = [ordered]@{}
$selectedIterations = [ordered]@{}
$suggestionsByLabel = [ordered]@{}

function Invoke-Benchmark([string]$ChildName, [string]$JarLabel, [string]$RunMode,
    [string]$CaseName, [int]$IterationCount) {
    Assert-Inputs
    $selectedJar = $jarByLabel[$JarLabel]
    # Production classes must resolve from the frozen jar before any harness classes.
    $childClasspath = (@($selectedJar, $harnessDirectory) + $dependencyJars) -join ';'
    $benchmarkOptions = @(
        "--label=$JarLabel", "--expected-server-jar=$selectedJar",
        "--mode=$RunMode", "--case=$CaseName", "--phase=$Phase",
        "--iterations=$IterationCount", '--reverse=false'
    )
    $commandArguments = @($commonJvmOptions) + @('-cp', $childClasspath, $entryClass) + $benchmarkOptions
    $stem = "$Prefix-$ChildName"
    $stdoutName = Join-Path $runDirectory ($stem + '.log')
    $stderrName = Join-Path $runDirectory ($stem + '.stderr.log')
    $childInfo = [Diagnostics.ProcessStartInfo]::new()
    $childInfo.FileName = $javaExecutable
    $childInfo.WorkingDirectory = $repositoryDirectory
    $childInfo.UseShellExecute = $false
    $childInfo.CreateNoWindow = $true
    $childInfo.RedirectStandardOutput = $true
    $childInfo.RedirectStandardError = $true
    foreach ($commandArgument in $commandArguments) {
        $childInfo.ArgumentList.Add($commandArgument)
    }
    $childProcess = [Diagnostics.Process]::new()
    $childProcess.StartInfo = $childInfo
    $stdoutStream = $null
    $stderrStream = $null
    $processStarted = $false
    $childExitCode = $null
    $executionError = $null
    $startedUtc = [DateTime]::UtcNow.ToString('O')
    try {
        $stdoutStream = [IO.File]::Open(
            $stdoutName, [IO.FileMode]::CreateNew, [IO.FileAccess]::Write, [IO.FileShare]::Read)
        $stderrStream = [IO.File]::Open(
            $stderrName, [IO.FileMode]::CreateNew, [IO.FileAccess]::Write, [IO.FileShare]::Read)
        $processStarted = $childProcess.Start()
        if (-not $processStarted) { throw "Could not start $stem" }
        $stdoutCopy = $childProcess.StandardOutput.BaseStream.CopyToAsync($stdoutStream)
        $stderrCopy = $childProcess.StandardError.BaseStream.CopyToAsync($stderrStream)
        $childProcess.WaitForExit()
        $childExitCode = $childProcess.ExitCode
        $null = $stdoutCopy.GetAwaiter().GetResult()
        $null = $stderrCopy.GetAwaiter().GetResult()
    } catch {
        $executionError = $_.Exception.ToString()
        if ($processStarted) {
            try {
                if (-not $childProcess.HasExited) { $childProcess.Kill($true) }
                $childProcess.WaitForExit()
                $childExitCode = $childProcess.ExitCode
            } catch {
                $executionError += [Environment]::NewLine + $_.Exception.ToString()
            }
        }
    } finally {
        if ($null -ne $stdoutStream) { $stdoutStream.Dispose() }
        if ($null -ne $stderrStream) { $stderrStream.Dispose() }
        $childProcess.Dispose()
    }
    $stdoutHash = if (Test-Path -LiteralPath $stdoutName -PathType Leaf) {
        (Get-FileHash -LiteralPath $stdoutName -Algorithm SHA256).Hash
    } else { $null }
    $stderrHash = if (Test-Path -LiteralPath $stderrName -PathType Leaf) {
        (Get-FileHash -LiteralPath $stderrName -Algorithm SHA256).Hash
    } else { $null }
    Write-NewJson (Join-Path $runDirectory ($stem + '.result.json')) ([ordered]@{
        name = $stem; label = $JarLabel; mode = $RunMode; case = $CaseName
        phase = $Phase; iterations = $IterationCount; jar = $selectedJar
        executable = $javaExecutable; commandArguments = $commandArguments
        entry = $entryClass; jvm = $commonJvmOptions; arguments = $benchmarkOptions
        startedUtc = $startedUtc; finishedUtc = [DateTime]::UtcNow.ToString('O')
        exitCode = $childExitCode; launchError = $executionError
        stdout = $stdoutName; logSha256 = $stdoutHash
        stderr = $stderrName; stderrSha256 = $stderrHash
    })
    $observedExitCodes[$stem] = $childExitCode
    if ($null -ne $executionError) { throw $executionError }
    if ($null -eq $childExitCode -or $childExitCode -ne 0 -or
        $null -eq $stdoutHash -or $null -eq $stderrHash) {
        throw "Child failed: $stem exit=$childExitCode; evidence: $runDirectory"
    }
    Write-Host "PASS $stem"
    return [pscustomobject]@{ name = $stem; stdout = $stdoutName }
}

function Read-ProtocolFields([string]$Line, [string]$Marker) {
    $protocolFields = @{}
    foreach ($token in $Line.Substring($Marker.Length).Split(' ', [StringSplitOptions]::RemoveEmptyEntries)) {
        $pair = $token.Split('=', 2)
        if ($pair.Count -ne 2 -or $protocolFields.ContainsKey($pair[0])) {
            throw "Malformed or duplicate protocol field: $Line"
        }
        $protocolFields[$pair[0]] = $pair[1]
    }
    return $protocolFields
}

function Read-Calibration([string]$LogName, [string]$JarLabel) {
    $caseSuggestions = [ordered]@{}
    $doneCount = 0
    foreach ($line in [IO.File]::ReadLines($LogName)) {
        if ($line.StartsWith('BRAIN_MEMORY_SUGGEST ', [StringComparison]::Ordinal)) {
            $fields = Read-ProtocolFields $line 'BRAIN_MEMORY_SUGGEST '
            if ($fields.label -cne $JarLabel -or $caseNames -cnotcontains $fields.case -or
                $fields.phase -cne "$Phase" -or $fields.parentMustFixCommonIterations -cne 'true' -or
                $caseSuggestions.Contains($fields.case) -or $fields.iterations -cnotmatch '^[1-9][0-9]*$') {
                throw "Invalid calibration suggestion: $line"
            }
            $suggestedCount = [long]$fields.iterations
            if ($suggestedCount -gt [int]::MaxValue) { throw "Iteration overflow: $line" }
            $caseSuggestions[$fields.case] = $suggestedCount
        } elseif ($line.StartsWith('BRAIN_MEMORY_DONE ', [StringComparison]::Ordinal)) {
            $fields = Read-ProtocolFields $line 'BRAIN_MEMORY_DONE '
            if ($fields.label -cne $JarLabel -or $fields.mode -cne 'calibrate' -or $fields.cases -cne '4') {
                throw "Invalid calibration completion: $line"
            }
            $doneCount++
        } elseif ($line.StartsWith('BRAIN_MEMORY_SAMPLE ', [StringComparison]::Ordinal)) {
            throw "Calibration must not publish formal samples: $line"
        }
    }
    if ($caseSuggestions.Count -ne 4 -or $doneCount -ne 1) {
        throw "Incomplete calibration for $JarLabel"
    }
    return $caseSuggestions
}

function Read-FormalWindows([string]$LogName, [string]$JarLabel,
    [string]$CaseName, [int]$IterationCount) {
    $sampleRounds = [Collections.Generic.HashSet[int]]::new()
    $windowEvidence = [Collections.Generic.List[object]]::new()
    $qualificationCount = 0
    $doneCount = 0
    $medianCount = 0
    foreach ($line in [IO.File]::ReadLines($LogName)) {
        $isSample = $line.StartsWith('BRAIN_MEMORY_SAMPLE ', [StringComparison]::Ordinal)
        $isQualification = $line.StartsWith('BRAIN_MEMORY_QUALIFICATION ', [StringComparison]::Ordinal)
        if ($isSample -or $isQualification) {
            $marker = if ($isSample) { 'BRAIN_MEMORY_SAMPLE ' } else { 'BRAIN_MEMORY_QUALIFICATION ' }
            $fields = Read-ProtocolFields $line $marker
            if ($fields.label -cne $JarLabel -or $fields.case -cne $CaseName -or
                $fields.phase -cne "$Phase" -or $fields.iterations -cne "$IterationCount" -or
                $fields.brains -cne '2000') {
                throw "Formal input mismatch: $line"
            }
            foreach ($numericField in @('cpuNs', 'wallNs', 'allocatedBytes', 'round')) {
                if ($fields[$numericField] -cnotmatch '^[0-9]+$') {
                    throw "Invalid formal counter: $line"
                }
            }
            foreach ($parityField in @('checksum', 'events', 'successes', 'mappers')) {
                if (-not $fields.ContainsKey($parityField) -or
                    [string]::IsNullOrEmpty($fields[$parityField])) {
                    throw "Missing formal parity field ${parityField}: $line"
                }
            }
            if ($fields.checksum -cnotmatch '^[0-9a-f]{16}$' -or
                $fields.events -cnotmatch '^[0-9]+$' -or
                $fields.successes -cnotmatch '^[^,:\s]+:[0-9]+(?:,[^,:\s]+:[0-9]+)*$' -or
                $fields.mappers -cnotmatch '^[^,:\s]+:[0-9]+(?:,[^,:\s]+:[0-9]+)*$') {
                throw "Invalid formal parity counter: $line"
            }
            $minimumCpu = if ($isSample) { 100000000L } else { 200000000L }
            if ([long]$fields.cpuNs -lt $minimumCpu -or [long]$fields.wallNs -le 0 -or
                [long]$fields.wallNs -gt 5000000000L) {
                throw "Unqualified formal window: $line"
            }
            if ($isSample) {
                $roundNumber = [int]$fields.round
                if ($roundNumber -ne $sampleRounds.Count + 1 -or $roundNumber -gt 9 -or
                    -not $sampleRounds.Add($roundNumber)) {
                    throw "Missing, duplicate or out-of-order sample: $line"
                }
            } else {
                if ($fields.round -cne '1' -or $sampleRounds.Count -ne 0) {
                    throw "Invalid qualification order: $line"
                }
                $qualificationCount++
            }
            $windowEvidence.Add([pscustomobject]@{
                kind = if ($isSample) { 'sample' } else { 'qualification' }
                round = $fields.round; checksum = $fields.checksum; events = $fields.events
                successes = $fields.successes; mappers = $fields.mappers; rawLine = $line
            })
        } elseif ($line.StartsWith('BRAIN_MEMORY_DONE ', [StringComparison]::Ordinal)) {
            $fields = Read-ProtocolFields $line 'BRAIN_MEMORY_DONE '
            if ($fields.label -cne $JarLabel -or $fields.mode -cne 'measure' -or $fields.cases -cne '1') {
                throw "Invalid formal completion: $line"
            }
            $doneCount++
        } elseif ($line.StartsWith('BRAIN_MEMORY_MEDIAN ', [StringComparison]::Ordinal)) {
            $fields = Read-ProtocolFields $line 'BRAIN_MEMORY_MEDIAN '
            if ($fields.label -cne $JarLabel -or $fields.case -cne $CaseName -or
                $fields.phase -cne "$Phase" -or $fields.iterations -cne "$IterationCount") {
                throw "Invalid formal summary: $line"
            }
            $medianCount++
        } elseif ($line.StartsWith('BRAIN_MEMORY_SUGGEST ', [StringComparison]::Ordinal) -or
            $line.StartsWith('BRAIN_MEMORY_CALIBRATION ', [StringComparison]::Ordinal)) {
            throw "Formal children must not recalibrate: $line"
        }
    }
    if ($sampleRounds.Count -ne 9 -or $qualificationCount -ne 1 -or
        $doneCount -ne 1 -or $medianCount -ne 1) {
        throw "Incomplete formal protocol for $JarLabel/$CaseName"
    }
    return [pscustomobject]@{
        label = $JarLabel; case = $CaseName; phase = $Phase; iterations = $IterationCount
        sampleCount = $sampleRounds.Count; windows = $windowEvidence.ToArray()
    }
}

$runSucceeded = $false
$runFailure = $null
try {
    $artifactPaths = @(Get-ArtifactPaths)
    $artifactIdentity = @($artifactPaths | ForEach-Object {
        [pscustomobject]@{ path = $_; sha256 = (Get-FileHash -LiteralPath $_ -Algorithm SHA256).Hash }
    })
    $benchmarkInventory = @(Get-ChildItem -LiteralPath $benchmarkDirectory -File `
        -Filter 'BrainMemoryDispatchBenchmark*.class' | Sort-Object FullName | ForEach-Object FullName)
    Write-NewJson (Join-Path $runDirectory 'inputs.json') ([ordered]@{
        prefix = $Prefix; startedUtc = [DateTime]::UtcNow.ToString('O')
        beforeJar = $beforeProductionJar; afterJar = $afterProductionJar
        java = $javaExecutable; jdkRelease = $jdkReleaseText; nativeDll = $nativeLibrary
        harness = $harnessDirectory; benchmarkMainClass = $benchmarkMainClass
        benchmarkClasses = $benchmarkInventory; libraries = $dependencyJars
        artifacts = $artifactIdentity; workingDirectory = $repositoryDirectory
        entry = $entryClass; jvm = $commonJvmOptions; phase = $Phase; cases = $caseNames
        order = @('before', 'after', 'after', 'before')
        expectedProcesses = 18; expectedCalibrationProcesses = 2; expectedMeasureProcesses = 16
        expectedFormalWindows = 144; warmupBeforeQualification = 5; warmupAfterQualification = 5
        minimumCalibrationCpuNs = 200000000; minimumCpuNs = 100000000; maximumWallNs = 5000000000
        classpathOrder = @('selected-production-jar', 'frozen-test-harness', 'frozen-dependency-jars')
        logEncoding = 'raw stdout and raw stderr in separate files'
        countPolicy = 'per-case ceil((2 * max(beforeSuggestion, afterSuggestion)) / phase) * phase'
        parityPolicy = 'exact raw checksum/events/successes/mappers across ABBA for each case/phase/count; qualification separately, samples by round'
    })
    foreach ($calibrationLabel in @('before', 'after')) {
        $calibrationChild = Invoke-Benchmark "calibrate-$calibrationLabel" `
            $calibrationLabel 'calibrate' 'all' 1
        $suggestionsByLabel[$calibrationLabel] = Read-Calibration $calibrationChild.stdout $calibrationLabel
    }
    foreach ($selectedCase in $caseNames) {
        $doubleMaximum = 2L * [Math]::Max(
            [long]$suggestionsByLabel.before[$selectedCase],
            [long]$suggestionsByLabel.after[$selectedCase])
        $roundedCount = $doubleMaximum + (($Phase - ($doubleMaximum % $Phase)) % $Phase)
        if ($roundedCount -le 0 -or $roundedCount -gt [int]::MaxValue) {
            throw "Common iteration count overflow for $selectedCase"
        }
        $selectedIterations[$selectedCase] = [int]$roundedCount
    }
    Write-NewJson (Join-Path $runDirectory 'calibration.json') ([ordered]@{
        phase = $Phase; suggestions = $suggestionsByLabel; commonIterations = $selectedIterations
        policy = 'double maximum per case, then round up to a multiple of phase; never retry'
    })
    foreach ($selectedCase in $caseNames) {
        $abbaPosition = 0
        $referenceWindows = $null
        foreach ($measureLabel in @('before', 'after', 'after', 'before')) {
            $abbaPosition++
            $measureChild = Invoke-Benchmark ("measure-$selectedCase-$abbaPosition-$measureLabel") `
                $measureLabel 'measure' $selectedCase $selectedIterations[$selectedCase]
            $formalEvidence = Read-FormalWindows $measureChild.stdout `
                $measureLabel $selectedCase $selectedIterations[$selectedCase]
            $formalWindowEvidence[$measureChild.name] = $formalEvidence
            $formalWindowCounts[$measureChild.name] = $formalEvidence.sampleCount
            if ($null -eq $referenceWindows) {
                $referenceWindows = $formalEvidence.windows
            } else {
                for ($windowIndex = 0; $windowIndex -lt $referenceWindows.Count; $windowIndex++) {
                    $expectedWindow = $referenceWindows[$windowIndex]
                    $observedWindow = $formalEvidence.windows[$windowIndex]
                    foreach ($comparedField in @('kind', 'round', 'checksum', 'events', 'successes', 'mappers')) {
                        if ($expectedWindow.$comparedField -cne $observedWindow.$comparedField) {
                            throw "ABBA parity mismatch: child=$($measureChild.name) " +
                                "kind=$($observedWindow.kind) round=$($observedWindow.round) " +
                                "field=$comparedField expected=$($expectedWindow.$comparedField) " +
                                "observed=$($observedWindow.$comparedField)"
                        }
                    }
                }
            }
        }
    }
    $totalWindows = ($formalWindowCounts.Values | Measure-Object -Sum).Sum
    if ($observedExitCodes.Count -ne 18 -or $formalWindowCounts.Count -ne 16 -or
        $totalWindows -ne 144 -or @($observedExitCodes.Values | Where-Object { $_ -cne 0 }).Count -ne 0) {
        throw 'Expected exactly 18 successful children and 144 formal windows'
    }
    Assert-Inputs
    $runSucceeded = $true
} catch {
    $runFailure = $_.Exception.ToString()
    throw
} finally {
    Write-NewJson (Join-Path $runDirectory 'observed-exits.json') $observedExitCodes
    Write-NewJson (Join-Path $runDirectory 'formal-windows.json') $formalWindowEvidence
    Write-NewJson (Join-Path $runDirectory 'run-result.json') ([ordered]@{
        success = $runSucceeded; failure = $runFailure
        attemptedChildren = $observedExitCodes.Count
        completedChildren = @($observedExitCodes.Values | Where-Object { $null -ne $_ }).Count
        formalProcesses = $formalWindowCounts.Count
        formalWindows = ($formalWindowCounts.Values | Measure-Object -Sum).Sum
        commonIterations = $selectedIterations
        finishedUtc = [DateTime]::UtcNow.ToString('O')
    })
    if ($runSucceeded) {
        Write-NewJson (Join-Path $runDirectory 'completion.json') $observedExitCodes
    }
    Write-Host "EVIDENCE $runDirectory"
}
