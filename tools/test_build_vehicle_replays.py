import json
import gzip
import unittest
import tempfile
import zipfile
from pathlib import Path
from build_vehicle_replays import convert, events_from, documents


class ConverterTest(unittest.TestCase):
    def capture(self):
        return [
            {"type": "session_start", "transport": "BLE AA:BB:CC:DD:EE:FF", "session_id": "PRIVATE", "data_source": "vehicle"},
            {"type": "wire", "direction": "TX", "command_id": 5, "monotonic_nanos": 1000000, "raw_hex": "41545A0D"},
            {"type": "wire", "direction": "RX", "command_id": 5, "monotonic_nanos": 2500000, "raw_hex": "454C4D0D3E"},
            {"type": "reply", "command": "ATZ", "command_id": 5, "attempt": 1, "status": "OK", "raw_text": "ELM"},
        ]

    def data(self, events):
        return json.dumps({"schema_version": 1, "events": events}).encode()

    def test_keeps_wire_timing_and_expectations_without_private_metadata(self):
        _, _, text = convert(self.data(self.capture()))
        self.assertIn("ATZ\tOK\t454C4D\t1500:454C4D0D3E", text)
        self.assertNotIn("AA:BB", text)
        self.assertNotIn("PRIVATE", text)

    def test_skips_simulators_and_replays_even_with_ble_transport(self):
        for source in ("synthetic", "recording"):
            events = self.capture()
            events[0]["data_source"] = source
            self.assertIsNone(convert(self.data(events)))
        events = self.capture()
        events[0]["transport"] = "Симулятор LEGACY_KWP"
        self.assertIsNone(convert(self.data(events)))
        events = self.capture()
        del events[0]["data_source"]
        self.assertIsNone(convert(self.data(events)))

    def test_rejects_partial_unmatched_unsafe_and_retry_captures(self):
        mutations = [
            lambda e: e[2].update(raw_hex="454C4D0D"),
            lambda e: e[2].update(raw_hex="454C4D0D3E3E"),
            lambda e: e[2].update(command_id=None),
            lambda e: e[2].update(monotonic_nanos=0),
            lambda e: e[1].update(raw_hex="30340D"),
            lambda e: e[1].update(raw_hex="303930320D"),
            lambda e: e[3].update(attempt=2),
            lambda e: e[3].update(command="ATI"),
            lambda e: e.pop(),
        ]
        for mutate in mutations:
            events = self.capture()
            mutate(events)
            with self.assertRaises(ValueError):
                convert(self.data(events))

    def test_multi_session_zip_reads_every_session_separately(self):
        first, second = self.capture(), self.capture()
        first[0]["session_id"], second[0]["session_id"] = "one", "two"
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "sessions.zip"
            with zipfile.ZipFile(path, "w", compression=zipfile.ZIP_DEFLATED) as archive:
                archive.writestr("rexton-b.jsonl", "\n".join(json.dumps(e) for e in second))
                archive.writestr("rexton-a.json", self.data(first))
                archive.writestr("ignored.txt", "not a session")
            captured = list(documents(path))
        self.assertEqual(["one", "two"], [events_from(data)[0]["session_id"] for data in captured])
        self.assertTrue(all(convert(data) is not None for data in captured))

    def test_internal_gzip_recording_remains_readable(self):
        with tempfile.TemporaryDirectory() as directory:
            path=Path(directory)/"session.jsonl.gz"
            with gzip.open(path,"wb") as stream:
                stream.write("\n".join(json.dumps(e) for e in self.capture()).encode())
            captured=list(documents(path))
        self.assertEqual(1,len(captured))
        self.assertIsNotNone(convert(captured[0]))

    def test_jsonl_supported_and_truncated_jsonl_rejected(self):
        events = self.capture()
        data = "\n".join(json.dumps(e) for e in events).encode()
        self.assertEqual(events, events_from(data))
        self.assertIsNotNone(convert(data))
        with self.assertRaises(ValueError):
            events_from(data + b"\n{broken")


if __name__ == "__main__":
    unittest.main()
