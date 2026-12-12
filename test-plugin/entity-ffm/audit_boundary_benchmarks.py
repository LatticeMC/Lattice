"""Strict boundary benchmark data audit. Reads logs; writes only to stdout/stderr.

Run after all children have stopped. No window is dropped, and statistics are
published only if the entire 28-process / 4464-window matrix passes.
Use --prefix to select a fresh batch (default: remaining-ffm-01).
Optional --completion names the runner's completion.json beside its logs and
manifests. Without it executionStatus is unknown, even for complete data.
Statistics and a successful audit exit require executionStatus=exit-zero-reported.
Child exit results, log hashes, input metadata and the final success marker must
agree. Artifact identity still relies on the runner's initial/final checks.
"""

import argparse
import codecs
import csv
import hashlib
import json
import math
import re
import statistics
import sys
from collections import defaultdict
from dataclasses import dataclass
from itertools import product
from pathlib import Path


DEFAULT_PREFIX = "remaining-ffm-01"
MIN_CPU = 100_000_000
MAX_WALL = 5_000_000_000
BACKENDS = ("JAVA", "JNI", "FFM")
SAMPLER_HEADER = (
    "family,width,obstacles,input,buffers,backend,iterations,wall-p50-ns/op,"
    "wall-p90-ns/op,cpu-p50-ns/op,cpu-p90-ns/op,bytes/op,checksum,parity-checksum"
)
QUERY_HEADER = (
    "sample,group,width,cap,stage,round,backend,iterations,wall-ns,cpu-ns,"
    "allocated-bytes,checksum"
)
QUERY_SUMMARY = (
    "summary,group,width,cap,backend,iterations,wall-p50-ns/op,wall-p90-ns/op,"
    "cpu-p50-ns/op,cpu-p90-ns/op,bytes-p50/op,parity-checksum"
)
SPAWN_HEADER = (
    "shape,java-baseline,width,backend,iterations,wall-p50-ns/op,wall-p90-ns/op,"
    "cpu-p50-ns/op,cpu-p90-ns/op,heap-bytes/op,checksum,parity-checksum"
)
PATH_HEADER = (
    "backend,mode,size,sample,iterations,cpu_ns_op,wall_ns_op,B_op,"
    "cpu_window_ns,wall_window_ns,qualified,checksum"
)


@dataclass(frozen=True)
class Spec:
    kind: str
    order: str
    shapes: tuple
    backends: tuple

    def keys(self):
        start = 1 if self.kind == "sampler" else 0
        return set(product(self.shapes, self.backends, range(start, start + 9)))


@dataclass
class Window:
    iterations: int
    cpu: int
    wall: int
    allocation_op: float
    checksum: int
    origin: str


def log_prefix(value):
    if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]*", value, flags=re.ASCII):
        raise ValueError("prefix must be a filename prefix without path or glob characters")
    return value


def expected_matrix(prefix=DEFAULT_PREFIX):
    prefix = log_prefix(prefix)
    matrix = {}
    for reverse in ("false", "true"):
        for label, families, widths, obstacles in (
            ("water", ("WATER",), (157, 158), 0),
            ("land-zero", ("APPROACH", "FLEE", "HOME"), (170, 171), 0),
            ("land-eight", ("APPROACH", "FLEE", "HOME"), (154, 155), 8),
        ):
            shapes = tuple(product(families, widths, (obstacles,),
                                   ("REUSE", "DEFORM"), ("FRESH", "REUSED")))
            matrix[f"{prefix}-{label}-{reverse}"] = Spec("sampler", reverse, shapes, BACKENDS)
        for group, widths in (("sorted", (256, 257)), ("unsorted", (32, 1024))):
            actual = "production-sorted" if group == "sorted" else "reference-unsorted"
            direct = ("DIRECT_JAVA_PRODUCTION_FALLBACK" if group == "sorted"
                      else "DIRECT_JAVA_UNSORTED_REFERENCE")
            matrix[f"{prefix}-query-{group}-{reverse}"] = Spec(
                "query", reverse, tuple(product((actual,), widths, ("1", "full"))),
                (direct, "JAVA_COLUMNS", "JNI", "FFM"))
        matrix[f"{prefix}-spawn-{reverse}"] = Spec(
            "spawn", reverse,
            tuple(product(("distance-clearance", "packed-null-sections"), (159, 160, 169, 170))),
            BACKENDS)
    for width, order, backend in product((68, 69, 108, 109), ("AB", "BA"), ("jni", "ffm")):
        matrix[f"{prefix}-path-{width}-{order}-{backend}"] = Spec(
            "path", order, tuple(product(range(3), (width,))), (backend,))
    assert len(matrix) == 28 and sum(len(spec.keys()) for spec in matrix.values()) == 4464
    return matrix


def integer(value):
    if not re.fullmatch(r"-?\d+", value, flags=re.ASCII):
        raise ValueError(f"invalid integer {value!r}")
    return int(value)


def checksum(value):
    result = integer(value)
    if not -(1 << 63) <= result < (1 << 63):
        raise ValueError(f"checksum outside Java long: {value!r}")
    return result


def number(value):
    result = float(value)
    if not math.isfinite(result) or result < 0:
        raise ValueError(f"invalid nonnegative finite number {value!r}")
    return result


def fields(text, required):
    result = {}
    for token in text.split():
        pair = token.split("=", 1)
        if len(pair) != 2 or pair[0] in result:
            raise ValueError(f"malformed/duplicate field {token!r}")
        result[pair[0]] = pair[1]
    if set(result) != set(required.split()):
        raise ValueError(f"field set expected={required!r} actual={sorted(result)}")
    return result


def cells(line, count):
    row = next(csv.reader([line], strict=True))
    if len(row) != count:
        raise ValueError(f"expected {count} CSV fields, got {len(row)}")
    return row


def require(condition, message):
    if not condition:
        raise ValueError(message)


def signed(value):
    return ((value + (1 << 63)) % (1 << 64)) - (1 << 63)


def repeated_cycle(cycle_hash, cycles):
    """Compose h -> h * 31**64 + cycle_hash with Java long overflow."""
    multiplier = pow(31, 64, 1 << 64)
    result = 0
    while cycles:
        if cycles & 1:
            result = signed(result * multiplier + cycle_hash)
        cycle_hash = signed(cycle_hash * multiplier + cycle_hash)
        multiplier = signed(multiplier * multiplier)
        cycles >>= 1
    return result


def ordered_backends(spec, round_id):
    if spec.kind == "path":
        return spec.backends
    round_index = round_id - 1 if spec.kind == "sampler" else round_id
    offset = round_index + (5 if spec.kind in ("sampler", "spawn") else 0)
    reverse = spec.order == "true"
    if spec.kind == "spawn":
        reverse ^= bool(offset & 1)
    count = len(spec.backends)
    return tuple(spec.backends[count - 1 - index if reverse else index]
                 for index in ((offset + slot) % count for slot in range(count)))


class LogAudit:
    def __init__(self, name, spec):
        self.name, self.spec = name, spec
        self.windows = {}
        self.summaries = {}
        self.parities = {}
        self.warmups = {}
        self.calibrations = {}
        self.sampler_trials = {}
        self.sampler_protocols = {}
        self.headers = []
        self.banners = []
        self.ends = []
        self.errors = []
        self.noise = []
        self.current = ""

    def fail(self, message):
        self.errors.append(f"{self.current}: {message}")

    def put(self, table, key, value):
        require(key not in table, f"duplicate key {key!r}; first={table.get(key)!r}")
        table[key] = value

    def counters(self, iterations, cpu, wall, allocation, consumed, formal):
        n, c, w, a = map(integer, (iterations, cpu, wall, allocation))
        require(n > 0, f"iterations must be > 0: {n}")
        require(0 < w <= MAX_WALL, f"wall outside (0, 5s]: {w}")
        require(c >= (MIN_CPU if formal else 0), f"CPU below required minimum: {c}")
        require(a >= 0, f"negative allocated bytes: {a}")
        return Window(n, c, w, a / n, checksum(consumed), self.current)

    def window(self, shape, backend, round_id, value, phase):
        require(shape in self.spec.shapes and backend in self.spec.backends,
                f"unexpected shape/backend {shape!r}/{backend}")
        if phase == "sample":
            key = (shape, backend, round_id)
            require(key in self.spec.keys(), f"unexpected formal key {key!r}")
            self.put(self.windows, key, value)
        elif phase in ("initial-warmup", "warmup"):
            require(round_id in range(5), f"unexpected {phase} round {round_id}")
            self.put(self.warmups, (shape, backend, phase, round_id), value)
        else:
            require(phase in ("calibration", "recalibration")
                    and round_id in range(12), f"unexpected phase/round {phase}/{round_id}")
            self.put(self.calibrations, (shape, backend, phase, round_id), value)

    def summary(self, shape, backend, iterations, metrics, parity, consumed=None):
        require(shape in self.spec.shapes and backend in self.spec.backends,
                f"unexpected summary {shape!r}/{backend}")
        n = integer(iterations)
        require(n > 0, "summary iterations must be positive")
        self.put(self.summaries, (shape, backend),
                 (n, list(map(number, metrics)), checksum(parity),
                  None if consumed is None else checksum(consumed), self.current))

    def parse(self, text):
        for line_id, line in enumerate(text.splitlines(), 1):
            self.current = f"{self.name}.log:{line_id}: {line!r}"
            try:
                require(not any(ord(c) < 32 and c != "\t" for c in line),
                        "control character in original output")
                require(not re.search(
                    r'Exception in thread|^(?:Caused by:|Suppressed:|\s+at [\w.$]+[/(])'
                    r'|^(?:[\w.$]+\.)?[\w$]*(?:Exception|Error)(?::|$)'
                    r'|fatal error|EXCEPTION_ACCESS_VIOLATION|^# A fatal error',
                    line, re.IGNORECASE), "runtime failure in log")
                self.parse_line(line)
            except (ValueError, csv.Error, IndexError) as error:
                self.fail(str(error))
        self.finish()
        return self

    def parse_line(self, line):
        kind = self.spec.kind
        headers = {"sampler": (SAMPLER_HEADER,), "query": (QUERY_HEADER, QUERY_SUMMARY),
                   "spawn": (SPAWN_HEADER,), "path": (PATH_HEADER,)}[kind]
        if line in headers:
            require(line not in self.headers, "duplicate CSV header")
            self.headers.append(line)
        elif line.startswith("java=") or line.startswith("Spawn filter full-wrapper "):
            require(kind != "path", "unexpected benchmark banner")
            require(f"reverse={self.spec.order}" in line.split(), "reverse banner differs from filename")
            if kind == "sampler":
                require(line.endswith(f"shapes={len(self.spec.shapes)}"), "shape count banner mismatch")
            if kind in ("query", "spawn"):
                require("warmup=5" in line.split() and "samples=9" in line.split(),
                        "expected five warmups and nine samples")
            if kind == "query":
                group = "sorted" if self.spec.shapes[0][0] == "production-sorted" else "unsorted"
                require(f"group={group}" in line.split(), "group banner mismatch")
            self.banners.append(line)
        elif line.startswith(("checksum=", "blackhole=")):
            expected = "checksum=" if kind == "sampler" else "blackhole="
            require(kind != "path" and line.startswith(expected), "unexpected terminal marker")
            checksum(line[len(expected):])
            self.ends.append(line)
        elif kind == "sampler" and line.startswith(("sample ", "calibration ", "calibration-window ")):
            phase, family, payload = line.split(" ", 2)
            common = "width obstacles input buffers backend iterations"
            modern = phase == "calibration" and any(
                token.startswith("windows=") for token in payload.split())
            tail = ("round cpu-ns wall-ns bytes checksum" if phase == "sample" else
                    "candidate window cpu-ns wall-ns checksum" if phase == "calibration-window" else
                    "windows min-cpu-ms" if modern else "cpu-ms")
            f = fields(payload, common + " " + tail)
            shape = (family, integer(f["width"]), integer(f["obstacles"]), f["input"], f["buffers"])
            key = (shape, f["backend"])
            require(shape in self.spec.shapes and f["backend"] in self.spec.backends,
                    "unexpected sampler shape/backend")
            if phase == "sample":
                require(key in self.calibrations, "formal sample precedes calibration completion")
                value = self.counters(f["iterations"], f["cpu-ns"], f["wall-ns"],
                                      f["bytes"], f["checksum"], True)
                self.window(shape, f["backend"], integer(f["round"]), value, "sample")
            elif phase == "calibration-window":
                require(key not in self.calibrations, "calibration window after completion")
                candidate, window = integer(f["candidate"]), integer(f["window"])
                require(candidate in range(1, 9) and window in range(1, 4),
                        "unexpected sampler calibration candidate/window")
                value = self.counters(f["iterations"], f["cpu-ns"], f["wall-ns"],
                                      "0", f["checksum"], False)
                require(value.iterations <= 20_000_000, "sampler calibration iteration cap exceeded")
                self.put(self.sampler_trials, (*key, candidate, window), value)
            else:
                minimum = number(f["min-cpu-ms"] if modern else f["cpu-ms"])
                require(integer(f["iterations"]) > 0 and minimum >= (300 if modern else 200),
                        "invalid sampler calibration")
                if modern:
                    require(integer(f["windows"]) == 3, "expected three sampler calibration windows")
                self.put(self.calibrations, key, integer(f["iterations"]))
                self.put(self.sampler_protocols, key,
                         ("three-window" if modern else "legacy", minimum, self.current))
        elif kind == "sampler" and "," in line and not line.startswith("["):
            r = cells(line, 14)
            self.summary((r[0], integer(r[1]), integer(r[2]), r[3], r[4]),
                         r[5], r[6], r[7:12], r[13], r[12])
        elif kind == "query" and line.startswith("sample,"):
            r = cells(line, 12)
            shape, stage, round_id = (r[1], integer(r[2]), r[3]), r[4], integer(r[5])
            require(stage in ("measure", "warmup", "calibrate-before-warmup", "calibrate-after-warmup"),
                    f"unknown query stage {stage}")
            value = self.counters(r[7], r[9], r[8], r[10], r[11], stage == "measure")
            if stage.startswith("calibrate-"):
                require(shape in self.spec.shapes and r[6] in self.spec.backends and round_id in range(10),
                        "unexpected query calibration")
                self.put(self.calibrations, (shape, r[6], stage, round_id), value)
            else:
                self.window(shape, r[6], round_id, value, "sample" if stage == "measure" else stage)
        elif kind == "query" and line.startswith("summary,"):
            r = cells(line, 12)
            self.summary((r[1], integer(r[2]), r[3]), r[4], r[5], r[6:11], r[11])
        elif kind == "query" and line.startswith("parity,"):
            r = cells(line, 8)
            require(r[4] == "phases=64" and r[6:] == ["JNI=required", "FFM=required"],
                    "invalid query parity protocol")
            require(r[5].startswith("checksum="), "missing parity checksum")
            shape = (r[1], integer(r[2]), r[3])
            require(shape in self.spec.shapes, "unexpected query parity shape")
            self.put(self.parities, shape, checksum(r[5][9:]))
        elif kind == "query" and line.startswith("calibrated,"):
            r = cells(line, 7)
            f = fields(" ".join(r[4:]), "stage iterations min-cpu-ns")
            shape = (r[1], integer(r[2]), r[3])
            require(shape in self.spec.shapes and f["stage"] in
                    ("calibrate-before-warmup", "calibrate-after-warmup"), "unexpected query calibration")
            require(integer(f["iterations"]) > 0 and integer(f["min-cpu-ns"]) >= 200_000_000,
                    "query calibration below 200ms")
            self.put(self.calibrations, (shape, f["stage"]), f)
        elif kind in ("spawn", "path") and line.startswith("window "):
            common = "backend phase round iterations cpu_window_ns wall_window_ns heap_bytes checksum"
            f = fields(line[7:], common + (" shape width qualified" if kind == "spawn" else " mode size"))
            shape = ((f["shape"], integer(f["width"])) if kind == "spawn"
                     else (integer(f["mode"]), integer(f["size"])))
            phase = f["phase"]
            value = self.counters(f["iterations"], f["cpu_window_ns"], f["wall_window_ns"],
                                  f["heap_bytes"], f["checksum"], phase == "sample")
            if kind == "spawn":
                qualified = value.cpu >= MIN_CPU and value.wall <= MAX_WALL
                require(f["qualified"] == str(qualified).lower(), "incorrect qualified flag")
            else:
                require(phase != "sample", "path formal windows must use CSV protocol")
            self.window(shape, f["backend"], integer(f["round"]), value, phase)
        elif kind == "spawn" and "," in line and not line.startswith("["):
            r = cells(line, 12)
            baseline = ("existing-java-fallback" if r[0] == "distance-clearance"
                        else "explicit-palette-reference")
            require(r[1] == baseline, "incorrect Java baseline label")
            self.summary((r[0], integer(r[2])), r[3], r[4], r[5:10], r[11], r[10])
        elif kind == "path" and ("," in line and not line.startswith("[")):
            r = cells(line, 12)
            n, c, w = map(integer, (r[4], r[8], r[9]))
            require(n > 0 and c >= MIN_CPU and 0 < w <= MAX_WALL, "unqualified path formal window")
            cpu_op, wall_op, alloc_op = map(number, r[5:8])
            require(abs(cpu_op - c / n) <= 0.000501 and abs(wall_op - w / n) <= 0.000501,
                    "rounded path per-op counters disagree with raw window")
            require(r[10] == "true", "path qualified flag must be true")
            value = Window(n, c, w, alloc_op, checksum(r[11]), self.current)
            self.window((integer(r[1]), integer(r[2])), r[0], integer(r[3]), value, "sample")
        elif kind == "query" and line == (
            "boundary=real-villager-getters+packing+id-map+explicit-backend+predicate+list+"
            "post-predicate-cap-consumption"
        ):
            self.put(self.parities, "boundary", line)
        else:
            # Do not normalize away a prefix/control-code that hides a protocol record.
            require(not re.search(
                r'(?:sample[ ,]|summary,|parity,|calibrated,|calibration(?:-window)? |window |'
                r'family,width,|shape,java-baseline,|backend,mode,|(?:jni|ffm),\d,|'
                r'(?:APPROACH|FLEE|HOME|WATER|distance-clearance|packed-null-sections),|'
                r'checksum=|blackhole=|boundary=|java=|^(?:sample|summary|window|calibration)\b)', line),
                "unparsed or misplaced benchmark protocol record")
            if line:
                self.noise.append(self.current)

    def finish(self):
        self.current = f"{self.name}.log"
        expected = self.spec.keys()
        missing, extra = expected - self.windows.keys(), self.windows.keys() - expected
        if missing or extra:
            self.fail(f"formal key set mismatch missing={sorted(missing)!r} extra={sorted(extra)!r}")
        headers = {"sampler": [SAMPLER_HEADER], "query": [QUERY_HEADER, QUERY_SUMMARY],
                   "spawn": [SPAWN_HEADER], "path": [PATH_HEADER]}[self.spec.kind]
        if self.headers != headers:
            self.fail(f"header set/order mismatch: {self.headers!r}")
        if self.spec.kind != "path" and (len(self.banners) != 1 or len(self.ends) != 1):
            self.fail(f"expected one banner and terminal marker; got {len(self.banners)}/{len(self.ends)}")
        summary_keys = set(product(self.spec.shapes, self.spec.backends))
        if self.spec.kind != "path" and self.summaries.keys() != summary_keys:
            self.fail(f"summary keys mismatch missing={sorted(summary_keys - self.summaries.keys())!r}")
        if self.spec.kind == "query" and self.parities.keys() != set(self.spec.shapes) | {"boundary"}:
            self.fail("query parity key set incomplete")
        if self.spec.kind == "sampler" and len({v[0] for v in self.sampler_protocols.values()}) > 1:
            self.fail("mixed legacy and three-window sampler calibration protocols")
        start = 1 if self.spec.kind == "sampler" else 0
        for shape, round_id in product(self.spec.shapes, range(start, start + 9)):
            actual = tuple(b for s, b, r in self.windows if s == shape and r == round_id)
            expected_order = ordered_backends(self.spec, round_id)
            if actual != expected_order:
                self.fail(f"formal backend order mismatch {shape!r}/round={round_id}: "
                          f"expected={expected_order!r} actual={actual!r}")
        for shape, backend in sorted(summary_keys):
            try:
                self.check_shape(shape, backend)
            except ValueError as error:
                self.fail(f"{shape!r}/{backend}: {error}")

    def check_sampler_calibration(self, shape, backend, iterations):
        key = (shape, backend)
        require(self.calibrations.get(key) == iterations, "calibration iterations mismatch")
        protocol, printed_minimum, origin = self.sampler_protocols[key]
        records = [(candidate, window, value)
                   for (s, b, candidate, window), value in self.sampler_trials.items()
                   if (s, b) == key]
        if protocol == "legacy":
            require(not records, f"legacy summary has modern calibration windows: {origin}")
            return
        require(records, f"three-window summary missing calibration windows: {origin}")
        final_candidate = max(candidate for candidate, _, _ in records)
        require([(c, w) for c, w, _ in records] ==
                list(product(range(1, final_candidate + 1), range(1, 4))),
                f"sampler calibration candidates/windows incomplete or out of order: {origin}; "
                f"records={[v.origin for _, _, v in records]!r}")
        previous_iterations = 0
        for candidate in range(1, final_candidate + 1):
            values = [v for c, _, v in records if c == candidate]
            context = f"candidate={candidate} records={[v.origin for v in values]!r}"
            require(len({v.iterations for v in values}) == 1,
                    f"calibration iterations changed within candidate: {context}")
            require(values[0].iterations > previous_iterations,
                    f"calibration candidate iterations did not grow: {context}")
            previous_iterations = values[0].iterations
            require(len({v.checksum for v in values}) == 1,
                    f"calibration checksum changed within candidate: {context}")
            minimum = min(v.cpu for v in values)
            if candidate < final_candidate:
                require(minimum < 300_000_000,
                        f"calibration continued after successful candidate: {context}")
            else:
                require(minimum >= 300_000_000 and previous_iterations == iterations,
                        f"final calibration does not qualify/match formal iterations: {context}")
                require(abs(printed_minimum - minimum / 1_000_000) <= 0.00501,
                        f"calibration summary minimum disagrees with raw windows: {origin}; {context}")
                require(values[0].checksum == self.windows[(shape, backend, 1)].checksum,
                        f"final calibration/formal checksum mismatch: {context}")

    def check_shape(self, shape, backend):
        kind = self.spec.kind
        start = 1 if kind == "sampler" else 0
        values = [self.windows.get((shape, backend, r)) for r in range(start, start + 9)]
        require(all(v is not None for v in values), "missing formal windows")
        require(len({v.iterations for v in values}) == 1, "iterations changed within formal rounds")
        n = values[0].iterations
        if kind == "sampler":
            self.check_sampler_calibration(shape, backend, n)
        else:
            phases = ("warmup",) if kind == "query" else ("initial-warmup", "warmup")
            for phase in phases:
                require(all((shape, backend, phase, r) in self.warmups for r in range(5)),
                        f"missing five {phase} rounds")
                require(len({self.warmups[(shape, backend, phase, r)].iterations
                             for r in range(5)}) == 1, f"{phase} iterations changed")
            for phase in (("calibrate-before-warmup", "calibrate-after-warmup")
                          if kind == "query" else ("calibration",)):
                trials = [v for k, v in self.calibrations.items()
                          if len(k) == 4 and k[:3] == (shape, backend, phase)]
                rounds = [k[3] for k in self.calibrations
                          if len(k) == 4 and k[:3] == (shape, backend, phase)]
                require(rounds == list(range(len(trials))), f"noncontiguous {phase} rounds")
                require(trials and trials[-1].cpu >= 200_000_000, f"missing successful {phase}")
                if kind == "query":
                    proof = self.calibrations.get((shape, phase))
                    require(proof is not None, f"missing {phase} completion")
                    require(trials[-1].iterations == integer(proof["iterations"]),
                            f"{phase} completion iterations mismatch")
                if phase == "calibrate-after-warmup":
                    require(trials[-1].iterations == n, "final query calibration differs from samples")
            if kind in ("spawn", "path"):
                rounds = [k[3] for k in self.calibrations
                          if k[:3] == (shape, backend, "recalibration")]
                require(rounds == list(range(len(rounds))), "noncontiguous recalibration rounds")
                trials = [v for k, v in self.calibrations.items()
                          if k[:2] == (shape, backend)]
                require(trials[-1].cpu >= 200_000_000 and trials[-1].iterations == n,
                        "final calibration differs from formal samples")
        if kind != "query":
            require(len({v.checksum for v in values}) == 1, "fixed query-cycle checksum changed")
        if kind == "path":
            return
        summary = self.summaries.get((shape, backend))
        require(summary is not None, "missing summary")
        count, metrics, parity, last_hash, origin = summary
        require(count == n, f"summary iteration mismatch: {origin}")
        if kind == "query":
            require(parity == self.parities.get(shape), f"summary/query parity mismatch: {origin}")
        else:
            require(last_hash == values[-1].checksum, f"summary/timed checksum mismatch: {origin}")
            if n % 64 == 0:
                require(last_hash == repeated_cycle(parity, n // 64),
                        f"timed hash differs from repeated 64-query parity: {origin}")
            if kind == "sampler":
                for (s, b, _, _), trial in self.sampler_trials.items():
                    if (s, b) == (shape, backend) and trial.iterations % 64 == 0:
                        require(trial.checksum == repeated_cycle(parity, trial.iterations // 64),
                                f"calibration checksum differs from parity64: {trial.origin}")
        cpu = sorted(v.cpu / n for v in values)
        wall = sorted(v.wall / n for v in values)
        alloc = sorted(v.allocation_op for v in values)
        expected = (wall[4], wall[8], cpu[4], cpu[8], alloc[4])
        tolerances = (0.00501,) * 4 + ((0.00501,) if kind == "query" else (0.05001,))
        require(all(abs(a - b) <= tolerance for a, b, tolerance in zip(metrics, expected, tolerances)),
                f"summary percentiles disagree with all nine raw windows: {origin}")


def decode(data):
    if data.startswith((codecs.BOM_UTF16_LE, codecs.BOM_UTF16_BE)):
        return data.decode("utf-16", errors="strict")
    return data.decode("utf-8-sig", errors="strict")


def cross_checks(audits):
    errors, hashes, parities = [], {}, {}
    for audit in audits:
        for (shape, backend, _, _), value in audit.sampler_trials.items():
            key = ("sampler", shape, value.iterations, 0)
            previous = hashes.setdefault(key, value)
            if previous.checksum != value.checksum:
                errors.append(f"calibration equal-input/equal-iterations checksum mismatch: "
                              f"{previous.origin} vs {value.origin}")
        for (shape, backend, round_id), value in audit.windows.items():
            # Query changes the cycle's initial phase each round. Other families start at zero.
            seed = round_id if audit.spec.kind == "query" else 0
            key = (audit.spec.kind, shape, value.iterations, seed)
            previous = hashes.setdefault(key, value)
            if previous.checksum != value.checksum:
                errors.append(f"equal-input/equal-iterations checksum mismatch: {previous.origin} vs {value.origin}")
        for (shape, backend), summary in audit.summaries.items():
            key = (audit.spec.kind, shape)
            parity, origin = summary[2], summary[4]
            previous = parities.setdefault(key, (parity, origin))
            if previous[0] != parity:
                errors.append(f"64-query backend/order parity mismatch: {previous[1]} vs {origin}")
        if audit.spec.kind == "query":
            for shape, round_id in product(audit.spec.shapes, range(9)):
                values = [audit.windows.get((shape, b, round_id)) for b in audit.spec.backends]
                if all(v is not None for v in values) and len({v.iterations for v in values}) != 1:
                    errors.append(f"{audit.name}: query common iterations differ: {shape!r}/{round_id}")
    return errors


def statistics_report(audits):
    groups = defaultdict(dict)
    for audit in audits:
        for shape, backend in product(audit.spec.shapes, audit.spec.backends):
            values = [v for (s, b, _), v in audit.windows.items() if s == shape and b == backend]
            groups[(audit.spec.kind, audit.spec.order, shape)][backend] = {
                "iterations": values[0].iterations,
                "cpuP50NsOp": statistics.median(v.cpu / v.iterations for v in values),
                "allocationP50BytesOp": statistics.median(v.allocation_op for v in values),
                "wallP50NsOp": statistics.median(v.wall / v.iterations for v in values),
                "cpuWindowMinNs": min(v.cpu for v in values),
                "wallWindowMaxNs": max(v.wall for v in values),
                "windows": len(values),
            }
    result = []
    for (kind, order, shape), backends in sorted(groups.items()):
        ffm, jni = ("ffm", "jni") if kind == "path" else ("FFM", "JNI")
        ratio = {"FFM/JNI": backends[ffm]["cpuP50NsOp"] / backends[jni]["cpuP50NsOp"]}
        java = [b for b in backends if b not in (ffm, jni)]
        for baseline in java:
            for label, backend in (("FFM", ffm), ("JNI", jni)):
                ratio[f"{label}/{baseline}"] = (
                    backends[backend]["cpuP50NsOp"] / backends[baseline]["cpuP50NsOp"])
        result.append({"family": kind, "order": order, "shape": shape,
                       "backends": backends, "cpuP50Ratios": ratio})
    return result


def read_evidence_json(path, fingerprints):
    def unique_object(pairs):
        result = {}
        for key, value in pairs:
            require(key not in result, f"duplicate evidence key {key!r}")
            result[key] = value
        return result

    raw = path.read_bytes()
    value = json.loads(raw.decode("utf-8-sig"), object_pairs_hook=unique_object)
    require(isinstance(value, dict), f"{path.name} must be a JSON object")
    fingerprints[path.name] = {"sha256": hashlib.sha256(raw).hexdigest(), "bytes": len(raw)}
    return value


def verify_execution(root, completion, matrix, logs, prefix, fingerprints):
    require(completion.resolve() == (root / "completion.json").resolve(),
            "--completion must name this run's completion.json, not observed or external exit codes")
    codes = read_evidence_json(completion, fingerprints)
    require(codes.keys() == matrix.keys(), "completion must map exactly all 28 log stems")
    require(all(type(v) is int for v in codes.values()), "exit codes must be integers")
    require(all(v == 0 for v in codes.values()), "completion contains a nonzero child exit")
    result = read_evidence_json(root / "run-result.json", fingerprints)
    require(result.get("success") is True and "failure" in result and result["failure"] is None,
            "run-result must report successful final input verification")
    require(type(result.get("completedChildren")) is int and result["completedChildren"] == 28,
            "run-result must report exactly 28 completed children")
    inputs = read_evidence_json(root / "inputs.json", fingerprints)
    require(inputs.get("prefix") == prefix, "inputs prefix mismatch")
    for key, expected in (("expectedProcesses", 28), ("expectedFormalWindows", 4464),
                          ("minimumCpuNs", MIN_CPU), ("maximumWallNs", MAX_WALL)):
        require(type(inputs.get(key)) is int and inputs[key] == expected,
                f"inputs {key} mismatch")
    artifacts = inputs.get("artifacts")
    require(isinstance(artifacts, list) and bool(artifacts), "inputs needs artifact fingerprints")
    paths = set()
    for artifact in artifacts:
        require(isinstance(artifact, dict), "artifact must be an object")
        path, digest = artifact.get("path"), artifact.get("sha256")
        require(isinstance(path, str) and bool(path), "artifact path must be nonempty")
        require(path.casefold() not in paths, f"duplicate artifact path {path!r}")
        paths.add(path.casefold())
        require(isinstance(digest, str) and re.fullmatch(r"[0-9a-fA-F]{64}", digest) is not None,
                f"invalid artifact SHA256: {path}")
    libraries = inputs.get("libraries")
    require(isinstance(libraries, list) and bool(libraries), "inputs needs library inventory")
    require(all(isinstance(path, str) and path.casefold() in paths for path in libraries),
            "library inventory must be covered by artifact fingerprints")
    require(logs.keys() == matrix.keys(), "execution evidence requires all parsed log hashes")
    for name in sorted(matrix):
        child = read_evidence_json(root / f"{name}.result.json", fingerprints)
        require(child.get("name") == name, f"child name mismatch: {name}")
        require(type(child.get("exitCode")) is int and child["exitCode"] == codes[name],
                f"child exit mismatch: {name}")
        require("launchError" in child and child["launchError"] is None,
                f"child launch error or missing field: {name}")
        digest = child.get("logSha256")
        require(isinstance(digest, str) and digest.casefold() == logs[name]["sha256"],
                f"child log SHA256 mismatch: {name}")


def audit_directory(root, completion=None, prefix=DEFAULT_PREFIX):
    matrix = expected_matrix(prefix)
    errors, audits, fingerprints = [], [], {}
    found = {p.stem: p for p in root.glob(f"{prefix}-*.log")}
    if found.keys() != matrix.keys():
        errors.append(f"file set mismatch missing={sorted(matrix.keys() - found.keys())!r} "
                      f"extra={sorted(found.keys() - matrix.keys())!r}")
    for name in sorted(matrix.keys() & found.keys()):
        path = found[name]
        try:
            before = path.stat()
            raw = path.read_bytes()
            after = path.stat()
            require((before.st_size, before.st_mtime_ns) == (after.st_size, after.st_mtime_ns),
                    "log changed while reading; retry after runner completion")
            text = decode(raw)
            require(text.endswith("\n"), "unterminated last line; possibly still running")
            audit = LogAudit(name, matrix[name]).parse(text)
            audits.append(audit)
            errors.extend(audit.errors)
            fingerprints[name] = {"sha256": hashlib.sha256(raw).hexdigest(), "bytes": len(raw),
                                  "mtimeNs": after.st_mtime_ns}
        except (OSError, UnicodeError, ValueError) as error:
            errors.append(f"{path}: {error!r}")
    errors.extend(cross_checks(audits))
    count = sum(len(a.windows) for a in audits)
    if count != 4464:
        errors.append(f"formal window count expected=4464 actual={count}")
    for name, fingerprint in fingerprints.items():
        try:
            stat = found[name].stat()
            require((stat.st_size, stat.st_mtime_ns) == (fingerprint["bytes"], fingerprint["mtimeNs"]),
                    "log changed during audit")
        except (OSError, ValueError) as error:
            errors.append(f"{found[name]}: {error!r}")
    execution = "unknown"
    execution_errors = []
    evidence = {}
    if completion is not None:
        try:
            verify_execution(root, completion, matrix, fingerprints, prefix, evidence)
            execution = "exit-zero-reported"
        except (OSError, UnicodeError, ValueError) as error:
            execution_errors.append(f"{completion}: {error!r}")
            execution = "invalid-evidence"
    limitations = [
        "No exit status is embedded in child logs. Last sample/summary never proves exit zero.",
        "Runner manifests and child log hashes must agree; they are local evidence, not signed attestation.",
        "Without completion evidence executionStatus is unknown: data audit is retained, "
        "but statistics are withheld and the audit exits nonzero.",
        "Path allocation is rounded to 0.001 B/op; raw allocated-byte totals are not logged.",
        "Logged parity covers runtime assertions. Per-query hashes are absent: partial-cycle "
        "checksums cannot be independently reconstructed; unequal iteration totals are never compared.",
        "Path has no logged parity64 hash; equal-iteration hashes and in-benchmark direct JNI "
        "reference assertions are checked, without claiming an independent result reconstruction.",
        "Artifact bytes at execution time rely on the runner's initial snapshot and final verification. "
        "This audit does not rehash current artifact paths after subsequent builds.",
        "No production selector hit, full world workload, or gate benefit is established.",
        "Sampler warmup windows are not logged. No claim of auditing their counters is made.",
    ]
    report = {
        "dataAudit": "failed" if errors else "passed",
        "executionStatus": execution,
        "prefix": prefix,
        "expectedJvms": 28, "expectedFormalWindows": 4464,
        "parsedJvms": len(audits), "parsedFormalWindows": count,
        "parsedSamplerCalibrationWindows": sum(len(a.sampler_trials) for a in audits),
        "samplerCalibrationProtocols": {
            a.name: sorted({v[0] for v in a.sampler_protocols.values()})
            for a in audits if a.spec.kind == "sampler"},
        "errors": errors, "executionErrors": execution_errors,
        "limitations": limitations, "logs": fingerprints, "executionEvidence": evidence,
        "unparsedNonProtocolLines": {a.name: a.noise for a in audits if a.noise},
        "statistics": statistics_report(audits) if not errors and not execution_errors
                      and execution == "exit-zero-reported" else [],
    }
    return report


def print_text(report):
    print(f"prefix={report['prefix']} dataAudit={report['dataAudit']} "
          f"executionStatus={report['executionStatus']} "
          f"JVM={report['parsedJvms']}/28 formalWindows={report['parsedFormalWindows']}/4464")
    for message in report["limitations"]:
        print(f"LIMIT: {message}")
    for error in report["errors"] + report["executionErrors"]:
        print(error, file=sys.stderr)
    writer = csv.writer(sys.stdout, lineterminator="\n")
    if report["statistics"]:
        writer.writerow(("family", "order", "shape", "backend", "iterations", "cpu-p50-ns/op",
                         "alloc-p50-B/op", "wall-p50-ns/op", "cpu-window-min-ns", "wall-window-max-ns"))
    for row in report["statistics"]:
        for backend, metrics in row["backends"].items():
            writer.writerow((row["family"], row["order"], repr(row["shape"]), backend,
                             metrics["iterations"], f"{metrics['cpuP50NsOp']:.6f}",
                             f"{metrics['allocationP50BytesOp']:.6f}", f"{metrics['wallP50NsOp']:.6f}",
                             metrics["cpuWindowMinNs"], metrics["wallWindowMaxNs"]))
        print("RATIOS " + json.dumps({k: row[k] for k in ("family", "order", "shape", "cpuP50Ratios")}))


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--reports-dir", type=Path, default=Path(__file__).resolve().parents[2]
                        / "build/reports/leaf-lattice-java25-20261212")
    parser.add_argument("--prefix", type=log_prefix, default=DEFAULT_PREFIX,
                        help="exact batch filename prefix (default: %(default)s)")
    parser.add_argument("--completion", type=Path,
                        help="runner completion.json beside inputs/run-result/child result manifests")
    parser.add_argument("--json", action="store_true", help="emit complete report to stdout as JSON")
    parser.add_argument("--expected", action="store_true", help="print exact expected formal keys; read no logs")
    args = parser.parse_args(argv)
    if args.expected:
        print(json.dumps({name: {"kind": spec.kind, "order": spec.order,
                                "formalWindows": len(spec.keys()), "keys": sorted(spec.keys())}
                          for name, spec in expected_matrix(args.prefix).items()}, indent=2))
        return 0
    report = audit_directory(args.reports_dir, args.completion, args.prefix)
    if args.json:
        print(json.dumps(report, indent=2, allow_nan=False))
    else:
        print_text(report)
    # Data completeness alone cannot establish successful execution of the matrix.
    return 1 if (report["errors"] or report["executionErrors"]
                 or report["executionStatus"] != "exit-zero-reported") else 0


if __name__ == "__main__":
    sys.exit(main())
