"""Audit one complete frozen BrainMemoryDispatchBenchmark ABBA run.

Reads evidence and the runner script; writes only to stdout/stderr. No Java is
invoked. Statistics are withheld unless all 18 children and 144 samples pass.
Build/JDK identities come from the sealed manifest, not mutable build paths.
"""

import argparse
from datetime import datetime, timezone
from decimal import Decimal, InvalidOperation
import hashlib
import json
import ntpath
from pathlib import Path
import re
import statistics
import sys


CASES = ("pure-single", "pure-multi", "mixed", "brain")
ORDER = ("before", "after", "after", "before")
SHAPES = ("ap3-a", "ap3-b", "ap3-c", "ap2", "ap4", "mapped-ap3")
ARITIES = (3, 3, 3, 2, 4, 3)
USED = {
    "pure-single": (0,),
    "pure-multi": (0, 1, 2),
    "mixed": (1, 3, 4, 5),
    "brain": (0, 1, 2, 3, 4, 5),
}
ENTRY = "net.minecraft.world.entity.ai.BrainMemoryDispatchBenchmark"
RUNNER = Path(__file__).with_name("run_memory_dispatch_benchmarks.ps1")
MIN_CPU = 100_000_000
QUAL_CPU = 200_000_000
MAX_WALL = 5_000_000_000
INT_MAX = (1 << 31) - 1
LONG_MAX = (1 << 63) - 1
COUNT_POLICY = (
    "per-case ceil((2 * max(beforeSuggestion, afterSuggestion)) / phase) * phase"
)
PARITY_POLICY = (
    "exact raw checksum/events/successes/mappers across ABBA for each case/phase/count; "
    "qualification separately, samples by round"
)
CAL_POLICY = "double maximum per case, then round up to a multiple of phase; never retry"
WINDOW_KEYS = (
    "label case phase round iterations brains cpuNs wallNs allocatedBytes checksum "
    "events successes mappers"
)
LIMITATIONS = [
    "Local manifests are consistency evidence, not signed execution attestation.",
    "Build, native, harness, dependency and JDK bytes at execution time rely on the "
    "runner's initial inventory and per-child/final verification. Mutable source "
    "artifact paths are not rehashed; the runner script and raw logs are rehashed.",
    "Warmup counts are declared by CONFIG and inputs; warmup windows are not logged.",
    "Checksums and counters are checked across ABBA; the Java oracle is not rerun.",
    "These are synthetic current-thread CPU/allocation windows, not whole-server CPU "
    "or independent statistical replications of the nine windows within one JVM.",
]


def require(condition, message):
    if not condition:
        raise ValueError(message)


def fields(value, names, where):
    require(type(value) is dict, f"{where}: expected an object")
    expected = set(names.split())
    require(set(value) == expected,
            f"{where}: fields missing={sorted(expected - set(value))} "
            f"unknown={sorted(set(value) - expected)}")
    return value


def same(actual, expected, where):
    require(type(actual) is type(expected),
            f"{where}: expected {type(expected).__name__}, got {type(actual).__name__}")
    if isinstance(expected, dict):
        require(actual.keys() == expected.keys(), f"{where}: object fields differ")
        for key in expected:
            same(actual[key], expected[key], f"{where}.{key}")
    elif isinstance(expected, list):
        require(len(actual) == len(expected), f"{where}: list lengths differ")
        for index, (observed, wanted) in enumerate(zip(actual, expected)):
            same(observed, wanted, f"{where}[{index}]")
    else:
        require(actual == expected, f"{where}: expected {expected!r}, got {actual!r}")


def uint(value, where, minimum=0, maximum=LONG_MAX):
    require(type(value) is int and minimum <= value <= maximum,
            f"{where}: expected integer in [{minimum}, {maximum}], got {value!r}")
    return value


def counter(value, where, minimum=0, maximum=LONG_MAX):
    require(type(value) is str and re.fullmatch(r"0|[1-9][0-9]*", value) is not None,
            f"{where}: invalid decimal counter {value!r}")
    return uint(int(value), where, minimum, maximum)


def text(value, where):
    require(type(value) is str and bool(value) and "\0" not in value,
            f"{where}: expected nonempty text")
    return value


def digest(value, where):
    require(type(value) is str and re.fullmatch(r"[0-9a-fA-F]{64}", value) is not None,
            f"{where}: invalid SHA256")
    return value.lower()


def hex64(value, where):
    require(type(value) is str and re.fullmatch(r"[0-9a-f]{16}", value) is not None,
            f"{where}: invalid 64-bit checksum")
    return int(value, 16)


def pathkey(value):
    text(value, "artifact path")
    require(ntpath.isabs(value) and bool(ntpath.splitdrive(value)[0]),
            f"not an absolute execution path: {value!r}")
    return ntpath.normcase(ntpath.normpath(value))


def below(path, directory):
    return path.startswith(directory.rstrip("\\") + "\\")


def paths(value, where, allow_empty=False):
    require(type(value) is list and (allow_empty or bool(value)),
            f"{where}: expected path inventory")
    normalized = [pathkey(item) for item in value]
    require(len(set(normalized)) == len(normalized), f"{where}: duplicate path")
    return normalized


def timestamp(value, where):
    text(value, where)
    try:
        parsed = datetime.fromisoformat(value.replace("Z", "+00:00"))
    except ValueError as error:
        raise ValueError(f"{where}: invalid timestamp {value!r}") from error
    require(parsed.tzinfo is not None and parsed.utcoffset() == timezone.utc.utcoffset(None),
            f"{where}: UTC timestamp required")
    return parsed


def unique_object(pairs):
    result = {}
    for key, value in pairs:
        require(key not in result, f"duplicate JSON key {key!r}")
        result[key] = value
    return result


def invalid_constant(value):
    raise ValueError(f"nonfinite JSON number {value}")


class Evidence:
    def __init__(self, root):
        self.root = root
        self.fingerprints = {}
        self.snapshots = {}

    def read(self, name):
        path = self.root / name
        before = path.stat()
        require(path.is_file() and before.st_size <= 64 * 1024 * 1024,
                f"{name}: not a bounded evidence file")
        raw = path.read_bytes()
        after = path.stat()
        identity = (before.st_size, before.st_mtime_ns)
        require(identity == (after.st_size, after.st_mtime_ns),
                f"{name}: changed while reading; wait for runner completion")
        self.snapshots[name] = identity
        self.fingerprints[name] = {
            "sha256": hashlib.sha256(raw).hexdigest(), "bytes": len(raw)
        }
        return raw

    def json(self, name):
        value = json.loads(self.read(name).decode("utf-8-sig"),
                           object_pairs_hook=unique_object,
                           parse_float=Decimal if name == "run-result.json" else float,
                           parse_constant=invalid_constant)
        require(type(value) is dict, f"{name}: JSON object required")
        return value

    def finish(self):
        for name, identity in self.snapshots.items():
            current = (self.root / name).stat()
            require(identity == (current.st_size, current.st_mtime_ns),
                    f"{name}: changed during audit")


def check_inputs(inputs, runner_path):
    fields(inputs, "prefix startedUtc beforeJar afterJar java jdkRelease nativeDll harness "
           "benchmarkMainClass benchmarkClasses libraries artifacts workingDirectory entry "
           "jvm phase cases order expectedProcesses expectedCalibrationProcesses "
           "expectedMeasureProcesses expectedFormalWindows warmupBeforeQualification "
           "warmupAfterQualification minimumCalibrationCpuNs minimumCpuNs maximumWallNs "
           "classpathOrder logEncoding countPolicy parityPolicy", "inputs")
    require(re.fullmatch(r"[a-z0-9-]+", text(inputs["prefix"], "prefix")) is not None,
            "invalid runner prefix")
    require(type(inputs["phase"]) is int and inputs["phase"] in (32, 64), "phase must be 32/64")
    for key, expected in {
        "entry": ENTRY, "cases": list(CASES), "order": list(ORDER),
        "expectedProcesses": 18, "expectedCalibrationProcesses": 2,
        "expectedMeasureProcesses": 16, "expectedFormalWindows": 144,
        "warmupBeforeQualification": 5, "warmupAfterQualification": 5,
        "minimumCalibrationCpuNs": QUAL_CPU, "minimumCpuNs": MIN_CPU,
        "maximumWallNs": MAX_WALL,
        "classpathOrder": ["selected-production-jar", "frozen-test-harness",
                           "frozen-dependency-jars"],
        "logEncoding": "raw stdout and raw stderr in separate files",
        "countPolicy": COUNT_POLICY, "parityPolicy": PARITY_POLICY,
    }.items():
        same(inputs[key], expected, f"inputs.{key}")
    timestamp(inputs["startedUtc"], "inputs.startedUtc")
    for key in ("beforeJar", "afterJar", "java", "nativeDll", "harness",
                "workingDirectory", "benchmarkMainClass"):
        pathkey(inputs[key])
        require(";" not in inputs[key], f"ambiguous classpath/input: {key}")
    require(inputs["beforeJar"].lower().endswith(".jar")
            and inputs["afterJar"].lower().endswith(".jar")
            and pathkey(inputs["beforeJar"]) != pathkey(inputs["afterJar"]),
            "before/after must identify separate production jars")
    java = pathkey(inputs["java"])
    require(ntpath.basename(java) == "java.exe", "java.exe required")
    release = text(inputs["jdkRelease"], "jdkRelease")
    versions = re.findall(r'^JAVA_VERSION="([^"]+)"\r?$', release, re.MULTILINE)
    require(len(versions) == 1 and re.match(r"25(?:[.+-]|$)", versions[0]) is not None,
            "manifest must identify Java25")
    jdk = ntpath.dirname(ntpath.dirname(java))
    bin_dir, lib_dir = ntpath.join(jdk, "bin"), ntpath.join(jdk, "lib")
    harness = pathkey(inputs["harness"])
    benchmark_dir = ntpath.join(harness, "net", "minecraft", "world", "entity", "ai")
    main_class = ntpath.join(benchmark_dir, "brainmemorydispatchbenchmark.class")
    same(pathkey(inputs["benchmarkMainClass"]), main_class, "benchmark main class")
    library_paths = paths(inputs["libraries"], "libraries")
    benchmark_paths = paths(inputs["benchmarkClasses"], "benchmarkClasses")
    require(main_class in benchmark_paths, "benchmark inventory omits main class")
    artifacts = inputs["artifacts"]
    require(type(artifacts) is list and bool(artifacts), "artifact inventory required")
    inventory = {}
    for artifact in artifacts:
        fields(artifact, "path sha256", "artifact")
        key = pathkey(artifact["path"])
        require(key not in inventory, f"duplicate artifact identity: {key}")
        inventory[key] = digest(artifact["sha256"], key)
    runner_key = pathkey(str(runner_path.resolve()))
    required = {
        runner_key, java, pathkey(inputs["beforeJar"]), pathkey(inputs["afterJar"]),
        pathkey(inputs["nativeDll"]), ntpath.join(jdk, "release"),
        ntpath.join(lib_dir, "modules"), ntpath.join(bin_dir, "server", "jvm.dll"),
        main_class, *library_paths, *benchmark_paths,
    }
    require(required <= inventory.keys(),
            f"artifact inventory missing {sorted(required - inventory.keys())}")
    require(all(path.endswith(".jar") for path in library_paths), "non-jar dependency")
    recorded_libraries = {path for path in inventory if path.endswith(".jar")}
    require(recorded_libraries == set(library_paths) | {
        pathkey(inputs["beforeJar"]), pathkey(inputs["afterJar"])
    }, "dependency jar inventory differs from manifest artifacts")
    recorded_benchmark = {
        path for path in inventory if ntpath.dirname(path) == benchmark_dir
        and re.fullmatch(r"brainmemorydispatchbenchmark.*\.class", ntpath.basename(path))
    }
    require(recorded_benchmark == set(benchmark_paths),
            "benchmark class inventory differs from manifest artifacts")
    native_dir = ntpath.dirname(pathkey(inputs["nativeDll"]))
    for path in inventory.keys() - required:
        extension = ntpath.splitext(path)[1]
        require(
            (below(path, harness) and extension == ".class")
            or (below(path, bin_dir) and extension in (".dll", ".jsa", ".cfg"))
            or (below(path, lib_dir) and extension in (".jsa", ".cfg", ".dat"))
            or below(path, ntpath.join(jdk, "conf"))
            or (ntpath.dirname(path) == native_dir and extension == ".dll"),
            f"unexpected artifact outside runner inventory: {path}")
    raw_runner = runner_path.read_bytes()
    require(hashlib.sha256(raw_runner).hexdigest() == inventory[runner_key],
            "runner script no longer matches its frozen SHA256")
    expected_jvm = [
        "--enable-native-access=ALL-UNNAMED", "--illegal-native-access=deny",
        "-Xms512m", "-Xmx512m", "-Dterminal.ansi=false", "-Dterminal.jline=false",
        f"-Dlattice.native.path={inputs['nativeDll']}", "-Dlattice.native.download=false",
    ]
    same(inputs["jvm"], expected_jvm, "inputs.jvm")
    return versions[0], inventory[runner_key]


def protocol_fields(line, names):
    marker, separator, body = line.partition(" ")
    require(separator and body and body == body.strip(), f"malformed protocol: {line}")
    result = {}
    # CONFIG jar paths and COVERAGE arrays contain unquoted spaces.
    for token in re.split(r" (?=[A-Za-z][A-Za-z0-9]*=)", body):
        key, equals, value = token.partition("=")
        require(equals and key not in result and bool(value),
                f"malformed/duplicate protocol field: {line}")
        result[key] = value
    fields(result, names, marker)
    return result


def window(fields_, label, case, phase, iterations, round_, minimum):
    for key, expected in {
        "label": label, "case": case, "phase": str(phase),
        "iterations": str(iterations), "round": str(round_), "brains": "2000",
    }.items():
        same(fields_[key], expected, f"window.{key}")
    for key in ("cpuNs", "wallNs", "allocatedBytes", "events"):
        counter(fields_[key], key, minimum if key == "cpuNs" else
                1 if key in ("wallNs", "events") else 0,
                MAX_WALL if key == "wallNs" else LONG_MAX)
    hex64(fields_["checksum"], "window.checksum")
    counts = {}
    for key in ("successes", "mappers"):
        parts = fields_[key].split(",")
        require(len(parts) == len(SHAPES), f"{key}: expected six shape counters")
        counts[key] = []
        for shape, part in zip(SHAPES, parts):
            name, colon, number = part.partition(":")
            require(colon and name == shape, f"{key}: incorrect shape order")
            counts[key].append(counter(number, f"{key}.{shape}"))
    require(all(a <= b for a, b in zip(counts["successes"], counts["mappers"])),
            "success count exceeds mapper count")
    require(sum(counts["mappers"]) <= int(fields_["events"]), "mappers exceed events")
    return fields_


class Protocol:
    def __init__(self, raw):
        decoded = raw.decode("utf-8-sig")
        require(decoded.endswith("\n"), "unterminated stdout; possibly still running")
        self.records = []
        self.noise = 0
        for line in decoded.splitlines():
            if line.startswith("BRAIN_MEMORY_"):
                self.records.append(line)
            else:
                require("BRAIN_MEMORY_" not in line, f"misplaced protocol marker: {line}")
                self.noise += 1
        self.position = 0

    def peek(self, kind):
        return self.position < len(self.records) and self.records[self.position].startswith(
            f"BRAIN_MEMORY_{kind} ")

    def take(self, kind, names):
        require(self.peek(kind), f"expected {kind} at protocol record {self.position + 1}")
        raw = self.records[self.position]
        self.position += 1
        return protocol_fields(raw, names), raw

    def fixture(self, case, phase):
        topology = None
        if case == "brain":
            topology, _ = self.take(
                "TOPOLOGY", "topSlots declarativesIncludingGate topBehaviors topGates "
                "activities gatePolicies sensors")
            for key, minimum in (("topSlots", 1), ("declarativesIncludingGate", 6),
                                 ("topBehaviors", 1), ("topGates", 2)):
                counter(topology[key], key, minimum, INT_MAX)
            for key, expected in (("activities", "WORK,CORE"),
                                  ("gatePolicies", "RUN_ONE,TRY_ALL"), ("sensors", "0")):
                same(topology[key], expected, f"topology.{key}")
        coverage = []
        for shape_index in USED[case]:
            observed, _ = self.take("COVERAGE", "case phase shape oracleSuccessFail0to4")
            for key, expected in (("case", case), ("phase", str(phase)),
                                  ("shape", SHAPES[shape_index])):
                same(observed[key], expected, f"coverage.{key}")
            value = observed["oracleSuccessFail0to4"]
            require(re.fullmatch(r"\[(?:0|[1-9][0-9]*)(?:, (?:0|[1-9][0-9]*)){4}\]", value)
                    is not None, "invalid coverage array")
            outcomes = [counter(item, "coverage") for item in value[1:-1].split(", ")]
            require(all(number > 0 if index <= ARITIES[shape_index] else number == 0
                        for index, number in enumerate(outcomes)),
                    "missing success/failure coverage or invalid unused outcome")
            coverage.append(observed)
        parity, _ = self.take(
            "PARITY", "case phase brains ticks perItemTrace perControllerStatus checksum events")
        for key, expected in (("case", case), ("phase", str(phase)), ("brains", "2000"),
                              ("ticks", str(phase * 2)), ("perItemTrace", "true"),
                              ("perControllerStatus", "true")):
            same(parity[key], expected, f"parity.{key}")
        hex64(parity["checksum"], "fixture.checksum")
        counter(parity["events"], "fixture.events", 1)
        return {"topology": topology, "coverage": coverage, "parity": parity}


def check_median(observed, samples, label, case, phase, iterations):
    for key, expected in (("label", label), ("case", case), ("phase", str(phase)),
                          ("iterations", str(iterations))):
        same(observed[key], expected, f"median.{key}")
    operations = iterations * 2000
    for key, source, denominator, places in (
        ("cpuNsPerBrainTick", "cpuNs", operations, 3),
        ("wallNsPerBrainTick", "wallNs", operations, 3),
        ("bytesPerBrainTick", "allocatedBytes", operations, 4),
        ("cpuMsPer2000", "cpuNs", iterations * 1_000_000, 6),
    ):
        value = observed[key]
        require(re.fullmatch(r"(?:0|[1-9][0-9]*)\.[0-9]{" + str(places) + "}", value)
                is not None, f"invalid finite median: {key}={value!r}")
        actual = Decimal(value)
        expected = Decimal(sorted(int(sample[source]) for sample in samples)[4]) / denominator
        tolerance = Decimal(5).scaleb(-places - 1) + Decimal("0.00000000001")
        require(abs(actual - expected) <= tolerance, f"median mismatch: {key}")


def parse_log(raw, spec, inputs, java_version):
    label, mode, case, iterations = (spec[key] for key in ("label", "mode", "case", "iterations"))
    phase = inputs["phase"]
    protocol = Protocol(raw)
    config, _ = protocol.take(
        "CONFIG", "label jar java mode phase brains initialWarmup postWarmup samples "
        "fixedIterations reverse timedMemoryUpdates syntheticBody wholeServerEvidence")
    for key, expected in {
        "label": label, "jar": inputs[f"{label}Jar"], "java": java_version, "mode": mode,
        "phase": str(phase), "brains": "2000", "initialWarmup": "5", "postWarmup": "5",
        "samples": "9", "fixedIterations": str(iterations), "reverse": "false",
        "timedMemoryUpdates": "true", "syntheticBody": "true", "wholeServerEvidence": "false",
    }.items():
        same(config[key], expected, f"config.{key}")
    result = {"fixtures": {}, "suggestions": {}, "windows": [], "samples": [],
              "noiseLines": protocol.noise}
    last = None
    for selected in CASES if mode == "calibrate" else (case,):
        result["fixtures"][selected] = protocol.fixture(selected, phase)
        if mode == "calibrate":
            count = 1
            candidate = 1
            while True:
                last, _ = protocol.take("CALIBRATION", WINDOW_KEYS)
                window(last, label, selected, phase, count, candidate, 0)
                if int(last["cpuNs"]) >= QUAL_CPU:
                    break
                require(count <= INT_MAX // 2, "calibration iteration overflow")
                count *= 2
                candidate += 1
            suggestion, _ = protocol.take(
                "SUGGEST", "label case phase iterations parentMustFixCommonIterations")
            same(suggestion, {"label": label, "case": selected, "phase": str(phase),
                              "iterations": str(count), "parentMustFixCommonIterations": "true"},
                 "calibration suggestion")
            result["suggestions"][selected] = count
        else:
            for kind, rounds, minimum in (("QUALIFICATION", (1,), QUAL_CPU),
                                          ("SAMPLE", range(1, 10), MIN_CPU)):
                for round_ in rounds:
                    last, raw_line = protocol.take(kind, WINDOW_KEYS)
                    window(last, label, selected, phase, iterations, round_, minimum)
                    result["windows"].append({
                        "kind": "sample" if kind == "SAMPLE" else "qualification",
                        **{key: last[key] for key in
                           ("round", "checksum", "events", "successes", "mappers")},
                        "rawLine": raw_line,
                    })
                    if kind == "SAMPLE":
                        result["samples"].append(last)
            median, _ = protocol.take(
                "MEDIAN", "label case phase iterations cpuNsPerBrainTick wallNsPerBrainTick "
                "bytesPerBrainTick cpuMsPer2000")
            check_median(median, result["samples"], label, selected, phase, iterations)
    done, _ = protocol.take("DONE", "label mode cases sink")
    same(done, {"label": label, "mode": mode, "cases": "4" if mode == "calibrate" else "1",
                "sink": f"{int(last['checksum'], 16) ^ int(last['events']):016x}"}, "done")
    require(protocol.position == len(protocol.records), "extra/reordered/unknown protocol records")
    return result


def child_specs(prefix, common):
    result = {}
    for label in ("before", "after"):
        result[f"{prefix}-calibrate-{label}"] = {
            "label": label, "mode": "calibrate", "case": "all", "iterations": 1}
    for case in CASES:
        for position, label in enumerate(ORDER, 1):
            result[f"{prefix}-measure-{case}-{position}-{label}"] = {
                "label": label, "mode": "measure", "case": case, "iterations": common[case]}
    return result


def exits(value, names, where):
    require(set(value) == set(names), f"{where}: expected exactly the 18 child identities")
    for name in names:
        same(value[name], 0, f"{where}.{name}")


def verify_child(child, spec, name, root, inputs, evidence):
    fields(child, "name label mode case phase iterations jar executable commandArguments entry "
           "jvm arguments startedUtc finishedUtc exitCode launchError stdout logSha256 "
           "stderr stderrSha256", name)
    label, mode, case, count = (spec[key] for key in ("label", "mode", "case", "iterations"))
    jar = inputs[f"{label}Jar"]
    arguments = [
        f"--label={label}", f"--expected-server-jar={jar}", f"--mode={mode}", f"--case={case}",
        f"--phase={inputs['phase']}", f"--iterations={count}", "--reverse=false",
    ]
    classpath = ";".join([jar, inputs["harness"], *inputs["libraries"]])
    command = [*inputs["jvm"], "-cp", classpath, ENTRY, *arguments]
    for key, expected in {
        "name": name, "label": label, "mode": mode, "case": case, "phase": inputs["phase"],
        "iterations": count, "jar": jar, "executable": inputs["java"],
        "entry": ENTRY, "jvm": inputs["jvm"], "arguments": arguments,
        "commandArguments": command, "exitCode": 0, "launchError": None,
    }.items():
        same(child[key], expected, f"{name}.{key}")
    start = timestamp(child["startedUtc"], f"{name}.startedUtc")
    finish = timestamp(child["finishedUtc"], f"{name}.finishedUtc")
    require(start <= finish, f"{name}: reversed execution timestamps")
    for stream, hash_field, suffix in (
        ("stdout", "logSha256", ".log"), ("stderr", "stderrSha256", ".stderr.log")
    ):
        filename = name + suffix
        same(pathkey(child[stream]), pathkey(str(root / filename)), f"{name}.{stream}")
        same(digest(child[hash_field], hash_field),
             evidence.fingerprints[filename]["sha256"], f"{name}.{hash_field}")
    return start, finish


def ratio(numerator, denominator):
    return numerator / denominator if denominator else None


def summarize(specs, parsed):
    result = []
    all_samples = []
    for case in CASES:
        jvms = []
        for name, spec in specs.items():
            if spec["mode"] != "measure" or spec["case"] != case:
                continue
            samples = parsed[name]["samples"]
            all_samples.extend(samples)
            operations = spec["iterations"] * 2000
            jvms.append({
                "name": name, "position": len(jvms) + 1, "label": spec["label"], "windows": 9,
                "iterations": spec["iterations"],
                "cpuMedianNsPerBrainTick": statistics.median(
                    int(sample["cpuNs"]) for sample in samples) / operations,
                "allocationMedianBytesPerBrainTick": statistics.median(
                    int(sample["allocatedBytes"]) for sample in samples) / operations,
                "wallMedianNsPerBrainTick": statistics.median(
                    int(sample["wallNs"]) for sample in samples) / operations,
            })
        before1, after1, after2, before2 = jvms
        entry = {"case": case, "jvms": jvms}
        for metric, key in (("cpu", "cpuMedianNsPerBrainTick"),
                            ("allocation", "allocationMedianBytesPerBrainTick")):
            entry[metric] = {
                "afterBeforeRatio": ratio(after1[key] + after2[key], before1[key] + before2[key]),
                "beforeDriftLastFirstRatio": ratio(before2[key], before1[key]),
                "afterDriftLastFirstRatio": ratio(after2[key], after1[key]),
                "afterMinusBeforePerBrainTick":
                    (after1[key] + after2[key] - before1[key] - before2[key]) / 2,
            }
        result.append(entry)
    require(len(all_samples) == 144, "expected 144 formal samples")
    ranges = {
        "windows": len(all_samples),
        "cpuNs": {"min": min(int(s["cpuNs"]) for s in all_samples),
                  "max": max(int(s["cpuNs"]) for s in all_samples)},
        "wallNs": {"min": min(int(s["wallNs"]) for s in all_samples),
                   "max": max(int(s["wallNs"]) for s in all_samples)},
    }
    return result, ranges


def audit_directory(root, runner_path=RUNNER):
    root = Path(root).resolve()
    evidence = Evidence(root)
    report = {
        "audit": "failed", "executionStatus": "invalid-evidence", "expectedChildren": 18,
        "expectedFormalWindows": 144, "errors": [], "statistics": [],
        "formalWindowRanges": None, "fingerprints": evidence.fingerprints,
        "limitations": LIMITATIONS,
        "numericCompatibility": "Only run-result.formalWindows accepts a JSON integer "
                                "or finite decimal number exactly equal to 144; all "
                                "other fields retain strict type checks.",
    }
    try:
        inputs = evidence.json("inputs.json")
        java_version, runner_hash = check_inputs(inputs, Path(runner_path))
        calibration = evidence.json("calibration.json")
        fields(calibration, "phase suggestions commonIterations policy", "calibration")
        same(calibration["phase"], inputs["phase"], "calibration.phase")
        same(calibration["policy"], CAL_POLICY, "calibration.policy")
        fields(calibration["suggestions"], "before after", "calibration.suggestions")
        common = fields(calibration["commonIterations"], " ".join(CASES), "commonIterations")
        for label in ("before", "after"):
            fields(calibration["suggestions"][label], " ".join(CASES), f"suggestions.{label}")
            for case in CASES:
                uint(calibration["suggestions"][label][case], f"suggestion.{label}.{case}",
                     1, INT_MAX)
        for case in CASES:
            maximum = max(calibration["suggestions"][label][case] for label in ("before", "after"))
            expected_count = ((2 * maximum + inputs["phase"] - 1) // inputs["phase"]) * inputs["phase"]
            uint(common[case], f"commonIterations.{case}", 1, INT_MAX)
            same(common[case], expected_count, f"commonIterations.{case}")
        specs = child_specs(inputs["prefix"], common)
        for manifest in ("completion.json", "observed-exits.json"):
            exits(evidence.json(manifest), specs, manifest)
        run_result = evidence.json("run-result.json")
        fields(run_result, "success failure attemptedChildren completedChildren formalProcesses "
               "formalWindows commonIterations finishedUtc", "run-result")
        # Measure-Object.Sum can serialize as 144.0; compare the JSON decimal exactly.
        formal_windows = run_result["formalWindows"]
        require(type(formal_windows) in (int, Decimal)
                and (type(formal_windows) is int or formal_windows.is_finite())
                and formal_windows == 144,
                "run-result.formalWindows: expected JSON integer or finite decimal "
                "number exactly equal to 144")
        for key, expected in {
            "success": True, "failure": None, "attemptedChildren": 18, "completedChildren": 18,
            "formalProcesses": 16, "commonIterations": common,
        }.items():
            same(run_result[key], expected, f"run-result.{key}")
        expected_logs = {name + suffix for name in specs for suffix in (".log", ".stderr.log")}
        expected_results = {name + ".result.json" for name in specs}
        actual_logs = {path.name for path in root.glob("*.log")}
        actual_results = {path.name for path in root.glob("*.result.json")}
        same(actual_logs, expected_logs, "stdout/stderr inventory")
        same(actual_results, expected_results, "child result inventory")
        formal_evidence = evidence.json("formal-windows.json")
        formal_names = {name for name, spec in specs.items() if spec["mode"] == "measure"}
        same(set(formal_evidence), formal_names, "formal-windows child identities")
        parsed = {}
        previous_finish = timestamp(inputs["startedUtc"], "inputs.startedUtc")
        fixture_reference = {}
        parity_reference = {}
        for name, spec in specs.items():
            raw = evidence.read(name + ".log")
            evidence.read(name + ".stderr.log")
            child = evidence.json(name + ".result.json")
            start, finish = verify_child(child, spec, name, root, inputs, evidence)
            require(start >= previous_finish, f"{name}: child order/serial execution mismatch")
            previous_finish = finish
            parsed[name] = parse_log(raw, spec, inputs, java_version)
            item = parsed[name]
            for case, fixture in item["fixtures"].items():
                if case in fixture_reference:
                    same(fixture, fixture_reference[case], f"{name}: fixture parity")
                else:
                    fixture_reference[case] = fixture
            if spec["mode"] == "calibrate":
                same(item["suggestions"], calibration["suggestions"][spec["label"]],
                     f"{name}: logged calibration suggestions")
            else:
                frozen = fields(formal_evidence[name],
                                "label case phase iterations sampleCount windows", name)
                same(frozen, {
                    "label": spec["label"], "case": spec["case"], "phase": inputs["phase"],
                    "iterations": spec["iterations"], "sampleCount": 9,
                    "windows": item["windows"],
                }, f"{name}: formal-windows evidence")
                signatures = [{key: value for key, value in entry.items() if key != "rawLine"}
                              for entry in item["windows"]]
                case = spec["case"]
                if case in parity_reference:
                    same(signatures, parity_reference[case], f"{name}: per-round ABBA parity")
                else:
                    parity_reference[case] = signatures
        require(timestamp(run_result["finishedUtc"], "run-result.finishedUtc") >= previous_finish,
                "run-result predates final child")
        evidence.finish()
        require(hashlib.sha256(Path(runner_path).read_bytes()).hexdigest() == runner_hash,
                "runner script changed during audit")
        statistics_, ranges = summarize(specs, parsed)
        report.update({
            "audit": "passed", "executionStatus": "exit-zero-reported",
            "prefix": inputs["prefix"], "phase": inputs["phase"], "brains": 2000,
            "parsedChildren": len(parsed), "commonIterations": common,
            "formalWindowsNumericType": "integer" if type(formal_windows) is int else "decimal",
            "sealedArtifactCount": len(inputs["artifacts"]), "runnerSha256": runner_hash,
            "executionIdentity": {key: inputs[key] for key in
                                  ("beforeJar", "afterJar", "java", "harness", "libraries",
                                   "nativeDll", "workingDirectory", "entry", "jvm")},
            "nonProtocolLines": {name: item["noiseLines"] for name, item in parsed.items()
                                 if item["noiseLines"]},
            "statistics": statistics_, "formalWindowRanges": ranges,
        })
    except (OSError, UnicodeError, ValueError, TypeError, KeyError, OverflowError,
            InvalidOperation) as error:
        report["errors"].append(f"{type(error).__name__}: {error}")
    return report


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--reports-dir", required=True, type=Path)
    parser.add_argument("--json", action="store_true")
    options = parser.parse_args(argv)
    report = audit_directory(options.reports_dir)
    if options.json:
        print(json.dumps(report, ensure_ascii=False, indent=2, allow_nan=False))
    elif report["audit"] == "passed":
        print(f"PASS children=18 samples=144 phase={report['phase']} brains=2000")
        for item in report["statistics"]:
            print(f"{item['case']}: cpu-after/before={item['cpu']['afterBeforeRatio']:.6f} "
                  f"cpu-before-drift={item['cpu']['beforeDriftLastFirstRatio']:.6f} "
                  f"cpu-after-drift={item['cpu']['afterDriftLastFirstRatio']:.6f}")
        print("Use --json for per-JVM CPU/allocation medians, ranges and evidence hashes.")
    else:
        print("FAIL: statistics withheld")
        for error in report["errors"]:
            print(error, file=sys.stderr)
    return 0 if report["audit"] == "passed" else 1


if __name__ == "__main__":
    raise SystemExit(main())
