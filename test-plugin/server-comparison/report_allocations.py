"""Report Server thread JFR allocation and execution samples for the diagnostic A/B batch."""
import argparse
from collections import Counter
import json
from pathlib import Path
import re
import subprocess


EVENT_WEIGHTS = {
    "jdk.ObjectAllocationInNewTLAB": "tlabSize",
    "jdk.ObjectAllocationOutsideTLAB": "allocationSize",
    "jdk.ObjectAllocationSample": "weight",
    "jdk.ExecutionSample": None,
}
HIDDEN_CLASS_SUFFIX = re.compile(r"[/.]0x[0-9a-fA-F]+$")


def class_name(name):
    return HIDDEN_CLASS_SUFFIX.sub("", name).replace("/", ".")


def stack_key(event, include_class):
    trace = event.get("stackTrace") or {}
    methods = []
    for frame in trace.get("frames", []):
        method = frame["method"]
        methods.append(class_name(method["type"]["name"]) + "." + method["name"])
    object_class = event.get("objectClass")
    name = class_name(object_class["name"]) if include_class and object_class else None
    return name, tuple(methods)


def read_counts(jfr, recording):
    print_result = subprocess.run([str(jfr), "print", "--json", "--stack-depth", "32",
                                   "--events", ",".join(EVENT_WEIGHTS), str(recording)],
                                  stdout=subprocess.PIPE, check=True)
    counts = {kind: Counter() for kind in EVENT_WEIGHTS}
    events = json.loads(print_result.stdout)["recording"]["events"]
    for event in events:
        kind = event["type"]
        values = event["values"]
        execution = kind == "jdk.ExecutionSample"
        thread = values.get("sampledThread" if execution else "eventThread") or {}
        if thread.get("javaName") != "Server thread":
            continue
        field = EVENT_WEIGHTS[kind]
        counts[kind][stack_key(values, not execution)] += values[field] if field else 1
    return counts


def stack_group(stack):
    for method in stack:
        if "NativeGoalQuerySupport" in method or "NativeEntityQuery" in method or "AnimalCandidateQuerySupport" in method:
            return "native sensor/query marshalling"
        if any(token in method for token in (".network.", ".netty.", "ServerEntity.send", ".Connection.send")):
            return "network send"
        if any(token in method for token in ("EquipmentWorkload", "EquipmentChanges", "EquipmentSlot", ".equipment.")):
            return "item stack/equipment mutation"
        if any(token in method for token in (".ai.behavior.", ".ai.sensing.", ".ai.Brain", ".ai.village.")):
            return "Brain/Behavior/Sensing"
    return "other"


def grouped(counts):
    totals = Counter()
    for (_, stack), weight in counts.items():
        totals[stack_group(stack)] += weight
    return totals


def as_markdown(stable, churn, limit):
    lines = ["# Server thread JFR allocation diagnosis", "",
             "Only the JFR A/B diagnostic batch is represented here. TLAB refill bytes are weights,",
             "not bytes allocated by the triggering object. Allocation samples are a separate",
             "weighted estimate. Outside-TLAB bytes are event allocation sizes. CPU samples are counts.",
             "Stack keys omit the per-JVM address suffix of hidden classes."]
    for mode, pair in (("stable", stable), ("churn", churn)):
        lines += ["", f"## {mode}"]
        for kind in EVENT_WEIGHTS:
            a, b = (counts[kind] for counts in pair)
            ga, gb = grouped(a), grouped(b)
            lines += ["", f"### {kind}", "", "| Group | A | B | B − A |", "| --- | ---: | ---: | ---: |"]
            lines.append(f"| All Server thread stacks | {a.total():,} | {b.total():,} | {b.total() - a.total():+,} |")
            for group in sorted(ga.keys() | gb.keys(), key=lambda g: gb[g] - ga[g], reverse=True):
                lines.append(f"| {group} | {ga[group]:,} | {gb[group]:,} | {gb[group] - ga[group]:+,} |")
            lines += ["", "| Object class and innermost stack frames | A | B | B − A |", "| --- | ---: | ---: | ---: |"]
            order = sorted(a.keys() | b.keys(), key=lambda key: abs(b[key] - a[key]), reverse=True)
            for key in order[:limit]:
                name, stack = key
                detail = " ← ".join(stack[:12]) or "(no stack)"
                if name:
                    detail = name + " · " + detail
                lines.append(f"| `{detail}` | {a[key]:,} | {b[key]:,} | {b[key] - a[key]:+,} |")
    return "\n".join(lines) + "\n"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("batch", type=Path)
    parser.add_argument("--top", type=int, default=15)
    parser.add_argument("--output", type=Path)
    args = parser.parse_args()
    batch = args.batch.resolve(strict=True)
    protocol = json.loads((batch / "protocol.json").read_text(encoding="utf-8"))
    if protocol.get("allocationProfile") is not True or protocol["orders"] != ["AB"]:
        parser.error("expected a single A/B allocation-profile batch")
    provenance = json.loads((batch.parent / "provenance.json").read_text(encoding="utf-8"))
    jfr = Path(provenance["javaHome"]) / "bin/jfr.exe"
    for variant in "AB":
        result = json.loads((batch / f"block-01-{variant}" / "result.json").read_text(encoding="utf-8"))
        if result["completed"] is not True:
            parser.error(f"incomplete diagnostic run: {variant}")
    results = [[read_counts(jfr, batch / f"block-01-{variant}" / f"{mode}.jfr") for variant in "AB"]
               for mode in ("stable", "churn")]
    output = args.output if args.output is not None else batch / "allocation-stacks.md"
    with output.open("x", encoding="utf-8") as report:
        report.write(as_markdown(*results, args.top))


if __name__ == "__main__":
    main()
