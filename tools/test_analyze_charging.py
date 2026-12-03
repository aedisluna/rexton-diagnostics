from datetime import datetime, timedelta, timezone
import unittest

from analyze_charging import analyze
from rexton_data.measurements import OEM_DECODER


START = datetime(2026, 12, 2, tzinfo=timezone.utc)


def reading(t, metric, value, epoch=1):
    return {"type": "kwp_reading", "timestamp": (START + timedelta(seconds=t)).isoformat(),
            "connection_epoch": epoch, "response_received_monotonic_ns": round(t * 1e9),
            "metric_id": metric, "value": value,
            "decoder_id": OEM_DECODER, "status": "CANDIDATE_VALUE"}


def rpm(t, value=800, epoch=1):
    return reading(t, "rpm", value, epoch)


def voltage(t, value, epoch=1):
    return reading(t, "voltage", value, epoch)


def session(*rows):
    return analyze(("drive.json", event) for event in rows)["sessions"][0]


class ChargingTest(unittest.TestCase):
    def test_time_weighting_keeps_threshold_crossing_intervals_separate(self):
        report = session(rpm(0), voltage(.2, 12.4), rpm(.5), voltage(.7, 12.4),
                         rpm(1.2), voltage(1.6, 13.4), rpm(2), voltage(2.2, 13.7), rpm(2.8))
        self.assertEqual(4, report["paired_samples"])
        self.assertEqual(2.8, report["observed_running_seconds"])
        self.assertEqual(2, report["analyzed_voltage_seconds"])
        self.assertEqual({"volts": 13, "below_seconds": .5, "at_or_above_seconds": .6,
                          "mixed_endpoints_seconds": .9, "below_percent_of_analyzed_time": 25},
                         report["thresholds"][1])
        episode, = report["longest_low_voltage_episodes"]
        self.assertEqual(.5, episode["seconds_between_low_samples"])
        self.assertEqual(12.4, episode["minimum_observed"]["value"])
        self.assertEqual(13.4, episode["subsequent_voltage_at_or_above_threshold"]["value"])

    def test_ignition_only_and_engine_stop_do_not_become_charging_samples(self):
        report = session(rpm(0, 0), voltage(.2, 9.5), rpm(.5, 192), voltage(.7, 8.6),
                         rpm(1, 736), voltage(1.2, 14), rpm(1.5, 736),
                         voltage(1.7, 8.4), rpm(2, 0))
        self.assertEqual(1, report["paired_samples"])
        self.assertEqual(14, report["minimum_voltage_observed"]["value"])
        self.assertEqual(.5, report["observed_running_seconds"])
        self.assertIsNone(report["thresholds"][0]["below_percent_of_analyzed_time"])

    def test_gaps_and_epochs_do_not_bridge_low_voltage_episodes(self):
        report = session(rpm(0), voltage(.1, 12.4), rpm(.5),
                         rpm(6), voltage(6.1, 12.3), rpm(6.5),
                         voltage(6.6, 12.2, 2), rpm(7, epoch=2),
                         voltage(7.1, 12.4, 2), rpm(7.5, epoch=2))
        self.assertEqual(3, report["paired_samples"])
        self.assertEqual(0, report["analyzed_voltage_seconds"])
        self.assertEqual(3, report["low_voltage_episode_count"])
        self.assertTrue(all(ep["subsequent_voltage_at_or_above_threshold"] is None
                            for ep in report["longest_low_voltage_episodes"]))

    def test_interruption_splits_running_intervals_even_with_same_epoch(self):
        report = session(rpm(0), voltage(.1, 12.4), rpm(.5),
                         {"type": "timeline_marker", "marker_kind": "ecu_no_data"},
                         voltage(.6, 12.3), rpm(1), voltage(1.2, 12.3), rpm(1.5))
        self.assertEqual(2, report["paired_samples"])
        self.assertEqual(1, report["observed_running_seconds"])
        self.assertEqual(0, report["analyzed_voltage_seconds"])

    def test_invalid_voltage_does_not_fill_a_gap_inside_running_rpm(self):
        report = session(rpm(0), voltage(.1, 12.4), rpm(.5),
                         voltage(.6, None) | {"status": "NO_DATA"},
                         rpm(1), voltage(1.1, 12.4), rpm(1.5))
        self.assertEqual(2, report["paired_samples"])
        self.assertEqual(0, report["analyzed_voltage_seconds"])
