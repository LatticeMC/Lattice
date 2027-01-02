import json
from pathlib import Path
import tempfile
import unittest

import fluid_workload as fluid


class FluidWorkloadTest(unittest.TestCase):
    def test_pack_is_local_exact_and_cannot_overwrite_existing_pack(self):
        with tempfile.TemporaryDirectory() as temporary:
            directory = Path(temporary)
            fluid.install_predicate(directory)
            pack = directory / "world/datapacks/lattice-fluid-probe"
            metadata = json.loads((pack / "pack.mcmeta").read_text(encoding="utf-8"))
            self.assertEqual([94, 1], metadata["pack"]["min_format"])
            predicate = json.loads((pack / "data/lattice_fluid_probe/predicate/in_water.json").read_text(encoding="utf-8"))
            self.assertEqual(dict(condition="minecraft:entity_properties", entity="this",
                                  predicate=dict(flags=dict(is_in_water=True))), predicate)
            with self.assertRaises(FileExistsError):
                fluid.install_predicate(directory)

    def test_fill_volume_order_and_failures(self):
        calls = []
        def command(value):
            calls.append(value)
            return "lattice-fluid-probe" if "datapack" in value else "Successfully filled"
        prepared = fluid.prepare(command)
        self.assertEqual(8, len(prepared["fills"]))
        self.assertEqual(1536, prepared["minimumWet"])
        for value in calls[1:]:
            fields = value.split()
            x1, y1, z1, x2, y2, z2 = map(int, fields[1:7])
            self.assertEqual(24576, (x2-x1+1)*(y2-y1+1)*(z2-z1+1))
            self.assertTrue(value.endswith("minecraft:water[level=0] replace minecraft:air"))
        with self.assertRaisesRegex(RuntimeError, "not enabled"):
            fluid.prepare(lambda value: "missing")
        with self.assertRaisesRegex(RuntimeError, "preparation failed"):
            fluid.prepare(lambda value: "lattice-fluid-probe" if "datapack" in value else "error")

    def test_census_reads_real_predicate_without_per_entity_output(self):
        calls = []
        def command(value):
            calls.append(value)
            if "time query" in value:
                return "The time is 1000"
            return "Test passed. Count: " + ("500" if "predicate=" in value else "768")
        result = fluid.capture(command)
        self.assertEqual(3072, result["total"])
        self.assertEqual(2000, result["wet"])
        self.assertEqual(10, len(calls))
        self.assertEqual(4, sum("predicate=lattice_fluid_probe:in_water" in value for value in calls))
        self.assertTrue(all(" run " not in value and " as " not in value for value in calls))

    def test_census_rejects_low_wet_wrong_total_and_unexpected_reply(self):
        for total, wet in ((768, 0), (768, 383), (767, 768), (768, 769), (700, 700)):
            def command(value):
                return ("The time is 1" if "time query" in value else
                        "Test passed. Count: " + str(wet if "predicate=" in value else total))
            with self.subTest(total=total, wet=wet), self.assertRaisesRegex(RuntimeError, "census failed"):
                fluid.capture(command)
        with self.assertRaisesRegex(RuntimeError, "Unexpected"):
            fluid.capture(lambda value: "unexpected")

    def test_census_accepts_only_recorded_vanilla_count_format(self):
        for reply in ("Test passed, count: 768", "Test passed. Count: -1",
                      "Test passed. Count: 768\ntruncated", "Test failed. Count: 768"):
            with self.subTest(reply=reply), self.assertRaisesRegex(RuntimeError, "Unexpected"):
                fluid.capture(lambda value: reply)

        def command(value):
            if "time query" in value:
                return "The time is 1"
            return "Test failed" if "predicate=" in value else "Test passed. Count: 768"
        with self.assertRaisesRegex(RuntimeError, '"wet": 0'):
            fluid.capture(command)


if __name__ == "__main__":
    unittest.main()
