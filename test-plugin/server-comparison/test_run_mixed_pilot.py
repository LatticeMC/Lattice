import json
from pathlib import Path
import subprocess
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import MagicMock, patch

import run_mixed_pilot as pilot
from run_mixed_pilot import arrival_report, capture_livestock, working_population


class LivestockCaptureTest(unittest.TestCase):
    def test_valid_population_only_reads_census(self):
        calls = []

        def command(value):
            calls.append(value)
            return "entitystress census valid=true live=768 entityChunksTarget=768"

        census, diagnostics = capture_livestock(command)
        self.assertEqual("768", census["live"])
        self.assertEqual({}, diagnostics)
        self.assertEqual(["entitystress census"], calls)

    def test_invalid_or_incomplete_population_captures_positions_without_hiding_failure(self):
        for reply in ("valid=false live=768 entityChunksTarget=767", "valid=true live=767", "failure=no_prepared_batch"):
            calls = []

            def command(value):
                calls.append(value)
                return reply if value == "entitystress census" else "positions for " + value

            census, diagnostics = capture_livestock(command)
            self.assertFalse(census.get("valid") == "true" and census.get("live") == "768")
            self.assertEqual(["cow", "sheep", "pig", "chicken"], list(diagnostics))
            self.assertEqual(5, len(calls))
            for kind, value in diagnostics.items():
                self.assertIn("type=minecraft:" + kind, value)
                self.assertIn("unless entity @s[x=-127,y=-64,z=-127,dx=253,dy=383,dz=253]", value)
                self.assertTrue(value.endswith("run data get entity @s Pos"))

    def test_inset_selector_retains_bounding_boxes_whose_centers_just_cross_the_boundary(self):
        # Entity selectors intersect AABBs. Census instead checks the center's chunk.
        def intersects_inner(x, z, half_width):
            return (x + half_width > -127 and x - half_width < 127
                    and z + half_width > -127 and z - half_width < 127)

        for half_width in (0.2, 0.45):
            for x, z in ((128, 0), (128.1, 0), (-128.1, 0), (0, 128.1),
                         (0, -128.1), (128.1, -128.1)):
                self.assertFalse(intersects_inner(x, z, half_width))
            self.assertTrue(intersects_inner(0, 0, half_width))

    def test_diagnostic_command_errors_are_not_suppressed(self):
        def command(value):
            if value == "entitystress census":
                return "valid=false live=768"
            raise RuntimeError("RCON unavailable")

        with self.assertRaisesRegex(RuntimeError, "RCON unavailable"):
            capture_livestock(command)

    def test_generic_population_requires_exact_count_and_keeps_failure_diagnostics(self):
        for reply, valid in (("valid=true live=3072", True), ("valid=true live=768", False),
                             ("valid=false live=3072", False)):
            command = MagicMock(side_effect=lambda value: reply if value == "entitystress census" else "positions")
            census, diagnostics = capture_livestock(command, 3072)
            self.assertEqual(valid, census.get("valid") == "true" and census.get("live") == "3072")
            self.assertEqual(0 if valid else 4, len(diagnostics))


class WorkingPopulationTest(unittest.TestCase):
    def test_rejects_sleeping_villagers_even_when_phase_is_work(self):
        census = dict(phase="work", ai="2000", entityTicking="2000", activityWork="0", sleeping="1999")
        self.assertFalse(working_population(census))
        self.assertFalse(working_population(dict(census, activityWork="1799", sleeping="0")))
        self.assertTrue(working_population(dict(census, activityWork="1800", sleeping="0")))
        self.assertFalse(working_population(dict(census, activityWork="1800", entityTicking="1999", sleeping="0")))


def arrival(x, z, chunk_nanos, entity_nanos):
    return dict(chunkX=x, chunkZ=z, chunkNanos=chunk_nanos, entityNanos=entity_nanos)


class ArrivalReportTest(unittest.TestCase):
    def test_selects_requested_destinations_and_preserves_missing_packets(self):
        bots = [dict(name="Explorer", arrivals=[
            arrival(0, 0, 12_000_000, 18_000_000),
            arrival(-2, 5, 800_000_000, -1),
            arrival(16, 5, -1, 200_000_000),
            arrival(32, 5, 600_000_000, 400_000_000),
        ])]
        result = arrival_report(bots, {"Explorer": [(-2, 5), (16, 5), (32, 5)]})
        self.assertEqual(3, result["expected"])
        self.assertEqual(dict(count=2, p50=600, p99=800, maximum=800), result["targetChunkMs"])
        self.assertEqual(dict(count=2, p50=200, p99=400, maximum=400), result["nearbyEntityMs"])

    def test_requires_receipt_of_each_requested_teleport(self):
        with self.assertRaisesRegex(RuntimeError, "did not receive teleport to chunk 1, 2"):
            arrival_report([dict(name="Explorer", arrivals=[])], {"Explorer": [(1, 2)]})


class ProfileRunTest(unittest.TestCase):
    def exercise(self, profile="generic", fault=None, fluid_load=False, native_density=False):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            snapshot = root / "snapshot"
            snapshot.mkdir()
            for name in ("cache", "libraries", "config", "world", "world_nether", "world_the_end"):
                (snapshot / name).mkdir()
                (snapshot / name / "frozen-fixture").write_bytes(b"snapshot")
            for name in ("eula.txt", "bukkit.yml", "purpur.yml", "spigot.yml", "lattice.yml"):
                (snapshot / name).write_text("frozen-config\n", encoding="utf-8")
            (snapshot / "server.properties").write_text("server-port=25565\nrcon.port=25575\n", encoding="utf-8")
            for name in ("java.exe", "server.jar", "plugin.jar", "lattice.dll", "bot.jar"):
                (root / name).write_bytes(b"mock-input")
            (root / "bot-classpath.txt").write_text(str(root / "bot.jar"), encoding="utf-8")
            output = root / "output"
            output.mkdir()
            args = SimpleNamespace(output=output, snapshot=snapshot, jar=root / "server.jar",
                                   plugin=root / "plugin.jar", bot_classpath=root / "bot-classpath.txt",
                                   java=root / "java.exe", native=root / "lattice.dll",
                                   port=25740, ticks=240, settle=20, fluid_load=fluid_load, native_density=native_density)
            directory = output / profile
            calls, processes, launches = [], [], []
            state = dict(mode="stable", ticks=0, windows=0, zeroChecks=0, saveCalls=0, teleports={})
            generic = profile == "generic"
            bot_count = 16 if profile in ("mixed", "generic") else 8
            bot_prefix = "CompareBot" if profile in ("mixed", "generic") else "ExploreBot"
            equipment_count = 4096 if generic else 512
            livestock_count = 3072 if generic else 768
            rcon = MagicMock()

            class Process:
                def __init__(self, bot):
                    self.bot = bot
                    self.returncode = None
                    self.killed = False

                def poll(self):
                    return self.returncode

                def wait(self, timeout):
                    if not self.bot and fault == "shutdown_hang" and not self.killed:
                        raise subprocess.TimeoutExpired("mock-server", timeout)
                    if self.returncode is None:
                        self.returncode = 0
                    if self.bot and not self.killed:
                        bots = [dict(name=f"{bot_prefix}{i}", connectedAtCompletion=fault != "offline_bot",
                                     arrivals=[arrival(x, z, 1, 1) for x, z in state["teleports"].get(f"{bot_prefix}{i}", [])])
                                 for i in range(1, bot_count + 1)]
                        (directory / "bots-result.json").write_text(
                            json.dumps(dict(success=True, stopRequested=True, bots=bots)), encoding="utf-8")
                    return self.returncode

                def kill(self):
                    self.killed = True
                    self.returncode = -9

            def popen(flags, **kwargs):
                bot = len(processes) == 1
                process = Process(bot)
                processes.append(process)
                launches.append(flags)
                kwargs["stdout"].write(b"ACTIVATION_BENCH_READY\n" if bot else
                                         (b"This server is running mock\nDone (1.0s)!\nLattice native library loaded\n"
                                          + (b"NativeDensityFunction enabled=true\n" if native_density else b"")))
                kwargs["stdout"].flush()
                return process

            def command(value):
                calls.append(value)
                if value == "minecraft:datapack list enabled":
                    return "missing" if fault == "fluid_pack" else "lattice-fluid-probe"
                if value == "minecraft:time query gametime":
                    return "The time is 1000"
                if value.startswith("minecraft:execute if entity @e[type=minecraft:") and "x=-128,y=-64,z=-128" in value:
                    count = (383 if fault == "fluid_wet" else 600) if "predicate=" in value else 768
                    return f"Test passed. Count: {count}"
                if value == "brainpoibench attach":
                    return "state=ready spawned=2000 live=2000 tickets=" + ("675" if fault == "footprint" else "676")
                if value == "minecraft:kill @e[type=minecraft:villager]":
                    return "Killed 2000 entities"
                if value == "minecraft:execute unless entity @e[type=minecraft:villager]":
                    index = state["zeroChecks"]
                    state["zeroChecks"] += 1
                    return "Test failed" if fault == f"villagers_{index}" else "Test passed, count: 1"
                if value == "brainpoibench census":
                    return ("ai=2000 entityTicking=2000 activityWork="
                            + ("1799" if fault == "work_population" else "1800"))
                if value == "equipmentworkload status":
                    count = equipment_count // 2 if fault == "equipment_count" else equipment_count
                    alive = count - 1 if fault == "equipment_alive" else count
                    ticks = state["ticks"]
                    mutation_rate = equipment_count // (32 if fault == "churn_rate" else 16)
                    mutations = ticks * mutation_rate if state["mode"] == "churn" else (1 if fault == "stable_mutations" and ticks else 0)
                    ages = dict(entityTickAgeDeltaMin=ticks, entityTickAgeDeltaMax=ticks,
                                entityTickAgeDeltaSum=ticks * equipment_count)
                    if fault in ages and ticks:
                        ages[fault] -= 1
                    if fault == "world_ticks" and ticks:
                        ticks -= 1
                    return (f"prepared=true running=true mode={state['mode']} count={count} alive={alive} "
                            f"workTicks={state['ticks']} mutations={mutations} countChanges={mutations} "
                            f"componentChanges=0 replacements=0 failure=none worldGameTime={1000 + ticks} "
                            + " ".join(f"{key}={number}" for key, number in ages.items()))
                if value.startswith("equipmentworkload start "):
                    state.update(mode=value.split()[-1], ticks=0)
                    return "started"
                if value == "equipmentworkload stop":
                    return "running=false"
                if value.startswith("minecraft:setworldspawn"):
                    return "Set the world spawn point"
                if value.startswith("minecraft:fill"):
                    return "Successfully filled"
                if value.startswith("minecraft:setblock"):
                    return "Changed"
                if value == "entitystress status":
                    return "phase=running"
                if value == "entitystress census":
                    live = livestock_count - 1 if fault == "livestock_count" else livestock_count
                    valid = "false" if fault == "livestock_invalid" else "true"
                    return f"valid={valid} live={live}"
                if value == "brainpoibench phase work":
                    return "phase=work phaseStart=1000"
                if value.startswith("minecraft:tp "):
                    fields = value.split()
                    state["teleports"].setdefault(fields[1], []).append((int(float(fields[2])) >> 4, int(float(fields[4])) >> 4))
                    return "Teleported " + fields[1]
                if value.startswith("minecraft:summon "):
                    return "Summoned"
                if value.startswith("schedulingbench start "):
                    state["windows"] += 1
                    (directory / f"scheduling-ticks-{state['windows']}.csv").touch()
                    return "started measurement"
                if value == "schedulingbench status":
                    state["ticks"] = args.ticks
                    return "complete " + " ".join(f"{key}=1" for key in
                        ("processCpuNs", "mainThreadCpuNs", "mainThreadAllocatedBytes", "gcCollections", "gcMillis", "elapsedNs"))
                if value == "minecraft:data get block 573 -60 516 Items":
                    return "empty" if fault == "hopper" else "minecraft:iron_ingot"
                if value.startswith("minecraft:execute "):
                    if fault == "comparator" and "if block" in value:
                        return "Test failed"
                    if fault == "spawner" and "type=minecraft:zombie" in value:
                        return "Test failed"
                    if fault == "breeding" and "tag=!MixedPilotParent" in value:
                        return "Test failed"
                    if fault == "loot" and "rotten_flesh" in value:
                        return "Test failed"
                    return "Test passed, count: 1"
                if value.startswith("minecraft:kill "):
                    return "Killed entities"
                if value == "minecraft:save-all flush":
                    playerdata = directory / "world/playerdata"
                    playerdata.mkdir(parents=True, exist_ok=True)
                    for i in range(bot_count - 1 if fault == "player_files" else bot_count):
                        (playerdata / f"{i}.dat").touch()
                    if profile == "worldgen":
                        region = directory / "world/region/r.0.0.mca"
                        region.parent.mkdir(parents=True, exist_ok=True)
                        entries = bytearray(region.read_bytes() if region.exists() else bytes(4096))
                        first = state["saveCalls"] * 24
                        for slot in range(first, first + 24):
                            entries[slot * 4] = 1
                        region.write_bytes(entries)
                        state["saveCalls"] += 1
                    return "save failed" if fault == "save" else "Saved the game"
                if value == "minecraft:jfr start":
                    return "JFR profiling started"
                if value == "minecraft:jfr stop":
                    return "JFR recording stopped"
                if value == "lattice density status":
                    n = state["windows"] * 12
                    return f"enabled=true stats=true cell=true slice={n}/{n} sliceBatch=1/2 cell=2/2 columnBatch=0/0"
                if value.startswith(("equipmentworkload prepare ", "entitystress start ")) or value == "stop":
                    return "ok"
                raise AssertionError("Unexpected command " + value)

            def wait_for(probe, processes, timeout, label):
                value = probe()
                if not value:
                    raise RuntimeError(label + ": mock probe failed")
                return value

            rcon.cmd.side_effect = command
            with patch.object(pilot.common, "REPORTS", root), \
                    patch("builtins.print"), \
                    patch.object(pilot.socket, "socket"), \
                    patch.object(pilot.subprocess, "Popen", side_effect=popen), \
                    patch.object(pilot.common.POI, "Rcon", return_value=rcon), \
                    patch.object(pilot.common.POI, "verify_csv", side_effect=lambda *a: dict(mean=1, p99=1, measurement_values=[])), \
                    patch.object(pilot.time, "sleep"), \
                    patch.object(pilot, "wait_for", side_effect=wait_for):
                if fault:
                    with self.assertRaises((RuntimeError, subprocess.TimeoutExpired)):
                        pilot.run(args, profile)
                    self.assertFalse((directory / "result.json").exists())
                    result = json.loads((directory / "failure.json").read_text(encoding="utf-8"))
                else:
                    pilot.run(args, profile)
                    result = json.loads((directory / "result.json").read_text(encoding="utf-8"))
            self.assertTrue(all(p.poll() is not None for p in processes))
            rcon.close.assert_called_once()
            self.assertEqual(profile != "worldgen", (directory / "world/frozen-fixture").exists())
            self.assertEqual(profile != "worldgen", (directory / "world_nether/frozen-fixture").exists())
            self.assertEqual("frozen-config\n", (directory / "bukkit.yml").read_text(encoding="utf-8"))
            bots_args = (directory / "bots.args").read_text(encoding="utf-8") if len(processes) > 1 else ""
            transcript = [json.loads(line) for line in (directory / "commands.jsonl").read_text(encoding="utf-8").splitlines()]
            return result, calls, processes, launches, bots_args, transcript

    def test_generic_uses_frozen_world_and_exact_loads_with_shared_functional_gates(self):
        result, calls, processes, launches, bots_args, _ = self.exercise()
        self.assertLess(calls.index("brainpoibench attach"), calls.index("minecraft:kill @e[type=minecraft:villager]"))
        self.assertIn("equipmentworkload prepare 4096", calls)
        self.assertIn("entitystress start 0 0 16 600 0 spread 0 false false 3072", calls)
        self.assertIn("minecraft:setworldspawn 0 -60 0", calls)
        for bounds in ("-129 -60 -129 -129 -56 128", "128 -60 -129 128 -56 128",
                       "-128 -60 -129 127 -56 -129", "-128 -60 128 127 -56 128"):
            self.assertIn(f"minecraft:fill {bounds} minecraft:barrier", calls)
        self.assertIn("brainpoibench phase work", calls)
        self.assertIn("--bots\n16\n--prefix\nCompareBot\n", bots_args)
        self.assertEqual(["stable", "churn"], list(result["windows"]))
        self.assertEqual(["stableBefore", "stableAfter", "churnBefore", "churnAfter"], list(result["villagerChecks"]))
        self.assertNotIn("brainpoibench census", calls)
        self.assertEqual("3072", result["livestockBefore"]["live"])
        self.assertEqual("3072", result["livestock"]["live"])
        self.assertEqual(0, result["windows"]["stable"]["equipmentMutations"])
        self.assertEqual(240 * 256, result["windows"]["churn"]["equipmentMutations"])
        self.assertEqual("4096", result["windows"]["churn"]["equipmentAfter"]["alive"])
        self.assertTrue(all(key in result for key in ("hopper", "comparator", "spawner", "breeding", "spawnerLoot", "flushReply")))
        self.assertEqual(16, result["playerFiles"])
        self.assertEqual([0, 0], [p.returncode for p in processes])
        self.assertIn("-Dlattice.native.download=false", launches[0])
        self.assertFalse(any(flag.startswith("-Dlattice.nativeDensityFunction") for flag in launches[0]))
        self.assertTrue(any(value.startswith("-Dlattice.native.path=") for value in launches[0]))

    def test_generic_rejects_villagers_at_every_window_boundary_and_keeps_reply(self):
        for index in range(4):
            with self.subTest(boundary=index):
                result, _, processes, _, _, transcript = self.exercise(fault=f"villagers_{index}")
                self.assertIn("Generic fixture contains villagers", result["error"])
                self.assertEqual("Test failed", list(result["partial"]["villagerChecks"].values())[-1])
                self.assertTrue(any(entry["reply"] == "Test failed" for entry in transcript))
                self.assertTrue(processes[1].killed)

    def test_optional_fluid_load_keeps_all_generic_gates_and_runs_census_outside_measurement(self):
        result, calls, _, _, _, _ = self.exercise(fluid_load=True)
        self.assertEqual(["stableBefore", "stableAfter", "churnBefore", "churnAfter"], list(result["fluidChecks"]))
        self.assertTrue(all(row["wet"] == 2400 and row["total"] == 3072 for row in result["fluidChecks"].values()))
        self.assertIn("world/datapacks/lattice-fluid-probe/pack.mcmeta", result["inputs"])
        self.assertEqual(8, sum("minecraft:water[level=0] replace minecraft:air" in value for value in calls))
        self.assertLess(calls.index("entitystress status"), calls.index("minecraft:datapack list enabled"))
        self.assertEqual(4, len(result["villagerChecks"]))
        self.assertEqual(3072, int(result["livestock"]["live"]))
        self.assertEqual(240 * 256, result["windows"]["churn"]["equipmentMutations"])
        for i, value in enumerate(calls):
            if value.startswith("schedulingbench start "):
                self.assertEqual("schedulingbench status", calls[i + 1])
        for fault in ("fluid_pack", "fluid_wet"):
            failed, _, _, _, _, _ = self.exercise(fault=fault, fluid_load=True)
            self.assertIn("Fluid", failed["error"])

    def test_generic_rejects_incomplete_footprint_population_and_work(self):
        for fault in ("footprint", "equipment_count", "equipment_alive", "churn_rate", "stable_mutations",
                      "entityTickAgeDeltaMin", "entityTickAgeDeltaMax", "entityTickAgeDeltaSum", "world_ticks",
                      "livestock_count", "livestock_invalid"):
            with self.subTest(fault=fault):
                result, _, _, _, _, _ = self.exercise(fault=fault)
                self.assertIn("error", result)
                if fault.startswith("livestock_"):
                    self.assertEqual(4, len(result["partial"]["livestockDiagnosticsBefore"]))

    def test_generic_keeps_functional_save_player_and_client_failure_gates(self):
        for fault in ("hopper", "comparator", "spawner", "breeding", "loot", "save", "player_files",
                      "offline_bot", "shutdown_hang"):
            with self.subTest(fault=fault):
                result, _, processes, _, _, _ = self.exercise(fault=fault)
                self.assertIn("error", result)
                if fault == "save":
                    self.assertEqual("save failed", result["partial"]["flushReply"])
                    self.assertTrue(processes[1].killed)
                if fault == "shutdown_hang":
                    self.assertTrue(processes[0].killed)

    def test_mixed_retains_original_populations_work_and_mutation_gate(self):
        result, calls, _, _, bots_args, _ = self.exercise("mixed")
        self.assertIn("equipmentworkload prepare 512", calls)
        self.assertIn("entitystress start 0 0 16 600 0 spread 0 false false 768", calls)
        self.assertNotIn("minecraft:kill @e[type=minecraft:villager]", calls)
        self.assertNotIn("villagerChecks", result)
        self.assertEqual(2, calls.count("brainpoibench census"))
        self.assertEqual("1800", result["poiBefore"]["activityWork"])
        self.assertEqual("2000", result["poiAfter"]["entityTicking"])
        self.assertEqual("768", result["livestock"]["live"])
        self.assertEqual(240 * 32, result["windows"]["churn"]["equipmentMutations"])
        self.assertIn("--bots\n16\n", bots_args)
        failure, _, _, _, _, _ = self.exercise("mixed", "work_population")
        self.assertIn("villagers entering work activity", failure["error"])
        for fault in ("equipment_count", "equipment_alive", "livestock_count", "livestock_invalid",
                      "stable_mutations", "churn_rate"):
            with self.subTest(fault=fault):
                failure, _, _, _, _, _ = self.exercise("mixed", fault)
                self.assertIn("error", failure)

    def test_profiles_accept_generic_explicitly_and_keep_original_defaults(self):
        for profiles, expected in (([], ["mixed", "worldgen"]),
                                   (["--profiles", "generic"], ["generic"])):
            with self.subTest(profiles=profiles), tempfile.TemporaryDirectory() as temp:
                output = Path(temp) / "new"
                argv = ["run_mixed_pilot.py"]
                for name in ("output", "snapshot", "jar", "plugin", "bot-classpath", "java"):
                    argv += ["--" + name, str(output if name == "output" else Path(temp))]
                with patch("sys.argv", argv + profiles), patch.object(pilot, "run") as run, \
                        patch.object(pilot.common, "REPORTS", Path(temp)):
                    pilot.main()
                self.assertEqual(expected, [call.args[1] for call in run.call_args_list])

    def test_density_rejects_disabled_missing_or_stale_counters(self):
        status = "enabled=true stats=true cell=true slice=3/4 sliceBatch=1/2 cell=2/2 columnBatch=0/0"
        for reply in (status.replace("stats=true", "stats=false"), status.replace("enabled=true", "enabled=false"),
                      status.replace("slice=3/4", "slice=unknown"), status + " slice=5/5"):
            with self.subTest(reply=reply), self.assertRaises(RuntimeError):
                pilot.density_snapshot(lambda value: reply)
        before = pilot.density_snapshot(lambda value: status)
        for reply in (status, status.replace("slice=3/4", "slice=1/4"),
                      status.replace("slice=3/4", "slice=4/4").replace("cell=2/2", "cell=1/2")):
            with self.subTest(reply=reply), self.assertRaises(RuntimeError):
                pilot.verify_density_progress(before, pilot.density_snapshot(lambda value: reply))

    def test_native_density_gate_is_explicit_and_worldgen_only(self):
        result, _, _, launches, _, _ = self.exercise("worldgen", native_density=True)
        self.assertIn("-Dlattice.nativeDensityFunction=true", launches[0])
        self.assertEqual("exploration", next(iter(result["windows"])))
        self.assertIn("-Dlattice.nativeDensityFunctionStats=true", launches[0])
        self.assertEqual(12, result["nativeDensityDelta"]["slice"])
        self.assertEqual(24, result["arrivals"]["targetChunkMs"]["count"])
        with tempfile.TemporaryDirectory() as temp:
            output = Path(temp) / "new"
            argv = ["run_mixed_pilot.py"]
            for name in ("output", "snapshot", "jar", "plugin", "bot-classpath", "java"):
                argv += ["--" + name, str(output if name == "output" else Path(temp))]
            with patch("sys.argv", argv + ["--profiles", "generic", "--native-density"]), \
                    patch.object(pilot.common, "REPORTS", Path(temp)):
                with self.assertRaises(SystemExit):
                    pilot.main()


if __name__ == "__main__":
    unittest.main()
