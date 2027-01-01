import unittest

from run_mixed_pilot import arrival_report, capture_livestock, working_population


class LivestockCaptureTest(unittest.TestCase):
    def test_valid_population_only_reads_census(self):
        calls = []

        def command(value):
            calls.append(value)
            return "entitystress census valid=true live=768 entityChunksTarget=768"

        census, diagnostics = capture_livestock(command)
        self.assertEqual("768", census["live"])
        self.assertEqual({}, diagnostics)
        self.assertEqual(["entitystress census"], calls)

    def test_invalid_or_incomplete_population_captures_positions_without_hiding_failure(self):
        for reply in ("valid=false live=768 entityChunksTarget=767", "valid=true live=767", "failure=no_prepared_batch"):
            calls = []

            def command(value):
                calls.append(value)
                return reply if value == "entitystress census" else "positions for " + value

            census, diagnostics = capture_livestock(command)
            self.assertFalse(census.get("valid") == "true" and census.get("live") == "768")
            self.assertEqual(["cow", "sheep", "pig", "chicken"], list(diagnostics))
            self.assertEqual(5, len(calls))
            for kind, value in diagnostics.items():
                self.assertIn("type=minecraft:" + kind, value)
                self.assertIn("unless entity @s[x=-127,y=-64,z=-127,dx=253,dy=383,dz=253]", value)
                self.assertTrue(value.endswith("run data get entity @s Pos"))

    def test_inset_selector_retains_bounding_boxes_whose_centers_just_cross_the_boundary(self):
        # Entity selectors intersect AABBs. Census instead checks the center's chunk.
        def intersects_inner(x, z, half_width):
            return (x + half_width > -127 and x - half_width < 127
                    and z + half_width > -127 and z - half_width < 127)

        for half_width in (0.2, 0.45):
            for x, z in ((128, 0), (128.1, 0), (-128.1, 0), (0, 128.1),
                         (0, -128.1), (128.1, -128.1)):
                self.assertFalse(intersects_inner(x, z, half_width))
            self.assertTrue(intersects_inner(0, 0, half_width))

    def test_diagnostic_command_errors_are_not_suppressed(self):
        def command(value):
            if value == "entitystress census":
                return "valid=false live=768"
            raise RuntimeError("RCON unavailable")

        with self.assertRaisesRegex(RuntimeError, "RCON unavailable"):
            capture_livestock(command)


class WorkingPopulationTest(unittest.TestCase):
    def test_rejects_sleeping_villagers_even_when_phase_is_work(self):
        census = dict(phase="work", ai="2000", entityTicking="2000", activityWork="0", sleeping="1999")
        self.assertFalse(working_population(census))
        self.assertFalse(working_population(dict(census, activityWork="1799", sleeping="0")))
        self.assertTrue(working_population(dict(census, activityWork="1800", sleeping="0")))
        self.assertFalse(working_population(dict(census, activityWork="1800", entityTicking="1999", sleeping="0")))


def arrival(x, z, chunk_nanos, entity_nanos):
    return dict(chunkX=x, chunkZ=z, chunkNanos=chunk_nanos, entityNanos=entity_nanos)


class ArrivalReportTest(unittest.TestCase):
    def test_selects_requested_destinations_and_preserves_missing_packets(self):
        bots = [dict(name="Explorer", arrivals=[
            arrival(0, 0, 12_000_000, 18_000_000),
            arrival(-2, 5, 800_000_000, -1),
            arrival(16, 5, -1, 200_000_000),
            arrival(32, 5, 600_000_000, 400_000_000),
        ])]
        result = arrival_report(bots, {"Explorer": [(-2, 5), (16, 5), (32, 5)]})
        self.assertEqual(3, result["expected"])
        self.assertEqual(dict(count=2, p50=600, p99=800, maximum=800), result["targetChunkMs"])
        self.assertEqual(dict(count=2, p50=200, p99=400, maximum=400), result["nearbyEntityMs"])

    def test_requires_receipt_of_each_requested_teleport(self):
        with self.assertRaisesRegex(RuntimeError, "did not receive teleport to chunk 1, 2"):
            arrival_report([dict(name="Explorer", arrivals=[])], {"Explorer": [(1, 2)]})


if __name__ == "__main__":
    unittest.main()
