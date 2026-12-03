import json
from pathlib import Path
import tempfile
import unittest
import zipfile
from datetime import datetime, timedelta, timezone

from analyze_start_attempts import OEM_DECODER, analyze
from rexton_data.sessions import events


START = datetime(2026, 12, 1, tzinfo=timezone.utc)


def timestamp(seconds):
    return (START + timedelta(seconds=seconds)).isoformat()


def reading(seconds, value, metric="rpm", epoch=2, **overrides):
    return {"type": "kwp_reading", "metric_id": metric, "value": value,
            "timestamp": timestamp(seconds), "response_received_monotonic_ns": round(seconds * 1e9),
            "connection_epoch": epoch, "status": "CANDIDATE_VALUE", "decoder_id": OEM_DECODER, **overrides}


def dtc(seconds, raw, epoch=2):
    return {"type": "dtc_result", "timestamp": timestamp(seconds), "connection_epoch": epoch,
            "command": "1802FF00", "status": "LIST_RECEIVED", "raw_hex": raw}


def document(rows):
    return analyze(("sample.json", row) for row in rows)["sessions"][0]


class StartAttemptsTest(unittest.TestCase):
    def test_success_reports_observed_values_and_raw_verified_dtc_context(self):
        rows = [
            {"type": "session_start", "session_id": "test", "data_source": "synthetic", "app_version": "0.8.9"},
            {"type": "cold_start_begin"},
            dtc(-0.2, "82F1105800DB"),
            reading(-0.1, -4, "coolant"), reading(-0.05, 12.4, "voltage"),
            reading(0, 0), reading(0.35, 96), reading(0.5, 9.8, "voltage"),
            reading(0.8, 160), reading(0.9, 10.1, "voltage"), reading(1.2, 864),
            dtc(1.4, "85F110580112354000"), dtc(1.5, "85F110580112354066"),
            reading(1.7, 896), reading(2.2, 896),
            {"type": "cold_start_end"},
        ]
        result = document(rows)
        self.assertEqual({"cold_start_begin": 1, "cold_start_end": 1}, result["start_capture_events"])
        attempt, = result["attempts"]
        self.assertEqual("test:1", attempt["start_id"])
        self.assertEqual("SUCCESS", attempt["outcome"])
        self.assertEqual(-4, attempt["temperature_before"]["coolant"]["value"])
        self.assertEqual(128, attempt["cranking_rpm"]["median_observed"])
        self.assertEqual(2.6, attempt["voltage"]["baseline_minus_minimum_observed"])
        self.assertEqual("monotonic", attempt["cranking_rpm"]["quality"]["interval_clock"])
        self.assertEqual([], attempt["dtc"]["before"]["codes"])
        self.assertEqual([{"code": "P1235", "status_hex": "40"}], attempt["dtc"]["after"]["codes"])

    def test_return_to_zero_twice_detects_two_failed_attempts(self):
        rows = [reading(i / 2, value) for i, value in enumerate((0, 96, 160, 0, 0, 128, 160, 0))]
        rows.append(dtc(4, "82F1105800DB"))
        first, second = document(rows)["attempts"]
        self.assertEqual(["FAILED", "FAILED"], [first["outcome"], second["outcome"]])
        self.assertIsNone(first["dtc"]["after"])
        self.assertEqual([], second["dtc"]["after"]["codes"])
        self.assertIsNone(first["voltage"]["minimum_observed"])

    def test_existing_running_and_engine_stop_are_not_attempts(self):
        rows = [reading(i / 2, value) for i, value in enumerate((800, 864, 320, 0, 0))]
        self.assertEqual([], document(rows)["attempts"])

    def test_gap_or_reconnect_does_not_assign_later_running_to_the_attempt(self):
        for intervening in [
            [reading(1.0, None, status="NO_DATA"), reading(1.4, 800)],
            [{"type": "timeline_marker", "marker_kind": "connection_lost"}, reading(1.4, 800)],
            [reading(1.4, 800, epoch=3)],
            [reading(4.0, 800)],
        ]:
            with self.subTest(intervening=intervening):
                attempt, = document([reading(0, 0), reading(0.5, 160), *intervening])["attempts"]
                self.assertEqual("INDETERMINATE", attempt["outcome"])
                self.assertEqual("COMMUNICATION_GAP", attempt["outcome_reason"])
                self.assertIsNone(attempt["outcome_observed_at"])
                self.assertEqual(timestamp(0.5), attempt["last_observed_at"])
                self.assertIsNone(attempt["dtc"]["after"])

    def test_poll_end_without_result_is_distinct_from_a_connection_gap(self):
        rows = [reading(0, 0), reading(0.5, 96), {"type": "kwp_poll_end"}]
        attempt, = document(rows)["attempts"]
        self.assertEqual("INDETERMINATE", attempt["outcome"])
        self.assertEqual("POLLING_ENDED", attempt["outcome_reason"])
        self.assertIsNone(attempt["outcome_observed_at"])

    def test_legacy_clock_and_zero_to_running_without_cranking(self):
        rows = [reading(i / 2, value, response_received_monotonic_ns=None)
                for i, value in enumerate((0, 800, 832, 864))]
        attempt, = document(rows)["attempts"]
        self.assertEqual("SUCCESS", attempt["outcome"])
        self.assertEqual("PARTIAL", attempt["rpm_event_coverage"])
        self.assertIsNone(attempt["cranking_rpm"]["minimum_observed"])
        self.assertIn("LOW_CRANKING_SAMPLE_COUNT", attempt["quality_flags"])

    def test_zip_reader_keeps_sessions_separate(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "sessions.zip"
            with zipfile.ZipFile(path, "w") as archive:
                archive.writestr("a.jsonl", "\n".join(map(json.dumps, [reading(0, 0), reading(0.5, 160)])))
                archive.writestr("b.json", json.dumps({
                    "schema_version": 1, "events": [reading(1, 800), reading(1.5, 832), reading(2, 864)],
                }))
            first, second = analyze(events(path))["sessions"]
        self.assertEqual("END_OF_LOG", first["attempts"][0]["outcome_reason"])
        self.assertEqual([], second["attempts"])
