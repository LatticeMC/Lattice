"""Read candidate2 CPU call chains without Java, jfr.exe or new recordings.

python -B report_cpu_call_chains.py --output-dir <new-directory>
The historical pure Python parser remains a runtime dependency (--parser).
Only a new output directory is written, after all evidence checks pass.
"""

import argparse
from bisect import bisect_right
from collections import Counter
import csv
from functools import cache
import json
from pathlib import Path, PureWindowsPath
import re
import runpy
import sys


sys.dont_write_bytecode = True
REPO = Path(__file__).resolve().parents[2]
CPU = "jdk.ExecutionSample"
EXPECTED = {("A", "stable"): 970, ("A", "churn"): 978,
            ("B", "stable"): 864, ("B", "churn"): 888}
TARGETS = {
    "Reference2ReferenceOpenHashMap.get": re.compile(
        r"^it\.unimi\.dsi\.fastutil\.objects\.Reference2ReferenceOpenHashMap\.get\("),
    "PoiCompetitorScan": re.compile(
        r"^net\.minecraft\.world\.entity\.ai\.behavior\.PoiCompetitorScan\."),
    "YieldJobSite": re.compile(
        r"^net\.minecraft\.world\.entity\.ai\.behavior\.YieldJobSite(?:\$[^.]*)?\."),
    "MemoryCondition$Absent": re.compile(
        r"^net\.minecraft\.world\.entity\.ai\.behavior\.declarative\.MemoryCondition\$Absent\."),
    "NativeGoalQuerySupport": re.compile(r"^com\.latticemc\.lattice\.bridge\.NativeGoalQuerySupport\."),
    "NativeEntityQuery": re.compile(r"^com\.latticemc\.lattice\.nativelib\.NativeEntityQuery\."),
    "ConcurrentLong2ReferenceChainedHashTable.getNode": re.compile(
        r"^ca\.spottedleaf\.concurrentutil\.map\.ConcurrentLong2ReferenceChainedHashTable\.getNode\("),
    "BehaviorBuilder$1.trigger": re.compile(
        r"^net\.minecraft\.world\.entity\.ai\.behavior\.declarative\.BehaviorBuilder\$1\.trigger\("),
    "Brain.tickEachRunningBehavior": re.compile(
        r"^net\.minecraft\.world\.entity\.ai\.Brain\.tickEachRunningBehavior\("),
    "getCollisionShape": re.compile(r"\.getCollisionShape\("),
}
CPU_FIELDS = ("startTime", "sampledThread", "stackTrace", "state")
NOTES = [
    "Counts are ExecutionSample events, not CPU durations or performance improvements.",
    "Only sampledThread.javaName == Server thread and the 400 CSV tick intervals [start,end) qualify; gaps are excluded.",
    "Frames are leaf-to-root, retain order and repeated frames, and have no presentation depth limit.",
    "Full means all recorded frames. Even truncated=false cannot prove the complete logical/inlined call tree.",
    "topFrame and ancestorOnly are disjoint; ancestorOnly requires the target below frame zero.",
    "getCollisionShape matches every declaring class and overload; full method descriptors distinguish them.",
    "Hidden-class address suffixes are normalized as in measurement-hotspots; raw class names are also retained.",
    "A/B alignment uses the entire ordered normalized method+descriptor sequence, excluding source lines, BCI and frame type. It is exact sequence alignment, not inferred semantic equivalence.",
    "MH verification projects to the previous export depth and method/line keys only; the new target reports retain all recorded frames.",
    "Duplicate event payloads are counted and reported, never silently deduplicated.",
    "CSV/JFR clock anchoring and sampling limitations are inherited from measurement-hotspots.",
]


def require(condition, message):
    if not condition:
        raise ValueError(message)


def signed32(value):
    require(0 <= value < 1 << 32, f"invalid JFR int: {value}")
    return value - (1 << 32) if value >= 1 << 31 else value


def read_cpu(path, parser):
    """Use only the parser's metadata/constant-pool/event primitives."""
    data = path.read_bytes()
    require(bool(data), f"empty recording: {path}")
    chunk_start = 0
    chunks = 0
    while chunk_start < len(data):
        header = parser["HEADER"]
        require(chunk_start + header.size <= len(data), f"truncated chunk header: {path}")
        magic, major, minor, size, pool, meta, start_ns, duration, start_tick, freq, _ = (
            header.unpack_from(data, chunk_start))
        require(magic == b"FLR\0" and (major, minor) == (2, 1) and freq > 0
                and duration >= 0 and header.size <= size <= len(data) - chunk_start
                and header.size <= pool < size and header.size <= meta < size,
                f"unsupported or invalid JFR chunk at {chunk_start}: {path}")
        chunk_end = chunk_start + size
        types = parser["read_metadata"](data, chunk_start + meta)
        ids = {name: type_id for type_id, (name, _) in types.items()}
        require(CPU in ids, f"ExecutionSample schema absent: {path}")
        fields = types[ids[CPU]][1]
        require(tuple(field["name"] for field in fields) == CPU_FIELDS,
                f"unexpected CPU fields: {fields}")
        require(tuple(types[int(field["class"])][0] for field in fields) ==
                ("long", "java.lang.Thread", "jdk.types.StackTrace", "jdk.types.ThreadState")
                and all(field.get("constantPool") == "true" for field in fields[1:])
                and all(not int(field.get("dimension", 0)) for field in fields),
                f"unsupported CPU field types: {fields}")
        pools = parser["read_constants"](data, chunk_start, chunk_end, chunk_start + pool, types)

        def pool_for(name):
            return pools[ids[name]]

        def string(value):
            return pool_for("java.lang.String")[value] if isinstance(value, int) else value

        def symbol(symbol_id):
            return string(pool_for("jdk.types.Symbol")[symbol_id]["string"])

        @cache
        def frame_method(method_id):
            method = pool_for("jdk.types.Method")[method_id]
            raw_class = symbol(pool_for("java.lang.Class")[method["type"]]["name"])
            class_name = parser["HIDDEN_SUFFIX"].sub("", raw_class).replace("/", ".")
            name, descriptor = symbol(method["name"]), symbol(method["descriptor"])
            require(isinstance(descriptor, str) and descriptor.startswith("("),
                    f"missing method descriptor: {raw_class}.{name}")
            return class_name + "." + name + descriptor, raw_class

        @cache
        def stack_frames(stack_id):
            if not stack_id:
                return (), False
            stack = pool_for("jdk.types.StackTrace")[stack_id]
            require(stack["truncated"] in (0, 1), "invalid stack truncated flag")
            frames = []
            for frame in stack["frames"]:
                method, raw_class = frame_method(frame["method"])
                frame_type = string(pool_for("jdk.types.FrameType")[frame["type"]]["description"])
                frames.append((method, signed32(frame["lineNumber"]),
                               signed32(frame["bytecodeIndex"]), frame_type, raw_class))
            return tuple(frames), bool(stack["truncated"])

        for type_id, reader, end in parser["iter_chunk_events"](
                data, chunk_start + header.size, chunk_end):
            if type_id != ids[CPU]:
                continue
            offset = reader.pos
            values = tuple(reader.uint() for _ in CPU_FIELDS)
            require(reader.pos == end, f"invalid CPU payload at {offset}: {path}")
            ticks, thread_id, stack_id, _ = values
            thread = pool_for("java.lang.Thread")[thread_id]
            timestamp = start_ns + (ticks - start_tick) * 1_000_000_000 // freq
            if string(thread["javaName"]) == "Server thread":
                frames, truncated = stack_frames(stack_id)
                yield {"time": timestamp, "thread": str(thread["javaThreadId"]),
                       "frames": frames, "truncated": truncated,
                       "payload": (chunks, values)}
            else:
                yield None
        chunks += 1
        chunk_start = chunk_end


def chain_rows(counter, pattern):
    rows = []
    for (frames, truncated), count in sorted(counter.items(), key=lambda item: (-item[1], str(item[0]))):
        rows.append({
            "sampleCount": count, "truncated": truncated,
            "targetFrameIndices": [i for i, frame in enumerate(frames) if pattern.search(frame[0])],
            "frames": [{"method": f[0], "lineNumber": f[1], "bytecodeIndex": f[2],
                        "frameType": f[3], "rawClassName": f[4]} for f in frames],
        })
    return {"events": sum(counter.values()), "distinctChains": len(counter), "rows": rows}


def report_cases(report, label):
    cases = {}
    for case in report["cases"]:
        if case["batch"] == "candidate2":
            key = (case["variant"], case["mode"])
            require(key not in cases, f"duplicate {label} case: {key}")
            cases[key] = case
    return cases


def verify_mh(events, reference):
    spec = reference["cpuStackFilter"]
    require(spec["eligibleCpuEvents"] == {
        "events": len(events),
        "eventsWithoutStack": sum(not event["frames"] for event in events),
        "truncatedStackEvents": sum(event["truncated"] for event in events),
    }, "MH eligible CPU evidence mismatch")
    pattern, depth = re.compile(spec["regex"]), spec["exportStackDepth"]
    require(type(depth) is int and depth > 0, "invalid MH export depth")
    actual, truncated, presentation_clipped = Counter(), 0, 0
    for event in events:
        frames = event["frames"]
        if frames and pattern.search(frames[0][0]):
            actual[tuple((frame[0], frame[1]) for frame in frames[:depth])] += 1
            truncated += event["truncated"]
            presentation_clipped += len(frames) > depth
    expected = Counter()
    for row in spec["chains"]["rows"]:
        key = tuple((frame["method"], frame["lineNumber"]) for frame in row["frames"])
        require(key not in expected, "duplicate MH reference chain")
        expected[key] = row["sampleCount"]
    require(len(expected) == spec["chains"]["distinctKeys"], "MH reference chain ranking is incomplete")
    require(actual == expected and sum(actual.values()) == spec["matchedEvents"]
            and truncated == spec["matchedTruncatedStackEvents"], "MH ordered chains/counts mismatch")
    return {"status": "matched", "events": sum(actual.values()), "distinctChains": len(actual),
            "exportDepth": depth, "truncatedEvents": truncated,
            "presentationClippedEvents": presentation_clipped}


def analyze_case(key, reference, inputs, ticks, parser, mh):
    starts = [start for _, start, _ in ticks]
    counts, exclusive, lines, seen = Counter(), Counter(), Counter(), Counter()
    per_tick, events, thread_ids = [0] * len(ticks), [], set()
    for event in read_cpu(Path(inputs["jfr"]["path"]), parser):
        counts["exported"] += 1
        if event is None:
            continue
        counts["serverThread"] += 1
        thread_ids.add(event["thread"])
        index = bisect_right(starts, event["time"]) - 1
        if index < 0 or event["time"] >= ticks[-1][2]:
            counts["outsideEnvelope"] += 1
        elif event["time"] >= ticks[index][2]:
            counts["tickGaps"] += 1
        else:
            counts["tickUnion"] += 1
            per_tick[index] += 1
            events.append(event)
            seen[event["payload"]] += 1
            frames = event["frames"]
            counts["eventsWithoutStack"] += not frames
            counts["truncatedStackEvents"] += event["truncated"]
            if frames:
                exclusive[frames[0][0]] += 1
                lines[frames[0][:2]] += 1
    require(counts["tickUnion"] == EXPECTED[key], f"{key}: expected {EXPECTED[key]} CPU events, got {counts['tickUnion']}")
    for scope in ("exported", "serverThread", "tickUnion", "tickGaps", "outsideEnvelope"):
        require(counts[scope] == reference["eventCounts"][scope][CPU], f"{key}: {scope} CPU mismatch")
    attribution = reference["attribution"][CPU]
    for field in ("eventsWithoutStack", "truncatedStackEvents"):
        require(counts[field] == attribution[field], f"{key}: {field} mismatch")
    require(sorted(thread_ids) == reference["serverThreadIds"], f"{key}: Server thread IDs mismatch")
    require(per_tick == [tick["events"][CPU]["count"] for tick in reference["ticks"]],
            f"{key}: per-tick CPU counts mismatch")
    require(len(exclusive) == attribution["exclusive"]["distinctKeys"], f"{key}: exclusive method cardinality mismatch")
    for row in attribution["exclusive"]["rows"]:
        require(exclusive[row["key"]] == row["value"], f"{key}: exclusive mismatch: {row['key']}")
    for row in attribution["topFrameLines"]["rows"]:
        require(lines[(row["method"], row["lineNumber"])] == row["value"], f"{key}: top-frame line mismatch")
    targets = {}
    for name, pattern in TARGETS.items():
        counters = {scope: Counter() for scope in ("topFrame", "ancestorOnly")}
        for event in events:
            frames = event["frames"]
            indices = [i for i, frame in enumerate(frames) if pattern.search(frame[0])]
            if indices:
                scope = "topFrame" if indices[0] == 0 else "ancestorOnly"
                counters[scope][(frames, event["truncated"])] += 1
        targets[name] = {scope: chain_rows(counter, pattern) for scope, counter in counters.items()}
    return {"variant": key[0], "mode": key[1], "inputs": inputs,
            "window": reference["window"], "cpuCounts": dict(counts),
            "duplicatePayloadEvents": sum(count - 1 for count in seen.values()),
            "maxRecordedFrameCount": max((len(e["frames"]) for e in events), default=0),
            "measurementCrossCheck": "matched counts, every tick, retained exclusive methods and lines",
            "mhCrossCheck": verify_mh(events, mh) if mh else {"status": "no reference case"},
            "targets": targets}


def align_cases(cases):
    indexed = {(case["variant"], case["mode"]): case for case in cases}
    result = []
    for mode in ("stable", "churn"):
        for target in TARGETS:
            for scope in ("topFrame", "ancestorOnly"):
                counters = {}
                for variant in ("A", "B"):
                    counter = Counter()
                    for row in indexed[(variant, mode)]["targets"][target][scope]["rows"]:
                        counter[tuple(f["method"] for f in row["frames"])] += row["sampleCount"]
                    counters[variant] = counter
                keys = counters["A"].keys() | counters["B"].keys()
                result.append({"mode": mode, "target": target, "position": scope,
                               "rows": [{"methods": list(chain), "A": counters["A"][chain],
                                         "B": counters["B"][chain]}
                                        for chain in sorted(keys, key=lambda chain: (
                                            -counters["A"][chain] - counters["B"][chain], chain))]})
    return result


def build_report(args):
    # Both imported scripts have guarded CLIs; no subprocess entry point is called.
    sys.path.insert(0, str(Path(__file__).resolve().parent))
    helper = runpy.run_path(str(Path(__file__).with_name("report_measurement_hotspots.py")),
                            run_name="cpu_chains_measurement")
    source, unchanged, read_json = helper["source"], helper["unchanged"], helper["read_json"]
    tools = [source(Path(__file__)), source(args.parser),
             source(Path(__file__).with_name("report_measurement_hotspots.py")),
             source(Path(__file__).with_name("report_allocations.py"))]
    parser = runpy.run_path(tools[1]["path"], run_name="cpu_chains_binary_parser")
    evidence = {"measurement": source(args.measurement_report), "mh": source(args.mh_report)}
    refs = report_cases(read_json(args.measurement_report), "measurement")
    mh_report = read_json(args.mh_report)
    mh_refs = report_cases(mh_report, "MH")
    require(set(refs) == set(EXPECTED), "expected exactly four candidate2 measurement cases")
    require(set(mh_refs) == {("B", "stable"), ("B", "churn")}, "unexpected MH reference case set")
    profile = args.profile.resolve(strict=True)
    shared = {"protocol": source(profile / "protocol.json"),
              "provenance": source(profile.parent / "provenance.json")}
    protocol = read_json(profile / "protocol.json")
    require(protocol.get("allocationProfile") is True and protocol["orders"] == ["AB"],
            "expected single AB diagnostic allocation profile")
    cases = []
    for key in EXPECTED:
        variant, mode = key
        run = profile / f"block-01-{variant}"
        metrics_info = source(run / f"{mode}.json")
        summary = read_json(run / f"{mode}.json")
        paths = {"protocol": profile / "protocol.json", "provenance": profile.parent / "provenance.json",
                 "result": run / "result.json", "teardown": run / "teardown.json",
                 "metrics": run / f"{mode}.json", "jfr": run / f"{mode}.jfr",
                 "tickCsv": run / "plugins/Lattice-Test-Plugin" / PureWindowsPath(summary["csv"]).name}
        inputs = dict(shared, metrics=metrics_info)
        inputs.update({name: source(path) for name, path in paths.items() if name not in inputs})
        for ref in (refs[key], mh_refs.get(key)):
            if ref is None:
                continue
            for name, info in inputs.items():
                old = ref["inputs"][name]
                require((info["sha256"], info["size"]) == (old["sha256"], old["size"]),
                        f"{key}: {name} identity differs from reference")
        require(read_json(paths["result"]).get("completed") is True
                and read_json(paths["teardown"]) == {"errors": [], "serverExit": 0, "botsExit": 0},
                f"{key}: incomplete or unclean diagnostic run")
        with paths["tickCsv"].open(encoding="utf-8-sig", newline="") as stream:
            ticks = helper["measurement_ticks"](csv.DictReader(stream), summary, protocol, 400)
        window = refs[key]["window"]
        require(window == {"ticks": 400, "firstTick": ticks[0][0], "lastTick": ticks[-1][0],
                           "unionNs": sum(end - start for _, start, end in ticks),
                           "envelopeNs": ticks[-1][2] - ticks[0][1],
                           "tickGapsNs": ticks[-1][2] - ticks[0][1] - sum(end - start for _, start, end in ticks)},
                f"{key}: measurement window mismatch")
        cases.append(analyze_case(key, refs[key], inputs, ticks, parser, mh_refs.get(key)))
    for info in tools + list(evidence.values()) + [info for case in cases for info in case["inputs"].values()]:
        unchanged(info)
    return {"schemaVersion": 1, "batch": "candidate2", "methodology": NOTES,
            "tools": tools, "referenceReports": evidence, "cases": cases,
            "orderedMethodAlignment": align_cases(cases)}


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    default = REPO / "build/reports/leaf-lattice-java25-20261212/candidate2"
    parser.add_argument("--profile", type=Path, default=default / "jfr")
    parser.add_argument("--parser", type=Path, default=REPO / (
        "build/reports/leaf-lattice-allocation-remediation-20261211-candidate6/"
        "jfr-attribution/recompute_jfr_attribution.py"))
    parser.add_argument("--measurement-report", type=Path)
    parser.add_argument("--mh-report", type=Path)
    parser.add_argument("--output-dir", type=Path, required=True, help="new directory; refuses overwrite")
    args = parser.parse_args()
    args.measurement_report = args.measurement_report or args.profile.parent / "measurement-hotspots/report.json"
    args.mh_report = args.mh_report or args.profile.parent / "mh-call-chains/report.json"
    if args.output_dir.exists():
        parser.error("--output-dir must not exist; refusing overwrite")
    # Keep original failures/tracebacks. Failed validation never creates an output directory.
    report = build_report(args)
    args.output_dir.mkdir(parents=True, exist_ok=False)
    destination = args.output_dir / "report.json"
    with destination.open("x", encoding="utf-8", newline="\n") as stream:
        json.dump(report, stream, ensure_ascii=True, indent=2)
        stream.write("\n")
    print(destination.resolve())


if __name__ == "__main__":
    main()
