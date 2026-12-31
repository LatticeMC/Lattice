import unittest

from run_mixed_pilot import arrival_report, working_population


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
