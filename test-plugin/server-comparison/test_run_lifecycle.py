"""使用可回放 Popen/RCON 边界验证失败留证和自有进程清理。"""
import importlib.util
import json
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import MagicMock, patch

SPEC = importlib.util.spec_from_file_location("comparison_lifecycle", Path(__file__).with_name("run_comparison.py"))
COMPARISON = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(COMPARISON)


class FakeProcess:
    def __init__(self, directory, bot=False, crashed=False, hang=False):
        self.directory = directory
        self.bot = bot
        self.pid = 1234 if not bot else 1235
        self.returncode = 17 if crashed else None
        self.stdin = MagicMock()
        self.terminated = False
        self.killed = False
        self.hang = hang
        self.waits = 0
        self.events = []

    def poll(self):
        return self.returncode

    def wait(self, timeout):
        if (self.directory / "result.json").exists():
            raise AssertionError("成功结果必须晚于所有进程退出")
        self.events.append("wait")
        self.waits += 1
        if self.hang and not self.killed:
            self.events.append("timeout")
            raise subprocess.TimeoutExpired("mock-owned-server", timeout)
        if self.returncode is None:
            self.returncode = 0
        if self.bot and self.returncode == 0:
            result = dict(success=True, stopRequested=True, requestedBots=16, bots=[
                dict(name=f"CompareBot{i}", connectedAtCompletion=True,
                     latestCoordinates=list(COMPARISON.bot_target(i))) for i in range(1, 17)])
            (self.directory / "bots-result.json").write_text(json.dumps(result), encoding="utf-8")
        return self.returncode

    def terminate(self):
        self.events.append("terminate")
        self.terminated = True
        if not self.hang:
            self.returncode = -15

    def kill(self):
        self.events.append("kill")
        self.killed = True
        self.returncode = -9


class LifecycleTest(unittest.TestCase):
    def exercise(self, auth_error=False, crashed=False, hang=False):
        with tempfile.TemporaryDirectory() as temp:
            campaign = Path(temp)
            snapshot = campaign / "snapshot"
            snapshot.mkdir()
            (snapshot / "server.properties").write_text(
                "server-port=25565\nrcon.port=25575\nrcon.password=GENERATED_PER_RUN\n", encoding="utf-8")
            artifacts = campaign / "artifacts"
            artifacts.mkdir()
            (artifacts / "plugin.jar").write_bytes(b"mock-plugin")
            batch = campaign / "batch"
            batch.mkdir()
            directory = batch / "block-01-B"
            processes = []
            rcon = MagicMock()

            def command(text):
                if text.startswith("minecraft:gamerule "):
                    _, key, value = text.split()
                    return f"Game rule minecraft:{key} is now set to: {value}"
                if text == "brainpoibench attach":
                    return "state=ready"
                if text == "equipmentworkload status":
                    return "prepared=true"
                if text == "brainpoibench status":
                    return "players=16 tick=100"
                if text.startswith("minecraft:gamemode"):
                    return f"Set {text.split()[-1]}'s game mode to Creative Mode"
                if text.startswith("minecraft:tp"):
                    return f"Teleported {text.split()[1]} to the requested location"
                return "ok"

            rcon.cmd.side_effect = command

            def popen(args, **kwargs):
                bot = len(processes) == 1
                process = FakeProcess(directory, bot, crashed and not bot, hang and not bot)
                processes.append(process)
                if bot:
                    kwargs["stdout"].write(b"ACTIVATION_BENCH_READY {\"bots\":16}\n")
                elif not crashed:
                    kwargs["stdout"].write(b"Done (1.0s)!\nLattice native library loaded; cpu=mock\n")
                kwargs["stdout"].flush()
                return process

            probe = MagicMock()
            probe.__enter__.return_value.connect_ex.return_value = 1
            protocol = dict(warmupTicks=0, settleTicks=0, measurementTicks=20)
            with patch.object(COMPARISON, "verify_inputs", return_value=(Path("mock-java.exe"), "mock-cp")), \
                    patch.object(COMPARISON, "runtime_identity"), \
                    patch.object(COMPARISON.socket, "socket", return_value=probe), \
                    patch.object(COMPARISON.subprocess, "Popen", side_effect=popen), \
                    patch.object(COMPARISON.POI, "Rcon", side_effect=OSError("mock auth refused") if auth_error else None,
                                 return_value=rcon), \
                    patch.object(COMPARISON, "measure", return_value={"mockWindow": True}) as measure:
                if auth_error or crashed or hang:
                    with self.assertRaises((RuntimeError, OSError)):
                        COMPARISON.run_one(campaign, batch, 1, "B", protocol, Path("mock-java.exe"), "mock-cp")
                    self.assertFalse((directory / "result.json").exists())
                    failure = json.loads((directory / "failure.json").read_text(encoding="utf-8"))
                    self.assertIn("error", failure)
                    if crashed:
                        self.assertEqual(1, len(processes))
                        measure.assert_not_called()
                else:
                    result = COMPARISON.run_one(campaign, batch, 1, "B", protocol, Path("mock-java.exe"), "mock-cp")
                    self.assertTrue(result["completed"])
                    self.assertTrue((directory / "bots-stop.request").is_file())
                    self.assertEqual(["stable", "churn"], [call.args[2] for call in measure.call_args_list])
                teardown = json.loads((directory / "teardown.json").read_text(encoding="utf-8"))
                return processes, rcon, teardown, None if not (directory / "failure.json").exists() else failure

    def test_normal_windows_require_clean_process_exit_before_success(self):
        processes, rcon, teardown, _ = self.exercise()
        self.assertEqual([], teardown["errors"])
        self.assertEqual([0, 0], [p.returncode for p in processes])
        self.assertFalse(any(p.terminated or p.killed for p in processes))
        rcon.cmd.assert_called_with("stop")
        rcon.close.assert_called_once()

    def test_rcon_auth_failure_stops_owned_server_via_stdin_and_keeps_original_error(self):
        processes, _, teardown, failure = self.exercise(auth_error=True)
        processes[0].stdin.write.assert_called_once_with(b"stop\n")
        processes[0].stdin.flush.assert_called_once()
        self.assertEqual(0, teardown["serverExit"])
        self.assertIn("mock auth refused", failure["error"])

    def test_startup_crash_is_never_a_completed_measurement(self):
        processes, _, teardown, _ = self.exercise(crashed=True)
        self.assertEqual(17, teardown["serverExit"])
        self.assertFalse(processes[0].terminated or processes[0].killed)

    def test_unresponsive_owned_server_is_terminated_then_killed_and_rejected(self):
        processes, rcon, teardown, _ = self.exercise(hang=True)
        self.assertTrue(processes[0].terminated and processes[0].killed)
        self.assertEqual(["wait", "timeout", "terminate", "wait", "timeout", "kill", "wait"], processes[0].events)
        self.assertEqual(-9, teardown["serverExit"])
        self.assertTrue(teardown["errors"])
        rcon.close.assert_called_once()


if __name__ == "__main__":
    unittest.main()
