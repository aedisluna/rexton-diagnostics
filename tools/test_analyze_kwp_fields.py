import json
from pathlib import Path
import tempfile
import unittest

from analyze_kwp_fields import Sample, analyze, car_scanner, frame, rexton, write_report


def raw_frame(data, block=0xB0, target=0xF1):
    payload = bytes([0x61, block]) + bytes(data)
    header = bytes([0x80 | len(payload), target, 0x10]) if len(payload) < 64 else bytes([0x80, target, 0x10, len(payload)])
    raw = header + payload
    return (raw + bytes([sum(raw) & 255])).hex().upper()


class FieldAnalysisTest(unittest.TestCase):
    def test_requires_checksum_length_address_and_positive_marker(self):
        good = raw_frame([0] * 28)
        self.assertEqual(("B0", bytes(28)), frame(good))
        for bad in [good[:-2], good[:-2] + "00", raw_frame([0] * 28, target=0xF2), "61B000", "XYZ", "OK"]:
            with self.assertRaises(ValueError):
                frame(bad)
        self.assertEqual(70, len(frame(raw_frame([0] * 70, block=0xB1))[1]))

    def test_trace_preserves_raw_zero_ff_context_and_excludes_appended_report(self):
        a = raw_frame([0, 255, 8])
        b = raw_frame([1, 255, 8])
        data = ("21B01\r" + a + "\r>ATZ\r" + b + "\rCONTACT DEVELOPER REPORT\r" + a).encode()
        samples, rejected, excluded = car_scanner(data)
        self.assertEqual(2, len(samples));self.assertEqual({}, rejected);self.assertEqual(0, excluded)
        self.assertTrue(samples[0].request_matched);self.assertFalse(samples[1].request_matched)
        report = analyze(samples)
        self.assertEqual(1, report["request_context_unconfirmed"])
        columns = report["blocks"][0]["columns"]
        self.assertEqual(1, columns[0]["zero_count"]);self.assertEqual(2, columns[1]["ff_count"])
        self.assertEqual(3, report["blocks"][0]["data_bytes"])

    def test_trace_never_pairs_reads_across_adapter_or_bus_reinitialization(self):
        b0 = raw_frame([0] * 28)
        b1 = raw_frame([0] * 45, block=0xB1)
        for boundary in ("ATZ", "ATFI"):
            samples, _, _ = car_scanner(("21B0\r" + b0 + "\r>" + boundary + "\r>21B1\r" + b1).encode())
            self.assertEqual(2, len(samples))
            self.assertTrue(all(c["pairs"] == 0 for c in analyze(samples)["adjacent_read_comparisons"]))

    def test_json_uses_one_raw_event_layer_and_excludes_simulator(self):
        event = {"type": "kwp_block", "command": "21B01", "raw_hex": raw_frame([0] * 28)}
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "private-device-name.json"
            def source(kind):
                path.write_text(json.dumps({"schema_version": 1, "events": [
                    {"type": "session_start", "transport": "BLE PRIVATE_MAC", "data_source": kind},
                    {"type": "wire", "raw_hex": event["raw_hex"]}, event]}))
            source("synthetic");self.assertEqual(1, rexton(path)[2])
            source("vehicle");samples, rejected, excluded = rexton(path)
            self.assertEqual(1, len(samples));self.assertEqual({}, rejected)
            report = analyze(samples)
            self.assertNotIn("PRIVATE_MAC", json.dumps(report))
            write_report(report, Path(tmp) / "out", "summary")
            self.assertEqual(29, len((Path(tmp) / "out/summary.csv").read_text(encoding="utf-8-sig").splitlines()))

    def test_real_field_fixtures_keep_all_73_offsets(self):
        source = Path(__file__).resolve().parents[1] / "core/src/test/resources/replays/vgate-kwp-field.tsv"
        samples = []
        for line in source.read_text(encoding="utf-8").splitlines():
            if line.startswith("21"):
                request, raw = line.split("\t")
                block, payload = frame(raw)
                self.assertEqual("21" + block, request)
                samples.append(Sample(block, payload, len(samples) // 2, True))
        report = analyze(samples)
        self.assertEqual(8, report["accepted_frames"])
        self.assertEqual([28, 45], [b["data_bytes"] for b in report["blocks"]])
        self.assertEqual([4, 4], [b["frames"] for b in report["blocks"]])
        self.assertEqual(70, report["blocks"][0]["columns"][12]["min"])
        self.assertEqual(77, report["blocks"][0]["columns"][12]["max"])
        self.assertEqual(4, report["adjacent_read_comparisons"][0]["exact_matches"])

    def test_groups_layouts_and_does_not_pair_different_sessions(self):
        a = Sample("B0", bytes(28), 1, True)
        b = Sample("B1", bytes(45), 2, True)
        report = analyze([a, b, Sample("B0", bytes(29), 3, True)])
        self.assertEqual(3, len(report["blocks"]))
        self.assertTrue(all(c["pairs"] == 0 for c in report["adjacent_read_comparisons"]))
        same = analyze([a, Sample("B1", bytes(45), 1, True)])
        self.assertEqual(1, same["adjacent_read_comparisons"][0]["exact_matches"])
        self.assertIsNone(same["adjacent_read_comparisons"][0]["pearson_r"])
        self.assertEqual(5, len(same["blocks"][1]["tail_word_hypotheses"]))


if __name__ == "__main__":
    unittest.main()
