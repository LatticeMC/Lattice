"""冻结输入后串行比较 Leaf / Lattice / Lattice 无 0182；仅创建测试运行数据。"""
import argparse
import csv
import hashlib
import importlib.util
import json
import math
import os
from pathlib import Path
import random
import re
import secrets
import shutil
import socket
import statistics
import subprocess
import time
import zipfile

import yaml

ROOT = Path(__file__).resolve().parents[2]
REPORTS = ROOT / "build/reports"
ORDERS = ("ABC", "ACB", "BAC", "BCA", "CAB", "CBA")
SPEC = importlib.util.spec_from_file_location("poi_acceptance", ROOT / "test-plugin/brain-bench/run_acceptance.py")
POI = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(POI)


def save(path, value):
    with path.open("x", encoding="utf-8") as stream:
        json.dump(value, stream, ensure_ascii=False, indent=2)


def sha(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def manifest(directory):
    return {p.relative_to(directory).as_posix(): sha(p) for p in sorted(directory.rglob("*")) if p.is_file()}


def checked_new(path):
    path = path.resolve()
    if not path.is_relative_to(REPORTS.resolve()) or path == REPORTS.resolve() or path.exists():
        raise ValueError("输出必须是仓库 build/reports 下尚不存在的子目录")
    return path


def properties(path):
    return dict(line.split("=", 1) for line in path.read_text(encoding="utf-8").splitlines()
                if "=" in line and not line.lstrip().startswith(("#", "!")))


def write_properties(path, values):
    path.write_text("\n".join(f"{k}={v}" for k, v in values.items()) + "\n", encoding="utf-8")


def update_yaml(path, changes):
    data = yaml.safe_load(path.read_text(encoding="utf-8")) or {}
    for keys, value in changes:
        node = data
        for key in keys[:-1]:
            node = node.setdefault(key, {})
        node[keys[-1]] = value
    path.write_text(yaml.safe_dump(data, allow_unicode=True, sort_keys=False), encoding="utf-8")


def freeze(args):
    out = checked_new(args.output)
    fixture = args.fixture.resolve(strict=True)
    reference = args.reference.resolve(strict=True)
    leaf_reference = args.leaf_reference.resolve(strict=True)
    if out.is_relative_to(fixture) or fixture.is_relative_to(out):
        raise ValueError("快照来源和输出不得互相包含")
    out.mkdir(parents=True)
    snapshot = out / "snapshot"
    snapshot.mkdir()
    # 仅复制运行数据；不会复制源码、插件状态、版本缓存、账户库或玩家档案。
    for name in ("world", "world_nether", "world_the_end", "cache", "libraries"):
        if (fixture / name).is_dir():
            shutil.copytree(fixture / name, snapshot / name,
                            ignore=shutil.ignore_patterns("playerdata", "advancements", "stats", "session.lock"))
    (snapshot / "config").mkdir()
    for name in ("server.properties", "bukkit.yml", "spigot.yml", "purpur.yml"):
        shutil.copy2(reference / name, snapshot / name)
    for name in ("paper-global.yml", "paper-world-defaults.yml"):
        shutil.copy2(reference / "config" / name, snapshot / "config" / name)
    for name in ("leaf-global.yml", "gale-global.yml", "gale-world-defaults.yml"):
        shutil.copy2(leaf_reference / "config" / name, snapshot / "config" / name)
    settings = properties(snapshot / "server.properties")
    settings.update({"server-ip": "127.0.0.1", "server-port": str(args.port), "rcon.ip": "127.0.0.1",
        "rcon.port": str(args.rcon_port), "rcon.password": "GENERATED_PER_RUN", "enable-rcon": "true",
        "online-mode": "false", "enforce-secure-profile": "false", "enable-query": "false",
        "pause-when-empty-seconds": "-1", "max-players": "32", "allow-flight": "true",
        "view-distance": "4", "simulation-distance": "4", "difficulty": "hard", "level-name": "world"})
    write_properties(snapshot / "server.properties", settings)
    update_yaml(snapshot / "bukkit.yml", [(("settings", "allow-end"), True), (("ticks-per", "autosave"), 0)])
    update_yaml(snapshot / "spigot.yml", [(("settings", "bungeecord"), False)] + [
        (("world-settings", "default", "entity-activation-range", category), 0)
        for category in ("animals", "monsters", "raiders", "misc", "water", "villagers", "flying-monsters")])
    update_yaml(snapshot / "config/paper-global.yml", [
        (("proxies", "velocity", "enabled"), False), (("proxies", "velocity", "secret"), ""),
        (("chunk-system", "io-threads"), 6), (("chunk-system", "worker-threads"), 6),
        (("spark", "enable-immediately"), False), (("spark", "enabled"), False)])
    # 统一会改变工作频率的选项；保留 Leaf 算法优化与其余原有开关。
    update_yaml(snapshot / "config/leaf-global.yml", [
        (("async", "async-mob-spawning", "enabled"), False),
        (("performance", "dab", "enabled"), False), (("performance", "dab", "max-tick-freq"), 1),
        (("performance", "skip-ai-for-non-aware-mob"), False),
        (("misc", "lag-compensation", "enabled"), False)])
    update_yaml(snapshot / "config/gale-global.yml", [
        (("small-optimizations", "reduced-intervals", "update-entity-line-of-sight"), 1)])
    update_yaml(snapshot / "config/gale-world-defaults.yml", [
        (("small-optimizations", "reduced-intervals", "check-stuck-in-wall"), 1),
        (("small-optimizations", "reduced-intervals", "villager-item-repickup"), -1)])
    # 当前默认优化，明确保留参考配置中的 Java scalar Perlin；去掉其重复 YAML 顶层。
    (snapshot / "lattice.yml").write_text("native:\n  download: false\n  scalar-perlin: false\n", encoding="utf-8")
    (snapshot / "eula.txt").write_text("eula=true\n", encoding="utf-8")
    jars = out / "artifacts"
    jars.mkdir()
    artifacts = {}
    for label, source in (("A", args.leaf), ("B", args.lattice), ("C", args.without_equipment), ("plugin", args.plugin)):
        target = jars / f"{label}.jar"
        shutil.copy2(source.resolve(strict=True), target)
        artifacts[label] = sha(target)
    cp = args.bot_classpath.read_text(encoding="utf-8").strip()
    for item in cp.split(os.pathsep):
        if not Path(item).exists():
            raise FileNotFoundError(f"Bot classpath entry missing: {item}")
    (out / "bot-classpath.txt").write_text(cp, encoding="utf-8")
    save(out / "bot-inputs.json", {item: sha(Path(item)) for item in cp.split(os.pathsep) if Path(item).is_file()})
    save(out / "bot-directories.json", {item: manifest(Path(item)) for item in cp.split(os.pathsep) if Path(item).is_dir()})
    save(out / "snapshot-sha256.json", manifest(snapshot))
    save(out / "artifacts-sha256.json", artifacts)
    save(out / "provenance.json", {"fixture": str(fixture), "reference": str(reference), "leafReference": str(leaf_reference),
        "javaHome": str(args.java_home.resolve(strict=True)), "javaSha256": sha(args.java_home / "bin/java.exe"),
        "jdkRelease": (args.java_home / "release").read_text(encoding="utf-8"),
        "runnerSha256": sha(Path(__file__)), "poiUtilitiesSha256": sha(Path(SPEC.origin)),
        "botClasspath": cp,
        "botClasses": manifest(Path(cp.split(os.pathsep)[0])),
        "scope": "Saved flat POI workload, 2000 active villagers plus 512 equipped no-AI zombies, 16 protocol clients; compute test with autosave disabled. Not a production workload distribution or world-generation/I/O benchmark."})
    print(f"FROZEN {out}", flush=True)


def verify_inputs(campaign):
    if manifest(campaign / "snapshot") != json.loads((campaign / "snapshot-sha256.json").read_text(encoding="utf-8")):
        raise RuntimeError("冻结快照已变化")
    for label, digest in json.loads((campaign / "artifacts-sha256.json").read_text(encoding="utf-8")).items():
        if sha(campaign / "artifacts" / f"{label}.jar") != digest:
            raise RuntimeError(f"冻结产物已变化: {label}")
    for item, digest in json.loads((campaign / "bot-inputs.json").read_text(encoding="utf-8")).items():
        if sha(Path(item)) != digest:
            raise RuntimeError(f"Bot依赖已变化: {item}")
    provenance = json.loads((campaign / "provenance.json").read_text(encoding="utf-8"))
    cp = (campaign / "bot-classpath.txt").read_text(encoding="utf-8").strip()
    if cp != provenance["botClasspath"] or sha(Path(__file__)) != provenance["runnerSha256"] or sha(Path(SPEC.origin)) != provenance["poiUtilitiesSha256"]:
        raise RuntimeError("冻结的runner/复用工具/classpath已变化，需重新freeze")
    for item, expected in json.loads((campaign / "bot-directories.json").read_text(encoding="utf-8")).items():
        if manifest(Path(item)) != expected:
            raise RuntimeError("Bot目录输入已变化: " + item)
    java = Path(provenance["javaHome"]) / "bin/java.exe"
    if sha(java) != provenance["javaSha256"]:
        raise RuntimeError("冻结JDK已变化")
    return java, cp


def runtime_identity(directory, server_jar, variant):
    with zipfile.ZipFile(server_jar) as outer:
        entries = [line.split("\t") for line in outer.read("META-INF/versions.list").decode().splitlines() if line.strip()]
    if len(entries) != 1:
        raise RuntimeError("预期单一MC运行版本jar")
    expected, version, name = entries[0]
    runtime = directory / "versions" / name
    if sha(runtime) != expected:
        raise RuntimeError("实际运行版本jar与冻结外层声明不符")
    with zipfile.ZipFile(runtime) as inner:
        native = {n: hashlib.sha256(inner.read(n)).hexdigest() for n in inner.namelist()
                  if n.startswith("META-INF/native/") and not n.endswith("/")}
    if variant in "BC" and "META-INF/native/windows-x86_64/lattice.dll" not in native:
        raise RuntimeError("运行版本jar缺少本平台native资源")
    save(directory / "runtime-identity.json", dict(version=version, runtimeJar=str(runtime),
        sha256=expected, nativeResources=native))


def verify_population(text, variant):
    values = POI.fields(text)
    expected = dict(live=2000, worldVillagers=2000, adult=2000, ai=2000, inBounds=2000,
        entityTicking=2000, players=16, tickets=676, invalidMemory=0, duplicateHome=0, duplicateJob=0,
        poiRecords=4075, poiCapacity=6400, ticketMismatches=0)
    errors = [f"{k}={values.get(k)}, expected {v}" for k, v in expected.items() if values.get(k) != str(v)]
    for key, limit in (("home", 1900), ("job", 1900), ("workedSincePhase", 1800)):
        if int(values.get(key, -1)) < limit:
            errors.append(f"{key}<{limit}")
    priority = (dict(brainPriorityOne=2000, brainPriorityOther=0, brainPriorityUnsupported=0,
                     brainPriorityMin=1, brainPriorityMax=1) if variant == "A"
                else dict(brainPriorityOne=0, brainPriorityOther=0, brainPriorityUnsupported=2000,
                          brainPriorityMin=0, brainPriorityMax=0))
    errors.extend(f"{k}={values.get(k)}, expected {v}" for k, v in priority.items() if values.get(k) != str(v))
    if errors:
        raise RuntimeError("POI工作量门槛失败: " + "; ".join(errors))
    return values


def verify_equipment(text, count=512, mode=None):
    values = POI.fields(text)
    if values.get("prepared") != "true" or values.get("count") != str(count) or values.get("alive") != str(count):
        raise RuntimeError("装备负载未准备/实体漂移: " + text)
    if sum(int(values[k]) for k in ("countChanges", "componentChanges", "replacements")) != int(values["mutations"]):
        raise RuntimeError("装备变更计数不闭合")
    if values.get("failure") != "none" or (mode is not None and (values.get("mode") != mode or values.get("running") != "true")):
        raise RuntimeError("装备负载状态失败: " + text)
    return values


def bot_target(index):
    return ((-160 + ((index - 1) % 4) * 80, -60, -160 + ((index - 1) // 4) * 240)
            if index <= 8 else (576, -60, 520))


def verify_bots(result):
    if not result.get("success") or not result.get("stopRequested") or result.get("requestedBots") != 16:
        raise RuntimeError("协议客户端驻留验收失败")
    bots = result.get("bots", [])
    if len(bots) != 16 or {b["name"] for b in bots} != {f"CompareBot{i}" for i in range(1, 17)}:
        raise RuntimeError("协议客户端身份不符")
    for bot in bots:
        expected = bot_target(int(bot["name"][10:]))
        position = bot.get("latestCoordinates")
        if (not bot.get("connectedAtCompletion") or position is None or len(position) != 3
                or any(not math.isfinite(a) or abs(a - b) > 1e-6 for a, b in zip(position, expected))):
            raise RuntimeError("协议客户端未驻留目标观察点: " + bot["name"])


def verify_progress(before, after, before_equipment, after_equipment, mode):
    if int(before_equipment["workTicks"]) <= 0 or int(before_equipment["workLastServerTick"]) < 0:
        raise RuntimeError("装备任务尚无有效首tick基线")
    dt = int(after["gameTime"]) - int(before["gameTime"])
    if dt <= 0 or int(after["ageSum"]) - int(before["ageSum"]) != dt * 2000:
        raise RuntimeError("村民实际tick年龄累计不闭合")
    for key in ("ageMin", "ageMax"):
        if int(after[key]) - int(before[key]) != dt:
            raise RuntimeError("村民实际tick年龄边界不闭合: " + key)
    equipment_dt = int(after_equipment["worldGameTime"]) - int(before_equipment["worldGameTime"])
    for key, factor in (("entityTickAgeDeltaMin", 1), ("entityTickAgeDeltaMax", 1), ("entityTickAgeDeltaSum", 512)):
        if equipment_dt <= 0 or int(after_equipment[key]) - int(before_equipment[key]) != equipment_dt * factor:
            raise RuntimeError("装备实体tick年龄不闭合: " + key)
    mutation_delta = int(after_equipment["mutations"]) - int(before_equipment["mutations"])
    work_delta = int(after_equipment["workTicks"]) - int(before_equipment["workTicks"])
    work_tick_delta = int(after_equipment["workLastServerTick"]) - int(before_equipment["workLastServerTick"])
    if work_delta <= 0 or work_delta != work_tick_delta or mutation_delta != (0 if mode == "stable" else work_delta * 32):
        raise RuntimeError("固定变更频率不闭合")


def measure(directory, command, mode, protocol, bots, variant):
    start = command("equipmentworkload start " + mode)
    if "failed" in start.lower():
        raise RuntimeError(start)
    before_equipment = verify_equipment(command("equipmentworkload status"), mode=mode)
    deadline = time.monotonic() + 10
    while int(before_equipment["workTicks"]) <= 0 or int(before_equipment["workLastServerTick"]) < 0:
        if time.monotonic() > deadline:
            raise RuntimeError("装备任务未进入首tick")
        time.sleep(.1)
        before_equipment = verify_equipment(command("equipmentworkload status"), mode=mode)
    before = verify_population(command("brainpoibench census"), variant)
    old = set(directory.rglob("scheduling-ticks-*.csv"))
    response = command(f'schedulingbench start {protocol["measurementTicks"]} {protocol["settleTicks"]}')
    if not response.startswith("started "):
        raise RuntimeError("计时命令失败: " + response)
    deadline = time.monotonic() + 300
    while True:
        time.sleep(2)
        if bots.poll() is not None:
            raise RuntimeError("协议客户端提前退出")
        response = command("schedulingbench status")
        if response.startswith("complete "):
            break
        if not response.startswith("running ") or time.monotonic() > deadline:
            raise RuntimeError("测量窗口失败: " + response)
    files = set(directory.rglob("scheduling-ticks-*.csv")) - old
    if len(files) != 1:
        raise RuntimeError("应有且仅有一个新CSV")
    result = POI.verify_csv(files.pop(), response, protocol["measurementTicks"], protocol["settleTicks"])
    result.pop("measurement_values")
    values = POI.fields(response)
    for key in ("mainThreadCpuNs", "mainThreadAllocatedBytes", "gcCollections", "gcMillis", "elapsedNs"):
        if values.get(key) in (None, "NA") or int(values[key]) < 0:
            raise RuntimeError(f"计数不可用: {key}={values.get(key)}")
        result[key] = int(values[key])
    with Path(result["csv"]).open() as stream:
        rows = [r for r in csv.DictReader(stream) if r["phase"] == "measurement"]
    result["eventBoundaryMs"] = POI.statistics_for([(int(r["endNanos"]) - int(r["startNanos"])) / 1e6 for r in rows])
    after = verify_population(command("brainpoibench census"), variant)
    after_equipment = verify_equipment(command("equipmentworkload status"), mode=mode)
    verify_progress(before, after, before_equipment, after_equipment, mode)
    result.update(status=response, beforePoi=before, afterPoi=after,
                  beforeEquipment=before_equipment, afterEquipment=after_equipment)
    stopped = POI.fields(command("equipmentworkload stop"))
    if stopped.get("running") != "false":
        raise RuntimeError("装备负载未停止")
    save(directory / f"{mode}.json", result)
    print(f'{directory.name}/{mode} mean={result["mean"]:.3f} p99={result["p99"]:.3f} '
          f'mainCPU={result["mainThreadCpuNs"]/protocol["measurementTicks"]/1e6:.3f}ms/tick', flush=True)
    return result


def record_allocation(java, server, directory, mode, start):
    if start:
        args = ["JFR.start", "name=allocation", "settings=profile", "disk=true",
                "jdk.ObjectAllocationInNewTLAB#enabled=true",
                "jdk.ObjectAllocationOutsideTLAB#enabled=true", "jdk.ExecutionSample#enabled=true"]
    else:
        args = ["JFR.stop", "name=allocation", f"filename={mode}.jfr"]
    with (directory / f"{mode}-jfr-{'start' if start else 'stop'}.log").open("xb") as log:
        subprocess.run([str(java.with_name("jcmd.exe")), str(server.pid), *args], cwd=directory,
                       stdout=log, stderr=subprocess.STDOUT, check=True, timeout=30)
    if not start and not (directory / f"{mode}.jfr").is_file():
        raise RuntimeError(f"JFR recording missing for {mode}")


def run_one(campaign, batch, block, variant, protocol, java, cp):
    verify_inputs(campaign)
    directory = batch / f"block-{block:02}-{variant}"
    if directory.exists():
        raise FileExistsError(directory)
    settings = properties(campaign / "snapshot/server.properties")
    for port in (int(settings["server-port"]), int(settings["rcon.port"])):
        with socket.socket() as probe:
            if probe.connect_ex(("127.0.0.1", port)) == 0:
                raise RuntimeError(f"测试端口已占用: {port}")
    shutil.copytree(campaign / "snapshot", directory)
    (directory / "plugins").mkdir()
    shutil.copy2(campaign / "artifacts/plugin.jar", directory / "plugins/test-plugin.jar")
    settings["rcon.password"] = secrets.token_hex(24)
    write_properties(directory / "server.properties", settings)
    flags = [str(java), "-Xms4g", "-Xmx4g", "-XX:+UseG1GC", "--enable-preview", "--enable-native-access=ALL-UNNAMED",
        "-Ddisable.watchdog=true", "-Dlattice.native.download=false", "-Dlattice.schedulingBenchmark=true",
        "-Dlattice.brainPoiBenchmark=true", "-Dlattice.equipmentWorkload=true", "-Dterminal.ansi=false",
        "-jar", str(campaign / "artifacts" / f"{variant}.jar"), "--nogui", "--noconsole"]
    result = dict(block=block, variant=variant, command=flags, protocol=protocol, phases={})
    save(directory / "command.json", result)
    server = bots = rcon = None
    failed = False
    with (directory / "console.log").open("xb") as console, (directory / "bots.log").open("xb") as botlog, \
            (directory / "commands.jsonl").open("x", encoding="utf-8") as transcript:
        try:
            server = subprocess.Popen(flags, cwd=directory, stdout=console, stderr=subprocess.STDOUT,
                stdin=subprocess.PIPE, creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
            print(f"START {directory.name} pid={server.pid}", flush=True)
            deadline = time.monotonic() + 240
            while not re.search(r"Done \(\d", (directory / "console.log").read_text(encoding="utf-8", errors="replace")):
                if server.poll() is not None or time.monotonic() > deadline:
                    raise RuntimeError("服务器启动失败，见console.log")
                time.sleep(1)
            rcon = POI.Rcon(int(settings["rcon.port"]), settings["rcon.password"])

            def command(text):
                response = rcon.cmd(text)
                if len(response) >= 4000:
                    raise RuntimeError("RCON响应接近分包上限，拒绝截断结果")
                transcript.write(json.dumps(dict(epoch=time.time(), command=text, response=response), ensure_ascii=False) + "\n")
                transcript.flush()
                return response

            result["version"] = command("version")
            result["plugins"] = command("plugins")
            if variant in "BC" and "Lattice native library loaded" not in (directory / "console.log").read_text(encoding="utf-8", errors="replace"):
                raise RuntimeError("Lattice native未成功加载，不接受静默fallback对照")
            runtime_identity(directory, campaign / "artifacts" / f"{variant}.jar", variant)
            command("minecraft:save-off")
            for key, value in (("advance_time", "false"), ("advance_weather", "false"),
                               ("spawn_mobs", "false"), ("random_tick_speed", "0"), ("max_entity_cramming", "0")):
                response = command(f"minecraft:gamerule {key} {value}")
                if not re.search(rf"{key}.*(?:{value})", response):
                    raise RuntimeError("游戏规则设置失败: " + response)
            command("minecraft:time set 6000")
            response = command("brainpoibench attach")
            if "state=ready" not in response:
                raise RuntimeError("保存世界导入失败: " + response)
            command("equipmentworkload prepare 512")
            deadline = time.monotonic() + 180
            while "prepared=true" not in (response := command("equipmentworkload status")):
                if "failed" in response.lower() or time.monotonic() > deadline:
                    raise RuntimeError("装备准备失败: " + response)
                time.sleep(1)
            argsfile = directory / "bots.args"
            argsfile.write_text('-Xms256m\n-Xmx1g\n-XX:+UseG1GC\n-cp\n"' + cp.replace("\\", "/") + '"\n'
                'org.purpurmc.testplugin.activationbench.ActivationBenchBotRunner\n'
                f'--host\n127.0.0.1\n--port\n{settings["server-port"]}\n--bots\n16\n--prefix\nCompareBot\n'
                '--max-bot-failures\n0\n--hold-seconds\n600\n--move-pattern\nnone\n--stop-file\nbots-stop.request\n--output\nbots-result.json\n', encoding="utf-8")
            bots = subprocess.Popen([str(java), "@" + str(argsfile)], cwd=directory, stdout=botlog,
                stderr=subprocess.STDOUT, creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
            deadline = time.monotonic() + 120
            while (POI.fields(command("brainpoibench status")).get("players") != "16"
                   or "ACTIVATION_BENCH_READY" not in (directory / "bots.log").read_text(encoding="utf-8", errors="replace")):
                if bots.poll() is not None or time.monotonic() > deadline:
                    raise RuntimeError("16个协议客户端未就绪")
                time.sleep(1)
            # 8个客户端分布村民区，8个观察装备区；两区均有实际实体跟踪及网络发送。
            for i in range(1, 17):
                x, y, z = bot_target(i)
                response = command(f"minecraft:gamemode creative CompareBot{i}")
                if "Creative" not in response and "creative" not in response:
                    raise RuntimeError("客户端游戏模式设置失败: " + response)
                response = command(f"minecraft:tp CompareBot{i} {x:.1f} {y:.1f} {z:.1f}")
                if f"Teleported CompareBot{i}" not in response:
                    raise RuntimeError("客户端传送失败: " + response)
            command("brainpoibench phase work")
            start = int(POI.fields(command("brainpoibench status"))["tick"])
            deadline = time.monotonic() + 240
            while int(POI.fields(command("brainpoibench status"))["tick"]) - start < protocol["warmupTicks"]:
                if bots.poll() is not None or time.monotonic() > deadline:
                    raise RuntimeError("预热失败")
                time.sleep(2)
            for mode in ("stable", "churn"):
                if protocol.get("allocationProfile"):
                    record_allocation(java, server, directory, mode, start=True)
                result["phases"][mode] = measure(directory, command, mode, protocol, bots, variant)
                if protocol.get("allocationProfile"):
                    record_allocation(java, server, directory, mode, start=False)
            (directory / "bots-stop.request").touch(exist_ok=False)
            bots.wait(timeout=30)
            bot_result = json.loads((directory / "bots-result.json").read_text(encoding="utf-8"))
            if bots.returncode != 0:
                raise RuntimeError("协议客户端驻留验收失败")
            verify_bots(bot_result)
            result["botResult"] = bot_result
        except BaseException as error:
            failed = True
            save(directory / "failure.json", dict(error=repr(error), partial=result))
            raise
        finally:
            cleanup_errors = []
            try:
                if bots is not None and bots.poll() is None:
                    bots.terminate()
                    try:
                        bots.wait(timeout=20)
                    except subprocess.TimeoutExpired:
                        bots.kill()
                        bots.wait(timeout=20)
            except Exception as error:
                cleanup_errors.append("bots: " + repr(error))
            try:
                if server is not None and server.poll() is None:
                    try:
                        if rcon is not None:
                            rcon.cmd("stop")
                        else:
                            server.stdin.write(b"stop\n")
                            server.stdin.flush()
                        server.wait(timeout=60)
                    except (OSError, RuntimeError, subprocess.TimeoutExpired) as error:
                        cleanup_errors.append("graceful server stop: " + repr(error))
                        server.terminate()
                        try:
                            server.wait(timeout=20)
                        except subprocess.TimeoutExpired:
                            server.kill()
                            server.wait(timeout=20)
                if server is not None and server.returncode != 0:
                    cleanup_errors.append("server exit: " + str(server.returncode))
            except Exception as error:
                cleanup_errors.append("server: " + repr(error))
            finally:
                if rcon is not None:
                    rcon.close()
            save(directory / "teardown.json", dict(errors=cleanup_errors,
                serverExit=None if server is None else server.returncode, botsExit=None if bots is None else bots.returncode))
            if cleanup_errors and not failed:
                save(directory / "failure.json", dict(error="; ".join(cleanup_errors), partial=result))
                raise RuntimeError("测试进程收尾失败: " + "; ".join(cleanup_errors))
    result["completed"] = True
    save(directory / "result.json", result)
    return result


def summarize(batch):
    runs = [json.loads(p.read_text(encoding="utf-8")) for p in sorted(batch.glob("block-*/result.json"))]
    blocks = sorted({r["block"] for r in runs})
    protocol = json.loads((batch / "protocol.json").read_text(encoding="utf-8"))
    summary = {"runs": len(runs), "blocks": blocks, "comparisons": {},
        "completeBalancedSchedule": protocol["orders"] == list(ORDERS) and len(runs) == 18,
        "limits": "Unit is JVM, paired by block; CI is percentile bootstrap over block log ratios. Controlled saved-flat compute workload only."}
    for mode in ("stable", "churn"):
        for numerator, denominator in (("B", "A"), ("B", "C")):
            key = f"{mode}:{numerator}/{denominator}"
            summary["comparisons"][key] = {}
            for metric in ("mainThreadCpuNs", "cpuNs", "mean", "p95", "p99", "mainThreadAllocatedBytes", "gcCollections", "gcMillis"):
                ratios = []
                differences = []
                for block in blocks:
                    pair = {r["variant"]: r["phases"][mode][metric] for r in runs if r["block"] == block}
                    if numerator in pair and denominator in pair:
                        differences.append(pair[numerator] - pair[denominator])
                    if numerator in pair and denominator in pair and pair[denominator] > 0 and pair[numerator] > 0:
                        ratios.append(pair[numerator] / pair[denominator])
                if metric.startswith("gc"):
                    summary["comparisons"][key][metric] = dict(pairedDifferences=differences,
                        meanDifference=statistics.mean(differences) if differences else None, pairs=len(differences))
                    continue
                if not ratios:
                    continue
                logs = list(map(math.log, ratios))
                rng = random.Random(20261129)
                samples = sorted(math.exp(statistics.mean(rng.choices(logs, k=len(logs)))) for _ in range(10000))
                summary["comparisons"][key][metric] = dict(ratios=ratios, geometricMean=math.exp(statistics.mean(logs)),
                    ci95=[samples[249], samples[9749]], pairs=len(ratios))
    save(batch / "summary.json", summary)
    print(json.dumps(summary["comparisons"], ensure_ascii=False), flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="action", required=True)
    freeze_parser = commands.add_parser("freeze")
    for key in ("output", "fixture", "reference", "leaf-reference", "leaf", "lattice", "without-equipment", "plugin", "bot-classpath", "java-home"):
        freeze_parser.add_argument("--" + key, type=Path, required=True)
    freeze_parser.add_argument("--port", type=int, default=25565)
    freeze_parser.add_argument("--rcon-port", type=int, default=25575)
    run_parser = commands.add_parser("run")
    run_parser.add_argument("--campaign", type=Path, required=True)
    run_parser.add_argument("--batch", required=True)
    run_parser.add_argument("--orders", nargs="+", default=list(ORDERS))
    run_parser.add_argument("--warmup-ticks", type=int, default=600)
    run_parser.add_argument("--settle-ticks", type=int, default=200)
    run_parser.add_argument("--measurement-ticks", type=int, default=400)
    run_parser.add_argument("--allocation-profile", action="store_true")
    args = parser.parse_args()
    if args.action == "freeze":
        freeze(args)
    else:
        campaign = args.campaign.resolve(strict=True)
        batch = checked_new(campaign / args.batch)
        if batch.parent != campaign or any(not order or set(order) - set("ABC") for order in args.orders):
            raise ValueError("batch必须是单个目录名，order仅含ABC")
        if args.allocation_profile and args.orders != ["AB"]:
            parser.error("--allocation-profile requires --orders AB")
        if args.warmup_ticks < 0 or args.settle_ticks < 0 or not 20 <= args.measurement_ticks <= 72000:
            raise ValueError("无效tick协议")
        java, cp = verify_inputs(campaign)
        batch.mkdir()
        protocol = dict(orders=args.orders, warmupTicks=args.warmup_ticks, settleTicks=args.settle_ticks,
            measurementTicks=args.measurement_ticks, runnerSha256=sha(Path(__file__)),
            primary="mainThreadCpuNs per tick", regressionThreshold=1.02,
            secondary="process CPU, MSPT tails, main-thread allocation, GC; report both modes independently")
        if args.allocation_profile:
            protocol["allocationProfile"] = True
        save(batch / "protocol.json", protocol)
        for block, order in enumerate(args.orders, 1):
            for variant in order:
                run_one(campaign, batch, block, variant, protocol, java, cp)
        if not args.allocation_profile:
            summarize(batch)


if __name__ == "__main__":
    main()
