"""Validate a completed query-limit run before reporting backend comparisons."""

import csv
from datetime import datetime
import hashlib
import itertools
import json
import math
import re
import sys
from pathlib import Path


BACKENDS = ("JAVA_COUNTED_PRIVATE_METHOD_HANDLE", "JNI_COUNTED_FORCED", "FFM_COUNTED_FORCED")
PLAN = (
    ("sorted", "32", "17,32"),
    ("sorted", "256,257", "1,16,17,32,0"),
    ("sorted", "384,512,642,643,1024", "0"),
    ("unsorted", "32,257,1024", "1,0"),
)
MASK = (1 << 64) - 1


def require(condition, message):
    if not condition:
        raise ValueError(message)


def read_plan(inputs):
    cases = tuple((row["group"], row["widths"], row["limits"]) for row in inputs["plan"])
    require(cases == PLAN and inputs["expectedProcesses"] == 8
            and inputs["expectedFormalWindows"] == 1242, "unexpected matrix plan")
    return [[*case, reverse] for reverse in ("false", "true") for case in cases]


def receipt_time(value):
    # Keep the seventh fractional digit in PowerShell's round-trip UTC format.
    require(re.fullmatch(r"\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{7}Z", value), "invalid receipt time")
    datetime.fromisoformat(value[:-2] + "+00:00")
    return value


def audit_log(log_bytes, arguments, harness_hash, runtime_hash, dll_hash):
    group, widths, limits, reverse = arguments
    cases = list(itertools.product(map(int, widths.split(",")), map(int, limits.split(","))))
    lines = log_bytes.decode("utf-8").splitlines()
    run = [line for line in lines if line.startswith("run,pid=")]
    require(len(run) == 1 and "java=25." in run[0] and run[0].endswith(
        f",group={group},widths=[{', '.join(widths.split(','))}],limits=[{', '.join(limits.split(','))}],"
        f"reverse={reverse},warmups=5,samples=9,fixed=false,fixed-iterations=0"), "run identity")
    for marker, digest in (("harness-sha256", harness_hash), ("production-sha256", runtime_hash),
                           ("native-sha256", dll_hash)):
        matches = re.findall(rf"\b{marker}=([0-9a-fA-F]{{64}})(?=,|$)", "\n".join(lines), re.MULTILINE)
        require([match.lower() for match in matches] == [digest.lower()], marker)
    records = (row for row in csv.reader(lines) if len(row) > 1 and row[1] == group
               and row[0] in {"sample", "parity", "calibrated", "summary"})
    blackhole = 0
    formal = []
    stats = []
    for width, limit in cases:
        case = [str(width), str(limit), str(width)]
        description = [group, f"width={width}", f"max-results={limit}"]
        parity = next(records)
        require(parity[:10] == ["parity", *description, "phases=64", "adversarial=5", "ids=raw",
                                "distances=raw", "ordinals=raw", "tails=all"]
                and parity[11:] == ["JAVA=required", "JNI=required", "FFM=required"], "parity record")
        parity_checksum = int(parity[10].removeprefix("checksum="))
        iterations = 64
        last_wall = None
        for stage, count in (("calibrate-before", 36), ("warmup", 5),
                             ("calibrate-after", 36), ("measure", 9)):
            consecutive = []
            for round_number in range(count):
                cpu_per_backend = {}
                calibration_factor = 1.25
                checksums = set()
                seed = (round_number * 11 + {"measure": 29, "warmup": 7}.get(stage, 43)) & 63
                for slot in range(3):
                    backend_index = (round_number + slot) % 3
                    backend = BACKENDS[2 - backend_index if reverse == "true" else backend_index]
                    row = next(records)
                    require(row[:9] == ["sample", group, *case, stage, str(round_number), str(slot), backend],
                            "sample shape or order")
                    requested, completed, logged_seed, ws, we, cs, ce, bs, be, wall, cpu, allocated, actual, expected = map(int, row[9:])
                    require(requested == completed == iterations and logged_seed == seed, "work count or seed")
                    require(last_wall is None or ws >= last_wall, "overlapping samples")
                    last_wall = we
                    require((wall, cpu, allocated) == (we - ws, ce - cs, be - bs) and 0 < wall <= 5_000_000_000
                            and min(cs, bs, cpu, allocated) >= 0, "raw counters or limits")
                    require(actual == expected, "sample checksum")
                    checksums.add(actual)
                    blackhole = (((blackhole << 1) | (blackhole >> 63)) ^ actual) & MASK
                    cpu_per_backend[backend] = cpu
                    if stage.startswith("calibrate"):
                        estimate = 300_000_000 / cpu if cpu else 600_000_000 / wall
                        calibration_factor = max(calibration_factor, estimate * 1.25)
                    if stage in {"warmup", "measure"}:
                        require(cpu >= 100_000_000, "short CPU window")
                    if stage == "measure":
                        formal.append((width, limit, backend, iterations, wall, cpu, allocated))
                require(len(checksums) == 1, "backends disagree")
                if not stage.startswith("calibrate"):
                    continue
                minimum = min(cpu_per_backend.values())
                if minimum < 300_000_000:
                    consecutive.clear()
                    next_iterations = min(20_000_000, math.ceil(iterations * min(16.0, calibration_factor)))
                    require(next_iterations > iterations, "calibration iteration cap")
                    iterations = next_iterations
                else:
                    consecutive.append(cpu_per_backend)
                    tail = consecutive[-3:]
                    if len(tail) == 3 and all(max(w[b] for w in tail) * 5 <= min(w[b] for w in tail) * 6
                                               for b in BACKENDS):
                        require(next(records) == ["calibrated", *description, f"stage={stage}",
                                                 f"iterations={iterations}", f"min-current-cpu-ns={minimum}",
                                                 f"consecutive={len(consecutive)}"], "calibration receipt")
                        break
            else:
                require(not stage.startswith("calibrate"), "calibration never converged")
        stats.append((case, iterations, parity_checksum))
    results = {}
    for index, ((width, limit), (case, iterations, checksum)) in enumerate(zip(cases, stats, strict=True)):
        matched = formal[index * 27:(index + 1) * 27]
        for backend in BACKENDS:
            row = next(records)
            require(row[:7] == ["summary", group, *case, backend, str(iterations)] and int(row[12]) == checksum,
                    "summary shape or parity")
            columns = list(zip(*(r[4:] for r in matched if r[2] == backend), strict=True))
            percentiles = [sorted(column)[index] / iterations for column, index in
                           ((columns[0], 4), (columns[0], 8), (columns[1], 4), (columns[1], 8), (columns[2], 4))]
            require(all(abs(float(text) - value) <= 0.00501 for text, value in zip(row[7:12], percentiles, strict=True)),
                    "summary percentiles")
            results[group, width, limit, backend] = (percentiles[2], percentiles[4], checksum)
    require(next(records, None) is None, "unexpected records")
    require(lines[-1] == f"complete,blackhole={blackhole if blackhole < 1 << 63 else blackhole - (1 << 64)}", "blackhole")
    return results, len(formal)


def audit(run, runtime_hash, dll_hash):
    inputs = json.loads((run / "inputs.json").read_text(encoding="utf-8"))
    completion = json.loads((run / "completion.json").read_text(encoding="utf-8"))
    plan = read_plan(inputs)
    results = completion["results"]
    require(completion["success"] is True and completion["failure"] is None
            and len(plan) == len(results) == inputs["expectedProcesses"], "incomplete batch")
    runs = {"false": {}, "true": {}}
    formal = 0
    last_end = ""
    for args, result in zip(plan, results, strict=True):
        group, widths, _, reverse = args
        stem = f"{group}-{widths.replace(',', '_')}-{reverse}"
        started, finished = map(receipt_time, (result["startedUtc"], result["finishedUtc"]))
        require(result["arguments"] == args and result["log"] == f"{stem}.log"
                and type(result["exitCode"]) is int and result["exitCode"] == 0
                and result["launchError"] is None and last_end <= started < finished, "receipt")
        last_end = finished
        standalone = json.loads((run / f"{stem}.result.json").read_text(encoding="utf-8"))
        require(standalone == result, "receipt mismatch")
        log = run / result["log"]
        log_bytes = log.read_bytes()
        require(hashlib.sha256(log_bytes).hexdigest() == result["logSha256"].lower(), "log hash")
        try:
            rows, count = audit_log(log_bytes, args, inputs["harnessSha256"], runtime_hash, dll_hash)
        except (ValueError, StopIteration) as error:
            raise ValueError(f"{log.name}: {error or 'truncated log'}") from error
        require(not runs[reverse].keys() & rows.keys(), "duplicate case")
        runs[reverse].update(rows)
        formal += count
    forward, reverse = runs.values()
    require(formal == inputs["expectedFormalWindows"] and forward.keys() == reverse.keys(), "batch coverage")
    require(all(forward[key][2] == reverse[key][2] for key in forward), "forward/reverse parity")
    print(f"PASS {len(results)} JVMs, {formal} formal windows")
    print("group,width,limit,ffm/java-forward,ffm/java-reverse,ffm/jni-forward,ffm/jni-reverse,ffm-bytes-forward,ffm-bytes-reverse")
    for *shape, backend in forward:
        if backend != BACKENDS[0]:
            continue
        key = tuple(shape)
        java, jni, ffm = (key + (b,) for b in BACKENDS)
        values = [rows[ffm][0] / rows[other][0] for other in (java, jni) for rows in (forward, reverse)]
        print(",".join(map(str, shape)) + "," + ",".join(f"{value:.4f}" for value in values)
              + f",{forward[ffm][1]:.2f},{reverse[ffm][1]:.2f}")


if __name__ == "__main__":
    if len(sys.argv) != 4:
        sys.exit("usage: audit_query_limit_benchmarks.py RUN_DIR RUNTIME_SHA256 EMBEDDED_DLL_SHA256")
    try:
        audit(Path(sys.argv[1]), *sys.argv[2:])
    except (ValueError, OSError, KeyError) as issue:
        sys.exit(f"FAIL: {issue}")
