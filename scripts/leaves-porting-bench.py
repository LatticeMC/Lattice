"""Run alternating JVM comparisons against a captured production-class baseline."""

from __future__ import annotations

import argparse
import csv
import hashlib
import json
import os
from pathlib import Path
import statistics
import subprocess
import zipfile


ROOT = Path(__file__).resolve().parents[1]
INIT = ROOT / "lattice-server/src/test/gradle/leaves-porting.init.gradle"
MAIN = "net.minecraft.world.level.LeavesPortingBenchmark"


def digest(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def gradle(task: str, log: Path, env: dict[str, str], init: Path = INIT) -> str:
    executable = ROOT / ("gradlew.bat" if os.name == "nt" else "gradlew")
    command = [str(executable), "-I", str(init), task, "--console=plain"]
    with log.open("x", encoding="utf-8") as output:
        result = subprocess.run(command, cwd=ROOT, env=env, stdout=output, stderr=subprocess.STDOUT)
    text = log.read_text(encoding="utf-8", errors="replace")
    if result.returncode:
        raise RuntimeError(f"Gradle exited {result.returncode}; see {log}\n{text[-6000:]}")
    return text


def snapshot(destination: Path, env: dict[str, str]) -> None:
    destination.parent.mkdir(parents=True, exist_ok=True)
    gradle(":lattice-server:classes", destination.with_suffix(".compile.log"), env)
    classes = ROOT / "lattice-server/build/classes/java/main"
    files = sorted(classes.rglob("*.class"))
    if not files:
        raise RuntimeError(f"No production classes in {classes}")
    with zipfile.ZipFile(destination, "x", zipfile.ZIP_DEFLATED) as archive:
        for file in files:
            archive.write(file, file.relative_to(classes).as_posix())
    metadata = {"jar": str(destination), "sha256": digest(destination), "class_count": len(files)}
    with destination.with_suffix(".manifest.json").open("x", encoding="utf-8") as output:
        json.dump(metadata, output, indent=2)
    print(json.dumps(metadata), flush=True)


def load_medians(path: Path) -> dict[str, dict[str, str]]:
    with path.open(newline="", encoding="utf-8") as source:
        return {row["case"]: row for row in csv.DictReader(source) if row["sample"] == "median"}


def freeze_classes(classpath: str, destination: Path) -> dict[str, object]:
    """Freeze compiled directory entries before any measured JVM starts."""
    entries: dict[str, Path] = {}
    saw_archive = False
    for value in classpath.split(os.pathsep):
        directory = Path(value)
        if directory.is_dir():
            for path in sorted(directory.rglob("*.class")):
                if saw_archive:
                    raise RuntimeError("Freezing requires class directories before dependency archives: " + value)
                name = path.relative_to(directory).as_posix()
                # Java uses the first matching classpath entry.
                entries.setdefault(name, path)
        elif directory.is_file():
            saw_archive = True
    if not entries:
        raise RuntimeError("No compiled directory classes found on the measured classpath")
    hashes = {}
    with zipfile.ZipFile(destination, "x", zipfile.ZIP_STORED) as archive:
        for name, path in entries.items():
            data = path.read_bytes()
            archive.writestr(name, data)
            hashes[name] = hashlib.sha256(data).hexdigest()
    return {"jar": str(destination), "sha256": digest(destination), "class_count": len(entries),
            "classes": hashes}


def compare(args: argparse.Namespace, env: dict[str, str]) -> None:
    baseline = args.baseline.resolve(strict=True)
    destination = args.output.resolve()
    destination.mkdir(parents=True, exist_ok=False)
    build = gradle(args.classpath_task, destination / "compile.log", env, args.init_script.resolve())
    classpaths = [line.removeprefix(args.classpath_marker) for line in build.splitlines()
                  if line.startswith(args.classpath_marker)]
    if len(classpaths) != 1:
        raise RuntimeError("Expected one LEAVES_BENCH_CLASSPATH line")
    classpath = classpaths[0]
    candidate = destination / "candidate-classes.jar"
    frozen = freeze_classes(classpath, candidate)
    with (destination / "candidate-classes.manifest.json").open("x", encoding="utf-8") as output:
        json.dump(frozen, output, indent=2)
    classpath = str(candidate) + os.pathsep + classpath
    java = Path(env["JAVA_HOME"]) / "bin/java.exe" if os.name == "nt" else Path(env["JAVA_HOME"]) / "bin/java"
    metadata = {
        "baseline": str(baseline), "baseline_sha256": digest(baseline),
        "candidate": str(candidate), "candidate_sha256": frozen["sha256"],
        "java": str(java), "pairs": args.pairs, "case": args.case,
        "rounds": args.rounds, "samples": args.samples, "warmup": args.warmup, "main": args.main,
        "patches": {str(path.relative_to(ROOT)): digest(path)
                    for path in sorted((ROOT / "lattice-server/minecraft-patches/features").glob("*.patch"))},
        "harness_sha256": digest(ROOT / "lattice-server/src/test/java" / (args.main.replace(".", "/") + ".java")),
        "init_script": str(args.init_script.resolve()), "init_sha256": digest(args.init_script.resolve()),
        "runner_sha256": digest(Path(__file__)),
        "java_version": subprocess.run([str(java), "-version"], env=env, capture_output=True, text=True, check=True).stderr,
        "jvm_args": ["-Xms512m", "-Xmx512m", "--enable-preview", "--enable-native-access=ALL-UNNAMED"],
        "classpath": classpath,
        "limits": "Isolated microbenchmarks; no production frequency weighting; Windows CPU timer may be coarse.",
    }
    runs: dict[str, list[dict[str, dict[str, str]]]] = {"baseline": [], "candidate": []}
    for pair in range(args.pairs):
        order = ("baseline", "candidate") if pair % 2 == 0 else ("candidate", "baseline")
        for variant in order:
            name = f"{pair:02d}-{variant}"
            output = destination / f"{name}.csv"
            prefix = args.property_prefix
            command = [str(java), "-Xms512m", "-Xmx512m", "--enable-preview",
                       "--enable-native-access=ALL-UNNAMED", f"-D{prefix}.case={args.case}",
                       f"-D{prefix}.samples={args.samples}", f"-D{prefix}.rounds={args.rounds}",
                       f"-D{prefix}.output={output}"]
            if args.warmup is not None:
                command.append(f"-D{prefix}.warmup={args.warmup}")
            cp = classpath
            if variant == "baseline":
                cp = str(baseline) + os.pathsep + cp
                command.append(f"-D{prefix}.baselineJar={baseline}")
            command += ["-cp", cp, args.main]
            with (destination / f"{name}.command.json").open("x", encoding="utf-8") as invocation:
                json.dump(command, invocation, indent=2)
            print(f"Starting {name}", flush=True)
            with (destination / f"{name}.log").open("x", encoding="utf-8") as log:
                result = subprocess.run(command, cwd=destination, env=env, stdout=log, stderr=subprocess.STDOUT)
            if result.returncode:
                raise RuntimeError(f"{name} exited {result.returncode}; see {destination / (name + '.log')}")
            values = load_medians(output)
            if not values:
                raise RuntimeError(f"No benchmark medians in {output}")
            runs[variant].append(values)
            print(f"Completed {name}: {len(values)} cases", flush=True)
    expected = set(runs["baseline"][0])
    if digest(candidate) != frozen["sha256"] or digest(baseline) != metadata["baseline_sha256"]:
        raise RuntimeError("Measured baseline/candidate class archive changed during the run")
    if any(set(run) != expected for variant in runs.values() for run in variant):
        raise RuntimeError("Case coverage differs between JVMs")
    summary = []
    for case in sorted(expected):
        rows = {variant: [run[case] for run in values] for variant, values in runs.items()}
        checksums = {row["checksum"] for variant in rows.values() for row in variant}
        if len(checksums) != 1:
            raise RuntimeError(f"Baseline/candidate checksum mismatch: {case}: {checksums}")
        old = [float(row["ns_op"]) for row in rows["baseline"]]
        new = [float(row["ns_op"]) for row in rows["candidate"]]
        ratios = [right / left for left, right in zip(old, new)]
        row = {
            "case": case, "baseline_ns": statistics.median(old), "candidate_ns": statistics.median(new),
            "paired_ratio_median": statistics.median(ratios), "paired_ratio_min": min(ratios),
            "paired_ratio_max": max(ratios),
            "baseline_B": statistics.median(float(row["bytes_op"]) for row in rows["baseline"]),
            "candidate_B": statistics.median(float(row["bytes_op"]) for row in rows["candidate"]),
            "checksum": next(iter(checksums)),
        }
        summary.append(row)
    with (destination / "summary.csv").open("x", newline="", encoding="utf-8") as output:
        writer = csv.DictWriter(output, fieldnames=list(summary[0]))
        writer.writeheader()
        writer.writerows(summary)
    metadata["results"] = summary
    with (destination / "summary.json").open("x", encoding="utf-8") as output:
        json.dump(metadata, output, indent=2)
    print(f"Results: {destination / 'summary.csv'}", flush=True)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java-home", type=Path, default=os.environ.get("JAVA_HOME"))
    commands = parser.add_subparsers(dest="command", required=True)
    capture = commands.add_parser("snapshot", help="Capture production classes before applying the candidate patches")
    capture.add_argument("destination", type=Path)
    run = commands.add_parser("compare", help="Compile the current candidate and compare isolated JVMs")
    run.add_argument("--baseline", type=Path, required=True)
    run.add_argument("--output", type=Path, required=True)
    run.add_argument("--pairs", type=int, default=3)
    run.add_argument("--samples", type=int, default=11)
    run.add_argument("--rounds", type=int, default=100_000,
                     help="Use 1,000,000 for short operations; cold class-map preparation needs a smaller batch")
    run.add_argument("--warmup", type=int)
    run.add_argument("--case", default="all")
    run.add_argument("--main", default=MAIN)
    run.add_argument("--property-prefix", default="leavesBench")
    run.add_argument("--init-script", type=Path, default=INIT)
    run.add_argument("--classpath-task", default=":lattice-server:leavesPortingClasspath")
    run.add_argument("--classpath-marker", default="LEAVES_BENCH_CLASSPATH=")
    args = parser.parse_args()
    if args.java_home is None:
        parser.error("Set JAVA_HOME or pass --java-home")
    if args.command == "compare" and min(args.pairs, args.samples, args.rounds) <= 0:
        parser.error("pairs, samples and rounds must be positive")
    env = dict(os.environ, JAVA_HOME=str(args.java_home))
    if args.command == "snapshot":
        snapshot(args.destination.resolve(), env)
    else:
        compare(args, env)


if __name__ == "__main__":
    main()
