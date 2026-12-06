"""严格性能门槛的失败回放；不启动外部服务。"""
import importlib.util
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

SPEC = importlib.util.spec_from_file_location("comparison", Path(__file__).with_name("run_comparison.py"))
COMPARISON = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(COMPARISON)


class AcceptanceGatesTest(unittest.TestCase):
    def test_jfr_controls_target_the_server_and_require_a_recording(self):
        java = Path("jdk/bin/java.exe")
        with tempfile.TemporaryDirectory() as tmp, patch.object(COMPARISON.subprocess, "run") as run:
            directory = Path(tmp)
            server = type("Server", (), {"pid": 1234})()
            COMPARISON.record_allocation(java, server, directory, "stable", start=True)
            args = run.call_args.args[0]
            self.assertEqual([str(java.with_name("jcmd.exe")), "1234", "JFR.start"], args[:3])
            self.assertIn("jdk.ObjectAllocationInNewTLAB#enabled=true", args)
            self.assertIn("jdk.ObjectAllocationOutsideTLAB#enabled=true", args)
            self.assertTrue(run.call_args.kwargs["check"])

            with self.assertRaisesRegex(RuntimeError, "recording missing"):
                COMPARISON.record_allocation(java, server, directory, "stable", start=False)
            self.assertEqual(["JFR.stop", "name=allocation", "filename=stable.jfr"], run.call_args.args[0][2:])

    def bots(self):
        return dict(success=True, stopRequested=True, requestedBots=16, bots=[
            dict(name=f"CompareBot{i}", connectedAtCompletion=True, latestCoordinates=list(COMPARISON.bot_target(i)))
            for i in range(1, 17)])

    def test_connected_bots_must_occupy_both_observer_regions(self):
        result = self.bots()
        COMPARISON.verify_bots(result)
        result["bots"][8]["latestCoordinates"] = [-160, -60, -160]
        with self.assertRaisesRegex(RuntimeError, "观察点"):
            COMPARISON.verify_bots(result)

    def test_duplicate_disconnected_and_nonfinite_bots_are_rejected(self):
        for mutation in (lambda r: r["bots"].__setitem__(0, r["bots"][1]),
                         lambda r: r["bots"][0].update(connectedAtCompletion=False),
                         lambda r: r["bots"][0].update(latestCoordinates=[float("nan"), -60, -160]),
                         lambda r: r["bots"][0].update(latestCoordinates=[-160])):
            with self.subTest(mutation=mutation):
                result = self.bots()
                mutation(result)
                with self.assertRaises(RuntimeError):
                    COMPARISON.verify_bots(result)

    def test_stopped_or_failed_equipment_cannot_pass_zero_mutation_closure(self):
        text = ("prepared=true count=512 alive=512 mutations=0 countChanges=0 componentChanges=0 "
                "replacements=0 mode=churn running=true failure=none")
        COMPARISON.verify_equipment(text, mode="churn")
        for changed in (text.replace("running=true", "running=false"), text.replace("failure=none", "failure=broken"),
                        text.replace("mutations=0", "mutations=1")):
            with self.assertRaises(RuntimeError):
                COMPARISON.verify_equipment(changed, mode="churn")

    def test_disabled_dab_does_not_excuse_leaf_brain_priority_twenty(self):
        counts = dict(live=2000, worldVillagers=2000, adult=2000, ai=2000, inBounds=2000,
            entityTicking=2000, players=16, tickets=676, invalidMemory=0, duplicateHome=0, duplicateJob=0,
            poiRecords=4075, poiCapacity=6400, ticketMismatches=0, home=2000, job=2000, workedSincePhase=2000,
            brainPriorityOne=2000, brainPriorityOther=0, brainPriorityUnsupported=0, brainPriorityMin=1, brainPriorityMax=1)
        text = lambda d: " ".join(f"{k}={v}" for k, v in d.items())
        COMPARISON.verify_population(text(counts), "A")
        with self.assertRaisesRegex(RuntimeError, "brainPriority"):
            COMPARISON.verify_population(text(dict(counts, brainPriorityOne=1000, brainPriorityOther=1000, brainPriorityMax=20)), "A")
        COMPARISON.verify_population(text(dict(counts, brainPriorityOne=0, brainPriorityOther=0,
            brainPriorityUnsupported=2000, brainPriorityMin=0, brainPriorityMax=0)), "B")

    def test_zero_gc_pairs_are_preserved_in_summary(self):
        metrics = dict(mainThreadCpuNs=100, cpuNs=100, mean=1, p95=2, p99=3,
                       mainThreadAllocatedBytes=100, gcCollections=0, gcMillis=0)
        with tempfile.TemporaryDirectory() as temp:
            batch = Path(temp)
            (batch / "protocol.json").write_text(json.dumps(dict(orders=["ABC"])), encoding="utf-8")
            for variant, gc in (("A", 1), ("B", 0), ("C", 0)):
                directory = batch / f"block-01-{variant}"
                directory.mkdir()
                data = dict(metrics, gcCollections=gc)
                (directory / "result.json").write_text(json.dumps(dict(block=1, variant=variant,
                    phases=dict(stable=data, churn=data))), encoding="utf-8")
            COMPARISON.summarize(batch)
            summary = json.loads((batch / "summary.json").read_text(encoding="utf-8"))
            self.assertEqual([-1], summary["comparisons"]["stable:B/A"]["gcCollections"]["pairedDifferences"])
            self.assertEqual([0], summary["comparisons"]["stable:B/C"]["gcCollections"]["pairedDifferences"])
            self.assertFalse(summary["completeBalancedSchedule"])

    def test_real_pilot_world_clock_drift_does_not_hide_dropped_entity_ticks(self):
        before = dict(tick=787, gameTime=10669, ageSum=21065000, ageMin=10483, ageMax=10582)
        after = dict(tick=913, gameTime=10796, ageSum=21319000, ageMin=10610, ageMax=10709)
        equipment = dict(worldGameTime=10669, entityTickAgeDeltaMin=0, entityTickAgeDeltaMax=0,
                         entityTickAgeDeltaSum=0, workTicks=1, mutations=0, workLastServerTick=787)
        equipment_after = dict(worldGameTime=10796, entityTickAgeDeltaMin=127, entityTickAgeDeltaMax=127,
                               entityTickAgeDeltaSum=127 * 512, workTicks=127, mutations=0, workLastServerTick=913)
        COMPARISON.verify_progress(before, after, equipment, equipment_after, "stable")
        empty_baseline = dict(equipment, workTicks=0, workLastServerTick=-1)
        with self.assertRaisesRegex(RuntimeError, "首tick基线"):
            COMPARISON.verify_progress(before, after, empty_baseline, equipment_after, "stable")
        after["ageSum"] -= 1
        with self.assertRaisesRegex(RuntimeError, "村民实际tick"):
            COMPARISON.verify_progress(before, after, equipment, equipment_after, "stable")
        after["ageSum"] += 1
        equipment_after["workTicks"] -= 1
        with self.assertRaisesRegex(RuntimeError, "固定变更频率"):
            COMPARISON.verify_progress(before, after, equipment, equipment_after, "stable")


if __name__ == "__main__":
    unittest.main()
