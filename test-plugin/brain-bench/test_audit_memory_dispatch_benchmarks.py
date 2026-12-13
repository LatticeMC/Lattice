"""Synthetic, memory-only regression tests for the Brain ABBA auditor.

Run with: py -3 -B test-plugin/brain-bench/test_audit_memory_dispatch_benchmarks.py
These fixtures validate Python evidence handling, not Java execution, oracle
correctness, benchmark timing, or real performance. They cannot replace Java
evidence. No fixture files, caches, Java processes, or build artifacts are made.
"""

import ast
import fnmatch
import hashlib
import io
import json
from contextlib import redirect_stdout
from pathlib import Path
import stat
from types import SimpleNamespace
import unittest
from unittest.mock import patch

import audit_memory_dispatch_benchmarks as audit


CASES = ("pure-single", "pure-multi", "mixed", "brain")
ORDER = ("before", "after", "after", "before")
SHAPES = ("ap3-a", "ap3-b", "ap3-c", "ap2", "ap4", "mapped-ap3")
ARITIES = (3, 3, 3, 2, 4, 3)
USED = {
    "pure-single": (0,),
    "pure-multi": (0, 1, 2),
    "mixed": (1, 3, 4, 5),
    "brain": tuple(range(6)),
}
ENTRY = "net.minecraft.world.entity.ai.BrainMemoryDispatchBenchmark"
ROOT = Path(__file__).resolve().parent / "__memory_only_brain_dispatch_evidence__"
RUNNER = Path(__file__).with_name("run_memory_dispatch_benchmarks.ps1").resolve()
FIRST = "fixture-measure-pure-single-1-before"
SECOND = "fixture-measure-pure-single-2-after"


def sha(raw):
    return hashlib.sha256(raw).hexdigest()


def record(kind, values):
    return "BRAIN_MEMORY_" + kind + " " + " ".join(
        f"{key}={value}" for key, value in values.items())


def put_json(memory, name, value):
    memory[name] = json.dumps(value).encode("utf-8")


def edit_json(memory, name, change):
    value = json.loads(memory[name])
    change(value)
    put_json(memory, name, value)


def make_evidence(phase=64):
    """Build protocol bytes independently of the auditor's parser/helpers."""
    memory = {}
    jdk = r"C:\Fixture JDK"
    harness = r"C:\Frozen Fixture\harness"
    main = harness + r"\net\minecraft\world\entity\ai\BrainMemoryDispatchBenchmark.class"
    nested = main.replace(".class", "$Fixture.class")
    libraries = [r"C:\Frozen Fixture\libraries\a.jar", r"C:\Frozen Fixture\libraries\b.jar"]
    native = r"C:\Frozen Fixture\lattice.dll"
    jars = {"before": r"C:\Frozen Fixture\before.jar", "after": r"C:\Frozen Fixture\after.jar"}
    jvm = [
        "--enable-native-access=ALL-UNNAMED", "--illegal-native-access=deny",
        "-Xms512m", "-Xmx512m", "-Dterminal.ansi=false", "-Dterminal.jline=false",
        f"-Dlattice.native.path={native}", "-Dlattice.native.download=false",
    ]
    artifacts = [
        str(RUNNER), jdk + r"\bin\java.exe", *jars.values(), native, jdk + r"\release",
        jdk + r"\lib\modules", jdk + r"\bin\server\jvm.dll", main, nested, *libraries,
        harness + r"\other\Support.class", jdk + r"\bin\java.dll",
        jdk + r"\conf\net.properties", r"C:\Frozen Fixture\support.dll",
    ]
    runner_hash = sha(RUNNER.read_bytes())
    inputs = {
        "prefix": "fixture", "startedUtc": "2026-12-13T00:00:00.0000000Z",
        "beforeJar": jars["before"], "afterJar": jars["after"],
        "java": jdk + r"\bin\java.exe",
        "jdkRelease": 'JAVA_VERSION="25.0.1"\r\nOS_ARCH="amd64"\r\n',
        "nativeDll": native, "harness": harness, "benchmarkMainClass": main,
        "benchmarkClasses": [main, nested], "libraries": libraries,
        "artifacts": [{"path": path, "sha256": runner_hash if path == str(RUNNER)
                       else "a" * 64} for path in artifacts],
        "workingDirectory": r"C:\Frozen Fixture", "entry": ENTRY, "jvm": jvm,
        "phase": phase, "cases": list(CASES), "order": list(ORDER),
        "expectedProcesses": 18, "expectedCalibrationProcesses": 2,
        "expectedMeasureProcesses": 16, "expectedFormalWindows": 144,
        "warmupBeforeQualification": 5, "warmupAfterQualification": 5,
        "minimumCalibrationCpuNs": 200_000_000, "minimumCpuNs": 100_000_000,
        "maximumWallNs": 5_000_000_000,
        "classpathOrder": ["selected-production-jar", "frozen-test-harness",
                           "frozen-dependency-jars"],
        "logEncoding": "raw stdout and raw stderr in separate files",
        "countPolicy": "per-case ceil((2 * max(beforeSuggestion, afterSuggestion)) / phase) * phase",
        "parityPolicy": "exact raw checksum/events/successes/mappers across ABBA for each "
                        "case/phase/count; qualification separately, samples by round",
    }
    suggestions = {
        "before": dict(zip(CASES, (1, 2, 4, 8))),
        "after": dict(zip(CASES, (2, 4, 8, 16))),
    }
    common = {
        case: ((2 * max(suggestions["before"][case], suggestions["after"][case])
                + phase - 1) // phase) * phase for case in CASES
    }
    put_json(memory, "inputs.json", inputs)
    put_json(memory, "calibration.json", {
        "phase": phase, "suggestions": suggestions, "commonIterations": common,
        "policy": "double maximum per case, then round up to a multiple of phase; never retry",
    })
    specs = [(f"fixture-calibrate-{label}", label, "calibrate", "all", 1)
             for label in ("before", "after")]
    specs += [(f"fixture-measure-{case}-{position}-{label}", label, "measure", case, common[case])
              for case in CASES for position, label in enumerate(ORDER, 1)]
    frozen = {}
    for number, (name, label, mode, case, count) in enumerate(specs, 1):
        lines = ["bootstrap non-protocol noise", record("CONFIG", {
            "label": label, "jar": jars[label], "java": "25.0.1", "mode": mode,
            "phase": phase, "brains": 2000, "initialWarmup": 5, "postWarmup": 5,
            "samples": 9, "fixedIterations": count, "reverse": "false",
            "timedMemoryUpdates": "true", "syntheticBody": "true", "wholeServerEvidence": "false",
        })]
        for selected in CASES if mode == "calibrate" else (case,):
            if selected == "brain":
                lines.append(record("TOPOLOGY", {
                    "topSlots": 20, "declarativesIncludingGate": 12, "topBehaviors": 4,
                    "topGates": 2, "activities": "WORK,CORE",
                    "gatePolicies": "RUN_ONE,TRY_ALL", "sensors": 0,
                }))
            for shape_index in USED[selected]:
                outcomes = [10 if i <= ARITIES[shape_index] else 0 for i in range(5)]
                lines.append(record("COVERAGE", {
                    "case": selected, "phase": phase, "shape": SHAPES[shape_index],
                    "oracleSuccessFail0to4": str(outcomes),
                }))
            lines.append(record("PARITY", {
                "case": selected, "phase": phase, "brains": 2000, "ticks": phase * 2,
                "perItemTrace": "true", "perControllerStatus": "true",
                "checksum": "123456789abcdef0", "events": 500,
            }))
            windows = []

            def add_window(kind, round_, iterations, cpu):
                counters = ",".join(
                    f"{shape}:{round_ if i in USED[selected] else 0}"
                    for i, shape in enumerate(SHAPES))
                values = {
                    "label": label, "case": selected, "phase": phase, "round": round_,
                    "iterations": iterations, "brains": 2000, "cpuNs": cpu,
                    "wallNs": cpu + 1_000_000,
                    "allocatedBytes": iterations * 2000 * (10 if label == "before" else 8),
                    "checksum": f"{1000 + round_:016x}", "events": 100 + round_,
                    "successes": counters, "mappers": counters,
                }
                raw = record(kind, values)
                lines.append(raw)
                windows.append({
                    "kind": "sample" if kind == "SAMPLE" else "qualification",
                    **{key: str(values[key]) for key in
                       ("round", "checksum", "events", "successes", "mappers")},
                    "rawLine": raw,
                })
                return values

            if mode == "calibrate":
                target = suggestions[label][selected]
                candidate, round_ = 1, 1
                while True:
                    last = add_window("CALIBRATION", round_, candidate,
                                      200_000_000 if candidate == target else 50_000_000)
                    if candidate == target:
                        break
                    candidate *= 2
                    round_ += 1
                lines.append(record("SUGGEST", {
                    "label": label, "case": selected, "phase": phase,
                    "iterations": target, "parentMustFixCommonIterations": "true",
                }))
            else:
                add_window("QUALIFICATION", 1, count, 220_000_000)
                cpu = 160_000_000 if label == "before" else 120_000_000
                for round_ in range(1, 10):
                    last = add_window("SAMPLE", round_, count, cpu + (round_ - 5) * 1_000_000)
                operations = count * 2000
                lines.append(record("MEDIAN", {
                    "label": label, "case": selected, "phase": phase, "iterations": count,
                    "cpuNsPerBrainTick": f"{cpu / operations:.3f}",
                    "wallNsPerBrainTick": f"{(cpu + 1_000_000) / operations:.3f}",
                    "bytesPerBrainTick": f"{10 if label == 'before' else 8:.4f}",
                    "cpuMsPer2000": f"{cpu / count / 1_000_000:.6f}",
                }))
                frozen[name] = {
                    "label": label, "case": selected, "phase": phase,
                    "iterations": count, "sampleCount": 9, "windows": windows,
                }
        lines.append(record("DONE", {
            "label": label, "mode": mode, "cases": 4 if mode == "calibrate" else 1,
            "sink": f"{int(last['checksum'], 16) ^ last['events']:016x}",
        }))
        raw = ("\r\n".join(lines) + "\r\n").encode("utf-8")
        memory[name + ".log"] = raw
        memory[name + ".stderr.log"] = b""
        arguments = [
            f"--label={label}", f"--expected-server-jar={jars[label]}", f"--mode={mode}",
            f"--case={case}", f"--phase={phase}", f"--iterations={count}", "--reverse=false",
        ]
        put_json(memory, name + ".result.json", {
            "name": name, "label": label, "mode": mode, "case": case, "phase": phase,
            "iterations": count, "jar": jars[label], "executable": inputs["java"],
            "commandArguments": jvm + ["-cp", ";".join([jars[label], harness] + libraries),
                                       ENTRY] + arguments,
            "entry": ENTRY, "jvm": jvm, "arguments": arguments,
            "startedUtc": f"2026-12-13T00:00:{number * 2:02d}.0000000Z",
            "finishedUtc": f"2026-12-13T00:00:{number * 2 + 1:02d}.0000000Z",
            "exitCode": 0, "launchError": None, "stdout": str(ROOT / (name + ".log")),
            "logSha256": sha(raw), "stderr": str(ROOT / (name + ".stderr.log")),
            "stderrSha256": sha(b""),
        })
    exits = {spec[0]: 0 for spec in specs}
    put_json(memory, "completion.json", exits)
    put_json(memory, "observed-exits.json", exits)
    put_json(memory, "formal-windows.json", frozen)
    put_json(memory, "run-result.json", {
        "success": True, "failure": None, "attemptedChildren": 18, "completedChildren": 18,
        "formalProcesses": 16, "formalWindows": 144, "commonIterations": common,
        "finishedUtc": "2026-12-13T00:00:40.0000000Z",
    })
    return memory


def run_audit(memory, *, cli=False, changed_runner=False):
    """Mock file IO, retaining the auditor's real Evidence and protocol logic."""
    original_read, original_stat, original_glob = Path.read_bytes, Path.stat, Path.glob

    def read(path):
        if path.parent == ROOT:
            if path.name not in memory:
                raise FileNotFoundError(path.name)
            return memory[path.name]
        if path == RUNNER:
            return b"changed runner" if changed_runner else original_read(path)
        raise AssertionError(f"Unexpected source artifact read: {path}")

    def info(path, *args, **kwargs):
        if path.parent == ROOT:
            if path.name not in memory:
                raise FileNotFoundError(path.name)
            return SimpleNamespace(st_size=len(memory[path.name]), st_mtime_ns=123,
                                   st_mode=stat.S_IFREG)
        return original_stat(path, *args, **kwargs)

    def glob(path, pattern, *args, **kwargs):
        if path == ROOT:
            return iter(ROOT / name for name in memory if fnmatch.fnmatchcase(name, pattern))
        return original_glob(path, pattern, *args, **kwargs)

    with patch.object(Path, "read_bytes", read), patch.object(Path, "stat", info), \
            patch.object(Path, "glob", glob):
        if cli:
            output = io.StringIO()
            with redirect_stdout(output):
                code = audit.main(["--reports-dir", str(ROOT), "--json"])
            return code, json.loads(output.getvalue())
        return audit.audit_directory(ROOT, runner_path=RUNNER)


def change_log(memory, name, change, *, sync=True):
    lines = memory[name + ".log"].decode("utf-8").splitlines()
    change(lines)
    memory[name + ".log"] = ("\r\n".join(lines) + "\r\n").encode("utf-8")
    edit_json(memory, name + ".result.json",
              lambda value: value.update(logSha256=sha(memory[name + ".log"])))
    if not sync:
        return

    # Keep the frozen raw lines and hash valid so parity mutations reach ABBA checks.
    def update_frozen(value):
        for window in value.get(name, {}).get("windows", []):
            marker = "BRAIN_MEMORY_" + window["kind"].upper() + " "
            matches = [line for line in lines if line.startswith(marker)
                       and f" round={window['round']} " in line]
            if len(matches) == 1:
                raw = matches[0]
                window["rawLine"] = raw
                for key in ("checksum", "events", "successes", "mappers"):
                    window[key] = raw.split(" " + key + "=", 1)[1].split(" ", 1)[0]

    edit_json(memory, "formal-windows.json", update_frozen)


def replace_record(memory, name, kind, old, new):
    def change(lines):
        index = next(i for i, line in enumerate(lines)
                     if line.startswith("BRAIN_MEMORY_" + kind + " "))
        if old not in lines[index]:
            raise AssertionError(f"Ineffective fixture: {kind} does not contain {old!r}")
        lines[index] = lines[index].replace(old, new)
    change_log(memory, name, change)


def reorder_samples(lines):
    index = next(i for i, line in enumerate(lines) if line.startswith("BRAIN_MEMORY_SAMPLE "))
    lines[index], lines[index + 1] = lines[index + 1], lines[index]


def truncate_stdout(memory):
    memory[FIRST + ".log"] = memory[FIRST + ".log"].rstrip(b"\r\n")
    edit_json(memory, FIRST + ".result.json",
              lambda value: value.update(logSha256=sha(memory[FIRST + ".log"])))


def negative_cases():
    """The original 53 evidence mutations; runner hash is tested separately."""
    child = FIRST + ".result.json"
    return [
        ("missing completion", lambda m: m.pop("completion.json")),
        ("missing failure field", lambda m: edit_json(m, "run-result.json", lambda d: d.pop("failure"))),
        ("unknown run-result field", lambda m: edit_json(m, "run-result.json", lambda d: d.update(extra=1))),
        ("bool completedChildren", lambda m: edit_json(m, "run-result.json", lambda d: d.update(completedChildren=True))),
        ("failure not null", lambda m: edit_json(m, "run-result.json", lambda d: d.update(failure="failed"))),
        ("bool observed exit", lambda m: edit_json(m, "observed-exits.json", lambda d: d.update({FIRST: False}))),
        ("nonzero completion exit", lambda m: edit_json(m, "completion.json", lambda d: d.update({FIRST: 1}))),
        ("missing child result", lambda m: m.pop(child)),
        ("extra child result", lambda m: m.update({"unrelated.result.json": b"{}"})),
        ("bool child exit", lambda m: edit_json(m, child, lambda d: d.update(exitCode=False))),
        ("nonzero child exit", lambda m: edit_json(m, child, lambda d: d.update(exitCode=1))),
        ("launch error", lambda m: edit_json(m, child, lambda d: d.update(launchError="cannot start"))),
        ("stdout hash mismatch", lambda m: m.update({FIRST + ".log": m[FIRST + ".log"] + b"noise\n"})),
        ("stderr hash mismatch", lambda m: m.update({FIRST + ".stderr.log": b"error"})),
        ("result stdout binding", lambda m: edit_json(m, child, lambda d: d.update(stdout=str(ROOT / "wrong.log")))),
        ("classpath harness first", lambda m: edit_json(m, child, lambda d: d["commandArguments"].__setitem__(
            9, d["commandArguments"][9].split(";")[1] + ";" + d["commandArguments"][9].split(";")[0]))),
        ("command option injection", lambda m: edit_json(m, child, lambda d: d["commandArguments"].insert(0, "-Dother=true"))),
        ("missing JDK modules", lambda m: edit_json(m, "inputs.json", lambda d: d.update(
            artifacts=[a for a in d["artifacts"] if not a["path"].endswith("modules")]))),
        ("missing benchmark artifact", lambda m: edit_json(m, "inputs.json", lambda d: d.update(
            artifacts=[a for a in d["artifacts"] if not a["path"].endswith("Benchmark.class")]))),
        ("missing dependency artifact", lambda m: edit_json(m, "inputs.json", lambda d: d.update(
            artifacts=[a for a in d["artifacts"] if not a["path"].endswith("a.jar")]))),
        ("duplicate artifact", lambda m: edit_json(m, "inputs.json", lambda d: d["artifacts"].append(d["artifacts"][0]))),
        ("Java21 release", lambda m: edit_json(m, "inputs.json", lambda d: d.update(jdkRelease='JAVA_VERSION="21.0.1"\n'))),
        ("wrong common iterations", lambda m: edit_json(m, "calibration.json", lambda d: d["commonIterations"].update(brain=128))),
        ("wrong logged suggestion", lambda m: replace_record(m, "fixture-calibrate-before", "SUGGEST", "iterations=1", "iterations=2")),
        ("calibration reaches qualification early", lambda m: replace_record(m, "fixture-calibrate-after", "CALIBRATION", "cpuNs=50000000", "cpuNs=200000000")),
        ("formal recalibration", lambda m: change_log(m, FIRST, lambda lines: lines.insert(-1, record("SUGGEST", {
            "label": "before", "case": "pure-single", "phase": 64, "iterations": 64,
            "parentMustFixCommonIterations": "true"})))),
        ("qualification CPU below minimum", lambda m: replace_record(m, FIRST, "QUALIFICATION", "cpuNs=220000000", "cpuNs=199999999")),
        ("sample CPU below minimum", lambda m: replace_record(m, FIRST, "SAMPLE", "cpuNs=156000000", "cpuNs=99999999")),
        ("wall above five seconds", lambda m: replace_record(m, FIRST, "SAMPLE", "wallNs=157000000", "wallNs=5000000001")),
        ("wall zero", lambda m: replace_record(m, FIRST, "SAMPLE", "wallNs=157000000", "wallNs=0")),
        ("negative allocation", lambda m: replace_record(m, FIRST, "SAMPLE", "allocatedBytes=1280000", "allocatedBytes=-1")),
        ("missing sample", lambda m: change_log(m, FIRST, lambda lines: lines.pop(
            next(i for i, line in enumerate(lines) if line.startswith("BRAIN_MEMORY_SAMPLE "))))),
        ("duplicate sample", lambda m: change_log(m, FIRST, lambda lines: lines.insert(
            next(i for i, line in enumerate(lines) if line.startswith("BRAIN_MEMORY_SAMPLE ")),
            next(line for line in lines if line.startswith("BRAIN_MEMORY_SAMPLE "))))),
        ("reordered samples", lambda m: change_log(m, FIRST, reorder_samples)),
        ("wrong median", lambda m: replace_record(m, FIRST, "MEDIAN", "cpuNsPerBrainTick=1250.000", "cpuNsPerBrainTick=1.000")),
        ("sample checksum ABBA mismatch", lambda m: replace_record(m, SECOND, "SAMPLE", "checksum=00000000000003e9", "checksum=00000000000003e8")),
        ("sample events ABBA mismatch", lambda m: replace_record(m, SECOND, "SAMPLE", "events=101", "events=102")),
        ("sample successes ABBA mismatch", lambda m: replace_record(m, SECOND, "SAMPLE", "successes=ap3-a:1", "successes=ap3-a:0")),
        ("sample mappers ABBA mismatch", lambda m: replace_record(m, SECOND, "SAMPLE", "mappers=ap3-a:1", "mappers=ap3-a:2")),
        ("qualification checksum ABBA mismatch", lambda m: replace_record(m, SECOND, "QUALIFICATION", "checksum=00000000000003e9", "checksum=00000000000003e8")),
        ("missing config field", lambda m: replace_record(m, FIRST, "CONFIG", " timedMemoryUpdates=true", "")),
        ("unknown protocol field", lambda m: replace_record(m, FIRST, "CONFIG", "syntheticBody=true", "syntheticBody=true extra=1")),
        ("wrong brains", lambda m: replace_record(m, FIRST, "SAMPLE", "brains=2000", "brains=1999")),
        ("wrong shape order", lambda m: replace_record(m, FIRST, "SAMPLE", "successes=ap3-a:1,ap3-b:0", "successes=ap3-b:0,ap3-a:1")),
        ("oracle mismatch", lambda m: replace_record(m, FIRST, "PARITY", "events=500", "events=501")),
        ("done sink mismatch", lambda m: replace_record(m, FIRST, "DONE", "sink=000000000000039c", "sink=0000000000000000")),
        ("overlap child timestamps", lambda m: edit_json(m, child, lambda d: d.update(startedUtc="2026-12-13T00:00:01Z"))),
        ("run-result predates final child", lambda m: edit_json(m, "run-result.json", lambda d: d.update(finishedUtc="2026-12-13T00:00:01Z"))),
        ("NaN JSON", lambda m: m.update({"run-result.json": m["run-result.json"].replace(b'"success": true', b'"success": NaN')})),
        ("duplicate JSON key", lambda m: m.update({"run-result.json": m["run-result.json"].replace(b'"success": true', b'"success": true, "success": true')})),
        ("raw-line freeze mismatch", lambda m: edit_json(m, "formal-windows.json", lambda d: d[FIRST]["windows"][1].update(rawLine="changed"))),
        ("extra noninventory log", lambda m: m.update({"wrong.log": b""})),
        ("unterminated stdout", truncate_stdout),
    ]


class AuditMemoryDispatchTest(unittest.TestCase):
    def assert_rejected(self, report):
        self.assertEqual("failed", report["audit"])
        self.assertEqual("invalid-evidence", report["executionStatus"])
        self.assertTrue(report["errors"])
        self.assertEqual([], report["statistics"])
        self.assertIsNone(report["formalWindowRanges"])

    def test_source_ast(self):
        for path in (Path(__file__), Path(audit.__file__)):
            with self.subTest(path=path.name):
                ast.parse(path.read_text(encoding="utf-8"), filename=str(path))

    def test_phase32_and_phase64_complete_batches(self):
        for phase in (32, 64):
            with self.subTest(phase=phase):
                report = run_audit(make_evidence(phase))
                self.assertEqual("passed", report["audit"], report["errors"])
                self.assertEqual("exit-zero-reported", report["executionStatus"])
                self.assertEqual(18, report["parsedChildren"])
                self.assertEqual(phase, report["phase"])
                self.assertEqual({case: phase for case in CASES}, report["commonIterations"])
                self.assertEqual({
                    "windows": 144, "cpuNs": {"min": 116_000_000, "max": 164_000_000},
                    "wallNs": {"min": 117_000_000, "max": 165_000_000},
                }, report["formalWindowRanges"])
                self.assertEqual(list(CASES), [item["case"] for item in report["statistics"]])
                for item in report["statistics"]:
                    self.assertEqual(list(ORDER), [jvm["label"] for jvm in item["jvms"]])
                    self.assertEqual(0.75, item["cpu"]["afterBeforeRatio"])
                    self.assertEqual(0.8, item["allocation"]["afterBeforeRatio"])
                    for metric in ("cpu", "allocation"):
                        self.assertEqual(1, item[metric]["beforeDriftLastFirstRatio"])
                        self.assertEqual(1, item[metric]["afterDriftLastFirstRatio"])
                    for jvm in item["jvms"]:
                        self.assertEqual(9, jvm["windows"])
                        cpu = 160_000_000 if jvm["label"] == "before" else 120_000_000
                        self.assertEqual(cpu / (phase * 2000), jvm["cpuMedianNsPerBrainTick"])
                        self.assertEqual(10 if jvm["label"] == "before" else 8,
                                         jvm["allocationMedianBytesPerBrainTick"])

    def test_53_negative_evidence_fixtures(self):
        base = make_evidence()
        cases = negative_cases()
        self.assertEqual(53, len(cases))
        self.assertEqual(53, len({label for label, _ in cases}))
        for label, mutate in cases:
            with self.subTest(fixture=label):
                memory = base.copy()
                mutate(memory)
                self.assertNotEqual(base, memory, "ineffective fixture")
                report = run_audit(memory)
                self.assert_rejected(report)
                if "ABBA mismatch" in label:
                    self.assertIn("per-round ABBA parity", " ".join(report["errors"]))

    def test_54th_negative_runner_hash(self):
        report = run_audit(make_evidence(), changed_runner=True)
        self.assert_rejected(report)
        self.assertIn("runner script no longer matches", " ".join(report["errors"]))

    def test_exact_formal_windows_integer_and_decimal(self):
        for phase in (32, 64):
            for literal, expected_type in ((b"144", "integer"), (b"144.0", "decimal"),
                                           (b"144.000", "decimal"), (b"1.44e2", "decimal")):
                with self.subTest(phase=phase, literal=literal):
                    memory = make_evidence(phase)
                    memory["run-result.json"] = memory["run-result.json"].replace(
                        b'"formalWindows": 144', b'"formalWindows": ' + literal)
                    code, report = run_audit(memory, cli=True)
                    self.assertEqual(0, code, report["errors"])
                    self.assertEqual("passed", report["audit"], report["errors"])
                    self.assertEqual(expected_type, report["formalWindowsNumericType"])
                    self.assertIn("Only run-result.formalWindows", report["numericCompatibility"])
                    self.assertEqual(144, report["formalWindowRanges"]["windows"])

    def test_reject_inexact_or_invalid_formal_windows(self):
        literals = (
            b"true", b"false", b'"144"', b"null", b"144.5", b"NaN", b"Infinity",
            b"-Infinity", b"143", b"145.0", b"-144", b"1e9999",
            b"144.0000000000000000000000000000000000000001",
            b"143.9999999999999999999999999999999999999999",
            b"1.440000000000000000000000000000000000001e2",
        )
        base = make_evidence()
        for literal in literals:
            with self.subTest(literal=literal):
                memory = base.copy()
                memory["run-result.json"] = memory["run-result.json"].replace(
                    b'"formalWindows": 144', b'"formalWindows": ' + literal)
                code, report = run_audit(memory, cli=True)
                self.assertEqual(1, code)
                self.assert_rejected(report)
                self.assertIn("formalWindows" if literal not in (b"NaN", b"Infinity", b"-Infinity")
                              else "nonfinite JSON number", " ".join(report["errors"]))

    def test_decimal_compatibility_does_not_relax_other_fields(self):
        base = make_evidence()
        for field, value in (("attemptedChildren", 18), ("completedChildren", 18),
                             ("formalProcesses", 16), ("pure-single", 64)):
            with self.subTest(field=field):
                memory = base.copy()
                old = f'"{field}": {value}'.encode()
                self.assertIn(old, memory["run-result.json"])
                memory["run-result.json"] = memory["run-result.json"].replace(old, old + b".0")
                report = run_audit(memory)
                self.assert_rejected(report)
                self.assertIn("expected int, got Decimal", " ".join(report["errors"]))
        with self.assertRaises(ValueError):
            audit.same(144.0, 144, "unchanged global same")

    def test_cli_success_and_failure_json_exit_codes(self):
        memory = make_evidence()
        code, report = run_audit(memory, cli=True)
        self.assertEqual(0, code)
        self.assertEqual("passed", report["audit"])
        del memory["completion.json"]
        code, report = run_audit(memory, cli=True)
        self.assertEqual(1, code)
        self.assert_rejected(report)


if __name__ == "__main__":
    unittest.main(verbosity=2)
