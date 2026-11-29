"""仅运行本地保存世界的调用频率 census；不收集或解释 CPU/MSPT 收益。"""
import argparse
import csv
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import socket
import struct
import subprocess
import time

ROOT = Path(__file__).resolve().parents[2]
REPORTS = ROOT / "build/reports"
PREFIX = "lattice.equipmentCensus."


def save(path, value):
    with path.open("x", encoding="utf-8") as target:
        json.dump(value, target, ensure_ascii=False, indent=2)


def sha(path):
    with path.open("rb") as source:
        return hashlib.file_digest(source, "sha256").hexdigest()


def properties(path):
    return dict(line.split("=", 1) for line in path.read_text(encoding="utf-8").splitlines()
                if "=" in line and not line.lstrip().startswith(("#", "!")))


def activation_ranges(text, coverage):
    start, end = 0, len(text)
    for depth, key in enumerate(("world-settings", "default", "entity-activation-range")):
        indent = depth * 2
        block = text[start:end]
        headers = list(re.finditer(rf"(?m)^{' ' * indent}{key}:[ \t]*(?:#[^\r\n]*)?(?:\r?\n|$)", block))
        if len(headers) != 1:
            raise RuntimeError(f"Missing or ambiguous activation-range mapping: {key}")
        body = headers[0].end()
        boundary = len(block)
        for line in re.finditer(r"(?m)^( *)([^ #\t\r\n][^\r\n]*)", block[body:]):
            if len(line[1]) <= indent:
                boundary = body + line.start()
                break
        start, end = start + body, start + boundary
    block = text[start:end]
    for category in (("villagers", "monsters", "misc") if coverage else ("villagers",)):
        pattern = rf"(?m)^(      {category}:[ \t]*)(\d+)([ \t]*(?:#[^\r\n]*)?\r?$)"
        if len(re.findall(pattern, block)) != 1:
            raise RuntimeError(f"Missing or ambiguous activation range: {category}")
        block = re.sub(pattern, lambda match: match[1] + "0" + match[3], block)
    return text[:start] + block + text[end:]


class Rcon:
    def __init__(self, port, password):
        self.connection = socket.create_connection(("127.0.0.1", port), timeout=30)
        self.sequence = 0
        self.request(3, password)

    def read(self, size):
        result = b""
        while len(result) < size:
            part = self.connection.recv(size - len(result))
            if not part:
                raise RuntimeError("RCON connection closed")
            result += part
        return result

    def request(self, kind, value):
        self.sequence += 1
        body = struct.pack("<ii", self.sequence, kind) + value.encode("utf-8") + b"\0\0"
        self.connection.sendall(struct.pack("<i", len(body)) + body)
        size = struct.unpack("<i", self.read(4))[0]
        if not 10 <= size <= 4_194_304:
            raise RuntimeError(f"Invalid RCON response size: {size}")
        packet = self.read(size)
        if struct.unpack("<i", packet[:4])[0] != self.sequence:
            raise RuntimeError("RCON authentication or sequence mismatch")
        return packet[8:-2].decode("utf-8")


def summarize(directory):
    status = properties(directory / "status.properties")
    if status.get("valid") != "true":
        raise RuntimeError(f"Invalid instrumentation status: {status}")
    by_type = {}
    with (directory / "entity-tick-bins.csv").open(encoding="utf-8", newline="") as source:
        for row in csv.DictReader(source):
            key = (row["phase"], row["entityType"])
            totals = by_type.setdefault(key, {"phase": key[0], "entityType": key[1], "identities": set(),
                **dict.fromkeys(("entityTicks", "detectCalls", "collectCalls", "collectNull", "collectEmpty",
                                 "collectNonempty", "collectFailed", "detectFailed", "nestedDetectCalls",
                                 "collectTicks", "noCollectTicks", "nullOnlyTicks", "nonemptyTicks",
                                 "failedTicks", "multipleDetectTicks"), 0)})
            totals["identities"].add((row["worldUuid"], row["entityUuid"]))
            for name in totals:
                if name in row and name not in ("phase", "entityType"):
                    totals[name] += int(row[name])
    result = []
    for _, row in sorted(by_type.items()):
        row["entities"] = len(row.pop("identities"))
        ticks = row["entityTicks"]
        row["actualCollectTickShare"] = row["collectTicks"] / ticks if ticks else None
        row["netChangeTickShare"] = row["nonemptyTicks"] / ticks if ticks else None
        row["skipTickShare"] = row["noCollectTicks"] / ticks if ticks else None
        if row["collectCalls"] != row["collectNull"] + row["collectEmpty"] + row["collectNonempty"] + row["collectFailed"]:
            raise RuntimeError("Unpaired collect calls in census")
        if row["failedTicks"]:
            raise RuntimeError("Production equipment methods failed during census")
        result.append(row)
    if sum(row["detectCalls"] for row in result) != int(status["detectCalls"]):
        raise RuntimeError("CSV/status detect count mismatch")
    if sum(row["collectCalls"] for row in result) != int(status["collectCalls"]):
        raise RuntimeError("CSV/status collect count mismatch")
    attribute = dict.fromkeys(("calls", "hits", "missCreated", "unsupportedNull", "failed", "nestedCalls"), 0)
    with (directory / "attribute-tick-bins.csv").open(encoding="utf-8", newline="") as source:
        for row in csv.DictReader(source):
            if int(row["calls"]) != sum(int(row[key]) for key in ("hits", "missCreated", "unsupportedNull", "failed")):
                raise RuntimeError("Unpaired AttributeMap.getInstance calls")
            for key in attribute:
                attribute[key] += int(row[key])
    if attribute["calls"] != int(status["attributeCalls"]):
        raise RuntimeError("CSV/status attribute count mismatch")
    if attribute["failed"]:
        raise RuntimeError("AttributeMap.getInstance failed during census")
    calls = attribute["calls"]
    supported = attribute["hits"] + attribute["missCreated"]
    attribute.update(hitShare=attribute["hits"] / calls if calls else None,
        missCreatedShare=attribute["missCreated"] / calls if calls else None,
        unsupportedShare=attribute["unsupportedNull"] / calls if calls else None,
        supportedHitShare=attribute["hits"] / supported if supported else None)
    return {"status": status, "byTypeAndPhase": result, "attributeGetInstance": attribute,
            "limits": "Local saved-world scenario only. Actual collect share includes any forced/untracked scans; "
                      "it is not proof of production dirty-tick share. Zero-call entity ticks are absent. "
                      "The instrumentation changes CPU/MSPT, which must not be used as performance evidence."}


def run(args):
    template = args.template.resolve(strict=True)
    output = args.output.resolve()
    if not output.is_relative_to(REPORTS.resolve()) or output == REPORTS.resolve() or output.exists():
        raise ValueError("--output must be a new child directory of repository build/reports")
    if output.is_relative_to(template) or template.is_relative_to(output):
        raise ValueError("Template and output must not contain one another")
    if not (template / "world/level.dat").is_file():
        raise ValueError("A saved local POI world with world/level.dat is required")
    for path in (args.server, args.plugin, args.agent, args.agent.with_name("leaves-equipment-census-helper.jar")):
        if not path.is_file():
            raise FileNotFoundError(path)
    for port in (args.port, args.rcon_port):
        with socket.socket() as probe:
            if probe.connect_ex(("127.0.0.1", port)) == 0:
                raise RuntimeError(f"Loopback port is already occupied: {port}")
    output.mkdir(parents=True)
    copied = []
    # 只复制明列的运行数据。已有测试结果、插件、版本 jar 和模板自身均不写入。
    for name in ("config", "cache", "libraries", "world", "world_nether", "world_the_end"):
        if (template / name).is_dir():
            shutil.copytree(template / name, output / name)
            copied.extend(path for path in (template / name).rglob("*") if path.is_file())
    for name in ("server.properties", "bukkit.yml", "spigot.yml", "purpur.yml", "lattice.yml", "eula.txt"):
        shutil.copy2(template / name, output / name)
        copied.append(template / name)
    # 单独保存初始世界/配置摘要；cache/libraries 的打包依赖另由 server jar 约束。
    manifest = {str(path.relative_to(template)): sha(path) for path in copied
                if path.relative_to(template).parts[0] not in ("cache", "libraries")}
    save(output / "template-sha256.json", manifest)
    settings = properties(output / "server.properties")
    settings.update({"server-ip": "127.0.0.1", "server-port": str(args.port), "rcon.ip": "127.0.0.1",
        "rcon.port": str(args.rcon_port), "rcon.password": secrets.token_hex(24), "enable-rcon": "true",
        "online-mode": "false", "enforce-secure-profile": "false", "enable-query": "false",
        "pause-when-empty-seconds": "-1"})
    (output / "server.properties").write_text("\n".join(f"{key}={value}" for key, value in settings.items()) + "\n", encoding="utf-8")
    spigot = output / "spigot.yml"
    text = spigot.read_bytes().decode("utf-8")
    spigot.write_bytes(activation_ranges(text, args.coverage).encode("utf-8"))
    (output / "plugins").mkdir()
    shutil.copy2(args.plugin, output / "plugins/test-plugin.jar")
    phase_file = output / "census-phase.txt"

    def phase(value):
        temporary = phase_file.with_suffix(".tmp")
        temporary.write_text(value + "\n", encoding="utf-8")
        os.replace(temporary, phase_file)

    phase("off")
    java = args.java_home / "bin/java.exe"
    command = [str(java), "-Xms2g", "-Xmx2g", "--enable-preview", "--enable-native-access=ALL-UNNAMED",
        "-Ddisable.watchdog=true", "-Dlattice.native.download=false", "-Dlattice.schedulingBenchmark=true",
        "-Dlattice.brainPoiBenchmark=true", f"-javaagent:{args.agent}",
        f"-D{PREFIX}output={output / 'census'}", f"-D{PREFIX}phaseFile={phase_file}",
        f"-D{PREFIX}maxTicks={args.ticks}", "-jar", str(args.server), "--nogui", "--noconsole"]
    metadata = {"template": str(template), "worldSeedProperty": settings.get("level-seed"), "command": command,
        "serverSha256": sha(args.server), "pluginSha256": sha(args.plugin), "agentSha256": sha(args.agent),
        "helperSha256": sha(args.agent.with_name("leaves-equipment-census-helper.jar")), "phase": args.phase,
        "ticks": args.ticks, "settleTicks": args.settle_ticks, "coverage": args.coverage,
        "workload": "Saved 2000-villager POI fixture; no protocol bots; four vanilla forceload rectangles; "
                    "villager activation range 0 in disposable runtime; optional vanilla summoned coverage actors "
                    "also set monster/misc activation range 0.",
        "limits": "Test instrumentation only; frequencies are local-scene evidence, never production frequencies or CPU/MSPT benefit."}
    save(output / "metadata.json", metadata)
    server = rcon = None
    with (output / "console.log").open("xb") as console, (output / "commands.jsonl").open("x", encoding="utf-8") as transcript:
        try:
            server = subprocess.Popen(command, cwd=output, stdout=console, stderr=subprocess.STDOUT,
                stdin=subprocess.PIPE, creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
            deadline = time.monotonic() + 240
            while not re.search(r"Done \(\d", (output / "console.log").read_text(errors="replace")):
                if server.poll() is not None or time.monotonic() > deadline:
                    raise RuntimeError("Server failed to start; see console.log")
                time.sleep(1)
            rcon = Rcon(args.rcon_port, settings["rcon.password"])

            def cmd(value):
                response = rcon.request(2, value)
                transcript.write(json.dumps({"epoch": time.time(), "command": value, "response": response}) + "\n")
                transcript.flush()
                return response

            def tick():
                result = re.search(r"(?:^|\s)tick=(\d+)", cmd("brainpoibench status"))
                if result is None:
                    raise RuntimeError("Existing test plugin did not expose currentTick")
                return int(result[1])

            def wait_ticks(count):
                start = tick()
                deadline = time.monotonic() + max(120, count / 10)
                while tick() - start < count:
                    if server.poll() is not None or time.monotonic() > deadline:
                        raise RuntimeError("Server tick window failed or timed out")
                    time.sleep(.5)
                return start

            cmd("minecraft:seed")
            for x1, z1, x2, z2 in ((-192, -192, 15, 15), (16, -192, 223, 15),
                                     (-192, 16, 15, 223), (16, 16, 223, 223)):
                cmd(f"minecraft:execute in minecraft:overworld run forceload add {x1} {z1} {x2} {z2}")
            if args.phase != "existing":
                value = {"work": 6000, "meet": 10000, "rest": 14000}[args.phase]
                cmd(f"minecraft:execute in minecraft:overworld run time set {value}")
            if args.coverage:
                for entity, x in (("zombie", 200), ("skeleton", 204), ("armor_stand", 208)):
                    nbt = '{PersistenceRequired:1b,Invulnerable:1b,Tags:["leaves_equipment_census_coverage"],equipment:{head:{id:"minecraft:leather_helmet",count:1},mainhand:{id:"minecraft:stone_sword",count:1}}}'
                    cmd(f"minecraft:execute in minecraft:overworld run summon minecraft:{entity} {x} -60 200 {nbt}")
            wait_ticks(args.settle_ticks)
            phase(args.phase)
            start = wait_ticks(args.ticks + 2)
            phase("off")
            save(output / "capture-window.json", {"requestedAfterTick": start, "observedEndTick": tick(),
                "note": "Agent status/CSV contains the exact captured currentTick boundaries; polling times are approximate."})
            cmd("stop")
            server.wait(timeout=120)
            if server.returncode != 0:
                raise RuntimeError(f"Server exited with {server.returncode}")
            result = summarize(output / "census")
            villagers = sum(row["entities"] for row in result["byTypeAndPhase"] if row["entityType"] == "entity.minecraft.villager")
            if villagers < args.minimum_villagers:
                raise RuntimeError(f"Expected at least {args.minimum_villagers} observed villagers, got {villagers}")
            save(output / "summary.json", result)
            print(output / "summary.json")
        except BaseException as error:
            save(output / "failure.json", {"error": repr(error)})
            raise
        finally:
            if rcon is not None:
                if server.poll() is None:
                    try:
                        rcon.request(2, "stop")
                        server.wait(timeout=60)
                    except (OSError, RuntimeError, subprocess.TimeoutExpired):
                        pass
                rcon.connection.close()
            if server is not None and server.poll() is None:
                server.terminate()
                try:
                    server.wait(timeout=20)
                except subprocess.TimeoutExpired:
                    server.kill()
                    server.wait()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="operation", required=True)
    collect = sub.add_parser("run")
    collect.add_argument("--template", type=Path, default=REPORTS / "brain-poi-acceptance-20261011-formal/run-16-memory")
    collect.add_argument("--output", type=Path, required=True)
    collect.add_argument("--java-home", type=Path, required=True)
    collect.add_argument("--server", type=Path, default=ROOT / "lattice-server/build/libs/lattice-paperclip-1.21.11-R0.1-SNAPSHOT-mojmap.jar")
    collect.add_argument("--plugin", type=Path, default=ROOT / "test-plugin/build/libs/test-plugin-1.0.0-SNAPSHOT.jar")
    collect.add_argument("--agent", type=Path, default=ROOT / "lattice-server/build/equipment-census/leaves-equipment-census-agent.jar")
    collect.add_argument("--phase", choices=("existing", "work", "meet", "rest"), default="work")
    collect.add_argument("--ticks", type=int, default=300)
    collect.add_argument("--settle-ticks", type=int, default=100)
    collect.add_argument("--port", type=int, default=25565)
    collect.add_argument("--rcon-port", type=int, default=25575)
    collect.add_argument("--minimum-villagers", type=int, default=2000)
    collect.add_argument("--coverage", action="store_true")
    summary = sub.add_parser("summarize")
    summary.add_argument("directory", type=Path)
    args = parser.parse_args()
    if args.operation == "summarize":
        print(json.dumps(summarize(args.directory), ensure_ascii=False, indent=2))
        return
    if not 20 <= args.ticks <= 7200 or not 0 <= args.settle_ticks <= 7200:
        parser.error("ticks must be 20..7200 and settle-ticks 0..7200")
    for name in ("server", "plugin", "agent", "java_home"):
        setattr(args, name, getattr(args, name).resolve(strict=True))
    run(args)


if __name__ == "__main__":
    main()
