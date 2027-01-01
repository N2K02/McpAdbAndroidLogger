import unittest
import native_profile as np


class NativeProfileTest(unittest.TestCase):
    def test_cpu_stat_with_spaces_and_closing_parentheses(self):
        # fields after comm: state, 10 dummy fields, utime, stime.
        row = "13 (synthetic ) process) S " + "0 " * 10 + "32 7 0"
        self.assertEqual(np.cpu_ticks(row), 39)
        self.assertIsNone(np.cpu_ticks("permission denied"))
        self.assertIsNone(np.cpu_ticks("13 (bad) S 0"))

    def test_delta_requires_same_live_process_and_monotonic_cpu(self):
        def sample(pid, ticks):
            return {"pid": pid, "cpu_ticks": ticks}
        self.assertEqual(np.delta(sample("2", 100), sample("2", 104)), 4)
        for a, b in [(sample("2", 100), sample("3", 104)), (sample("2", 100), sample("2", 90)),
                     (sample(None, 10), sample(None, 20)), (sample("2", None), sample("2", 1))]:
            self.assertIsNone(np.delta(a, b))
