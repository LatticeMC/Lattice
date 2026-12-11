import unittest

from report_allocations import stack_key


class StackKeyTest(unittest.TestCase):
    def test_hidden_class_addresses_do_not_split_identical_stacks(self):
        def event(frame_owner, allocated_type):
            return {
                "objectClass": {"name": allocated_type},
                "stackTrace": {"frames": [{"method": {"type": {"name": frame_owner}, "name": "accept"}}]},
            }

        a = event("net/minecraft/PoiScan$$Lambda.0x00a0", "net/minecraft/Task$$Lambda/0x00b")
        b = event("net/minecraft/PoiScan$$Lambda/0x00B0", "net/minecraft/Task$$Lambda.0x00c")
        self.assertEqual(stack_key(a, True), stack_key(b, True))
        self.assertEqual(
            ("net.minecraft.Task$$Lambda", ("net.minecraft.PoiScan$$Lambda.accept",)),
            stack_key(a, True),
        )
        self.assertNotEqual(stack_key(a, True), stack_key(event("net/minecraft/AnotherScan$$Lambda.0x00a0",
                                                               "net/minecraft/Task$$Lambda/0x00b"), True))
