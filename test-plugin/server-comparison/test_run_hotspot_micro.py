import json
from pathlib import Path
import subprocess
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

import run_hotspot_micro as probe


def sample_log(variant="baseline", scenario="dry-none", warmups=1, samples=2, duration=50):
    lines = ["ordinary bootstrap log", "HOTSPOT_LAYOUT {}"]
    for phase, count in (("warmup", warmups), ("measurement", samples)):
        for iteration in range(count):
            lines.append("HOTSPOT_SAMPLE " + json.dumps(dict(
                variant=variant, scenario=scenario, phase=phase, iteration=iteration,
                operations=1024, elapsedNs=duration * 1_000_000, cpuNs=31_250_000,
                allocatedBytes=0, checksum=-20480)))
    return "\n".join(lines)


class ProtocolTest(unittest.TestCase):
    def test_independent_forks_alternate_start_order(self):
        self.assertEqual([(1, "baseline"), (1, "candidate"), (2, "candidate"),
                          (2, "baseline"), (3, "baseline"), (3, "candidate")],
                         list(probe.fork_order(3)))
        with self.assertRaises(ValueError):
            list(probe.fork_order(0))

    def test_warmups_are_retained_and_excluded_from_metrics(self):
        rows, layout = probe.parse_samples(sample_log(), "baseline", "dry-none", 1, 2, 50)
        self.assertEqual(3, len(rows))
        self.assertEqual({}, layout)
        rows[0]["elapsedNs"] = 9_000_000_000
        self.assertEqual(50_000_000 / 1024, probe.fork_metrics(rows)["wallNsPerOp"])

    def test_missing_duplicate_wrong_identity_and_short_samples_fail(self):
        valid = sample_log()
        for invalid in (valid.rsplit("\n", 1)[0], valid + "\n" + valid.splitlines()[-1],
                        valid.replace('"baseline"', '"candidate"'),
                        valid.replace('"dry-none"', '"other"'),
                        valid.replace('"elapsedNs": 50000000', '"elapsedNs": 1'),
                        valid.replace('"elapsedNs": 50000000', '"elapsedNs": NaN'),
                        valid.replace('"operations": 1024', '"operations": 0'),
                        valid.replace('"operations": 1024', '"operations": true'),
                        valid.replace('"cpuNs": 31250000', '"cpuNs": -2')):
            with self.subTest(invalid=invalid[-100:]), self.assertRaises(ValueError):
                probe.parse_samples(invalid, "baseline", "dry-none", 1, 2, 50)

    def test_missing_or_duplicate_layout_is_rejected(self):
        for invalid in (sample_log().replace("HOTSPOT_LAYOUT {}", ""),
                        sample_log() + "\nHOTSPOT_LAYOUT {}"):
            with self.assertRaises(ValueError):
                probe.parse_samples(invalid, "baseline", "dry-none", 1, 2, 50)

    def test_unsupported_optional_counters_remain_unknown(self):
        rows, _ = probe.parse_samples(sample_log(), "baseline", "dry-none", 1, 2, 50)
        rows[1]["cpuNs"] = -1
        rows[2]["allocatedBytes"] = -1
        metrics = probe.fork_metrics(rows)
        self.assertIsNone(metrics["cpuNsPerOp"])
        self.assertIsNone(metrics["bytesPerOp"])

    def test_repeatable_fluid_checksums_cover_every_batch_and_runtime(self):
        layout = dict(operationsPerBatch=1024, expectedBatchChecksum=2**63 - 1)
        rows = [dict(operations=2048, checksum=-2)]
        probe.validate_repeatable_probe("fluid", rows, layout)
        with self.assertRaisesRegex(ValueError, "not replayable"):
            probe.validate_repeatable_probe("fluid", [dict(operations=2048, checksum=0)], layout)
        with self.assertRaisesRegex(ValueError, "Incomplete"):
            probe.validate_repeatable_probe("fluid", [dict(operations=1025, checksum=0)], layout)
        runs = [dict(probe="fluid", scenario="dry", layout=layout),
                dict(probe="fluid", scenario="dry", layout=dict(expectedBatchChecksum=0))]
        with self.assertRaisesRegex(ValueError, "differ across"):
            probe.summarize(runs)

    def test_summary_weights_forks_equally_and_keeps_bad_pairs(self):
        runs = []
        for pair, variant, elapsed, operations in ((1, "baseline", 1000, 100),
                                                  (1, "candidate", 2000, 100),
                                                  (2, "baseline", 1000, 1000),
                                                  (2, "candidate", 500, 1000)):
            runs.append(dict(probe="rain", scenario="dry-none", pair=pair, variant=variant, samples=[dict(
                phase="measurement", elapsedNs=elapsed, operations=operations, cpuNs=-1, allocatedBytes=0)]))
        summary = probe.summarize(runs)["rain/dry-none"]
        self.assertEqual(5.5, summary["baseline"]["wallNsPerOp"])
        self.assertEqual(10.25, summary["candidate"]["wallNsPerOp"])
        self.assertEqual([100, -50], [row["wallChangePercent"] for row in summary["pairs"]])
        with self.assertRaises(ValueError):
            probe.summarize(runs[:-1])


class ExecutionTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        self.sources = self.root / "sources"
        self.sources.mkdir()
        for name in ("MicroProbeSupport", "RainExtinguishProbe", "ComponentLookupProbe", "FluidPushProbe"):
            (self.sources / f"{name}.java").write_text("source")
        for name in ("java.exe", "javac.exe", "baseline.jar", "candidate.jar"):
            (self.root / name).write_bytes(name.encode())
        self.bin = self.root / "jdk/bin"
        (self.bin / "server").mkdir(parents=True)
        for name in ("java.exe", "javac.exe"):
            (self.bin / name).write_bytes(name.encode())
        (self.bin.parent / "release").write_text("JAVA_VERSION=25")
        (self.bin / "server/jvm.dll").write_bytes(b"test-jvm")
        libraries = self.root / "libraries"
        libraries.mkdir()
        (libraries / "dependency.jar").write_bytes(b"library")
        self.args = SimpleNamespace(
            java=self.bin / "java.exe", baseline=self.root / "baseline.jar",
            candidate=self.root / "candidate.jar", libraries=libraries, output=self.root / "output",
            probe="rain", scenario="dry-none", forks=2, warmups=1, samples=2, duration_ms=50, jit_log=False)
        self.calls = []

    def child(self, command, **kwargs):
        self.calls.append(command)
        if command[0].endswith("java.exe"):
            variant, scenario, warmups, samples, duration = command[-5:]
            log = sample_log(variant, scenario, int(warmups), int(samples), int(duration))
            if command[-6].endswith("FluidPushProbe"):
                log = log.replace("HOTSPOT_LAYOUT {}", 'HOTSPOT_LAYOUT {"operationsPerBatch":1024,"expectedBatchChecksum":-20480}')
            kwargs["stdout"].write(log.encode())
        return SimpleNamespace(returncode=0)

    def execute(self, child=None):
        with patch.object(probe, "SOURCE", self.sources), patch.object(
                probe.subprocess, "run", side_effect=child or self.child):
            return probe.execute(self.args)

    def test_success_preserves_commands_hashes_and_samples(self):
        result = self.execute()
        self.assertTrue(result["passed"])
        self.assertEqual(["baseline", "candidate", "candidate", "baseline"],
                         [run["variant"] for run in result["runs"]])
        self.assertEqual(12, sum(len(run["samples"]) for run in result["runs"]))
        for run in result["runs"]:
            log = Path(run["log"])
            self.assertTrue(log.with_suffix(".command.json").is_file())
            self.assertEqual(probe.sha(getattr(self.args, run["variant"])), run["runtimeSha256"])
        self.assertFalse((self.args.output / "failure.json").exists())
        manifest = json.loads((self.args.output / "inputs.json").read_text())
        self.assertIn(str(Path(probe.__file__).resolve()), manifest["inputs"])
        self.assertIn(str(self.bin / "server/jvm.dll"), manifest["inputs"])
        self.assertIn(str(self.bin.parent / "release"), manifest["inputs"])

    def test_component_both_variants_use_same_baseline_runtime(self):
        self.args.probe = "component"
        self.args.scenario = "fallback"
        result = self.execute()
        self.assertEqual({probe.sha(self.args.baseline)}, {row["runtimeSha256"] for row in result["runs"]})
        self.assertEqual(5, len(self.calls))

    def test_key_gate_both_variants_bind_the_selected_strategy(self):
        self.args.probe = "component-key-gate"
        self.args.scenario = "fallback"
        result = self.execute()
        self.assertEqual({probe.sha(self.args.baseline)}, {row["runtimeSha256"] for row in result["runs"]})
        for command in self.calls[1:]:
            self.assertIn("-Dlattice.micro.component.key-gate=true", command)
        self.assertEqual(1, sum(path.endswith("ComponentLookupProbe.java") for path in self.calls[0]))

    def test_fluid_variants_use_separate_audited_runtimes(self):
        self.args.probe = "fluid"
        self.args.scenario = "dry"
        result = self.execute()
        for row, command in zip(result["runs"], self.calls[1:]):
            expected = getattr(self.args, row["variant"])
            self.assertEqual(probe.sha(expected), row["runtimeSha256"])
            self.assertIn(str(expected), command[command.index("-cp") + 1])

    def test_child_failure_is_preserved_without_summary(self):
        def failed(command, **kwargs):
            kwargs["stdout"].write(b"original compiler failure")
            return SimpleNamespace(returncode=7)

        with self.assertRaises(subprocess.CalledProcessError):
            self.execute(failed)
        self.assertEqual(b"original compiler failure", (self.args.output / "compile.log").read_bytes())
        self.assertTrue((self.args.output / "failure.json").is_file())
        self.assertFalse((self.args.output / "summary.json").exists())

    def test_timeout_keeps_log_and_timeout_receipt(self):
        def timeout(command, **kwargs):
            kwargs["stdout"].write(b"partial output")
            raise subprocess.TimeoutExpired(command, kwargs["timeout"])

        with self.assertRaises(subprocess.TimeoutExpired):
            self.execute(timeout)
        receipt = json.loads((self.args.output / "compile.command.json").read_text())
        self.assertTrue(receipt["timeout"])
        self.assertEqual(b"partial output", (self.args.output / "compile.log").read_bytes())

    def test_changed_input_aborts_acceptance(self):
        def changed(command, **kwargs):
            result = self.child(command, **kwargs)
            if len(self.calls) == 5:
                self.args.candidate.write_bytes(b"changed externally")
            return result

        with self.assertRaisesRegex(ValueError, "Inputs changed"):
            self.execute(changed)
        self.assertFalse((self.args.output / "summary.json").exists())

    def test_existing_output_and_invalid_scenario_never_start_child(self):
        self.args.output.mkdir()
        with self.assertRaises(FileExistsError):
            self.execute()
        self.assertEqual([], self.calls)
        self.args.scenario = "unknown"
        with self.assertRaises(ValueError):
            self.execute()
        self.assertEqual([], self.calls)

    def test_jit_logging_is_explicit_in_command_and_protocol(self):
        self.args.jit_log = True
        result = self.execute()
        self.assertTrue(result["protocol"]["jitLog"])
        self.assertIn("-XX:+LogCompilation", self.calls[1])
        self.assertIn("-XX:LogFile=jit.xml", self.calls[1])


if __name__ == "__main__":
    unittest.main()
