#Requires -Version 7.0
<#
Run explicitly with PowerShell 7 on Windows, after other builds/probes have stopped.
Builds Java 21 main classes and jars, then compiles the existing standalone probe.
No testClasses, tests, benchmarks, native build, server startup, or Java 25 restore.
The caller must rebuild Java 25 afterwards; JAVA_HOME/PATH changes are restored.
Gradle uses its existing wrapper cache and --offline. The probe loads a frozen copy
of the real DLL by absolute override, with native downloads disabled.
Exit 0 requires every gate below, including a real child exit code of zero.
Relative inputs resolve against RepoRoot, including the default EvidenceRoot.
#>
[CmdletBinding()]
param(
    [string]$RepoRoot = (Join-Path $PSScriptRoot '../..'),
    [string]$Java21_HOME = 'C:\Program Files\Dragonwell\dragonwell-21.0.12.0.12+8-GA',
    [string]$ServerJar = 'lattice-server/build/libs/lattice-server-1.21.11-R0.1-SNAPSHOT.jar',
    [string]$ApiJar = 'lattice-api/build/libs/lattice-api-1.21.11-R0.1-SNAPSHOT.jar',
    [string]$NativeDll = 'build/lattice-native/lattice.dll',
    [string]$Libraries = 'build/reports/leaf-lattice-java25-20261212/baseline/jfr/block-01-B/libraries',
    [string]$EvidenceRoot = 'build/reports/leaf-lattice-java25-20261212'
)
Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $false
if (-not $IsWindows -or -not [Environment]::Is64BitProcess) {
    throw 'Requires 64-bit PowerShell 7 on Windows'
}
$repo = (Resolve-Path -LiteralPath $RepoRoot).ProviderPath
if (-not (Test-Path -LiteralPath (Join-Path $repo 'lattice-server') -PathType Container)) {
    throw "Not the Lattice repository: $repo"
}
if (-not [IO.Path]::IsPathRooted($EvidenceRoot)) { $EvidenceRoot = Join-Path $repo $EvidenceRoot }
$evidenceParent = (Resolve-Path -LiteralPath $EvidenceRoot).ProviderPath
if ($evidenceParent.Contains(';')) { throw "Classpath-unsafe evidence path: $evidenceParent" }
$run = Join-Path $evidenceParent ('java21-compatibility-' +
    [DateTime]::UtcNow.ToString('yyyyMMddTHHmmssfffZ') + '-' + [guid]::NewGuid().ToString('N'))
if (Test-Path -LiteralPath $run) { throw "Refusing existing evidence directory: $run" }
$null = New-Item -ItemType Directory -Path $run
$originalLocation = Get-Location
$savedEnvironment = @{}
$trackedInputs = [Collections.Generic.List[object]]::new()
$stage = 'preflight'
$overallExit = 1
$failure = $null

function Write-NewText([string]$Path, [string]$Text) {
    $stream = [IO.File]::Open($Path, [IO.FileMode]::CreateNew, [IO.FileAccess]::Write, [IO.FileShare]::Read)
    try {
        $bytes = [Text.UTF8Encoding]::new($false).GetBytes($Text)
        $stream.Write($bytes, 0, $bytes.Length)
    } finally { $stream.Dispose() }
}
function Write-NewJson([string]$Path, $Value) {
    Write-NewText $Path (ConvertTo-Json -InputObject $Value -Depth 20)
}
function Resolve-Input([string]$Path, [string]$Kind = 'Leaf') {
    if (-not [IO.Path]::IsPathRooted($Path)) { $Path = Join-Path $repo $Path }
    $resolved = (Resolve-Path -LiteralPath $Path).ProviderPath
    if (-not (Test-Path -LiteralPath $resolved -PathType $Kind)) { throw "Expected $Kind input: $resolved" }
    if ($resolved.Contains(';')) { throw "Classpath-unsafe semicolon in path: $resolved" }
    return $resolved
}
function Track-Input([string]$Path, [string]$Role) {
    $record = [pscustomobject]@{
        role = $Role; path = $Path
        sha256 = (Get-FileHash -LiteralPath $Path -Algorithm SHA256).Hash
        bytes = (Get-Item -LiteralPath $Path).Length
    }
    $trackedInputs.Add($record)
    return $record
}
function Copy-Frozen([string]$Source, [string]$Destination, [string]$Role) {
    $record = Track-Input $Source $Role
    [IO.File]::Copy($Source, $Destination, $false)
    if ((Get-FileHash -LiteralPath $Destination -Algorithm SHA256).Hash -cne $record.sha256) {
        throw "Copy/hash mismatch: $Source -> $Destination"
    }
    $null = Track-Input $Destination ('frozen-' + $Role)
    return $Destination
}
function Invoke-Logged([string]$Name, [string]$Executable, [string[]]$Arguments) {
    $log = Join-Path $run ($Name + '.log')
    Write-NewJson (Join-Path $run ($Name + '.command.json')) ([ordered]@{
        executable = $Executable; arguments = $Arguments; workingDirectory = (Get-Location).ProviderPath
        startedUtc = [DateTime]::UtcNow.ToString('O')
    })
    $stream = [IO.File]::Open($log, [IO.FileMode]::CreateNew, [IO.FileAccess]::Write, [IO.FileShare]::Read)
    $writer = [IO.StreamWriter]::new($stream, [Text.UTF8Encoding]::new($false))
    $writer.AutoFlush = $true
    $childExit = $null
    $launchFailure = $null
    try {
        # Do not truncate or select from this pipeline: consume all native output.
        & $Executable @Arguments 2>&1 | ForEach-Object { $writer.WriteLine($_.ToString()) }
        $childExit = $LASTEXITCODE
    } catch {
        $launchFailure = $_.ToString()
        $writer.WriteLine($launchFailure)
        throw
    } finally {
        $writer.Dispose()
        Write-NewJson (Join-Path $run ($Name + '.exit.json')) ([ordered]@{
            exitCode = $childExit; launchFailure = $launchFailure
            finishedUtc = [DateTime]::UtcNow.ToString('O')
        })
    }
    if ($null -eq $childExit -or $childExit -ne 0) {
        throw "$Name failed: exit=$childExit; original output: $log"
    }
}
function Assert-WrapperCached([string]$WrapperProperties, [string]$CacheRoot) {
    $properties = [IO.File]::ReadAllText($WrapperProperties)
    foreach ($setting in @('distributionBase=GRADLE_USER_HOME', 'distributionPath=wrapper/dists',
            'zipStoreBase=GRADLE_USER_HOME', 'zipStorePath=wrapper/dists')) {
        if ($properties -cnotmatch ('(?m)^' + [regex]::Escape($setting) + '\r?$')) {
            throw "Unsupported wrapper cache layout; inspect before running: $setting"
        }
    }
    $urlRecords = [regex]::Matches($properties, '(?m)^distributionUrl=(.+?)\r?$')
    if ($urlRecords.Count -ne 1) { throw 'Expected exactly one wrapper distributionUrl' }
    $url = $urlRecords[0].Groups[1].Value.Replace('\:', ':')
    $archiveBase = [IO.Path]::GetFileNameWithoutExtension(([uri]$url).AbsolutePath)
    if ($archiveBase -cnotmatch '^(gradle-[0-9]+(?:\.[0-9]+)+)-bin$') {
        throw "Unsupported wrapper archive: $archiveBase"
    }
    $gradleDirectory = $Matches[1]
    $md5 = [Security.Cryptography.MD5]::Create()
    try { $digest = $md5.ComputeHash([Text.Encoding]::UTF8.GetBytes($url)) } finally { $md5.Dispose() }
    $number = [Numerics.BigInteger]::new($digest, $true, $true)
    $hash = ''
    do {
        $remainder = [Numerics.BigInteger]::Zero
        $number = [Numerics.BigInteger]::DivRem($number, 36, [ref]$remainder)
        $hash = '0123456789abcdefghijklmnopqrstuvwxyz'[[int]$remainder] + $hash
    } while ($number -gt 0)
    $distribution = Join-Path $CacheRoot "wrapper/dists/$archiveBase/$hash"
    foreach ($relative in @("$archiveBase.zip.ok", "$gradleDirectory/bin/gradle.bat",
            "$gradleDirectory/lib/gradle-launcher-$($gradleDirectory.Substring(7)).jar")) {
        if (-not (Test-Path -LiteralPath (Join-Path $distribution $relative) -PathType Leaf)) {
            throw "Wrapper is not already installed; refusing bootstrap/download: $distribution/$relative"
        }
    }
    return $distribution
}
function Read-ClassHeader([IO.Stream]$Stream) {
    $header = [byte[]]::new(8)
    $count = 0
    while ($count -lt 8) {
        $read = $Stream.Read($header, $count, 8 - $count)
        if ($read -eq 0) { throw 'Truncated class header' }
        $count += $read
    }
    if ($header[0] -ne 0xca -or $header[1] -ne 0xfe -or
            $header[2] -ne 0xba -or $header[3] -ne 0xbe) { throw 'Invalid class magic' }
    return [pscustomobject]@{
        major = (([int]$header[6] -shl 8) -bor $header[7])
        minor = (([int]$header[4] -shl 8) -bor $header[5])
    }
}
function Audit-Jar([string]$Path, [bool]$ProductionJar, [string[]]$RequiredClasses = @()) {
    $zip = [IO.Compression.ZipFile]::OpenRead($Path)
    $violations = [Collections.Generic.List[string]]::new()
    $seen = [Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
    $versions = @{}
    $classCount = 0
    $ignoredVersions = 0
    try {
        $manifests = @($zip.Entries | Where-Object { $_.FullName -ceq 'META-INF/MANIFEST.MF' })
        if ($manifests.Count -gt 1) { $violations.Add('Duplicate manifest') }
        $multiRelease = $false
        if ($manifests.Count -eq 1) {
            $reader = [IO.StreamReader]::new($manifests[0].Open())
            try {
                $manifest = $reader.ReadToEnd() -replace '\r?\n ', ''
                $multiRelease = $manifest -match '(?im)^Multi-Release:\s*true\s*\r?$'
            } finally { $reader.Dispose() }
        }
        foreach ($entry in $zip.Entries) {
            if (-not $entry.FullName.EndsWith('.class', [StringComparison]::Ordinal)) { continue }
            if (-not $seen.Add($entry.FullName)) { $violations.Add("Duplicate class entry: $($entry.FullName)") }
            $logicalName = $entry.FullName
            $effective = $true
            if ($logicalName -cmatch '^META-INF/versions/([0-9]+)/(.+)$') {
                $version = [int]$Matches[1]
                $logicalName = $Matches[2]
                $effective = $multiRelease -and $version -ge 9 -and $version -le 21
                if (-not $effective) { $ignoredVersions++ }
            }
            if ($logicalName -cmatch '^com/latticemc/lattice/nativelib/(?:[^/]*Ffm|EntityDowncalls)(?:\$[^/]*)?\.class$' -or
                    $logicalName.StartsWith('java/lang/foreign/', [StringComparison]::Ordinal)) {
                $violations.Add("FFM implementation remains: $($entry.FullName)")
            }
            if (-not $ProductionJar -and
                    $logicalName -cmatch '^(?:com/latticemc/lattice/|net/minecraft/|org/bukkit/)') {
                $violations.Add("Baseline dependency shadows rebuilt production: $($entry.FullName)")
            }
            if (-not $ProductionJar -and -not $effective) { continue }
            $stream = $entry.Open()
            try { $header = Read-ClassHeader $stream } finally { $stream.Dispose() }
            $key = "$($header.major)/$($header.minor)"
            if (-not $versions.ContainsKey($key)) { $versions[$key] = 0 }
            $versions[$key]++
            $classCount++
            if ($ProductionJar) {
                if ($header.major -ne 65 -or $header.minor -notin @(0, 65535)) {
                    $violations.Add("Expected major65, minor0/65535: $($entry.FullName) is $key")
                }
            } elseif ($header.major -gt 65 -or
                    ($header.minor -eq 65535 -and $header.major -ne 65)) {
                $violations.Add("Dependency class incompatible with Java21: $($entry.FullName) is $key")
            }
        }
        foreach ($requiredClass in $RequiredClasses) {
            if (-not $seen.Contains($requiredClass)) { $violations.Add("Missing required class: $requiredClass") }
        }
        if ($ProductionJar -and $classCount -eq 0) { $violations.Add('No production classes found') }
    } finally { $zip.Dispose() }
    return [pscustomobject]@{
        path = $Path; productionJar = $ProductionJar; auditedClasses = $classCount
        versions = $versions; ignoredDependencyVersionedClasses = $ignoredVersions
        violations = @($violations.ToArray())
    }
}
function Assert-ProbeOutput([string]$Path, [string]$DllPath) {
    $lines = [IO.File]::ReadAllLines($Path)
    $headers = @($lines | Where-Object { $_ -cmatch '^probe java=' })
    $headerPattern = '^probe java=21(?:[.+-]\S*)? expectedLoaded=true expectedFfm=false ' +
        'ffmAllowedBeforeLoad=false disable=false disableEntityFfm=false nativePath=' + [regex]::Escape($DllPath) + '$'
    if ($headers.Count -ne 1 -or $headers[0] -cnotmatch $headerPattern) {
        throw 'Probe runtime/header does not prove Java21, native enabled, automatic FFM gating, and the frozen DLL'
    }
    $loadRecords = @($lines | Where-Object { $_ -cmatch '^load(?:\s|$)' })
    if ($loadRecords.Count -ne 1 -or
            $loadRecords[0] -cnotmatch '^load loaded=true unavailable=false reason=null cpu=.+$') {
        throw 'Expected one successful real native load record'
    }
    $ffm = @('aabb', 'visibility', 'query', 'collision-offset', 'collision-aos', 'collision-soa',
        'collision-gather', 'los-single', 'los-batch', 'brain-csr', 'brain-packed',
        'approach', 'flee', 'home', 'water', 'biological', 'pathfinder', 'spawn')
    $jni = @('brain-jni', 'query-counted-jni', 'biological-jni', 'pathfinder-jni', 'spawn-jni')
    $expected = [Collections.Generic.Dictionary[string, bool]]::new([StringComparer]::Ordinal)
    foreach ($name in $ffm) { $expected.Add($name, $false) }
    foreach ($name in $jni) { $expected.Add($name, $true) }
    $seen = [Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
    foreach ($line in @($lines | Where-Object { $_ -cmatch '^capability(?:\s|$)' })) {
        if ($line -cnotmatch '^capability ([a-z0-9-]+) expected=(true|false) actual=(true|false) PASS$') {
            throw "Malformed capability record: $line"
        }
        $name = $Matches[1]
        $expectedValue = $Matches[2]
        $actualValue = $Matches[3]
        if (-not $expected.ContainsKey($name) -or -not $seen.Add($name)) {
            throw "Unknown or duplicate capability: $line"
        }
        $value = $expected[$name].ToString().ToLowerInvariant()
        if ($expectedValue -cne $value -or $actualValue -cne $value) { throw "Wrong capability: $line" }
    }
    if ($seen.Count -ne 23) { throw "Expected all 23 unique capabilities, got $($seen.Count)" }
    $verified = [Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
    foreach ($line in @($lines | Where-Object { $_ -cmatch '^verified(?:\s|$)' })) {
        if ($line -cnotmatch '^verified ([a-z0-9-]+) dispatch=JNI parity=PASS detail=.+$') {
            throw "Non-JNI, missing parity, or malformed production record: $line"
        }
        $name = $Matches[1]
        if ($name -cnotin ($ffm + @('query-counted')) -or -not $verified.Add($name)) {
            throw "Unknown or duplicate production record: $line"
        }
    }
    if ($verified.Count -ne 19) { throw "Expected 19 JNI production/parity records, got $($verified.Count)" }
    $passes = @($lines | Where-Object { $_ -cmatch '^PASS(?:\s|$)' })
    if ($passes.Count -ne 1 -or $passes[0] -cnotmatch
            '^PASS backend=JNI loaded=true ffmCapabilities=0/18 checks=([1-9][0-9]*) checksum=(-?[0-9]+)$') {
        throw 'Expected one exact terminal PASS backend=JNI, ffmCapabilities=0/18, positive checks and long checksum'
    }
    $checks = [int]::Parse($Matches[1], [Globalization.CultureInfo]::InvariantCulture)
    $checksum = [long]::Parse($Matches[2], [Globalization.CultureInfo]::InvariantCulture)
    if (@($lines | Where-Object {
            $_ -cmatch '^(?:FAIL|limits|Exception in thread)(?:\s|$)|JNI entry absent:'
        }).Count -ne 0) { throw 'Failure, native-only limitation, or absent JNI entry in probe log' }
    return [ordered]@{ capabilities = 23; ffmFalse = 18; jniTrue = 5; productionRecords = 19
        checks = $checks; checksum = $checksum; terminalPass = $passes[0] }
}
function Assert-ClassLoads([string]$Path, [string]$ServerPath, [string]$ProbeClasses) {
    if (-not (Test-Path -LiteralPath $Path -PathType Leaf)) { throw "Missing class-load log: $Path" }
    $loaded = [Collections.Generic.Dictionary[string, string]]::new([StringComparer]::Ordinal)
    # Exact observed Java21 bootstrap/NIO types, not permission to use the FFM API.
    # A CDS source alone does not establish why a type was loaded.
    $allowedForeign = [Collections.Generic.Dictionary[string, string]]::new([StringComparer]::Ordinal)
    $allowedForeign.Add('jdk.internal.foreign.abi.NativeEntryPoint', 'shared objects file')
    $allowedForeign.Add('jdk.internal.foreign.abi.ABIDescriptor', 'shared objects file')
    $allowedForeign.Add('jdk.internal.foreign.abi.VMStorage', 'shared objects file')
    $allowedForeign.Add('jdk.internal.foreign.abi.UpcallLinker$CallRegs', 'shared objects file')
    $allowedForeign.Add('java.lang.foreign.MemorySegment$Scope', 'jrt:/java.base')
    $allowedForeign.Add('jdk.internal.foreign.MemorySessionImpl', 'jrt:/java.base')
    $records = 0
    $javaLangForeignClasses = 0
    $jdkInternalForeignClasses = 0
    foreach ($line in [IO.File]::ReadLines($Path)) {
        if ($line -cnotmatch '^\[[^\]]+\]\[info\s*\]\[class,load\s*\]\s+(\S+)\s+source:\s+(.+)$') {
            throw "Unrecognized class-load record: $line"
        }
        $className = $Matches[1]
        $source = $Matches[2]
        $records++
        if ($className -cmatch '^com[./]latticemc[./]lattice[./]nativelib[./](?:[^./]*Ffm|EntityDowncalls)(?:\$|[./]|$)') {
            throw "Forbidden class loaded: $line"
        }
        if ($className -cmatch '^(?:java[./]lang|jdk[./]internal)[./]foreign(?:[./]|$)') {
            $expectedSource = $null
            if (-not $allowedForeign.TryGetValue($className, [ref]$expectedSource) -or $source -cne $expectedSource) {
                throw "Forbidden foreign class or source: $line"
            }
            if ($className.StartsWith('java.lang.foreign.', [StringComparison]::Ordinal)) {
                $javaLangForeignClasses++
            } else { $jdkInternalForeignClasses++ }
        }
        if ($className.StartsWith('com.latticemc.lattice.', [StringComparison]::Ordinal)) {
            if (-not $loaded.TryAdd($className, $source)) { throw "Duplicate Lattice class load: $className" }
            # Hidden lambda records name their defining host rather than a file URL.
            if ($className -cmatch '^(.+)\$\$Lambda(?:\$[0-9]+)?/0x[0-9a-fA-F]+$') {
                $lambdaHost = $Matches[1]
                if ($source -cne $lambdaHost -or -not $loaded.ContainsKey($lambdaHost)) {
                    throw "Lambda host is not a previously verified production/probe class: $line"
                }
                continue
            }
            $expectedPath = if ($className -cmatch '^com\.latticemc\.lattice\.nativelib\.EntityBackendProbe(?:\$|$)') {
                $ProbeClasses
            } else { $ServerPath }
            $uri = [uri]$source
            if (-not $uri.IsAbsoluteUri -or -not $uri.IsFile -or
                    [IO.Path]::GetFullPath($uri.LocalPath).TrimEnd('\', '/') -ine $expectedPath.TrimEnd('\', '/')) {
                throw "Production/probe class came from unexpected input: $line"
            }
        }
    }
    foreach ($name in @('LatticeNative', 'EntityForeign', 'NativeAabbQuery', 'NativeBrainEligibility',
            'NativePathfinder', 'NativeSpawnFilter', 'EntityBackendProbe')) {
        if (-not $loaded.ContainsKey("com.latticemc.lattice.nativelib.$name")) {
            throw "Class-load evidence missing: $name"
        }
    }
    return [ordered]@{ records = $records; latticeClasses = $loaded.Count
        forbiddenLatticeFfmClasses = 0; javaLangForeignClasses = $javaLangForeignClasses
        jdkInternalForeignClasses = $jdkInternalForeignClasses
        codeSourcesVerified = $true }
}

try {
    $jdk21 = Resolve-Input $Java21_HOME 'Container'
    $java = Resolve-Input (Join-Path $jdk21 'bin/java.exe')
    $javac = Resolve-Input (Join-Path $jdk21 'bin/javac.exe')
    $release = Resolve-Input (Join-Path $jdk21 'release')
    $releaseText = [IO.File]::ReadAllText($release)
    if ($releaseText -cnotmatch '(?m)^JAVA_VERSION="21(?:[.+-][^"]*)?"\r?$' -or
            $releaseText -cnotmatch '(?m)^OS_ARCH="(?:x86_64|amd64)"\r?$') {
        throw "Java21 x64 JDK required: $release"
    }
    $wrapper = Resolve-Input 'gradlew.bat'
    $wrapperProperties = Resolve-Input 'gradle/wrapper/gradle-wrapper.properties'
    $probeSource = Resolve-Input 'lattice-server/src/test/java/com/latticemc/lattice/nativelib/EntityBackendProbe.java'
    $dllSource = Resolve-Input $NativeDll
    $libraryRoot = Resolve-Input $Libraries 'Container'
    $cacheRoot = if ([string]::IsNullOrWhiteSpace($env:GRADLE_USER_HOME)) {
        Join-Path ([Environment]::GetFolderPath('UserProfile')) '.gradle'
    } else { $env:GRADLE_USER_HOME }
    $cacheRoot = Resolve-Input $cacheRoot 'Container'
    $cachedDistribution = Assert-WrapperCached $wrapperProperties $cacheRoot
    $allLibraries = @(Get-ChildItem -LiteralPath $libraryRoot -Recurse -File -Filter '*.jar' | Sort-Object FullName)
    $excluded = @($allLibraries | Where-Object {
        $_.Name -like 'lattice-api-*.jar' -or $_.Name -like 'jline-terminal-ffm-*.jar'
    })
    $excludedPaths = @($excluded | ForEach-Object { $_.FullName })
    $libraryJars = @($allLibraries | Where-Object { $_.FullName -notin $excludedPaths })
    if ($libraryJars.Count -eq 0) { throw "No baseline dependency jars: $libraryRoot" }
    foreach ($file in $libraryJars) {
        $null = Resolve-Input $file.FullName
        $null = Track-Input $file.FullName 'baseline-dependency'
    }
    foreach ($entry in @(@($java, 'java21'), @($javac, 'javac21'), @($release, 'jdk-release'),
            @($wrapper, 'gradle-wrapper'), @($wrapperProperties, 'gradle-wrapper-properties'),
            @($PSCommandPath, 'runner'))) {
        $null = Track-Input $entry[0] $entry[1]
    }
    $frozen = Join-Path $run 'frozen'
    $classes = Join-Path $run 'probe-classes'
    $sourceDirectory = Join-Path $run 'probe-source'
    foreach ($directory in @($frozen, $classes, $sourceDirectory)) {
        $null = New-Item -ItemType Directory -Path $directory
    }
    $dll = Copy-Frozen $dllSource (Join-Path $frozen 'lattice.dll') 'real-native-dll'
    $source = Copy-Frozen $probeSource (Join-Path $sourceDirectory 'EntityBackendProbe.java') 'probe-source'
    Write-NewJson (Join-Path $run 'preflight.json') ([ordered]@{
        repo = $repo; Java21_HOME = $jdk21; gradleCache = $cacheRoot
        cachedDistribution = $cachedDistribution; libraries = $libraryRoot
        excludedClasspathJars = $excludedPaths; dependencyJars = $libraryJars.Count
        nativeSource = $dllSource; nativeOverride = $dll; startedUtc = [DateTime]::UtcNow.ToString('O')
        scope = 'Java21 main compile/jars plus standalone JNI routing/parity; not full server startup or performance'
        networkPolicy = 'cached wrapper, Gradle --offline, explicit DLL override, native.download=false; no packet capture'
    })
    foreach ($name in @('JAVA_HOME', 'Java21_HOME', 'PATH', 'GRADLE_USER_HOME', 'JAVA_TOOL_OPTIONS',
            '_JAVA_OPTIONS', 'JDK_JAVA_OPTIONS', 'JAVA_OPTS', 'GRADLE_OPTS', 'CLASSPATH')) {
        $savedEnvironment[$name] = [Environment]::GetEnvironmentVariable($name, 'Process')
    }
    foreach ($name in @('JAVA_TOOL_OPTIONS', '_JAVA_OPTIONS', 'JDK_JAVA_OPTIONS',
            'JAVA_OPTS', 'GRADLE_OPTS', 'CLASSPATH')) {
        [Environment]::SetEnvironmentVariable($name, $null, 'Process')
    }
    $env:Java21_HOME = $jdk21
    $env:JAVA_HOME = $jdk21
    $env:PATH = (Join-Path $jdk21 'bin') + ';' + $savedEnvironment['PATH']
    $env:GRADLE_USER_HOME = $cacheRoot
    Set-Location -LiteralPath $repo
    $stage = 'Java21 Gradle main compile/API jar/server jar'
    # One invocation, one worker, no parallel projects; task dependencies retain Gradle order.
    $gradleArguments = @('--offline', '--no-daemon', '--no-parallel', '--max-workers=1', '--console=plain',
        "-Dorg.gradle.java.home=$jdk21", "-Porg.gradle.java.installations.paths=$jdk21",
        '-Porg.gradle.java.installations.auto-detect=false', '-Porg.gradle.java.installations.auto-download=false',
        '-PlatticeJavaVersion=21', ':lattice-server:compileJava', ':lattice-api:jar', ':lattice-server:jar',
        '-x', ':buildLatticeNative')
    Invoke-Logged 'build' $wrapper $gradleArguments
    $stage = 'freeze and audit Java21 jars/classpath'
    $serverSource = Resolve-Input $ServerJar
    $apiSource = Resolve-Input $ApiJar
    $server = Copy-Frozen $serverSource (Join-Path $frozen 'lattice-server-java21.jar') 'built-java21-server'
    $api = Copy-Frozen $apiSource (Join-Path $frozen 'lattice-api-java21.jar') 'built-java21-api'
    $audits = [Collections.Generic.List[object]]::new()
    $audits.Add((Audit-Jar $server $true @(
        'com/latticemc/lattice/nativelib/LatticeNative.class',
        'com/latticemc/lattice/nativelib/EntityForeign.class',
        'net/minecraft/world/level/pathfinder/PathType.class')))
    $audits.Add((Audit-Jar $api $true @('org/bukkit/Material.class', 'org/bukkit/NamespacedKey.class')))
    foreach ($file in $libraryJars) { $audits.Add((Audit-Jar $file.FullName $false)) }
    Write-NewJson (Join-Path $run 'jar-class-audit.json') @($audits.ToArray())
    $invalidAudits = @($audits | Where-Object { $_.violations.Count -ne 0 })
    if ($invalidAudits.Count -ne 0) { throw 'Jar/classpath audit failed; see jar-class-audit.json' }
    $compileClasspath = (@($server, $api) + @($libraryJars.FullName)) -join ';'
    $runtimeClasspath = $classes + ';' + $compileClasspath
    Write-NewText (Join-Path $run 'runtime-classpath.txt') ($runtimeClasspath + [Environment]::NewLine)
    Write-NewJson (Join-Path $run 'input-hashes.json') @($trackedInputs.ToArray())
    $stage = 'standalone Java21 javac'
    Invoke-Logged 'javac' $javac @('--enable-preview', '--release', '21', '-proc:none', '-implicit:none',
        '-encoding', 'UTF-8', '-cp', $compileClasspath, '-d', $classes, $source)
    $probeClass = Join-Path $classes 'com/latticemc/lattice/nativelib/EntityBackendProbe.class'
    $classStream = [IO.File]::OpenRead($probeClass)
    try { $probeHeader = Read-ClassHeader $classStream } finally { $classStream.Dispose() }
    if ($probeHeader.major -ne 65 -or $probeHeader.minor -notin @(0, 65535)) {
        throw "Fresh probe was not compiled for Java21: $($probeHeader.major)/$($probeHeader.minor)"
    }
    $stage = 'Java21 real-DLL JNI probe'
    # Relative Xlog filename avoids Windows drive-colon parsing in -Xlog.
    Set-Location -LiteralPath $run
    if (Test-Path -LiteralPath (Join-Path $run 'classload.log')) { throw 'Refusing existing classload.log' }
    Invoke-Logged 'probe' $java @('--enable-preview', '--enable-native-access=ALL-UNNAMED',
        '-Xlog:class+load=info:file=classload.log:uptime,level,tags:filecount=0', '-Xms128m', '-Xmx512m',
        '-Dfile.encoding=UTF-8', '-Dterminal.ansi=false', '-Dterminal.jline=false',
        '-Dlattice.disable=false', '-Dlattice.disableEntityFfm=false',
        "-Dlattice.native.path=$dll", '-Dlattice.native.download=false',
        '-cp', $runtimeClasspath, 'com.latticemc.lattice.nativelib.EntityBackendProbe', 'true', 'false', '-')
    $stage = 'strict protocol/class-load/input validation'
    $probeResult = Assert-ProbeOutput (Join-Path $run 'probe.log') $dll
    $classLoads = Assert-ClassLoads (Join-Path $run 'classload.log') $server $classes
    $changedInputs = @($trackedInputs | Where-Object {
        (Get-FileHash -LiteralPath $_.path -Algorithm SHA256).Hash -cne $_.sha256
    })
    if ($changedInputs.Count -ne 0) {
        Write-NewJson (Join-Path $run 'changed-inputs.json') $changedInputs
        throw 'Inputs changed during validation; evidence is not a frozen run'
    }
    $overallExit = 0
    Write-NewJson (Join-Path $run 'result.json') ([ordered]@{
        status = 'PASS'; exitCode = 0; probe = $probeResult; classLoads = $classLoads
        productionClassMajor = 65; inputHashesUnchanged = $true
        finishedUtc = [DateTime]::UtcNow.ToString('O')
        limitation = 'Prepared primitive JNI routing/parity only; not full world/plugin startup or performance acceptance'
        nextStep = 'Caller restores Java25 main compile/jars after this serial run'
    })
} catch {
    $overallExit = 1
    $failure = $_.ToString()
    Write-NewText (Join-Path $run 'failure.txt') ($_ | Out-String)
    if (-not (Test-Path -LiteralPath (Join-Path $run 'result.json'))) {
        Write-NewJson (Join-Path $run 'result.json') ([ordered]@{
            status = 'FAIL'; exitCode = 1; stage = $stage; reason = $failure
            finishedUtc = [DateTime]::UtcNow.ToString('O')
        })
    }
} finally {
    Set-Location -LiteralPath $originalLocation.ProviderPath
    foreach ($name in $savedEnvironment.Keys) {
        [Environment]::SetEnvironmentVariable($name, $savedEnvironment[$name], 'Process')
    }
    $evidenceHashes = @(Get-ChildItem -LiteralPath $run -Recurse -File | Sort-Object FullName | ForEach-Object {
        [pscustomobject]@{
            path = [IO.Path]::GetRelativePath($run, $_.FullName)
            bytes = $_.Length; sha256 = (Get-FileHash -LiteralPath $_.FullName -Algorithm SHA256).Hash
        }
    })
    Write-NewJson (Join-Path $run 'sha256.json') $evidenceHashes
}
Write-Host "Java21 compatibility evidence: $run"
if ($overallExit -ne 0) { Write-Host "FAIL stage=$stage : $failure" }
else { Write-Host 'PASS Java21 build + real-DLL JNI probe; restore Java25 next (caller responsibility).' }
exit $overallExit
