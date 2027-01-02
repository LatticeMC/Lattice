#Requires -Version 7.0
<#
Frozen GateLifecycleBenchmark ABBA comparison; no calibration, retries or window selection.
Ticks is mandatory: the caller fixes one count for all four children before the batch.
Only the selected production jar changes on the classpath. Logs remain separate raw bytes.
Any failure retains evidence and prevents completion.json. Results describe the synthetic
2000-Brain Gate lifecycle workload, including instrumentation, not whole-server CPU.

Static syntax check (does not execute this script or Java):
  $tokens = $null; $errors = $null
  $null = [System.Management.Automation.Language.Parser]::ParseFile(
      (Resolve-Path './test-plugin/brain-bench/run_gate_lifecycle_benchmarks.ps1'),
      [ref]$tokens, [ref]$errors)
  if ($errors.Count) { throw ($errors | Out-String) }
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory)][ValidateNotNullOrEmpty()][string]$BeforeJar,
    [Parameter(Mandatory)][ValidateNotNullOrEmpty()][string]$AfterJar,
    [string]$Java = 'C:\Program Files\Zulu\zulu-25\bin\java.exe',
    [string]$NativeDll = 'build/lattice-native/lattice.dll',
    [string]$Harness = 'lattice-server/build/classes/java/test',
    [string]$Libraries = 'build/reports/leaf-lattice-java25-20261212/baseline/jfr/block-01-B/libraries',
    [string]$EvidenceRoot = 'build/reports/leaf-lattice-java25-20261212',
    [Parameter(Mandatory)][ValidateRange(1, 2147483647)][int]$Ticks
)
Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
$repositoryDirectory = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '../..')).ProviderPath
$runnerPath = $PSCommandPath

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
        (ConvertTo-Json -InputObject $Value -Depth 20))
    $stream = [IO.File]::Open(
        $OutputName, [IO.FileMode]::CreateNew, [IO.FileAccess]::Write, [IO.FileShare]::Read)
    try { $stream.Write($encoded, 0, $encoded.Length) } finally { $stream.Dispose() }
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
foreach ($productionJar in @($beforeProductionJar, $afterProductionJar)) {
    if ([IO.Path]::GetExtension($productionJar) -ine '.jar') {
        throw "A runtime production jar is required: $productionJar"
    }
}
$entryClass = 'net.minecraft.world.entity.ai.GateLifecycleBenchmark'
$benchmarkMainClass = Resolve-Input (Join-Path $harnessDirectory (
    'net/minecraft/world/entity/ai/GateLifecycleBenchmark.class'))
$dependencyJars = @(Get-ChildItem -LiteralPath $dependencyDirectory -Recurse -File -Filter '*.jar' |
    Sort-Object FullName | ForEach-Object FullName)
if ($dependencyJars.Count -eq 0) { throw "No dependency jars: $dependencyDirectory" }
$jarByLabel = [ordered]@{ before = $beforeProductionJar; after = $afterProductionJar }
$abbaOrder = @('before', 'after', 'after', 'before')
$commonJvmOptions = @(
    '--enable-native-access=ALL-UNNAMED', '--illegal-native-access=deny',
    '-Xms512m', '-Xmx512m', '-Dterminal.ansi=false', '-Dterminal.jline=false',
    "-Dlattice.native.path=$nativeLibrary", '-Dlattice.native.download=false'
)

function Get-ArtifactPaths {
    @($runnerPath, $javaExecutable, $beforeProductionJar, $afterProductionJar,
        $nativeLibrary, $jdkReleaseFile, $jdkModulesFile, $jdkVmFile) + @(
        Get-ChildItem -LiteralPath $harnessDirectory -Recurse -File -Filter '*.class' |
            ForEach-Object FullName
    ) + @(
        Get-ChildItem -LiteralPath $dependencyDirectory -Recurse -File -Filter '*.jar' |
            ForEach-Object FullName
    ) + @(
        # Include every runtime file, not only the launcher and VM DLL.
        foreach ($runtimeDirectory in @('bin', 'lib', 'conf')) {
            Get-ChildItem -LiteralPath (Join-Path $jdkDirectory $runtimeDirectory) -Recurse -File |
                ForEach-Object FullName
        }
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
    foreach ($artifact in $artifactIdentity) {
        if ((Get-FileHash -LiteralPath $artifact.path -Algorithm SHA256).Hash -cne $artifact.sha256) {
            throw "Input changed during the comparison: $($artifact.path)"
        }
    }
}

function Assert-NoInjectedOptions {
    foreach ($optionVariable in @('JAVA_TOOL_OPTIONS', '_JAVA_OPTIONS', 'JDK_JAVA_OPTIONS')) {
        if (-not [string]::IsNullOrEmpty([Environment]::GetEnvironmentVariable($optionVariable))) {
            throw "Unset $optionVariable before running the frozen comparison"
        }
    }
}

function Assert-NoJava([string]$Checkpoint) {
    # No exclusions: this also rejects a user's Leaf server and any Gradle JVM.
    $runningJava = @(Get-CimInstance -ClassName Win32_Process -Filter "Name = 'java.exe'" |
        Select-Object ProcessId, ParentProcessId, ExecutablePath, CommandLine)
    $javaProcessChecks.Add([pscustomobject]@{
        checkpoint = $Checkpoint; utc = [DateTime]::UtcNow.ToString('O'); processes = $runningJava
    })
    if ($runningJava.Count -ne 0) {
        throw "Existing java.exe prevents batch/child start at ${Checkpoint}: $(
            ConvertTo-Json -InputObject $runningJava -Depth 4 -Compress)"
    }
}

if (-not [IO.Path]::IsPathRooted($EvidenceRoot)) {
    $evidenceBase = Join-Path $repositoryDirectory $EvidenceRoot
} else {
    $evidenceBase = $EvidenceRoot
}
$runDirectory = Join-Path $evidenceBase (
    'gate-lifecycle-' + [DateTime]::UtcNow.ToString('yyyyMMddTHHmmssfffZ') + '-' +
    [guid]::NewGuid().ToString('N'))
if (Test-Path -LiteralPath $runDirectory) { throw "Existing evidence: $runDirectory" }
$null = New-Item -ItemType Directory -Path $runDirectory
$observedExitCodes = [ordered]@{}
$childReceipts = [Collections.Generic.List[object]]::new()
$formalEvidence = [Collections.Generic.List[object]]::new()
$javaProcessChecks = [Collections.Generic.List[object]]::new()

function Invoke-Benchmark([int]$Position, [string]$JarLabel) {
    $selectedJar = $jarByLabel[$JarLabel]
    # Production classes resolve from the selected frozen jar before all test classes.
    $classpath = (@($selectedJar, $harnessDirectory) + $dependencyJars) -join ';'
    $benchmarkArguments = @($JarLabel, $selectedJar, '5', '9', "$Ticks")
    $commandArguments = @($commonJvmOptions) + @('-cp', $classpath, $entryClass) + $benchmarkArguments
    $stem = "gate-lifecycle-$Position-$JarLabel"
    $stdoutName = Join-Path $runDirectory ($stem + '.log')
    $stderrName = Join-Path $runDirectory ($stem + '.stderr.log')
    $childInfo = [Diagnostics.ProcessStartInfo]::new()
    $childInfo.FileName = $javaExecutable
    $childInfo.WorkingDirectory = $repositoryDirectory
    $childInfo.UseShellExecute = $false
    $childInfo.CreateNoWindow = $true
    $childInfo.RedirectStandardOutput = $true
    $childInfo.RedirectStandardError = $true
    foreach ($argument in $commandArguments) { $childInfo.ArgumentList.Add($argument) }
    $childProcess = [Diagnostics.Process]::new()
    $childProcess.StartInfo = $childInfo
    $stdoutStream = $null
    $stderrStream = $null
    $stdoutCopy = $null
    $stderrCopy = $null
    $processStarted = $false
    $childExitCode = $null
    $childProcessId = $null
    $executionErrors = [Collections.Generic.List[string]]::new()
    $inputCheckError = $null
    $startedUtc = [DateTime]::UtcNow.ToString('O')
    try {
        $stdoutStream = [IO.File]::Open(
            $stdoutName, [IO.FileMode]::CreateNew, [IO.FileAccess]::Write, [IO.FileShare]::Read)
        $stderrStream = [IO.File]::Open(
            $stderrName, [IO.FileMode]::CreateNew, [IO.FileAccess]::Write, [IO.FileShare]::Read)
        Assert-Inputs
        Assert-NoInjectedOptions
        # The child has not started yet; check after expensive hashing, just before Start.
        Assert-NoJava $stem
        $processStarted = $childProcess.Start()
        if (-not $processStarted) { throw "Could not start $stem" }
        $childProcessId = $childProcess.Id
        $stdoutCopy = $childProcess.StandardOutput.BaseStream.CopyToAsync($stdoutStream)
        $stderrCopy = $childProcess.StandardError.BaseStream.CopyToAsync($stderrStream)
        $childProcess.WaitForExit()
        $childExitCode = $childProcess.ExitCode
    } catch {
        $executionErrors.Add($_.Exception.ToString())
        if ($processStarted) {
            try {
                if (-not $childProcess.HasExited) { $childProcess.Kill($true) }
                $childProcess.WaitForExit()
                $childExitCode = $childProcess.ExitCode
            } catch { $executionErrors.Add($_.Exception.ToString()) }
        }
    } finally {
        # Drain both raw streams even on failure before closing the evidence files.
        foreach ($copyTask in @($stdoutCopy, $stderrCopy)) {
            if ($null -ne $copyTask) {
                try { $null = $copyTask.GetAwaiter().GetResult() }
                catch { $executionErrors.Add($_.Exception.ToString()) }
            }
        }
        if ($null -ne $stdoutStream) { $stdoutStream.Dispose() }
        if ($null -ne $stderrStream) { $stderrStream.Dispose() }
        $childProcess.Dispose()
    }
    try { Assert-Inputs } catch { $inputCheckError = $_.Exception.ToString() }
    $stdoutHash = if (Test-Path -LiteralPath $stdoutName -PathType Leaf) {
        (Get-FileHash -LiteralPath $stdoutName -Algorithm SHA256).Hash
    } else { $null }
    $stderrHash = if (Test-Path -LiteralPath $stderrName -PathType Leaf) {
        (Get-FileHash -LiteralPath $stderrName -Algorithm SHA256).Hash
    } else { $null }
    $receipt = [pscustomobject][ordered]@{
        name = $stem; position = $Position; label = $JarLabel; jar = $selectedJar
        executable = $javaExecutable; commandArguments = $commandArguments
        entry = $entryClass; jvm = $commonJvmOptions; arguments = $benchmarkArguments
        ticks = $Ticks; warmup = 5; samples = 9; processId = $childProcessId
        startedUtc = $startedUtc; finishedUtc = [DateTime]::UtcNow.ToString('O')
        exitCode = $childExitCode; executionErrors = $executionErrors.ToArray()
        postInputCheckError = $inputCheckError
        stdout = $stdoutName; logSha256 = $stdoutHash
        stderr = $stderrName; stderrSha256 = $stderrHash
    }
    Write-NewJson (Join-Path $runDirectory ($stem + '.result.json')) $receipt
    $childReceipts.Add($receipt)
    $observedExitCodes[$stem] = $childExitCode
    if ($executionErrors.Count -ne 0 -or $null -ne $inputCheckError -or
        $null -eq $childExitCode -or $childExitCode -ne 0 -or
        $null -eq $stdoutHash -or $null -eq $stderrHash) {
        throw "Child failed: $stem exit=$childExitCode; errors=$($executionErrors -join '; ') " +
            "inputCheck=$inputCheckError; evidence: $runDirectory"
    }
    return $receipt
}

function Read-ProtocolFields([string]$Line, [string]$Marker, [string[]]$ExpectedFields) {
    $fields = [Collections.Generic.Dictionary[string, string]]::new([StringComparer]::Ordinal)
    foreach ($token in $Line.Substring($Marker.Length + 1).Split(' ')) {
        if ($token -cnotmatch '^[A-Za-z][A-Za-z0-9]*=[^\s=]+$') {
            throw "Malformed protocol token: $Line"
        }
        $pair = $token.Split('=', 2)
        if (-not $fields.TryAdd($pair[0], $pair[1])) { throw "Duplicate field: $Line" }
    }
    if ($fields.Count -ne $ExpectedFields.Count) { throw "Wrong field count: $Line" }
    foreach ($field in $ExpectedFields) {
        if (-not $fields.ContainsKey($field)) { throw "Missing field ${field}: $Line" }
    }
    return ,$fields
}

function Read-Counter([string]$Value) {
    if ($Value -cnotmatch '^(?:0|[1-9][0-9]*)$') { throw "Invalid integer counter: $Value" }
    return [long]::Parse($Value, [Globalization.CultureInfo]::InvariantCulture)
}

function Read-Decimal([string]$Value, [int]$Places) {
    if ($Value -cnotmatch ('^(?:0|[1-9][0-9]*)\.[0-9]{' + $Places + '}$')) {
        throw "Invalid decimal metric: $Value"
    }
    return [decimal]::Parse($Value, [Globalization.CultureInfo]::InvariantCulture)
}

$eventFields = @('rejects', 'accepts', 'starts', 'leafTicks', 'stops', 'timeouts',
    'sensors', 'stopAll', 'switches')
$parityFields = @('index', 'ticks', 'startTick', 'events', 'event', 'state', 'result') + $eventFields
$sampleFields = @('label', 'index', 'ticks', 'startTick', 'cpuMs', 'wallMs',
    'cpuNsPerBrainTick', 'wallNsPerBrainTick', 'bytesPerBrainTick', 'events', 'event', 'state', 'result') +
    $eventFields
$coverageFields = @('first', 'middle', 'last', 'empty', 'oneShotSameTick', 'persistent',
    'timeouts', 'stopAll', 'switches', 'expired', 'restarts', 'multiRunningTimed')
$metricFields = @('cpuNsPerBrainTick', 'wallNsPerBrainTick', 'bytesPerBrainTick')

function Read-FormalWindows($Receipt) {
    $traces = [Collections.Generic.List[string]]::new()
    $windows = [Collections.Generic.List[object]]::new()
    $origin = $null
    $coverage = $null
    $boundary = $null
    $reportedMedian = $null
    $computedMedian = [ordered]@{}
    foreach ($line in [IO.File]::ReadLines($Receipt.stdout)) {
        if (-not $line.StartsWith('GATE_', [StringComparison]::Ordinal)) {
            # Bootstrap.realStdoutPrintln uses the saved STDOUT directly. Never strip
            # logger prefixes or ANSI, or search a message for a usable sample window.
            if ($line.Contains('GATE_', [StringComparison]::Ordinal)) {
                throw "Prefixed/contaminated marker; inspect Bootstrap.realStdoutPrintln: $line"
            }
            continue
        }
        $separator = $line.IndexOf(' ')
        if ($separator -lt 0) { throw "Malformed marker: $line" }
        $marker = $line.Substring(0, $separator)
        switch -CaseSensitive ($marker) {
            'GATE_ORIGIN' {
                # jar may contain spaces, so origin is not split into whitespace tokens.
                $originPattern = '^GATE_ORIGIN label=(before|after) jar=(.+) java=(25[^\s]*) ' +
                    'brains=2000 warmup=5 samples=9 ticks=([1-9][0-9]*) seed=673a2bc19d04e85f$'
                if ($null -ne $origin -or $traces.Count -ne 0 -or $line -cnotmatch $originPattern) {
                    throw "Invalid/duplicate origin: $line"
                }
                if ($Matches[1] -cne $Receipt.label -or $Matches[2] -ine $Receipt.jar -or
                    $Matches[4] -cne "$Ticks") { throw "Origin input mismatch: $line" }
                $origin = $line
            }
            'GATE_TRACE' {
                if ($null -eq $origin -or $null -ne $coverage -or $traces.Count -ge 512) {
                    throw "Unexpected trace order/count: $line"
                }
                $fields = Read-ProtocolFields $line $marker @('tick', 'events', 'event', 'state', 'result', 'detail')
                if ((Read-Counter $fields.tick) -ne $traces.Count + 1 -or
                    (Read-Counter $fields.events) -le 0) { throw "Invalid trace counter: $line" }
                foreach ($field in @('event', 'state', 'result', 'detail')) {
                    if ($fields[$field] -cnotmatch '^[0-9a-f]{16}$') { throw "Invalid trace digest: $line" }
                }
                $traces.Add($line)
            }
            'GATE_COVERAGE' {
                if ($traces.Count -ne 512 -or $null -ne $coverage) { throw "Unexpected coverage: $line" }
                $fields = Read-ProtocolFields $line $marker $coverageFields
                foreach ($field in $coverageFields) {
                    $count = Read-Counter $fields[$field]
                    if (($field -ceq 'multiRunningTimed' -and $count -ne 0) -or
                        ($field -cne 'multiRunningTimed' -and $count -le 0)) {
                        throw "Incomplete lifecycle coverage: $line"
                    }
                }
                $coverage = $line
            }
            'GATE_BOUNDARY' {
                $expected = 'GATE_BOUNDARY multiRunning=outside-timing laterStopsEarlier=ok ' +
                    'stopPropagation=ok finalScanCme=ok tickIteratorCme=ok stopIteratorCme=ok'
                if ($null -eq $coverage -or $null -ne $boundary -or $line -cne $expected) {
                    throw "Invalid boundary protocol: $line"
                }
                $boundary = $line
            }
            'GATE_SAMPLE' {
                if ($null -eq $boundary -or $null -ne $reportedMedian -or $windows.Count -ge 9) {
                    throw "Unexpected sample order/count: $line"
                }
                $fields = Read-ProtocolFields $line $marker $sampleFields
                $sampleIndex = Read-Counter $fields.index
                if ($fields.label -cne $Receipt.label -or $fields.ticks -cne "$Ticks" -or
                    $sampleIndex -ne $windows.Count + 1 -or
                    (Read-Counter $fields.startTick) -ne ((5L + $sampleIndex - 1) * $Ticks)) {
                    throw "Sample input/order mismatch: $line"
                }
                foreach ($field in @('event', 'state', 'result')) {
                    if ($fields[$field] -cnotmatch '^[0-9a-f]{16}$') { throw "Invalid sample digest: $line" }
                }
                $counterSum = 0L
                foreach ($field in $eventFields) { $counterSum += Read-Counter $fields[$field] }
                if ((Read-Counter $fields.events) -le 0 -or $counterSum -ne (Read-Counter $fields.events)) {
                    throw "Invalid sample event counts: $line"
                }
                $cpuMs = Read-Decimal $fields.cpuMs 3
                $wallMs = Read-Decimal $fields.wallMs 3
                $cpuNs = Read-Decimal $fields.cpuNsPerBrainTick 3
                $wallNs = Read-Decimal $fields.wallNsPerBrainTick 3
                $bytes = Read-Decimal $fields.bytesPerBrainTick 4
                if ($cpuMs -lt 100 -or $wallMs -le 0 -or $wallMs -gt 5000 -or
                    $cpuNs -le 0 -or $wallNs -le 0) { throw "Unqualified sample window: $line" }
                # Both displayed metrics are rounded; compare their rounding intervals.
                $scale = [decimal]$Ticks * 2000 / 1000000
                $roundingTolerance = [decimal]0.0005 * (1 + $scale)
                if ([decimal]::Abs($cpuMs - $cpuNs * $scale) -gt $roundingTolerance -or
                    [decimal]::Abs($wallMs - $wallNs * $scale) -gt $roundingTolerance) {
                    throw "Inconsistent normalized sample metrics: $line"
                }
                $parity = [ordered]@{}
                foreach ($field in $parityFields) { $parity[$field] = $fields[$field] }
                $windows.Add([pscustomobject]@{
                    index = $sampleIndex; ticks = $Ticks; startTick = [long]$fields.startTick
                    cpuMs = $cpuMs; wallMs = $wallMs; cpuNsPerBrainTick = $cpuNs
                    wallNsPerBrainTick = $wallNs; bytesPerBrainTick = $bytes
                    parity = $parity; rawLine = $line
                })
            }
            'GATE_MEDIAN' {
                if ($windows.Count -ne 9 -or $null -ne $reportedMedian) { throw "Unexpected median: $line" }
                $fields = Read-ProtocolFields $line $marker (@('label', 'ticks') + $metricFields +
                    @('cpuMsPer2000BrainTicks'))
                if ($fields.label -cne $Receipt.label -or $fields.ticks -cne "$Ticks") {
                    throw "Median input mismatch: $line"
                }
                foreach ($field in $metricFields) {
                    $places = if ($field -ceq 'bytesPerBrainTick') { 4 } else { 3 }
                    $value = Read-Decimal $fields[$field] $places
                    $sorted = @($windows | ForEach-Object { $_.$field } | Sort-Object)
                    $computedMedian[$field] = $sorted[4]
                    if ($value -ne $sorted[4]) { throw "Median does not match all nine windows: $line" }
                }
                $reportedCpuMs = Read-Decimal $fields.cpuMsPer2000BrainTicks 6
                $computedCpuMs = $computedMedian.cpuNsPerBrainTick * [decimal]0.002
                if ([decimal]::Abs($reportedCpuMs - $computedCpuMs) -gt [decimal]0.0000015) {
                    throw "Inconsistent median CPU conversion: $line"
                }
                $computedMedian['cpuMsPer2000BrainTicks'] = $computedCpuMs
                $reportedMedian = $line
            }
            default { throw "Unknown Gate protocol marker: $line" }
        }
    }
    if ($null -eq $origin -or $traces.Count -ne 512 -or $null -eq $coverage -or
        $null -eq $boundary -or $windows.Count -ne 9 -or $null -eq $reportedMedian) {
        throw "Incomplete Gate protocol for $($Receipt.name)"
    }
    return [pscustomobject]@{
        name = $Receipt.name; position = $Receipt.position; label = $Receipt.label
        ticks = $Ticks; origin = $origin; traces = $traces.ToArray(); coverage = $coverage
        boundary = $boundary; windows = $windows.ToArray()
        reportedMedian = $reportedMedian; recomputedP50 = $computedMedian
    }
}

function Assert-Parity($Reference, $Observed) {
    for ($traceIndex = 0; $traceIndex -lt 512; $traceIndex++) {
        if ($Reference.traces[$traceIndex] -cne $Observed.traces[$traceIndex]) {
            throw "ABBA trace mismatch: $($Observed.name) tick=$($traceIndex + 1)"
        }
    }
    if ($Reference.coverage -cne $Observed.coverage -or $Reference.boundary -cne $Observed.boundary) {
        throw "ABBA coverage/boundary mismatch: $($Observed.name)"
    }
    for ($sampleIndex = 0; $sampleIndex -lt 9; $sampleIndex++) {
        foreach ($field in $parityFields) {
            if ($Reference.windows[$sampleIndex].parity[$field] -cne
                $Observed.windows[$sampleIndex].parity[$field]) {
                throw "ABBA sample mismatch: $($Observed.name) index=$($sampleIndex + 1) field=$field"
            }
        }
    }
}

function New-MetricSummary([string]$Metric) {
    $beforeFirst = $formalEvidence[0].recomputedP50[$Metric]
    $afterFirst = $formalEvidence[1].recomputedP50[$Metric]
    $afterSecond = $formalEvidence[2].recomputedP50[$Metric]
    $beforeLast = $formalEvidence[3].recomputedP50[$Metric]
    $beforeSum = $beforeFirst + $beforeLast
    $afterSum = $afterFirst + $afterSecond
    return [ordered]@{
        childP50InAbbaOrder = @($beforeFirst, $afterFirst, $afterSecond, $beforeLast)
        beforeP50Sum = $beforeSum; afterP50Sum = $afterSum
        bOverA = if ($beforeSum -ne 0) { $afterSum / $beforeSum } else { $null }
        beforeDriftAbsolute = $beforeLast - $beforeFirst
        beforeDriftRatio = if ($beforeFirst -ne 0) { $beforeLast / $beforeFirst } else { $null }
        beforeDriftPercent = if ($beforeFirst -ne 0) {
            100 * ($beforeLast / $beforeFirst - 1)
        } else { $null }
    }
}

$runSucceeded = $false
$runFailure = $null
$artifactIdentity = @()
$artifactPaths = @()
try {
    Assert-NoInjectedOptions
    Assert-NoJava 'batch-preflight'
    $artifactPaths = @(Get-ArtifactPaths)
    $artifactIdentity = @($artifactPaths | ForEach-Object {
        [pscustomobject]@{ path = $_; sha256 = (Get-FileHash -LiteralPath $_ -Algorithm SHA256).Hash }
    })
    Assert-Inputs
    Write-NewJson (Join-Path $runDirectory 'inputs.json') ([ordered]@{
        startedUtc = [DateTime]::UtcNow.ToString('O'); runner = $runnerPath
        beforeJar = $beforeProductionJar; afterJar = $afterProductionJar
        java = $javaExecutable; jdkRelease = $jdkReleaseText; nativeDll = $nativeLibrary
        harness = $harnessDirectory; benchmarkMainClass = $benchmarkMainClass
        libraries = $dependencyJars; artifacts = $artifactIdentity
        workingDirectory = $repositoryDirectory; entry = $entryClass; jvm = $commonJvmOptions
        ticks = $Ticks; warmup = 5; samplesPerChild = 9; brains = 2000
        order = $abbaOrder; expectedChildren = 4; expectedFormalWindows = 36
        expectedTraceLinesPerChild = 512; minimumCpuMs = 100; maximumWallMs = 5000
        classpathOrder = @('selected-production-jar', 'frozen-test-harness', 'frozen-dependency-jars')
        logEncoding = 'separate raw stdout/stderr bytes; no ANSI cleaning or prefix stripping'
        markerPolicy = 'bare markers from Bootstrap.realStdoutPrintln; reject prefixed markers'
        ticksPolicy = 'caller-fixed once for all children; no calibration, retries, or extra children'
        parityPolicy = 'exact trace/coverage/boundary; sample counters/digests by index across ABBA'
        scope = 'synthetic 2000-Brain Gate lifecycle, including instrumentation; not whole-server CPU'
    })
    for ($position = 1; $position -le 4; $position++) {
        $receipt = Invoke-Benchmark $position $abbaOrder[$position - 1]
        $evidence = Read-FormalWindows $receipt
        $formalEvidence.Add($evidence)
        if ($position -gt 1) { Assert-Parity $formalEvidence[0] $evidence }
        Write-Host "PASS $($receipt.name)"
    }
    if ($observedExitCodes.Count -ne 4 -or $formalEvidence.Count -ne 4 -or
        @($observedExitCodes.Values | Where-Object { $null -eq $_ -or $_ -ne 0 }).Count -ne 0 -or
        ($formalEvidence | ForEach-Object { $_.windows.Count } | Measure-Object -Sum).Sum -ne 36) {
        throw 'Expected exactly four successful ABBA children and all 36 formal windows'
    }
    Assert-Inputs
    foreach ($receipt in $childReceipts) {
        if ((Get-FileHash -LiteralPath $receipt.stdout -Algorithm SHA256).Hash -cne $receipt.logSha256 -or
            (Get-FileHash -LiteralPath $receipt.stderr -Algorithm SHA256).Hash -cne $receipt.stderrSha256) {
            throw "Raw log changed after receipt: $($receipt.name)"
        }
    }
    $metrics = [ordered]@{}
    foreach ($metric in $metricFields) { $metrics[$metric] = New-MetricSummary $metric }
    Write-NewJson (Join-Path $runDirectory 'summary.json') ([ordered]@{
        scope = 'synthetic 2000-Brain Gate lifecycle including instrumentation; not whole-server CPU'
        ticks = $Ticks; order = $abbaOrder; formalWindows = 36
        bOverAFormula = '(after child 2 p50 + after child 3 p50) / (before child 1 p50 + before child 4 p50)'
        beforeDriftFormula = 'before child 4 p50 / before child 1 p50; percent = 100 * (ratio - 1)'
        zeroDenominatorPolicy = 'ratio and drift percent are null when the denominator is zero'
        medianPolicy = 'fifth sorted value of all nine printed samples per child; no pooled median'
        metrics = $metrics; children = $formalEvidence.ToArray()
        rounding = 'printed sample medians; CPU conversion tolerates only documented decimal rounding'
    })
    $runSucceeded = $true
} catch {
    $runFailure = $_.Exception.ToString()
    throw
} finally {
    Write-NewJson (Join-Path $runDirectory 'observed-exits.json') $observedExitCodes
    Write-NewJson (Join-Path $runDirectory 'formal-windows.json') $formalEvidence.ToArray()
    Write-NewJson (Join-Path $runDirectory 'java-process-checks.json') $javaProcessChecks.ToArray()
    Write-NewJson (Join-Path $runDirectory 'run-result.json') ([ordered]@{
        success = $runSucceeded; failure = $runFailure; ticks = $Ticks
        attemptedChildren = $observedExitCodes.Count
        completedChildren = @($observedExitCodes.Values | Where-Object { $null -ne $_ }).Count
        parsedChildren = $formalEvidence.Count
        formalWindows = ($formalEvidence | ForEach-Object { $_.windows.Count } | Measure-Object -Sum).Sum
        finishedUtc = [DateTime]::UtcNow.ToString('O')
    })
    if ($runSucceeded) {
        Write-NewJson (Join-Path $runDirectory 'completion.json') ([ordered]@{
            success = $true; order = $abbaOrder; ticks = $Ticks
            children = $childReceipts.ToArray(); summary = (Join-Path $runDirectory 'summary.json')
            completedUtc = [DateTime]::UtcNow.ToString('O')
        })
    }
    Write-Host "EVIDENCE $runDirectory"
}
