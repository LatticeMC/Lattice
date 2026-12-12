"""统一诊断批次的逐 tick JFR 归因；不执行服务端或重新采集。

python -B report_measurement_hotspots.py <allocation-profile> [<allocation-profile> ...]
默认输出 JSON 到 stdout；--output-dir 必须指向尚不存在的目录。
--events-json-dir 可读取预先导出的 <批次父目录名>/block-01-A/stable.json 等文件，
此模式不启动 jfr。否则使用 --jfr 或各批次 provenance.json 的 javaHome/bin/jfr.exe。
"""

import argparse
from bisect import bisect_right
from collections import Counter
import csv
from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path, PureWindowsPath
import re
import subprocess
import sys

# Reuse the existing hidden-class normalization without creating bytecode files.
sys.dont_write_bytecode = True
from report_allocations import class_name


CPU = "jdk.ExecutionSample"
SAMPLE = "jdk.ObjectAllocationSample"
REFILL = "jdk.ObjectAllocationInNewTLAB"
OUTSIDE = "jdk.ObjectAllocationOutsideTLAB"
WEIGHTS = {CPU: None, SAMPLE: "weight", REFILL: "tlabSize", OUTSIDE: "allocationSize"}
ISO_TIME = re.compile(r"(\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d)(?:\.(\d{1,9}))?(Z|[+-]\d\d:\d\d)")
EPOCH = datetime(1970, 1, 1, tzinfo=timezone.utc)
NOTES = [
    "只接受 javaName 精确为 Server thread 的事件；CPU 取 sampledThread，分配取 eventThread。",
    "过滤采用 CSV 的 measurement tick 区间并集 [start,end)，不包含 tick 间隙；边界事件最多计入一次。",
    "CSV 的 epochMillisAnchor/nanoTimeAnchor 只近似关联 JFR；毫秒量化、配对误差和插件回调位置使边界并非完整内部 tick。",
    "正式 mainThreadCpuNs/mainThreadAllocatedBytes 是首个正式 TickStart 到最后 TickEnd 的累计差，包含 tick 间隙及端点读数偏移；不能拿并集采样权重直接闭合正式 counter。",
    "ExecutionSample 是栈采样次数，不是 CPU 纳秒；exclusive 只取顶帧，inclusive 每方法每事件计一次，inclusive 项互相重叠。",
    "顶帧行号来自 JFR lineNumber；缺失或负值保留，不推断源码位置。方法键保留完整类名和可用的 descriptor，隐藏类地址后缀归一化。",
    "三类分配独立报告：ObjectAllocationSample 的 weight 为抽样权重，InNewTLAB 的 tlabSize 为 refill 容量，OutsideTLAB 的 allocationSize 为事件大小；不得相加当作精确分配。",
    "分配权重按事件时间归入 tick，权重可能代表此前发生的工作，尤其首个 allocation sample；不据此推断逐 tick 精确分配。",
    "零个已观测事件不能证明该事件已启用或真实零分配；targetEventTimeRange 不是 JFR capture 边界或完整性证明。",
    "预导出 JSON 模式只记录 JSON/JFR 各自的 hash，无法证明二者对应；调用方须保证原录制、四类事件和导出栈深。stackDepth 在此模式是声明值。",
    "top 仅截断聚合排名，不截断输入；逐 tick CPU 归因不截断。样本量与截栈计数必须一起审阅，不作显著性或正式性能门禁结论。",
]


def read_json(path):
    return json.loads(path.read_text(encoding="utf-8-sig"))


def source(path):
    path = path.resolve(strict=True)
    before = path.stat()
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    after = path.stat()
    if (before.st_size, before.st_mtime_ns) != (after.st_size, after.st_mtime_ns):
        raise ValueError(f"input changed while hashing: {path}")
    return {"path": str(path), "sha256": digest.hexdigest(), "size": after.st_size,
            "mtimeNs": after.st_mtime_ns}


def unchanged(info):
    stat = Path(info["path"]).stat()
    if (stat.st_size, stat.st_mtime_ns) != (info["size"], info["mtimeNs"]):
        raise ValueError(f"input changed during analysis: {info['path']}")


def time_ns(value):
    match = ISO_TIME.fullmatch(value)
    if match is None:
        raise ValueError(f"unsupported JFR timestamp: {value!r}")
    whole, fraction, offset = match.groups()
    delta = datetime.fromisoformat(whole + offset.replace("Z", "+00:00")) - EPOCH
    return (delta.days * 86400 + delta.seconds) * 1_000_000_000 + int((fraction or "").ljust(9, "0"))


class JsonStream:
    """Decode one JFR JSON value at a time, with a bounded unfinished value."""

    def __init__(self, stream, chunk_size=65536, max_value=16 * 1024 * 1024):
        self.stream, self.chunk_size, self.max_value = stream, chunk_size, max_value
        self.buffer = ""
        self.decoder = json.JSONDecoder()
        self.eof = False

    def more(self):
        chunk = self.stream.read(self.chunk_size)
        self.buffer += chunk
        self.eof = not chunk
        if len(self.buffer) > self.max_value:
            raise ValueError("JFR JSON value exceeds 16 MiB; refusing unbounded buffering")

    def peek(self):
        self.buffer = self.buffer.lstrip()
        while not self.buffer and not self.eof:
            self.more()
            self.buffer = self.buffer.lstrip()
        return self.buffer[:1]

    def take(self, token):
        if self.peek() != token:
            raise ValueError(f"expected JSON token {token!r}, got {self.buffer[:60]!r}")
        self.buffer = self.buffer[1:]

    def value(self):
        self.peek()
        while True:
            try:
                value, end = self.decoder.raw_decode(self.buffer)
                self.buffer = self.buffer[end:]
                return value
            except json.JSONDecodeError:
                if self.eof:
                    raise
                self.more()


def iter_events(stream, chunk_size=65536):
    reader = JsonStream(stream, chunk_size)
    reader.take("{")
    if reader.value() != "recording":
        raise ValueError("expected jfr print --json recording object")
    reader.take(":")
    reader.take("{")
    if reader.value() != "events":
        raise ValueError("expected jfr print --json events array")
    reader.take(":")
    reader.take("[")
    if reader.peek() != "]":
        while True:
            event = reader.value()
            if not isinstance(event, dict):
                raise ValueError("expected JFR event object")
            yield event
            if reader.peek() == "]":
                break
            reader.take(",")
    reader.take("]")
    reader.take("}")
    reader.take("}")
    if reader.peek():
        raise ValueError("trailing content after JFR JSON")


def measurement_ticks(rows, summary, protocol, expected):
    ticks, settling, anchors = [], 0, set()
    for row in rows:
        anchors.add((int(row["epochMillisAnchor"]), int(row["nanoTimeAnchor"])))
        origin = int(row["epochMillisAnchor"]) * 1_000_000 - int(row["nanoTimeAnchor"])
        start, end = origin + int(row["startNanos"]), origin + int(row["endNanos"])
        if start >= end:
            raise ValueError("empty or inverted CSV tick interval")
        if row["phase"] == "measurement":
            ticks.append((int(row["tick"]), start, end))
        elif row["phase"] == "settling":
            if ticks:
                raise ValueError("CSV settling tick occurs after measurement began")
            settling += 1
        else:
            raise ValueError(f"unknown CSV phase: {row['phase']}")
    if (len(anchors) != 1 or len(ticks) != expected or protocol["measurementTicks"] != expected
            or settling != protocol["settleTicks"]
            or [tick for tick, _, _ in ticks] != list(range(summary["first"], summary["last"] + 1))):
        raise ValueError("CSV anchors, phase counts or continuous measurement tick IDs do not match")
    if any(left[2] > right[1] for left, right in zip(ticks, ticks[1:])):
        raise ValueError("CSV measurement tick intervals overlap or run backwards")
    if summary["elapsedNs"] != ticks[-1][2] - ticks[0][1]:
        raise ValueError("CSV measurement envelope does not match elapsedNs")
    for key in ("mainThreadCpuNs", "mainThreadAllocatedBytes"):
        if type(summary[key]) is not int or summary[key] < 0:
            raise ValueError(f"invalid formal counter: {key}")
    return ticks


def stack_frames(values):
    frames = []
    for frame in (values.get("stackTrace") or {}).get("frames", []):
        method = frame["method"]
        key = class_name(method["type"]["name"]) + "." + method["name"] + (method.get("descriptor") or "")
        frames.append((key, frame.get("lineNumber")))
    return frames


def ranking(counter, total, top, lines=False):
    ordered = sorted(counter, key=lambda key: (-counter[key], str(key)))
    rows = []
    for key in ordered[:top]:
        row = {"method": key[0], "lineNumber": key[1]} if lines else {"key": key}
        rows.append({**row, "value": counter[key], "fractionOfEventWeight": counter[key] / total if total else None})
    return {"distinctKeys": len(counter), "rows": rows}


class Attribution:
    def __init__(self):
        self.events = self.weight = self.no_stack = self.truncated = 0
        self.exclusive, self.inclusive, self.lines, self.classes = (Counter() for _ in range(4))

    def add(self, values, weight, frames):
        self.events += 1
        self.weight += weight
        self.truncated += bool((values.get("stackTrace") or {}).get("truncated"))
        if frames:
            self.exclusive[frames[0][0]] += weight
            self.lines[frames[0]] += weight
            self.inclusive.update({method: weight for method, _ in frames})
        else:
            self.no_stack += 1
        if values.get("objectClass"):
            self.classes[class_name(values["objectClass"]["name"])] += weight

    def report(self, kind, top):
        return {
            "events": self.events, "weight": self.weight, "weightField": WEIGHTS[kind] or "sampleCount",
            "eventsWithoutStack": self.no_stack, "truncatedStackEvents": self.truncated,
            "exclusive": ranking(self.exclusive, self.weight, top),
            "inclusive": ranking(self.inclusive, self.weight, top),
            "topFrameLines": ranking(self.lines, self.weight, top, lines=True),
            **({"objectClasses": ranking(self.classes, self.weight, top)} if kind != CPU else {}),
        }


def attribute(events, ticks, top, cpu_stack_filter=None, stack_depth=48):
    starts = [start for _, start, _ in ticks]
    totals = {kind: Attribution() for kind in WEIGHTS}
    counts = {scope: Counter() for scope in ("exported", "serverThread", "tickUnion", "tickGaps", "outsideEnvelope")}
    gap_weights = Counter()
    per_tick = [{"tick": tick, "startEpochNs": start, "endEpochNs": end,
                 "events": {kind: {"count": 0, "weight": 0} for kind in WEIGHTS},
                 "cpu": Attribution()} for tick, start, end in ticks]
    thread_ids, event_range, first_sample = set(), [], None
    cpu_chains, matched_truncated = Counter(), 0
    for event in events:
        kind, values = event["type"], event["values"]
        if kind not in WEIGHTS:
            continue
        counts["exported"][kind] += 1
        thread = values.get("sampledThread" if kind == CPU else "eventThread") or {}
        if thread.get("javaName") != "Server thread":
            continue
        counts["serverThread"][kind] += 1
        thread_ids.add(str(thread.get("javaThreadId", "<missing>")))
        timestamp = time_ns(values["startTime"])
        if not event_range:
            event_range = [timestamp, timestamp]
        else:
            event_range = [min(event_range[0], timestamp), max(event_range[1], timestamp)]
        weight = values[WEIGHTS[kind]] if WEIGHTS[kind] else 1
        if type(weight) is not int or weight < 0:
            raise ValueError(f"invalid {kind} weight: {weight!r}")
        if kind == SAMPLE and (first_sample is None or timestamp < first_sample["timeEpochNs"]):
            first_sample = {"timeEpochNs": timestamp, "weight": weight,
                            "beforeMeasurement": timestamp < ticks[0][1]}
        index = bisect_right(starts, timestamp) - 1
        if index < 0 or timestamp >= ticks[-1][2]:
            counts["outsideEnvelope"][kind] += 1
            continue
        if timestamp >= ticks[index][2]:
            counts["tickGaps"][kind] += 1
            gap_weights[kind] += weight
            continue
        counts["tickUnion"][kind] += 1
        frames = stack_frames(values)
        totals[kind].add(values, weight, frames)
        tick = per_tick[index]
        tick["events"][kind]["count"] += 1
        tick["events"][kind]["weight"] += weight
        if kind == CPU:
            tick["cpu"].add(values, weight, frames)
            if cpu_stack_filter is not None and frames and cpu_stack_filter.search(frames[0][0]):
                cpu_chains[tuple(frames)] += 1
                matched_truncated += bool((values.get("stackTrace") or {}).get("truncated"))
    if not totals[CPU].events:
        raise ValueError("no Server thread ExecutionSample in measurement tick union")
    for tick in per_tick:
        tick["cpu"] = tick["cpu"].report(CPU, sys.maxsize)
    report = {
        "targetEventTimeRangeEpochNs": event_range, "serverThreadIds": sorted(thread_ids),
        "observedFirstAllocationSample": first_sample,
        "eventCounts": {scope: {kind: counts[scope][kind] for kind in WEIGHTS} for scope in counts},
        "tickGapWeights": {kind: gap_weights[kind] for kind in WEIGHTS},
        "attribution": {kind: totals[kind].report(kind, top) for kind in WEIGHTS},
        "ticks": per_tick,
    }
    if cpu_stack_filter is not None:
        matched = sum(cpu_chains.values())
        ordered = sorted(cpu_chains, key=lambda chain: (-cpu_chains[chain], str(chain)))
        report["cpuStackFilter"] = {
            "regex": cpu_stack_filter.pattern, "exportStackDepth": stack_depth,
            "methodology": [
                "正则仅对测量 tick 并集内 Server thread ExecutionSample 的顶帧方法键执行 re.search。",
                "方法键沿用归因的隐藏类归一化及 descriptor；调用链保留全部导出帧的 method/lineNumber、原顺序和重复帧。",
                "eligibleCpuEvents 是正则匹配前的统计；无栈事件不能匹配。匹配及链计数均为采样事件数，不是 CPU 时间。",
                "exportStackDepth 在预导出 JSON 模式仅为声明值；truncated 按事件标志统计，未截栈不能证明包含完整逻辑调用链。",
            ],
            "eligibleCpuEvents": {
                "events": totals[CPU].events, "eventsWithoutStack": totals[CPU].no_stack,
                "truncatedStackEvents": totals[CPU].truncated,
            },
            "matchedEvents": matched, "matchedTruncatedStackEvents": matched_truncated,
            "chains": {
                "distinctKeys": len(cpu_chains),
                "rows": [
                    {"frames": [{"method": method, "lineNumber": line} for method, line in chain],
                     "sampleCount": cpu_chains[chain],
                     "fractionOfMatchedEvents": cpu_chains[chain] / matched}
                    for chain in ordered[:top]
                ],
            },
        }
    return report


def from_jfr(command, ticks, top, cpu_stack_filter=None, stack_depth=48):
    process = subprocess.Popen(command, stdout=subprocess.PIPE, text=True, encoding="utf-8")
    try:
        with process.stdout:
            report = attribute(iter_events(process.stdout), ticks, top, cpu_stack_filter, stack_depth)
        if process.wait() != 0:
            raise subprocess.CalledProcessError(process.returncode, command)
        return report
    finally:
        if process.poll() is None:
            process.terminate()
            try:
                process.wait(timeout=10)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()


def build_report(args):
    profiles = [path.resolve(strict=True) for path in args.profiles]
    if len(profiles) != len(set(profiles)) or len({path.parent.name for path in profiles}) != len(profiles):
        raise ValueError("profiles and their parent directory names must be distinct")
    report = {
        "schemaVersion": 1, "methodology": NOTES, "expectedMeasurementTicks": args.expected_ticks,
        "stackDepth": args.stack_depth, "top": args.top,
        "tools": [source(Path(__file__)), source(Path(__file__).with_name("report_allocations.py"))],
        "cases": [],
    }
    for profile in profiles:
        protocol_path = profile / "protocol.json"
        provenance_path = profile.parent / "provenance.json"
        protocol_info, provenance_info = source(protocol_path), source(provenance_path)
        protocol, provenance = read_json(protocol_path), read_json(provenance_path)
        if protocol.get("allocationProfile") is not True or protocol["orders"] != ["AB"]:
            raise ValueError(f"expected a single AB allocation-profile: {profile}")
        for variant in args.variant or ["A", "B"]:
            run = profile / f"block-01-{variant}"
            teardown_path, result_path = run / "teardown.json", run / "result.json"
            teardown_info, result_info = source(teardown_path), source(result_path)
            if (read_json(teardown_path) != {"errors": [], "serverExit": 0, "botsExit": 0}
                    or read_json(result_path).get("completed") is not True):
                raise ValueError(f"incomplete or unclean diagnostic run: {run}")
            for mode in args.mode or ["stable", "churn"]:
                metrics_path = run / f"{mode}.json"
                metrics_info = source(metrics_path)
                summary = read_json(metrics_path)
                csv_path = run / "plugins/Lattice-Test-Plugin" / PureWindowsPath(summary["csv"]).name
                csv_info = source(csv_path)
                with csv_path.open(encoding="utf-8-sig", newline="") as stream:
                    ticks = measurement_ticks(csv.DictReader(stream), summary, protocol, args.expected_ticks)
                recording = run / f"{mode}.jfr"
                inputs = {"protocol": protocol_info, "provenance": provenance_info,
                          "result": result_info, "teardown": teardown_info,
                          "metrics": metrics_info, "tickCsv": csv_info, "jfr": source(recording)}
                if args.events_json_dir:
                    exported = args.events_json_dir / profile.parent.name / run.name / f"{mode}.json"
                    inputs["eventsJson"] = source(exported)
                    command = None
                    with exported.open(encoding="utf-8-sig") as stream:
                        analysis = attribute(iter_events(stream), ticks, args.top,
                                             args.cpu_stack_filter, args.stack_depth)
                else:
                    jfr = args.jfr or Path(provenance["javaHome"]) / "bin/jfr.exe"
                    inputs["jfrTool"] = source(jfr)
                    command = [inputs["jfrTool"]["path"], "print", "--json", "--stack-depth", str(args.stack_depth),
                               "--events", ",".join(WEIGHTS), str(recording)]
                    analysis = from_jfr(command, ticks, args.top, args.cpu_stack_filter, args.stack_depth)
                union_ns = sum(end - start for _, start, end in ticks)
                envelope_ns = ticks[-1][2] - ticks[0][1]
                report["cases"].append({
                    "batch": profile.parent.name, "variant": variant, "mode": mode,
                    "inputs": inputs, "exportCommand": command,
                    "window": {"ticks": len(ticks), "firstTick": ticks[0][0], "lastTick": ticks[-1][0],
                               "unionNs": union_ns, "envelopeNs": envelope_ns, "tickGapsNs": envelope_ns - union_ns},
                    "formalCounters": {key: summary[key] for key in
                                       ("mainThreadCpuNs", "mainThreadAllocatedBytes", "elapsedNs")},
                    **analysis,
                })
                for info in inputs.values():
                    unchanged(info)
    for info in report["tools"]:
        unchanged(info)
    return report


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("profiles", nargs="+", type=Path, help="含 protocol.json、block-01-A/B 的诊断目录")
    parser.add_argument("--jfr", type=Path, help="显式 jfr.exe；默认从每个批次 provenance 读取")
    parser.add_argument("--events-json-dir", type=Path, help="预导出 JSON 根目录；使用时不启动 jfr")
    parser.add_argument("--output-dir", type=Path, help="新目录，独占创建 report.json；默认仅 stdout")
    parser.add_argument("--mode", action="append", choices=("stable", "churn"))
    parser.add_argument("--variant", action="append", choices=("A", "B"))
    parser.add_argument("--expected-ticks", type=int, default=400)
    parser.add_argument("--stack-depth", type=int, default=48)
    parser.add_argument("--top", type=int, default=30)
    parser.add_argument("--cpu-stack-filter", metavar="REGEX",
                        help="正则 search CPU 顶帧方法键，另报完整导出调用链；沿用 --top")
    args = parser.parse_args()
    try:
        args.cpu_stack_filter = re.compile(args.cpu_stack_filter) if args.cpu_stack_filter is not None else None
    except re.error as error:
        parser.error(f"invalid --cpu-stack-filter: {error}")
    if min(args.expected_ticks, args.stack_depth, args.top) < 1:
        parser.error("expected-ticks, stack-depth and top must be positive")
    if args.jfr and args.events_json_dir:
        parser.error("--jfr and --events-json-dir are mutually exclusive")
    if args.output_dir and args.output_dir.exists():
        parser.error("--output-dir must not exist; refusing overwrite")
    try:
        report = build_report(args)
        if args.output_dir:
            args.output_dir.mkdir(parents=True, exist_ok=False)
            with (args.output_dir / "report.json").open("x", encoding="utf-8", newline="\n") as stream:
                json.dump(report, stream, ensure_ascii=True, indent=2)
                stream.write("\n")
            print(args.output_dir.resolve() / "report.json")
        else:
            json.dump(report, sys.stdout, ensure_ascii=True, indent=2)
            print()
    except (OSError, ValueError, KeyError, subprocess.SubprocessError) as error:
        parser.exit(1, f"{type(error).__name__}: {error}\n")


if __name__ == "__main__":
    main()
