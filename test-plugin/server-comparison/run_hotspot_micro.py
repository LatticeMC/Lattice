"""在独立 JVM 中初筛热点候选，保留预热、正式样本和输入指纹。

只编译 microbench/ 中的隔离探针，不修改服务器代码。rain 和 fluid 使用指定的两份
runtime，component 系列在 baseline runtime 上比较探针内部的两种容器。输出只用于
初筛及诊断，不能据此声称整服提速。--jit-log 产生单独的编译诊断批次。
"""

import argparse
import hashlib
import json
from pathlib import Path
import statistics
import subprocess
import sys
import time


SOURCE = Path(__file__).resolve().parent / "microbench"
PROBES = {
    "rain": ("RainExtinguishProbe", ("dry-none", "dry-burning", "dry-mixed", "control")),
    "component": ("ComponentLookupProbe",
                  ("prototype-enchantments", "prototype-max-stack", "fallback", "patched-empty")),
    "component-key-gate": ("ComponentLookupProbe",
                           ("prototype-enchantments", "prototype-max-stack", "fallback", "patched-empty")),
    "fluid": ("FluidPushProbe", ("dry", "shallow", "deep", "lava", "boundary", "cross",
                                  "not-pushed", "world-top", "zero-flow", "unloaded")),
}
RUNTIME_PROBES = frozenset(("rain", "fluid"))


def sha(path):
    with Path(path).open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def write_json(path, data):
    with Path(path).open("x", encoding="utf-8") as stream:
        json.dump(data, stream, ensure_ascii=False, indent=2)


def fork_order(forks):
    if forks < 1:
        raise ValueError("forks must be positive")
    for pair in range(1, forks + 1):
        for variant in (("baseline", "candidate") if pair % 2 else ("candidate", "baseline")):
            yield pair, variant


def parse_samples(log, variant, scenario, warmups, samples, duration_ms):
    rows = [json.loads(line.removeprefix("HOTSPOT_SAMPLE "))
            for line in log.splitlines() if line.startswith("HOTSPOT_SAMPLE ")]
    expected = [("warmup", i) for i in range(warmups)] + [("measurement", i) for i in range(samples)]
    if len(rows) != len(expected):
        raise ValueError(f"Expected {len(expected)} samples, got {len(rows)}")
    for row, (phase, iteration) in zip(rows, expected):
        if (row["variant"], row["scenario"], row["phase"], row["iteration"]) != (
                variant, scenario, phase, iteration):
            raise ValueError("Sample identity or order differs from protocol")
        counters = ("operations", "elapsedNs", "cpuNs", "allocatedBytes", "checksum")
        if (any(type(row[key]) is not int for key in counters) or row["operations"] <= 0
                or row["elapsedNs"] < duration_ms * 1_000_000
                or row["cpuNs"] < -1 or row["allocatedBytes"] < -1
                ):
            raise ValueError("Invalid measurement counters")
    layouts = [json.loads(line.removeprefix("HOTSPOT_LAYOUT "))
               for line in log.splitlines() if line.startswith("HOTSPOT_LAYOUT ")]
    if len(layouts) != 1:
        raise ValueError("Expected exactly one verified fixture layout")
    return rows, layouts[0]


def fork_metrics(rows):
    measured = [row for row in rows if row["phase"] == "measurement"]
    operations = sum(row["operations"] for row in measured)
    metrics = {}
    for label, field in (("wallNsPerOp", "elapsedNs"), ("cpuNsPerOp", "cpuNs"),
                         ("bytesPerOp", "allocatedBytes")):
        metrics[label] = (sum(row[field] for row in measured) / operations
                          if all(row[field] >= 0 for row in measured) else None)
    return metrics


def validate_repeatable_probe(probe, rows, layout):
    if probe != "fluid":
        return
    batch_size = layout["operationsPerBatch"]
    expected = layout["expectedBatchChecksum"]
    if type(batch_size) is not int or batch_size < 1 or type(expected) is not int:
        raise ValueError("Invalid repeatable fixture identity")
    for row in rows:
        if row["operations"] % batch_size:
            raise ValueError("Incomplete fluid operation batch")
        checksum = (expected * (row["operations"] // batch_size) + 2**63) % 2**64 - 2**63
        if row["checksum"] != checksum:
            raise ValueError("Fluid checksum is not replayable")


def summarize(runs):
    summary = {}
    for probe, scenario in dict.fromkeys((run["probe"], run["scenario"]) for run in runs):
        selected = [run for run in runs if (run["probe"], run["scenario"]) == (probe, scenario)]
        if probe == "fluid" and len({run["layout"]["expectedBatchChecksum"] for run in selected}) != 1:
            raise ValueError("Fluid results differ across runtimes or forks")
        group = {}
        for variant in ("baseline", "candidate"):
            forks = [fork_metrics(run["samples"]) for run in selected if run["variant"] == variant]
            if not forks:
                raise ValueError("Both variants are required")
            group[variant] = {key: (statistics.mean(fork[key] for fork in forks)
                                    if all(fork[key] is not None for fork in forks) else None)
                              for key in forks[0]}
        group["wallChangePercent"] = (group["candidate"]["wallNsPerOp"] / group["baseline"]["wallNsPerOp"] - 1) * 100
        pairs = sorted(set(run["pair"] for run in selected))
        changes = []
        for pair in pairs:
            values = {run["variant"]: fork_metrics(run["samples"])["wallNsPerOp"]
                      for run in selected if run["pair"] == pair}
            if len(values) != 2:
                raise ValueError("Incomplete fork pair")
            changes.append(dict(pair=pair, wallChangePercent=(values["candidate"] / values["baseline"] - 1) * 100))
        group["pairs"] = changes
        group["note"] = "Fork means receive equal weight. Samples within one JVM are not independent forks."
        summary[f"{probe}/{scenario}"] = group
    return summary


def run_recorded(command, directory, log_path, timeout):
    started = time.time_ns()
    with log_path.open("xb") as log:
        try:
            result = subprocess.run(command, cwd=directory, stdout=log, stderr=subprocess.STDOUT, timeout=timeout)
        except subprocess.TimeoutExpired:
            write_json(log_path.with_suffix(".command.json"), dict(
                command=command, cwd=str(directory), startedNs=started, finishedNs=time.time_ns(), timeout=True))
            raise
    write_json(log_path.with_suffix(".command.json"), dict(
        command=command, cwd=str(directory), startedNs=started, finishedNs=time.time_ns(), exitCode=result.returncode))
    if result.returncode:
        raise subprocess.CalledProcessError(result.returncode, command)


def execute(args):
    output = args.output.resolve()
    java = args.java.resolve(strict=True)
    javac = java.with_name("javac.exe" if java.suffix.lower() == ".exe" else "javac")
    runtimes = {variant: getattr(args, variant).resolve(strict=True) for variant in ("baseline", "candidate")}
    libraries = sorted(args.libraries.resolve(strict=True).rglob("*.jar"))
    if not libraries:
        raise ValueError("No runtime dependencies found")
    selected = PROBES if args.probe == "all" else {args.probe: PROBES[args.probe]}
    if args.scenario and (len(selected) != 1 or args.scenario not in next(iter(selected.values()))[1]):
        raise ValueError("Select one probe and one of its scenarios")
    sources = [SOURCE / "MicroProbeSupport.java"] + list(dict.fromkeys(
        SOURCE / f"{entry[0]}.java" for entry in selected.values()))
    for path in sources:
        path.resolve(strict=True)
    java_home = java.parent.parent
    jdk_runtime = [path for path in (java_home / "release", java_home / "bin/server/jvm.dll",
                                    java_home / "lib/server/libjvm.so",
                                    java_home / "lib/server/libjvm.dylib") if path.is_file()]
    output.mkdir(parents=True, exist_ok=False)
    classes = output / "classes"
    classes.mkdir()
    import os
    dependency_classpath = os.pathsep.join(map(str, libraries))
    inputs = {str(path): sha(path) for path in [java, javac, *jdk_runtime, *runtimes.values(),
                                               Path(__file__).resolve(), *sources, *libraries]}
    manifest = dict(inputs=inputs, protocol=dict(
        forks=args.forks, warmups=args.warmups, samples=args.samples, durationMs=args.duration_ms,
        probe=args.probe, scenario=args.scenario, jitLog=args.jit_log, order=list(fork_order(args.forks))),
        jdkRuntimeFiles=list(map(str, jdk_runtime)),
        note="Isolated micro screening. No live-server MSPT claim. Warmups retained. JIT logging is diagnostic. JDK launcher and any standard release/VM files present are hashed, not every JDK file.")
    write_json(output / "inputs.json", manifest)
    runs = []
    try:
        compile_command = [str(javac), "-J-Duser.language=en", "-J-Dfile.encoding=UTF-8",
                           "--enable-preview", "--release", "25", "-encoding", "UTF-8",
                           "-cp", os.pathsep.join([str(runtimes["baseline"]), dependency_classpath]),
                           "-d", str(classes), *map(str, sources)]
        run_recorded(compile_command, output, output / "compile.log", 120)
        for probe, (main_class, scenarios) in selected.items():
            for scenario in ((args.scenario,) if args.scenario else scenarios):
                for pair, variant in fork_order(args.forks):
                    directory = output / probe / scenario / f"{pair}-{variant}"
                    directory.mkdir(parents=True)
                    runtime = runtimes[variant] if probe in RUNTIME_PROBES else runtimes["baseline"]
                    command = [str(java), "--enable-preview", "--enable-native-access=ALL-UNNAMED",
                               "-Dlattice.native.download=false", "-Xms512m", "-Xmx512m"]
                    if probe == "component-key-gate":
                        command.append("-Dlattice.micro.component.key-gate=true")
                    if args.jit_log:
                        command += ["-XX:+UnlockDiagnosticVMOptions", "-XX:+LogCompilation",
                                    "-XX:LogFile=jit.xml"]
                    command += ["-cp", os.pathsep.join([str(classes), str(runtime), dependency_classpath]),
                                f"com.latticemc.microbench.{main_class}", variant, scenario, str(args.warmups),
                                str(args.samples), str(args.duration_ms)]
                    log_path = directory / "probe.log"
                    run_recorded(command, directory, log_path,
                                 max(120, 60 + (args.warmups + args.samples) * args.duration_ms / 1000))
                    rows, layout = parse_samples(log_path.read_text(encoding="utf-8"), variant, scenario,
                                                 args.warmups, args.samples, args.duration_ms)
                    validate_repeatable_probe(probe, rows, layout)
                    run = dict(probe=probe, scenario=scenario, pair=pair, variant=variant,
                               runtimeSha256=inputs[str(runtime)], log=str(log_path), samples=rows, layout=layout)
                    runs.append(run)
                    write_json(directory / "result.json", run)
                    print(f"{probe}/{scenario} {pair}-{variant} {fork_metrics(rows)}", flush=True)
        if any(sha(path) != expected for path, expected in inputs.items()):
            raise ValueError("Inputs changed during campaign")
        result = dict(passed=True, runs=runs, summary=summarize(runs), protocol=manifest["protocol"])
        write_json(output / "summary.json", result)
        return result
    except BaseException as exception:
        write_json(output / "failure.json", dict(type=type(exception).__name__, message=str(exception), completedRuns=runs))
        raise


def positive(value):
    number = int(value)
    if number < 1:
        raise argparse.ArgumentTypeError("must be positive")
    return number


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java", type=Path, required=True)
    parser.add_argument("--baseline", type=Path, required=True)
    parser.add_argument("--candidate", type=Path, required=True)
    parser.add_argument("--libraries", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--probe", choices=["all", *PROBES], default="all")
    parser.add_argument("--scenario")
    parser.add_argument("--forks", type=positive, default=3)
    parser.add_argument("--warmups", type=positive, default=5)
    parser.add_argument("--samples", type=positive, default=5)
    parser.add_argument("--duration-ms", type=positive, default=500)
    parser.add_argument("--jit-log", action="store_true")
    execute(parser.parse_args())


if __name__ == "__main__":
    try:
        main()
    except subprocess.CalledProcessError as exception:
        print(f"Child process exited with code {exception.returncode}. See the selected output directory for its log and command receipt.", file=sys.stderr)
        raise SystemExit(1)
