"""Regression coverage for matching start conditions without inferred repair claims."""
import json
from pathlib import Path
import unittest

from compare_cold_starts import compare


class ColdStartComparisonTest(unittest.TestCase):
    def test_baseline_requires_comparable_temperature_and_declared_assistance(self):
        path = Path(__file__).parents[1] / "test-data" / "cold-start-before-c2i-2026-12-06.json"
        baseline = json.loads(path.read_text(encoding="utf-8"))
        self.assertEqual(["FAILED", "FAILED", "SUCCESS"], [row["outcome"] for row in baseline["attempts"]])
        after = {**baseline["attempts"][0], "rail_b0_8_bar_range": [200, 220]}
        warm = {**after, "coolant_c": 55}
        matched, hot = compare(baseline, [after, warm], 3, "no")
        self.assertEqual([100, 90], [row["cranking_max_rail_change_bar"]
                                     for row in matched["matched_temperature_and_aid"]])
        self.assertEqual([], hot["same_temperature_baseline"])
        self.assertEqual([], compare(baseline, [after], 3, "unknown")[0]["matched_temperature_and_aid"])
