#Requires -Version 7.0
<#
Run explicitly with PowerShell 7 on Windows. Relative inputs resolve against
RepoRoot (default: this repository), regardless of the caller's directory.
Uses Java 25 and one fresh child JVM per routing/parity case; no benchmarks.
Compile EntityBackendProbe and build the production jar/DLL before running.

Exit codes: 0 = all 21 cases verified; 1 = failure; 2 = old JNI unverified.
Old JNI must come from the supplied frozen archive, never a fabricated DLL.
Export presence establishes expectations, not ABI compatibility.
#>
[CmdletBinding()]
param(
    [string]$RepoRoot = (Join-Path $PSScriptRoot '../..'),
    [string]$Java = 'C:\Program Files\Zulu\zulu-25\bin\java.exe',
    [string]$RuntimeJar = 'lattice-server/build/libs/lattice-server-1.21.11-R0.1-SNAPSHOT.jar',
    [string]$NativeDll = 'build/lattice-native/lattice.dll',
    [string]$Harness = 'lattice-server/build/classes/java/test',
    [string]$BaselineJar = 'build/reports/leaf-lattice-java25-20261212/baseline/jfr/block-01-B/versions/1.21.11/lattice-1.21.11.jar',
    [string]$Libraries = 'build/reports/leaf-lattice-java25-20261212/baseline/jfr/block-01-B/libraries',
    [string]$EvidenceRoot = 'build/reports/entity-ffm',
    [ValidateRange(10, 600)][int]$TimeoutSeconds = 120
)
Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

$repo = (Resolve-Path -LiteralPath $RepoRoot -ErrorAction Stop).ProviderPath
if (-not (Test-Path -LiteralPath (Join-Path $repo 'lattice-server') -PathType Container)) {
    throw "RepoRoot must name the Lattice repository: $repo"
}
if (-not $IsWindows -or -not [Environment]::Is64BitProcess) {
    throw 'This matrix requires 64-bit PowerShell on Windows'
}
if (-not [IO.Path]::IsPathRooted($EvidenceRoot)) { $EvidenceRoot = Join-Path $repo $EvidenceRoot }
$run = [IO.Path]::GetFullPath((Join-Path $EvidenceRoot (
    'entity-backend-matrix-' + [DateTime]::UtcNow.ToString('yyyyMMddTHHmmssfffZ') +
    '-' + [guid]::NewGuid().ToString('N'))))
if (Test-Path -LiteralPath $run) { throw "Refusing existing evidence path: $run" }
$null = New-Item -ItemType Directory -Path $run
$results = [Collections.Generic.List[object]]::new()
$artifacts = [Collections.Generic.List[object]]::new()
$overall = 1

$ffmSymbols = [ordered]@{
    'aabb' = @('lattice_aabb_scan_v1')
    'visibility' = @('lattice_visibility_scan_v1')
    'query' = @('lattice_entity_query_v1')
    'collision-offset' = @('lattice_collision_calc_max_offset_v1')
    'collision-aos' = @('lattice_collision_adjust_movement_v1')
    'collision-soa' = @('lattice_collision_adjust_movement_soa_v1')
    'collision-gather' = @('lattice_collision_adjust_movement_gather_v1')
    'los-single' = @('lattice_los_check_single_v1')
    'los-batch' = @('lattice_los_check_batch_v1')
    'brain-csr' = @('lattice_brain_evaluate_csr_v1')
    'brain-packed' = @('lattice_brain_evaluate_packed_v1')
    'approach' = @('lattice_approach_target_v1')
    'flee' = @('lattice_flee_target_v1')
    'home' = @('lattice_home_target_v1')
    'water' = @('lattice_water_target_v1')
    'biological' = @('lattice_biological_ai_decide_v1')
    'pathfinder' = @(
        'lattice_pathfinder_abi_v1', 'lattice_pathfinder_create_world_v1',
        'lattice_pathfinder_retire_world_v1', 'lattice_pathfinder_invalidate_v1',
        'lattice_pathfinder_covers_v1', 'lattice_pathfinder_diagnostics_v1',
        'lattice_pathfinder_search_v1')
    'spawn' = @('lattice_spawn_filter_v1')
}
$optionalJni = [ordered]@{
    'brain-jni' = @('NativeBrainEligibility_nativeAbiVersion',
        'NativeBrainEligibility_nativeEvaluate', 'NativeBrainEligibility_nativeEvaluatePackedInto')
    'query-counted-jni' = @('NativeEntityQuery_nativeQueryCounted')
    'biological-jni' = @('NativeBiologicalAi_nativeAbiVersion',
        'NativeBiologicalAi_nativeDecide', 'NativeBiologicalAi_nativeDecideForSpecies')
    'pathfinder-jni' = @('NativePathfinder_nativeAbiVersion', 'NativePathfinder_nativeCreateMirrorWorld',
        'NativePathfinder_nativeRetireMirrorWorld', 'NativePathfinder_nativeMirrorLifecycleDiagnostics',
        'NativePathfinder_nativeFindPath', 'NativePathfinder_nativeFindPathFromStateSnapshot',
        'NativePathfinder_nativeFindPathFromStateMirror', 'NativePathfinder_nativeInvalidateStateMirror',
        'NativePathfinder_nativeStateMirrorCovers')
    'spawn-jni' = @('NativeSpawnFilter_nativeFilterCandidates')
}
$partialCases = @(
    [pscustomobject]@{ name = 'missing-aabb'; capability = 'aabb'; symbol = $ffmSymbols['aabb'][0] }
    [pscustomobject]@{ name = 'missing-visibility'; capability = 'visibility'; symbol = $ffmSymbols['visibility'][0] }
    [pscustomobject]@{ name = 'missing-query'; capability = 'query'; symbol = $ffmSymbols['query'][0] }
    [pscustomobject]@{ name = 'missing-collision'; capability = 'collision-offset'; symbol = $ffmSymbols['collision-offset'][0] }
    [pscustomobject]@{ name = 'missing-los'; capability = 'los-single'; symbol = $ffmSymbols['los-single'][0] }
    [pscustomobject]@{ name = 'missing-brain'; capability = 'brain-csr'; symbol = $ffmSymbols['brain-csr'][0] }
    [pscustomobject]@{ name = 'missing-samplers'; capability = 'approach'; symbol = $ffmSymbols['approach'][0] }
    [pscustomobject]@{ name = 'missing-biological'; capability = 'biological'; symbol = $ffmSymbols['biological'][0] }
    [pscustomobject]@{ name = 'missing-spawn'; capability = 'spawn'; symbol = $ffmSymbols['spawn'][0] }
    foreach ($symbol in $ffmSymbols['pathfinder']) {
        [pscustomobject]@{ name = 'missing-' + ($symbol -creplace '^lattice_', '' -creplace '_v1$', '')
            capability = 'pathfinder'; symbol = $symbol }
    }
)
$requiredCases = @('current-ffm', 'disable-entity-ffm', 'native-disabled',
    'no-native-access-warn', 'old-jni') + @($partialCases | ForEach-Object name)

function Resolve-Input([string]$Path) {
    if (-not [IO.Path]::IsPathRooted($Path)) { $Path = Join-Path $repo $Path }
    return (Resolve-Path -LiteralPath $Path -ErrorAction Stop).ProviderPath
}
function Write-NewBytes([string]$Path, [byte[]]$Bytes) {
    $stream = [IO.File]::Open($Path, [IO.FileMode]::CreateNew, [IO.FileAccess]::Write, [IO.FileShare]::Read)
    try { $stream.Write($Bytes, 0, $Bytes.Length) } finally { $stream.Dispose() }
}
function Write-NewText([string]$Path, [string]$Text) {
    Write-NewBytes $Path ([Text.UTF8Encoding]::new($false).GetBytes($Text))
}
function Write-NewJson([string]$Path, $Value) {
    Write-NewText $Path (ConvertTo-Json -InputObject $Value -Depth 16)
}
function Record-Artifact([string]$Path, [string]$Role, [string]$Source = '') {
    $item = Get-Item -LiteralPath $Path
    $artifacts.Add([pscustomobject]@{
        role = $Role; path = $item.FullName; source = $Source
        bytes = $item.Length; sha256 = (Get-FileHash -LiteralPath $Path -Algorithm SHA256).Hash
    })
}
function Add-PreparationResult([string]$Name, [string]$Status, [string]$Reason) {
    $record = [pscustomobject]@{ name = $Name; status = $Status; exitCode = $null
        reason = $Reason; finishedUtc = [DateTime]::UtcNow.ToString('O') }
    $results.Add($record)
    Write-NewJson (Join-Path $run ($Name + '.preparation.json')) $record
}
function Check-Range([byte[]]$Data, [long]$Offset, [long]$Length) {
    if ($Offset -lt 0 -or $Length -lt 0 -or $Offset -gt $Data.LongLength - $Length) {
        throw "PE range out of bounds: offset=$Offset length=$Length"
    }
}
function U16([byte[]]$Data, [long]$Offset) {
    Check-Range $Data $Offset 2
    return [BitConverter]::ToUInt16($Data, [int]$Offset)
}
function U32([byte[]]$Data, [long]$Offset) {
    Check-Range $Data $Offset 4
    return [BitConverter]::ToUInt32($Data, [int]$Offset)
}
function Rva-Offset($Pe, [long]$Rva, [long]$Length) {
    if ($Rva -ge 0 -and $Rva -lt $Pe.Headers -and $Rva + $Length -le $Pe.Headers) {
        Check-Range $Pe.Data $Rva $Length
        return $Rva
    }
    foreach ($section in $Pe.Sections) {
        $delta = $Rva - $section.Rva
        if ($delta -ge 0 -and $delta + $Length -le $section.RawSize) {
            $offset = $section.Raw + $delta
            Check-Range $Pe.Data $offset $Length
            return $offset
        }
    }
    throw "Unmapped PE RVA $Rva length $Length"
}
function Read-Pe([byte[]]$Data) {
    if ((U16 $Data 0) -ne 0x5a4d) { throw 'Not a DOS/PE image' }
    $nt = [long](U32 $Data 0x3c)
    if ((U32 $Data $nt) -ne 0x4550) { throw 'Invalid PE signature' }
    if ((U16 $Data ($nt + 4)) -ne 0x8664) { throw 'Expected Windows AMD64 DLL' }
    if (((U16 $Data ($nt + 22)) -band 0x2000) -eq 0) { throw 'PE is not a DLL' }
    $count = U16 $Data ($nt + 6)
    $optionalSize = U16 $Data ($nt + 20)
    $optional = $nt + 24
    Check-Range $Data $optional $optionalSize
    if ($optionalSize -lt 120 -or (U16 $Data $optional) -ne 0x20b) {
        throw 'Expected PE32+ optional header with export directory'
    }
    if ((U32 $Data ($optional + 108)) -lt 1) { throw 'PE has no export directory' }
    $sections = @(
        for ($i = 0; $i -lt $count; $i++) {
            $at = $optional + $optionalSize + 40 * $i
            Check-Range $Data $at 40
            [pscustomobject]@{
                Rva = [long](U32 $Data ($at + 12))
                RawSize = [long](U32 $Data ($at + 16))
                Raw = [long](U32 $Data ($at + 20))
            }
        }
    )
    $pe = [pscustomobject]@{
        Data = $Data; Headers = [long](U32 $Data ($optional + 60)); Sections = $sections
        ExportRva = [long](U32 $Data ($optional + 112))
        ExportSize = [long](U32 $Data ($optional + 116))
        FunctionsOffset = 0L; NamesOffset = 0L; OrdinalsOffset = 0L
        Entries = @(); Functions = @()
    }
    if ($pe.ExportRva -eq 0 -or $pe.ExportSize -lt 40) { throw 'Missing PE exports' }
    $export = Rva-Offset $pe $pe.ExportRva 40
    $functions = [long](U32 $Data ($export + 20))
    $names = [long](U32 $Data ($export + 24))
    if ($functions -gt 1000000 -or $names -gt 1000000) { throw 'Unreasonable PE export count' }
    $pe.FunctionsOffset = Rva-Offset $pe (U32 $Data ($export + 28)) ($functions * 4)
    $pe.NamesOffset = Rva-Offset $pe (U32 $Data ($export + 32)) ($names * 4)
    $pe.OrdinalsOffset = Rva-Offset $pe (U32 $Data ($export + 36)) ($names * 2)
    $pe.Functions = @(for ($i = 0; $i -lt $functions; $i++) { U32 $Data ($pe.FunctionsOffset + $i * 4) })
    $seen = [Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
    $previous = $null
    $pe.Entries = @(
        for ($i = 0; $i -lt $names; $i++) {
            $nameRva = U32 $Data ($pe.NamesOffset + $i * 4)
            $start = Rva-Offset $pe $nameRva 1
            $end = $start
            while ($true) {
                if ($end - $start -gt 16384) { throw 'Unterminated PE export name' }
                $at = Rva-Offset $pe ($nameRva + $end - $start) 1
                if ($at -ne $end) { throw 'Noncontiguous PE export name' }
                if ($Data[$end] -eq 0) { break }
                if ($Data[$end] -gt 127) { throw 'Non-ASCII PE export name' }
                $end++
            }
            $name = [Text.Encoding]::ASCII.GetString($Data, [int]$start, [int]($end - $start))
            if (-not $seen.Add($name)) { throw "Duplicate export: $name" }
            if ($null -ne $previous -and [StringComparer]::Ordinal.Compare($previous, $name) -ge 0) {
                throw 'PE export names are not strictly sorted'
            }
            $previous = $name
            $ordinal = U16 $Data ($pe.OrdinalsOffset + $i * 2)
            if ($ordinal -ge $functions) { throw 'Export ordinal outside address table' }
            [pscustomobject]@{ Name = $name; NameRva = $nameRva; Offset = $start
                Ordinal = $ordinal; FunctionRva = $pe.Functions[$ordinal] }
        }
    )
    return $pe
}
function Export-Map($Pe) {
    $map = [Collections.Generic.Dictionary[string,object]]::new([StringComparer]::Ordinal)
    foreach ($entry in $Pe.Entries) { $map.Add($entry.Name, $entry) }
    return ,$map
}
function New-PartialExport($Pe, [string]$Symbol) {
    $map = Export-Map $Pe
    if (-not $map.ContainsKey($Symbol)) { throw "Current DLL missing partial-test target: $Symbol" }
    $index = -1
    for ($i = 0; $i -lt $Pe.Entries.Count; $i++) {
        if ($Pe.Entries[$i].Name -ceq $Symbol) { $index = $i; break }
    }
    $previous = if ($index -gt 0) { $Pe.Entries[$index - 1].Name } else { $null }
    $next = if ($index + 1 -lt $Pe.Entries.Count) { $Pe.Entries[$index + 1].Name } else { $null }
    $replacement = $null
    $changedIndex = -1
    # Preserve binary-search order without touching name RVAs, ordinals or EAT.
    for ($i = $Symbol.Length - 1; $i -ge 0 -and $null -eq $replacement; $i--) {
        foreach ($character in '0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ_abcdefghijklmnopqrstuvwxyz'.ToCharArray()) {
            if ($character -ceq $Symbol[$i]) { continue }
            $candidate = $Symbol.Substring(0, $i) + $character + $Symbol.Substring($i + 1)
            if ($map.ContainsKey($candidate)) { continue }
            if ($null -ne $previous -and [StringComparer]::Ordinal.Compare($previous, $candidate) -ge 0) { continue }
            if ($null -ne $next -and [StringComparer]::Ordinal.Compare($candidate, $next) -ge 0) { continue }
            $replacement = $candidate
            $changedIndex = $i
            break
        }
    }
    if ($null -eq $replacement) { throw "No sorted single-byte replacement for $Symbol" }
    $offset = [long]$map[$Symbol].Offset + $changedIndex
    $copy = [byte[]]$Pe.Data.Clone()
    $copy[$offset] = [byte][char]$replacement[$changedIndex]
    $after = Read-Pe $copy
    if ($after.Entries.Count -ne $Pe.Entries.Count -or $after.Functions.Count -ne $Pe.Functions.Count) {
        throw 'Export counts changed'
    }
    for ($i = 0; $i -lt $Pe.Entries.Count; $i++) {
        $beforeEntry = $Pe.Entries[$i]
        $afterEntry = $after.Entries[$i]
        $wanted = if ($i -eq $index) { $replacement } else { $beforeEntry.Name }
        if ($afterEntry.Name -cne $wanted -or $afterEntry.NameRva -ne $beforeEntry.NameRva -or
            $afterEntry.Offset -ne $beforeEntry.Offset -or $afterEntry.Ordinal -ne $beforeEntry.Ordinal -or
            $afterEntry.FunctionRva -ne $beforeEntry.FunctionRva) {
            throw "Unexpected export mapping change at index $i"
        }
    }
    # Exact whole-file comparison after restoring the sole edited byte.
    $copy[$offset] = $Pe.Data[$offset]
    if ([Convert]::ToBase64String($copy) -cne [Convert]::ToBase64String($Pe.Data)) {
        throw 'Bytes outside the selected export name changed'
    }
    $copy[$offset] = [byte][char]$replacement[$changedIndex]
    return [pscustomobject]@{
        Bytes = $copy
        Evidence = [pscustomobject]@{
            symbol = $Symbol; replacement = $replacement; offset = $offset
            beforeByte = $Pe.Data[$offset]; afterByte = $copy[$offset]; changedBytes = 1
            namesRemainStrictlySorted = $true; nameRvaTableUnchanged = $true
            ordinalTableUnchanged = $true; functionAddressTableUnchanged = $true
            allOtherBytesUnchanged = $true; before = $Pe.Entries; after = $after.Entries
            note = 'Only one export-name byte changes. PE checksum/signature is not repaired.'
        }
    }
}
function Get-JniExpectations($Map) {
    $expectations = [ordered]@{}
    $prefix = 'Java_com_latticemc_lattice_nativelib_'
    foreach ($capability in $optionalJni.Keys) {
        $present = @($optionalJni[$capability] | Where-Object { $Map.ContainsKey($prefix + $_) })
        if ($present.Count -ne 0 -and $present.Count -ne $optionalJni[$capability].Count) {
            throw "Incomplete JNI export family: $capability; cannot infer strict expectation"
        }
        foreach ($suffix in $present) {
            if ($Map[$prefix + $suffix].FunctionRva -eq 0) { throw "Null JNI export: $prefix$suffix" }
        }
        $expectations[$capability] = $present.Count -gt 0
    }
    return $expectations
}
function Get-ExpectedCapabilities([bool]$Loaded, [bool]$Ffm, [Collections.IDictionary]$Overrides) {
    if ($Ffm -and -not $Loaded) { throw 'FFM requires a loaded library' }
    $expected = [ordered]@{}
    foreach ($key in $ffmSymbols.Keys) { $expected[$key] = $Loaded -and $Ffm }
    foreach ($key in $optionalJni.Keys) { $expected[$key] = $Loaded }
    if ($null -ne $Overrides) {
        foreach ($key in $Overrides.Keys) {
            if (-not $expected.Contains($key) -or $Overrides[$key] -isnot [bool]) {
                throw "Unknown or nonboolean override: $key"
            }
            if ($Overrides[$key] -and (-not $Loaded -or (-not $Ffm -and $ffmSymbols.Contains($key)))) {
                throw "Override contradicts loaded/FFM expectation: $key"
            }
            $expected[$key] = $Overrides[$key]
        }
    }
    return $expected
}
function Test-ProbeOutput([string]$Stdout, [Collections.IDictionary]$Expected,
                          [bool]$Loaded, [bool]$Ffm, [bool]$Allowed) {
    if ($Stdout.IndexOf([char]0x1b) -ge 0) {
        throw 'Probe stdout contains terminal escape bytes; refusing decorated protocol output'
    }
    $headers = [regex]::Matches($Stdout,
        '(?m)^probe java=(\S+) expectedLoaded=(true|false) expectedFfm=(true|false) ffmAllowedBeforeLoad=(true|false) .*\r?$')
    if ($headers.Count -ne 1 -or $headers[0].Groups[1].Value -notmatch '^25(?:[.+-]|$)' -or
        [bool]::Parse($headers[0].Groups[2].Value) -ne $Loaded -or
        [bool]::Parse($headers[0].Groups[3].Value) -ne $Ffm -or
        [bool]::Parse($headers[0].Groups[4].Value) -ne $Allowed) {
        throw 'Probe Java version, input expectations or pre-load access snapshot mismatch'
    }
    $actual = [ordered]@{}
    $lines = [regex]::Matches($Stdout,
        '(?m)^capability ([a-z][a-z0-9-]*) expected=(true|false) actual=(true|false) PASS\r?$')
    if ($lines.Count -ne $Expected.Count) { throw "Expected $($Expected.Count) capability lines, found $($lines.Count)" }
    foreach ($line in $lines) {
        $key = $line.Groups[1].Value
        if (-not $Expected.Contains($key) -or $actual.Contains($key)) { throw "Unknown/duplicate capability: $key" }
        $value = [bool]::Parse($line.Groups[3].Value)
        if ([bool]::Parse($line.Groups[2].Value) -ne $Expected[$key] -or $value -ne $Expected[$key]) {
            throw "Capability expectation mismatch: $key"
        }
        $actual[$key] = $value
    }
    $passes = [regex]::Matches($Stdout,
        '(?m)^PASS backend=(\S+) loaded=(true|false) ffmCapabilities=(\d+)/18 checks=(\d+) checksum=(-?\d+)\r?$')
    if ($passes.Count -ne 1) { throw 'Expected exactly one 18-capability PASS line' }
    $pass = $passes[0]
    $ffmCount = @($ffmSymbols.Keys | Where-Object { $Expected[$_] }).Count
    if ([bool]::Parse($pass.Groups[2].Value) -ne $Loaded -or
        [int]$pass.Groups[3].Value -ne $ffmCount -or [int]$pass.Groups[4].Value -le 0) {
        throw 'PASS loaded flag, FFM count or check count mismatch'
    }
    $optionalJava = $Loaded -and (
        (-not $Expected['query'] -and -not $Expected['query-counted-jni']) -or
        ((-not $Expected['brain-csr'] -or -not $Expected['brain-packed']) -and -not $Expected['brain-jni']) -or
        (-not $Expected['biological'] -and -not $Expected['biological-jni']))
    $backend = if (-not $Loaded) { 'JAVA' }
        elseif ($ffmCount -eq 0) { if ($optionalJava) { 'JNI_JAVA' } else { 'JNI' } }
        elseif ($ffmCount -eq 18 -and -not $optionalJava) { 'FFM' }
        elseif ($optionalJava) { 'MIXED_FFM_JNI_JAVA' } else { 'MIXED_FFM_JNI' }
    if ($pass.Groups[1].Value -cne $backend) { throw "Expected backend $backend; found $($pass.Groups[1].Value)" }
    return [pscustomobject]@{
        passLine = $pass.Value.Trim(); backend = $backend; ffmCapabilities = $ffmCount
        checks = [int]$pass.Groups[4].Value; checksum = $pass.Groups[5].Value; capabilities = $actual
    }
}
function Stop-OwnedProcess([Diagnostics.Process]$Process) {
    if (-not $Process.HasExited) {
        $Process.Kill($true)
        if (-not $Process.WaitForExit(10000)) { throw "Child process did not exit after Kill: $($Process.Id)" }
    }
}
function Wait-OutputCopy([Threading.Tasks.Task]$Task) {
    if (-not $Task.Wait(10000)) { throw 'Timed out draining child output' }
    [void]$Task.GetAwaiter().GetResult()
}
function Run-Probe([string]$Name, [string]$Dll, [string[]]$Options,
                   [bool]$Loaded, [bool]$Ffm, [Collections.IDictionary]$Overrides = $null) {
    $expected = Get-ExpectedCapabilities $Loaded $Ffm $Overrides
    $overrideText = if ($null -eq $Overrides -or $Overrides.Count -eq 0) { '-' } else {
        @(
            foreach ($key in $Overrides.Keys) { "$key=$($Overrides[$key].ToString().ToLowerInvariant())" }
        ) -join ','
    }
    $caseDir = Join-Path $run $Name
    $null = New-Item -ItemType Directory -Path $caseDir
    $allowed = $Options -ccontains '--enable-native-access=ALL-UNNAMED' -and
        $Options -cnotcontains '-Dlattice.disableEntityFfm=true'
    # Terminal ANSI resets after a log newline can prefix the next protocol record.
    $argsList = @($Options) + @('-Xms128m', '-Xmx512m',
        '-Dterminal.ansi=false', '-Dterminal.jline=false', "-Dlattice.native.path=$Dll",
        '-Dlattice.native.download=false', "-Dlattice.native.cacheDir=$(Join-Path $caseDir 'cache')",
        '-cp', $script:classpath, 'com.latticemc.lattice.nativelib.EntityBackendProbe',
        $Loaded.ToString().ToLowerInvariant(), $Ffm.ToString().ToLowerInvariant(), $overrideText)
    $psi = [Diagnostics.ProcessStartInfo]::new()
    $psi.FileName = $script:javaPath
    $psi.WorkingDirectory = $caseDir
    $psi.UseShellExecute = $false
    $psi.CreateNoWindow = $true
    $psi.RedirectStandardOutput = $true
    $psi.RedirectStandardError = $true
    foreach ($arg in $argsList) { $psi.ArgumentList.Add($arg) }
    $removedKeys = @(
        foreach ($key in @('JAVA_TOOL_OPTIONS', '_JAVA_OPTIONS', 'JDK_JAVA_OPTIONS', 'CLASSPATH')) {
            if ($psi.Environment.ContainsKey($key)) { $null = $psi.Environment.Remove($key); $key }
        }
    )
    Write-NewJson (Join-Path $caseDir 'command.json') ([pscustomobject]@{
        executable = $psi.FileName; arguments = $argsList; workingDirectory = $caseDir
        removedEnvironmentKeys = $removedKeys; expectedLoaded = $Loaded; expectedFfm = $Ffm
        expectedFfmAllowedBeforeLoad = $allowed; expectedCapabilities = $expected
    })
    $proc = [Diagnostics.Process]::new()
    $proc.StartInfo = $psi
    $record = [ordered]@{
        name = $Name; status = 'FAIL'; exitCode = $null; pid = $null
        timedOut = $false; startedUtc = [DateTime]::UtcNow.ToString('O'); finishedUtc = $null
        validation = $null; error = $null
    }
    $started = $false
    $outStream = $null
    $errStream = $null
    $outTask = $null
    $errTask = $null
    try {
        $outStream = [IO.File]::Open((Join-Path $caseDir 'stdout.log'), 'CreateNew', 'Write', 'Read')
        $errStream = [IO.File]::Open((Join-Path $caseDir 'stderr.log'), 'CreateNew', 'Write', 'Read')
        if (-not $proc.Start()) { throw 'Process.Start returned false' }
        $started = $true
        $record.pid = $proc.Id
        $outTask = $proc.StandardOutput.BaseStream.CopyToAsync($outStream)
        $errTask = $proc.StandardError.BaseStream.CopyToAsync($errStream)
        if (-not $proc.WaitForExit($TimeoutSeconds * 1000)) {
            $record.timedOut = $true
            Stop-OwnedProcess $proc
        }
        $record.exitCode = $proc.ExitCode
        Wait-OutputCopy $outTask
        Wait-OutputCopy $errTask
        $outStream.Dispose()
        $errStream.Dispose()
        $outStream = $null
        $errStream = $null
        if ($record.timedOut) { throw "Probe exceeded $TimeoutSeconds seconds" }
        if ($record.exitCode -ne 0) { throw "Probe exited with code $($record.exitCode)" }
        $stdout = [IO.File]::ReadAllText((Join-Path $caseDir 'stdout.log'))
        $stderr = [IO.File]::ReadAllText((Join-Path $caseDir 'stderr.log'))
        $record.validation = Test-ProbeOutput $stdout $expected $Loaded $Ffm $allowed
        if ($Name -ceq 'no-native-access-warn' -and
            $stderr -notmatch '(?i)WARNING:.*(restricted|native access|native-access)') {
            throw 'Warn case produced no native-access/restricted-method warning'
        }
        $record.status = 'PASS'
    } catch {
        $record.error = $_.Exception.ToString()
    } finally {
        try {
            if ($started) { Stop-OwnedProcess $proc; $record.exitCode = $proc.ExitCode }
            if ($null -ne $outTask) { Wait-OutputCopy $outTask }
            if ($null -ne $errTask) { Wait-OutputCopy $errTask }
        } catch {
            $record.status = 'FAIL'
            $record.error = "$($record.error)`n$($_.Exception)"
        }
        if ($null -ne $outStream) { $outStream.Dispose() }
        if ($null -ne $errStream) { $errStream.Dispose() }
        $proc.Dispose()
        $record.finishedUtc = [DateTime]::UtcNow.ToString('O')
        $results.Add([pscustomobject]$record)
        Write-NewJson (Join-Path $caseDir 'result.json') ([pscustomobject]$record)
    }
}
function Run-OldJni([string[]]$Options, [string]$CurrentDll) {
    $baselinePath = $null
    try { $baselinePath = Resolve-Input $BaselineJar } catch {
        Add-PreparationResult 'old-jni' 'UNVERIFIED' "Frozen baseline archive unavailable: $($_.Exception.Message)"
        return
    }
    Record-Artifact $baselinePath 'frozen-baseline-archive'
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $archive = [IO.Compression.ZipFile]::OpenRead($baselinePath)
    try {
        $resource = 'META-INF/native/windows-x86_64/lattice.dll'
        $matches = @($archive.Entries | Where-Object { $_.FullName -ceq $resource })
        if ($matches.Count -ne 1) {
            Add-PreparationResult 'old-jni' 'UNVERIFIED' "Expected one $resource; found $($matches.Count)"
            return
        }
        $memory = [IO.MemoryStream]::new()
        $stream = $matches[0].Open()
        try { $stream.CopyTo($memory); $oldBytes = $memory.ToArray() }
        finally { $stream.Dispose(); $memory.Dispose() }
        $oldPath = Join-Path $run 'baseline-old-jni.dll'
        Write-NewBytes $oldPath $oldBytes
        Record-Artifact $oldPath 'frozen-baseline-native' ($baselinePath + '!/' + $resource)
        $oldPe = Read-Pe $oldBytes
        $oldMap = Export-Map $oldPe
        Write-NewJson (Join-Path $run 'old-jni-exports.json') $oldPe.Entries
        $oldEntityC = @($oldPe.Entries | Where-Object {
            $_.Name -cmatch '^lattice_(aabb|visibility|entity_query|collision|los|brain|approach|flee|home|water|biological|pathfinder|spawn)_'
        } | ForEach-Object Name)
        $jni = @($oldPe.Entries | Where-Object { $_.Name.StartsWith('Java_', [StringComparison]::Ordinal) })
        $same = (Get-FileHash -LiteralPath $CurrentDll -Algorithm SHA256).Hash -ceq
            (Get-FileHash -LiteralPath $oldPath -Algorithm SHA256).Hash
        if ($same -or $oldEntityC.Count -gt 0 -or $jni.Count -eq 0) {
            Add-PreparationResult 'old-jni' 'UNVERIFIED' (
                "Not a distinct JNI-only entity library: identical=$same; entityC=$($oldEntityC -join ','); JNI=$($jni.Count). No substitute fabricated.")
            return
        }
        $overrides = Get-JniExpectations $oldMap
        Write-NewJson (Join-Path $run 'old-jni-expectations.json') ([pscustomobject]@{
            source = 'actual PE exports'; groups = $optionalJni; expectations = $overrides
            limit = 'Present symbols must still pass runtime ABI checks; incompatible ABI remains FAIL.'
        })
        Run-Probe 'old-jni' $oldPath $Options $true $false $overrides
    } finally { $archive.Dispose() }
}

try {
    if ($ffmSymbols.Count -ne 18 -or $optionalJni.Count -ne 5 -or $requiredCases.Count -ne 21) {
        throw 'Matrix definition must contain 18 FFM capabilities, 5 JNI capabilities and 21 cases'
    }
    $javaPath = Resolve-Input $Java
    $releasePath = Join-Path ([IO.Path]::GetDirectoryName([IO.Path]::GetDirectoryName($javaPath))) 'release'
    if (-not (Test-Path -LiteralPath $releasePath -PathType Leaf) -or
        [IO.File]::ReadAllText($releasePath) -notmatch '(?m)^JAVA_VERSION="25(?:[.+"-])') {
        throw 'Expected a JDK 25 java.exe with matching release metadata'
    }
    $runtimePath = Resolve-Input $RuntimeJar
    $nativePath = Resolve-Input $NativeDll
    $harnessPath = Resolve-Input $Harness
    $librariesPath = Resolve-Input $Libraries
    $probeDir = Join-Path $harnessPath 'com/latticemc/lattice/nativelib'
    $null = Resolve-Input (Join-Path $probeDir 'EntityBackendProbe.class')
    Record-Artifact $PSCommandPath 'matrix-script'
    Record-Artifact $releasePath 'jdk-release-metadata'
    Record-Artifact $javaPath 'java'
    Record-Artifact $runtimePath 'runtime-jar'
    Record-Artifact $nativePath 'current-native-source'
    $probeClasses = @(Get-ChildItem -LiteralPath $probeDir -File -Filter 'EntityBackendProbe*.class' | Sort-Object Name)
    foreach ($probeClass in $probeClasses) { Record-Artifact $probeClass.FullName 'probe-class' }
    $deps = @(Get-ChildItem -LiteralPath $librariesPath -File -Recurse -Filter '*.jar' |
        Sort-Object FullName | ForEach-Object FullName)
    if ($deps.Count -eq 0) { throw 'No frozen dependency jars in Libraries' }
    foreach ($dep in $deps) { Record-Artifact $dep 'classpath-dependency' }
    $classpath = (@($harnessPath, $runtimePath) + $deps) -join [IO.Path]::PathSeparator
    Write-NewJson (Join-Path $run 'inputs.json') ([pscustomobject]@{
        repoRoot = $repo; java = $javaPath; runtimeJar = $runtimePath; nativeDll = $nativePath
        harness = $harnessPath; libraries = $librariesPath; classpath = $classpath
        requiredCases = $requiredCases; ffmSymbols = $ffmSymbols; optionalJni = $optionalJni
        timeoutSeconds = $TimeoutSeconds
    })
    $sourceBytes = [IO.File]::ReadAllBytes($nativePath)
    $current = Join-Path $run 'current.dll'
    Write-NewBytes $current $sourceBytes
    Record-Artifact $current 'current-native-snapshot' $nativePath
    $currentPe = Read-Pe $sourceBytes
    $currentMap = Export-Map $currentPe
    Write-NewJson (Join-Path $run 'current-exports.json') $currentPe.Entries
    foreach ($capability in $ffmSymbols.Keys) {
        foreach ($symbol in $ffmSymbols[$capability]) {
            if (-not $currentMap.ContainsKey($symbol) -or $currentMap[$symbol].FunctionRva -eq 0) {
                throw "Current DLL missing required $capability export: $symbol"
            }
        }
    }
    $currentJni = Get-JniExpectations $currentMap
    foreach ($capability in $currentJni.Keys) {
        if (-not $currentJni[$capability]) { throw "Current DLL missing JNI fallback group: $capability" }
    }
    $allow = @('--enable-native-access=ALL-UNNAMED', '--illegal-native-access=deny')
    Run-Probe 'current-ffm' $current $allow $true $true
    Run-Probe 'disable-entity-ffm' $current ($allow + '-Dlattice.disableEntityFfm=true') $true $false
    Run-Probe 'native-disabled' $current ($allow + '-Dlattice.disable=true') $false $false
    Run-Probe 'no-native-access-warn' $current @('--illegal-native-access=warn') $true $false

    foreach ($case in $partialCases) {
        try {
            $partial = New-PartialExport $currentPe $case.symbol
            $dll = Join-Path $run ($case.name + '.dll')
            Write-NewBytes $dll $partial.Bytes
            Record-Artifact $dll 'single-missing-c-abi-symbol' $current
            Write-NewJson (Join-Path $run ($case.name + '.exports.json')) $partial.Evidence
            $overrides = [ordered]@{}
            $overrides[$case.capability] = $false
            Run-Probe $case.name $dll $allow $true $true $overrides
        } catch {
            Add-PreparationResult $case.name 'FAIL' $_.Exception.ToString()
        }
    }
    try { Run-OldJni $allow $current } catch {
        Add-PreparationResult 'old-jni' 'FAIL' $_.Exception.ToString()
    }
} catch {
    Add-PreparationResult 'matrix-setup' 'FAIL' $_.Exception.ToString()
} finally {
    # Reject rebuilds during the run instead of mixing evidence from input versions.
    foreach ($artifact in $artifacts) {
        try {
            $now = (Get-FileHash -LiteralPath $artifact.path -Algorithm SHA256).Hash
            if ($now -cne $artifact.sha256) { throw "Input changed during matrix: $($artifact.path)" }
        } catch {
            $results.Add([pscustomobject]@{ name = 'artifact-stability'; status = 'FAIL'
                exitCode = $null; error = $_.Exception.ToString() })
        }
    }
    foreach ($name in $requiredCases) {
        $observed = @($results | Where-Object name -CEQ $name)
        if ($observed.Count -ne 1) {
            $results.Add([pscustomobject]@{ name = 'case-coverage'; status = 'FAIL'; exitCode = $null
                error = "Expected exactly one result for $name; found $($observed.Count)" })
        }
    }
    if (@($results | Where-Object status -EQ 'FAIL').Count -gt 0) { $overall = 1 }
    elseif (@($results | Where-Object status -EQ 'UNVERIFIED').Count -gt 0) { $overall = 2 }
    else { $overall = 0 }
    Write-NewJson (Join-Path $run 'artifacts.json') $artifacts.ToArray()
    Write-NewJson (Join-Path $run 'summary.json') ([pscustomobject]@{
        exitCode = $overall; repoRoot = $repo; evidence = $run
        ffmCapabilityCount = 18; optionalJniCapabilityCount = 5
        expectedCaseCount = 21; cases = $results.ToArray()
        scope = 'Java 25 production jar and real DLL; independent routing/parity child JVMs; no performance measurement'
        limits = @(
            'Prepared primitive-input probes do not establish world/plugin integration or server CPU acceptance.'
            'JNI export presence cannot prove ABI compatibility; runtime ABI failures remain failures.'
            'Missing or unsuitable old JNI artifact is UNVERIFIED; no substitute is synthesized.'
            'Partial DLLs change one export-name byte; checksum/signature is intentionally not repaired.')
    })
    $results | Format-Table name, status, exitCode -AutoSize
    Write-Output "Evidence: $run"
}
exit $overall
