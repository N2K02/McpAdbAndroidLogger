import unittest
from xml.etree.ElementTree import Element
from unittest.mock import patch
import urllib.error

import reliability_smoke as smoke


def node(text, box):
    x1, y1, x2, y2 = box
    return Element("node", {"text": text, "bounds": f"[{x1},{y1}][{x2},{y2}]"})


class ReliabilityContracts(unittest.TestCase):
    def test_layout_detects_duplicate_header_and_overlap(self):
        tree = [node("Home", (20, 40, 120, 100)),
                node("MCP Logger", (600, 45, 750, 90))]
        tree.extend(node(label, (i * 180 + 10, 1550, i * 180 + 150, 1600))
                    for i, label in enumerate(smoke.NAV))
        smoke.layout(tree, "Home", 1000, 1800)
        with self.assertRaises(AssertionError):
            smoke.layout(tree + [node("Home", (200, 40, 300, 100))], "Home", 1000, 1800)
        tree[1] = node("MCP Logger", (80, 45, 250, 90))
        with self.assertRaises(AssertionError):
            smoke.layout(tree, "Home", 1000, 1800)

    def test_service_record_requires_active_record_not_history(self):
        pkg = "dev.n2k02.mcplogger"
        record = "  * ServiceRecord{abc u0 dev.n2k02.mcplogger/.core.LogMonitorService}"
        self.assertEqual(smoke.service_count(record, pkg), 1)
        self.assertEqual(smoke.service_count("recent ServiceRecord{abc " + pkg +
                                           "/.core.LogMonitorService}", pkg), 0)
        self.assertEqual(smoke.service_count(record + "\n" + record, pkg), 2)

    def test_job_history_is_not_active(self):
        pkg = "dev.n2k02.mcplogger"
        self.assertFalse(smoke.active_jobs("  Active jobs:\n    (none)\n  History:\n    " +
                                           pkg + "/.Worker", pkg))
        self.assertTrue(smoke.active_jobs("  Active jobs:\n    " + pkg +
                                          "/.Worker\n  History:", pkg))
        self.assertIsNone(smoke.active_jobs("unknown format", pkg))

    @patch("reliability_smoke.urllib.request.urlopen")
    def test_http_error_never_means_stopped(self, request):
        request.side_effect = urllib.error.HTTPError(smoke.BASE, 401, "Unauthorized", None, None)
        self.assertEqual(smoke.probe(), "other")
        request.side_effect = urllib.error.URLError("connection refused")
        self.assertEqual(smoke.probe(), "closed")


if __name__ == "__main__":
    unittest.main()
