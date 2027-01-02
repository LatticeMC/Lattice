"""Run representative 1.21.11 workloads in new loopback-only server directories."""

import argparse
import json
import math
from pathlib import Path
import re
import secrets
import shutil
import socket
import subprocess
import time

import run_comparison as common
import fluid_workload


def require(condition, reason):
    if not condition:
        raise RuntimeError(reason)


def wait_for(probe, processes, timeout, label):
    deadline = time.monotonic() + timeout
    while all(p.poll() is None for p in processes) and time.monotonic() < deadline:
        if result := probe():
            return result
        time.sleep(1)
    raise RuntimeError(f"{label}: timeout or process exit")


def saved_chunks(world):
    """Count populated region location table entries, keyed by region and slot."""
    result = set()
    for path in (world / "region").glob("r.*.*.mca"):
        with path.open("rb") as stream:
            entries = stream.read(4096)
        require(len(entries) == 4096, f"Incomplete region header: {path}")
        result.update((path.name, i) for i in range(1024) if entries[4*i:4*i+3] != b"\x00\x00\x00")
    return result


def arrival_report(bots, destinations):
    chunks = []
    entities = []
    for bot in bots:
        by_chunk = {(a["chunkX"], a["chunkZ"]): a for a in bot["arrivals"]}
        for x, z in destinations[bot["name"]]:
            arrival = by_chunk.get((x, z))
            require(arrival is not None, f"{bot['name']} did not receive teleport to chunk {x}, {z}")
            if arrival["chunkNanos"] >= 0:
                chunks.append(arrival["chunkNanos"] / 1e6)
            if arrival["entityNanos"] >= 0:
                entities.append(arrival["entityNanos"] / 1e6)

    def distribution(samples):
        samples.sort()
        return dict(count=len(samples), p50=samples[math.ceil(len(samples) * .5) - 1],
                    p99=samples[math.ceil(len(samples) * .99) - 1], maximum=samples[-1]) if samples else dict(count=0)

    return dict(expected=sum(map(len, destinations.values())), targetChunkMs=distribution(chunks),
                nearbyEntityMs=distribution(entities))


def working_population(census):
    return (census.get("entityTicking") == "2000" and census.get("ai") == "2000"
            and int(census.get("activityWork", "0")) >= 1800)


def capture_livestock(command, expected_count=768):
    census = common.POI.fields(command("entitystress census"))
    diagnostics = {}
    if census.get("valid") != "true" or census.get("live") != str(expected_count):
        # Keep positions before plugin shutdown removes its workload entities.
        # The central selector excludes the separate breeding pen at x=583.
        # Include a one-block inner border since selectors intersect entity boxes.
        for kind in ("cow", "sheep", "pig", "chicken"):
            diagnostics[kind] = command(
                f"minecraft:execute as @e[type=minecraft:{kind},x=-384,y=-64,z=-384,dx=767,dy=383,dz=767] "
                "unless entity @s[x=-127,y=-64,z=-127,dx=253,dy=383,dz=253] run data get entity @s Pos")
    return census, diagnostics


def density_snapshot(command):
    reply = command("lattice density status")
    fields = reply.split()
    require("enabled=true" in fields and "stats=true" in fields, "Native density or statistics disabled: " + reply)
    counts = {}
    for key in ("slice", "sliceBatch", "cell", "columnBatch"):
        matches = re.findall(rf"(?:^|\s){key}=(\d+)/(\d+)(?=\s|$)", reply)
        require(len(matches) == 1, "Missing or ambiguous native density counters: " + reply)
        counts[key] = int(matches[0][0])
    return dict(reply=reply, counts=counts)


def verify_density_progress(before, after):
    changes = {k: value - before["counts"][k] for k, value in after["counts"].items()}
    require(all(value >= 0 for value in changes.values()) and changes["slice"] > 0,
            f"Native density slice evaluation did not advance consistently: {changes}")
    return changes


def run(args, profile):
    entity_profile = profile in ("mixed", "generic")
    generic = profile == "generic"
    fluid_load = getattr(args, "fluid_load", False)
    native_density = getattr(args, "native_density", False)
    require(not native_density or (profile == "worldgen" and args.native),
            "Native density benchmarking requires worldgen and an explicit native library")
    require(not fluid_load or generic, "The optional fluid workload requires the generic profile")
    livestock_count = 3072 if generic else 768
    equipment_count = 4096 if generic else 512
    directory = common.checked_new(args.output / profile)
    directory.mkdir()
    snapshot = args.snapshot.resolve(strict=True)
    for name in ("cache", "libraries", "config", "world", "world_nether", "world_the_end"):
        if (snapshot / name).is_dir() and (entity_profile or not name.startswith("world")):
            shutil.copytree(snapshot / name, directory / name)
    for name in ("eula.txt", "bukkit.yml", "purpur.yml", "spigot.yml", "lattice.yml"):
        shutil.copy2(snapshot / name, directory / name)
    if fluid_load:
        fluid_workload.install_predicate(directory)
    (directory / "plugins").mkdir()
    for name, source in (("server.jar", args.jar), ("plugins/test-plugin.jar", args.plugin)):
        shutil.copy2(source, directory / name)
    bot_cp = args.bot_classpath.read_text(encoding="utf-8-sig").strip()
    bot_inputs = {}
    for item in bot_cp.split(";"):
        path = Path(item).resolve(strict=True)
        bot_inputs[str(path)] = common.manifest(path) if path.is_dir() else common.sha(path)
    settings = common.properties(snapshot / "server.properties")
    settings.update({"server-ip": "127.0.0.1", "server-port": str(args.port), "rcon.port": str(args.port + 1),
                     "enable-rcon": "true", "rcon.ip": "127.0.0.1", "rcon.password": secrets.token_hex(24),
                     "enable-query": "false", "enable-jmx-monitoring": "false", "online-mode": "false",
                     "level-name": "world", "level-seed": "8097351", "allow-flight": "true", "generate-structures": "true",
                     "level-type": "minecraft:normal", "gamemode": "creative", "difficulty": "normal", "max-players": "24"})
    for key in ("server-port", "rcon.port"):
        with socket.socket() as probe:
            probe.bind(("127.0.0.1", int(settings[key])))
    common.write_properties(directory / "server.properties", settings)
    java = args.java.resolve(strict=True)
    flags = [str(java), "-Xms2g", "-Xmx3g", "-XX:+UseG1GC", "--enable-native-access=ALL-UNNAMED",
             "-Dlattice.native.download=false", "-Dlattice.schedulingBenchmark=true", "-Dlattice.equipmentWorkload=true",
             "-Dlattice.brainPoiBenchmark=true", "-Dlattice.entityStressSeed=8097351", "-Dterminal.ansi=false"]
    if native_density:
        flags.extend(("-Dlattice.nativeDensityFunction=true", "-Dlattice.nativeDensityFunctionStats=true"))
    if args.native:
        dll = directory / "lattice.dll"
        shutil.copy2(args.native, dll)
        flags.append(f"-Dlattice.native.path={dll}")
    flags += ["-jar", "server.jar", "--nogui", "--noconsole"]
    flags_os = getattr(subprocess, "CREATE_NO_WINDOW", 0)
    result = dict(profile=profile, inputs=common.manifest(directory), java=str(java), javaSha256=common.sha(java),
                  botInputs=bot_inputs, launch=flags, ticks=args.ticks, settle=args.settle, windows={})
    server = bots = rcon = None
    console_path = directory / "console.log"
    with console_path.open("xb") as console, (directory / "bots.log").open("xb") as bot_log, (directory / "commands.jsonl").open("x", encoding="utf-8") as transcript:
        try:
            server = subprocess.Popen(flags, cwd=directory, stdout=console, stderr=subprocess.STDOUT,
                                      stdin=subprocess.PIPE, creationflags=flags_os)
            log = lambda: console_path.read_text(encoding="utf-8", errors="replace")
            wait_for(lambda: re.search(r"Done \(\d", log()), [server], 240, "server startup")
            rcon = common.POI.Rcon(args.port + 1, settings["rcon.password"])
            def command(value):
                reply = rcon.cmd(value)
                transcript.write(json.dumps({"time": time.time(), "command": value, "reply": reply}) + "\n")
                transcript.flush()
                require(len(reply) < 4000, "RCON reply may be incomplete")
                return reply

            result["version"] = next(line for line in log().splitlines() if "This server is running" in line)
            if args.native:
                require("Lattice native library loaded" in log(), "Lattice native initialization failed")
            if native_density:
                require("NativeDensityFunction enabled=true" in log(), "Native density evaluation did not enable")
            if entity_profile:
                attached = command("brainpoibench attach")
                require("state=ready" in attached, "POI fixture attach failed")
                if generic:
                    result["poiAttached"] = common.POI.fields(attached)
                    require(all(result["poiAttached"].get(key) == value for key, value in
                                (("spawned", "2000"), ("live", "2000"), ("tickets", "676"))),
                            "Generic fixture did not load the complete saved villager footprint")
                    result["villagerKill"] = command("minecraft:kill @e[type=minecraft:villager]")
                    require("Killed" in result["villagerKill"], "Failed to remove generic fixture villagers")
                    result["villagerChecks"] = {}
                command(f"equipmentworkload prepare {equipment_count}")
                wait_for(lambda: "prepared=true" in command("equipmentworkload status"), [server], 120, "equipment prepare")
                # EntityStress centers its 16x16 chunk square on the world spawn chunk.
                spawn = command("minecraft:setworldspawn 0 -60 0")
                require("Set the world spawn point" in spawn, spawn)
                # Put the walls outside that square so all target chunks still have
                # unobstructed spawn positions and roaming animals remain ticked.
                for bounds in ("-129 -60 -129 -129 -56 128", "128 -60 -129 128 -56 128",
                               "-128 -60 -129 127 -56 -129", "-128 -60 128 127 -56 128"):
                    reply = command(f"minecraft:fill {bounds} minecraft:barrier")
                    require("Successfully filled" in reply, reply)
                command(f"entitystress start 0 0 16 600 0 spread 0 false false {livestock_count}")
                wait_for(lambda: "phase=running" in command("entitystress status"), [server], 120, "livestock prepare")
                if fluid_load:
                    result["fluidPreparation"] = fluid_workload.prepare(command)
                    result["fluidChecks"] = {}
                # EntityStress pins midnight during setup. Restore work time afterwards.
                phase = command("brainpoibench phase work")
                require(phase.startswith("phase=work "), phase)
                # Add a ticking hopper, comparator and lamp next to the equipment observers.
                for placement in (
                    "fill 571 -60 515 576 -60 517 minecraft:stone",
                    "setblock 572 -59 516 minecraft:chest{Items:[{Slot:0b,id:\"minecraft:iron_ingot\",count:64}]}",
                    "setblock 572 -60 516 minecraft:hopper[facing=east]",
                    "setblock 573 -60 516 minecraft:chest",
                    "setblock 574 -61 516 minecraft:stone",
                    "setblock 574 -60 516 minecraft:comparator[facing=west]",
                    "setblock 575 -60 516 minecraft:redstone_lamp",
                    "fill 580 -60 520 580 -58 527 minecraft:barrier",
                    "fill 587 -60 520 587 -58 527 minecraft:barrier",
                    "fill 581 -60 520 586 -58 520 minecraft:barrier",
                    "fill 581 -60 527 586 -58 527 minecraft:barrier",
                    'setblock 578 -59 516 minecraft:spawner{Delay:20s,MinSpawnDelay:30s,MaxSpawnDelay:60s,SpawnCount:2s,MaxNearbyEntities:80s,SpawnRange:2s,RequiredPlayerRange:16s,SpawnData:{entity:{id:"minecraft:zombie",Tags:["MixedPilotSpawner"]},custom_spawn_rules:{block_light_limit:[0,15],sky_light_limit:[0,15]}}}',
                ):
                    reply = command("minecraft:" + placement)
                    require("Changed" in reply or "Successfully filled" in reply or "No blocks were filled" in reply, reply)
            bot_count = 16 if entity_profile else 8
            prefix = "CompareBot" if entity_profile else "ExploreBot"
            args_file = directory / "bots.args"
            bot_flags = ["-Xms128m", "-Xmx512m", "-cp", '"' + bot_cp.replace("\\", "/") + '"',
                         "org.purpurmc.testplugin.activationbench.ActivationBenchBotRunner", "--host", "127.0.0.1",
                         "--port", str(args.port), "--bots", str(bot_count), "--prefix", prefix, "--hold-seconds", "600",
                         "--max-bot-failures", "0", "--stop-file", "bots-stop.request", "--output", "bots-result.json",
                         "--move-pattern", "none"]
            bot_flags.insert(2, "-Dlattice.activationBench.measureArrivals=true")
            args_file.write_text("\n".join(bot_flags) + "\n", encoding="utf-8")
            bots = subprocess.Popen([str(java), "@bots.args"], cwd=directory, stdout=bot_log, stderr=subprocess.STDOUT, creationflags=flags_os)
            wait_for(lambda: "ACTIVATION_BENCH_READY" in (directory / "bots.log").read_text(encoding="utf-8", errors="replace"),
                     [server, bots], 120, "protocol clients ready")
            destinations = {}
            def teleport(index, x, y, z):
                name = f"{prefix}{index}"
                reply = command(f"minecraft:tp {name} {x} {y} {z}")
                require(f"Teleported {name}" in reply, reply)
                destinations.setdefault(name, []).append((x >> 4, z >> 4))

            def measure(label, during=None):
                files = set(directory.rglob("scheduling-ticks-*.csv"))
                require(command(f"schedulingbench start {args.ticks} {args.settle}").startswith("started "), "measurement refused")
                if during:
                    during()
                status = wait_for(lambda: (reply if (reply := command("schedulingbench status")).startswith("complete ") else None),
                                  [server, bots], 240, "measurement window")
                added = set(directory.rglob("scheduling-ticks-*.csv")) - files
                require(len(added) == 1, "Expected one new measurement CSV")
                window = common.POI.verify_csv(added.pop(), status, args.ticks, args.settle)
                window.pop("measurement_values")
                counters = common.POI.fields(status)
                window.update({key: int(counters[key]) for key in ("processCpuNs", "mainThreadCpuNs", "mainThreadAllocatedBytes", "gcCollections", "gcMillis", "elapsedNs")})
                result["windows"][label] = window
                print(profile, label, f"mean={window['mean']:.3f} p99={window['p99']:.3f}", flush=True)

            if entity_profile:
                for i in range(1, 17):
                    teleport(i, *common.bot_target(i))
                def work_census():
                    census = common.POI.fields(command("brainpoibench census"))
                    return census if working_population(census) else None

                def verify_no_villagers(label):
                    reply = command("minecraft:execute unless entity @e[type=minecraft:villager]")
                    result["villagerChecks"][label] = reply
                    require("passed" in reply.lower(), "Generic fixture contains villagers: " + reply)

                if not generic:
                    result["poiBefore"] = wait_for(work_census, [server, bots], 60, "villagers entering work activity")
                result["livestockBefore"], result["livestockDiagnosticsBefore"] = capture_livestock(command, livestock_count)
                require(result["livestockBefore"].get("valid") == "true" and result["livestockBefore"].get("live") == str(livestock_count),
                        "Initial livestock census failed")
                for x in (583, 584):
                    reply = command(f'minecraft:summon minecraft:cow {x} -60 524 {{Age:0,InLove:600,Tags:["MixedPilotParent"]}}')
                    require("Summoned" in reply, reply)
                for mode in ("stable", "churn"):
                    if generic:
                        verify_no_villagers(mode + "Before")
                    if fluid_load:
                        result["fluidChecks"][mode + "Before"] = fluid_workload.capture(command)
                    reply = command("equipmentworkload start " + mode)
                    require("started" in reply, reply)
                    before = common.verify_equipment(command("equipmentworkload status"), count=equipment_count, mode=mode)
                    measure(mode)
                    if fluid_load:
                        result["fluidChecks"][mode + "After"] = fluid_workload.capture(command)
                    after = common.verify_equipment(command("equipmentworkload status"), count=equipment_count, mode=mode)
                    ticks = int(after["workTicks"]) - int(before["workTicks"])
                    mutations = int(after["mutations"]) - int(before["mutations"])
                    require(ticks >= args.ticks and mutations == (ticks * (equipment_count // 16) if mode == "churn" else 0), "Equipment workload incomplete")
                    result["windows"][mode].update(equipmentTicks=ticks, equipmentMutations=mutations)
                    if generic:
                        result["windows"][mode].update(equipmentBefore=before, equipmentAfter=after)
                        world_ticks = int(after["worldGameTime"]) - int(before["worldGameTime"])
                        require(world_ticks >= args.ticks and all(
                            int(after[key]) - int(before[key]) == world_ticks * scale
                            for key, scale in (("entityTickAgeDeltaMin", 1), ("entityTickAgeDeltaMax", 1),
                                               ("entityTickAgeDeltaSum", equipment_count))),
                            "Generic equipment entities did not tick for the complete window")
                    require("running=false" in command("equipmentworkload stop"), "Failed to stop equipment workload")
                    if generic:
                        verify_no_villagers(mode + "After")
                if not generic:
                    result["poiAfter"] = common.POI.fields(command("brainpoibench census"))
                    require(working_population(result["poiAfter"]), "POI fixture left work activity")
                result["livestock"], result["livestockDiagnostics"] = capture_livestock(command, livestock_count)
                require(result["livestock"].get("valid") == "true" and result["livestock"].get("live") == str(livestock_count), "Livestock census failed")
                result["hopper"] = command("minecraft:data get block 573 -60 516 Items")
                require("iron_ingot" in result["hopper"], "Hopper did not move items into target chest")
                result["comparator"] = command("minecraft:execute if block 574 -60 516 minecraft:comparator[powered=true]")
                require("passed" in result["comparator"].lower(), "Comparator did not receive target inventory signal")
                result["spawner"] = command("minecraft:execute if entity @e[type=minecraft:zombie,tag=MixedPilotSpawner]")
                require("passed" in result["spawner"].lower(), "Spawner did not produce zombies")
                result["breedingParents"] = command('minecraft:execute if entity @e[type=minecraft:cow,tag=MixedPilotParent]')
                result["breeding"] = command('minecraft:execute if entity @e[type=minecraft:cow,x=581,y=-61,z=521,dx=5,dy=3,dz=5,tag=!MixedPilotParent]')
                require("passed" in result["breeding"].lower(), "Breeding pen did not produce a calf")
                result["spawnerKill"] = command("minecraft:kill @e[type=minecraft:zombie,tag=MixedPilotSpawner]")
                require("Killed" in result["spawnerKill"], "Could not kill spawned zombies")
                result["spawnerLoot"] = wait_for(
                    lambda: reply if "passed" in (reply := command('minecraft:execute if entity @e[type=minecraft:item,x=578,y=-59,z=516,distance=..48,nbt={Item:{id:"minecraft:rotten_flesh"}}]')).lower() else None,
                    [server, bots], 10, "spawner loot")
            else:
                command("minecraft:save-all flush")
                before = saved_chunks(directory / "world")
                result["initialChunks"] = len(before)
                if native_density:
                    result["nativeDensityBefore"] = density_snapshot(command)
                reply = command("minecraft:jfr start")
                require("JFR profiling started" in reply, reply)
                def explore():
                    time.sleep(args.settle / 20 + 1)
                    for row in range(3):
                        for i in range(1, bot_count + 1):
                            teleport(i, 3072 + row * 256, 150, 3072 + i * 256)
                        time.sleep(4)
                measure("exploration", explore)
                result["jfrStop"] = command("minecraft:jfr stop")
                require("Failed" not in result["jfrStop"], result["jfrStop"])
                if native_density:
                    result["nativeDensityAfter"] = density_snapshot(command)
                    result["nativeDensityDelta"] = verify_density_progress(
                        result["nativeDensityBefore"], result["nativeDensityAfter"])
            started = time.monotonic_ns()
            result["flushReply"] = command("minecraft:save-all flush")
            result["flushWallMs"] = (time.monotonic_ns() - started) / 1e6
            require("Saved the game" in result["flushReply"], "Save did not complete")
            result["playerFiles"] = len(list((directory / "world/playerdata").glob("*.dat")))
            require(result["playerFiles"] == bot_count, "Missing player data files after save")
            if profile == "worldgen":
                result["newSavedChunks"] = len(saved_chunks(directory / "world") - before)
                require(result["newSavedChunks"] >= 24, "Exploration did not produce enough saved chunks")
            (directory / "bots-stop.request").touch(exist_ok=False)
            bots.wait(timeout=30)
            bot_result = json.loads((directory / "bots-result.json").read_text(encoding="utf-8"))
            require(bots.returncode == 0 and bot_result["success"] and bot_result["stopRequested"] and
                    len(bot_result["bots"]) == bot_count and all(b["connectedAtCompletion"] for b in bot_result["bots"]), "Protocol client verification failed")
            result["arrivals"] = arrival_report(bot_result["bots"], destinations)
            if profile == "worldgen":
                require(result["arrivals"]["targetChunkMs"]["count"] == result["arrivals"]["expected"],
                        "Exploration clients did not receive every target chunk")
            command("stop")
            server.wait(timeout=120)
            require(server.returncode == 0, "Server shutdown failed")
            common.save(directory / "result.json", result)
        except BaseException as error:
            common.save(directory / "failure.json", {"error": repr(error), "partial": result})
            raise
        finally:
            for process in (bots, server):
                if process is not None and process.poll() is None:
                    if process is server and rcon is not None:
                        try:
                            rcon.cmd("stop")
                            server.wait(timeout=30)
                        except (OSError, RuntimeError, subprocess.TimeoutExpired):
                            pass
                    if process.poll() is None:
                        process.kill()
                        process.wait(timeout=20)
            if rcon is not None:
                rcon.close()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("output", "snapshot", "jar", "plugin", "bot-classpath", "java"):
        parser.add_argument("--" + name, type=Path, required=True)
    parser.add_argument("--native", type=Path)
    parser.add_argument("--port", type=int, default=25740)
    parser.add_argument("--ticks", type=int, default=400)
    parser.add_argument("--settle", type=int, default=100)
    parser.add_argument("--profiles", nargs="+", choices=("mixed", "generic", "worldgen"), default=("mixed", "worldgen"))
    parser.add_argument("--fluid-load", action="store_true", help="Add water only to an explicit generic-only campaign")
    parser.add_argument("--native-density", action="store_true", help="Enable the existing native density-function gate in a worldgen comparison")
    args = parser.parse_args()
    if not (1024 <= args.port < 65535 and args.ticks >= 240 and args.settle >= 20 and len(set(args.profiles)) == len(args.profiles)):
        parser.error("Require valid loopback ports, distinct profiles, at least 240 measured and 20 settling ticks")
    if args.fluid_load and args.profiles != ["generic"]:
        parser.error("--fluid-load requires --profiles generic")
    if args.native_density and (args.profiles != ["worldgen"] or not args.native):
        parser.error("--native-density requires --profiles worldgen and --native")
    args.output = common.checked_new(args.output)
    args.output.mkdir(parents=True)
    for profile in args.profiles:
        run(args, profile)


if __name__ == "__main__":
    main()
