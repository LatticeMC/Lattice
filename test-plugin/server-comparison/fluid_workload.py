"""通用实服场景的可选涉水夹具，计数命令只在测量窗口之外执行。"""

import json
import re


KINDS = ("cow", "sheep", "pig", "chicken")
PREDICATE = "lattice_fluid_probe:in_water"


def install_predicate(directory):
    pack = directory / "world/datapacks/lattice-fluid-probe"
    (pack / "data/lattice_fluid_probe/predicate").mkdir(parents=True, exist_ok=False)
    metadata = dict(pack=dict(description="Lattice fluid workload census",
                              min_format=[94, 1], max_format=[94, 1]))
    condition = dict(condition="minecraft:entity_properties", entity="this",
                     predicate=dict(flags=dict(is_in_water=True)))
    for path, value in ((pack / "pack.mcmeta", metadata),
                        (pack / "data/lattice_fluid_probe/predicate/in_water.json", condition)):
        with path.open("x", encoding="utf-8") as stream:
            json.dump(value, stream, indent=2)


def prepare(command):
    enabled = command("minecraft:datapack list enabled")
    if "lattice-fluid-probe" not in enabled:
        raise RuntimeError("Fluid census predicate data pack is not enabled")
    replies = []
    for minimum in range(-128, 128, 32):
        # Preserve saved POI geometry and the original spawn positions. Each fill is 24576 blocks.
        value = (f"minecraft:fill {minimum} -60 -128 {minimum + 31} -58 127 "
                 "minecraft:water[level=0] replace minecraft:air")
        reply = command(value)
        if "Successfully filled" not in reply and "No blocks were filled" not in reply:
            raise RuntimeError("Fluid basin preparation failed: " + reply)
        replies.append(reply)
    return dict(enabled=enabled, fills=replies, bottomY=-60, topY=-58, minimumWet=1536,
                note="Water replaces air after animal spawn. Original POI geometry remains; normal water updates can remove beds and create drops.")


def capture(command, expected_count=3072, minimum_wet=1536):
    before = command("minecraft:time query gametime")
    counts = {}
    for kind in KINDS:
        selector = f"@e[type=minecraft:{kind},x=-128,y=-64,z=-128,dx=255,dy=383,dz=255]"
        # Terminal 'if entity' returns the number of matches once, keeping the RCON reply bounded.
        total = command("minecraft:execute if entity " + selector)
        wet = command("minecraft:execute if entity " + selector[:-1] + f",predicate={PREDICATE}]")
        def count(reply):
            match = re.fullmatch(r"Test passed\. Count: (\d+)\s*", reply)
            if match:
                return int(match.group(1))
            if reply.strip() == "Test failed":
                return 0
            raise RuntimeError("Unexpected fluid census reply: " + reply)
        counts[kind] = dict(total=count(total), wet=count(wet))
    after = command("minecraft:time query gametime")
    total = sum(row["total"] for row in counts.values())
    wet = sum(row["wet"] for row in counts.values())
    result = dict(total=total, wet=wet, byType=counts, gameTimeBefore=before, gameTimeAfter=after,
                  expectedCount=expected_count, minimumWet=minimum_wet,
                  predicate=PREDICATE, source="EntityFlagsPredicate.is_in_water reads Entity.isInWater")
    if (total != expected_count or any(row["total"] != expected_count // 4 for row in counts.values())
            or wet < minimum_wet or any(row["wet"] > row["total"] for row in counts.values())):
        raise RuntimeError("Fluid workload census failed: " + json.dumps(result, sort_keys=True))
    return result
