import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from zipfile import ZipFile

from virtual_ecu import VirtualElm, byte_patch, brc_metadata, kwp_frame, select_recording, strict_reply
from rexton_data.kwp import physical_payload

FIELD_FRAMES = {
    "21B0": bytes.fromhex("9EF11061B050506263000000181866668383393932311A8C5A1D050101181467DC7F"),
    "21B1": bytes.fromhex("AFF11061B18C001117578439636C191DE5E5001B00008A7E07107F7F7F7F7F50177F7F7F7F7F0201006B006B006B006B006B0A"),
    "21B2": bytes.fromhex("9CF11061B28C02010101000032310909000100000001000000000001000000B9"),
}


class VirtualEcuTest(unittest.TestCase):
    def setUp(self):
        self.packets = {cmd: [frame] for cmd, frame in FIELD_FRAMES.items()}

    @staticmethod
    def initialize(elm):
        for command in (b"ATZ\r", b"ATE0\r", b"ATL0\r", b"ATH1\r", b"ATS0\r", b"ATSP5\r", b"ATFI\r"):
            elm.exchange(command)
        _, row = elm.exchange(b"1081\r")
        assert row["payload_hex"] == "5081"

    def test_exact_recorded_frames_and_known_at_settings(self):
        elm = VirtualElm(self.packets)
        self.initialize(elm)
        for command, expected in FIELD_FRAMES.items():
            wire, row = elm.exchange((command + "1\r").encode())
            self.assertEqual(expected.hex().upper().encode() + b"\r>", wire)
            self.assertEqual("recorded_vehicle_replay", row["response_origin"])
        elm.exchange(b"ATH0\r")
        elm.exchange(b"ATS1\r")
        wire, row = elm.exchange(b"21B2\r")
        self.assertTrue(wire.startswith(b"61 B2 8C "))
        self.assertFalse(wire.startswith(b"9C F1"))
        self.assertEqual("9CF110", row["frame_hex"][:6])

    def test_patch_updates_single_data_and_checksum_only(self):
        elm = VirtualElm(self.packets, [byte_patch("B2:0=82")])
        self.initialize(elm)
        _, row = elm.exchange(b"21B2\r")
        result = bytes.fromhex(row["frame_hex"])
        self.assertEqual("patched_replay", row["response_origin"])
        self.assertEqual(0x82, physical_payload(result)[2])
        self.assertEqual(FIELD_FRAMES["21B2"][6:-1], result[6:-1])
        self.assertEqual(0x8C, physical_payload(self.packets["21B2"][0])[2])
        with self.assertRaises(ValueError):
            VirtualElm(self.packets, [byte_patch("B2:26=82")])

    def test_unknown_reads_get_nrc_without_claiming_support(self):
        elm = VirtualElm(self.packets)
        self.initialize(elm)
        for command, payload in [(b"21DF\r", "7F2131"), (b"1A80\r", "7F1A31")]:
            _, row = elm.exchange(command)
            self.assertEqual(payload, row["payload_hex"])
            self.assertEqual("synthetic", row["response_origin"])
        for command in [b"2701\r", b"2E10FFFF\r", b"1101\r", b"14FF00\r"]:
            _, row = elm.exchange(command)
            self.assertIsNone(row["frame_hex"])
            self.assertEqual("?", row["response"])

    def test_archive_uses_one_vehicle_epoch_and_preserves_alternate_lengths(self):
        with TemporaryDirectory() as tmp:
            archive = Path(tmp) / "capture.zip"
            def session(source, epochs):
                rows = [{"type": "session_start", "data_source": source}]
                for (command, frame), edge in zip(FIELD_FRAMES.items(), epochs):
                    rows.append(dict(type="kwp_block", command=command, status="RAW_RECEIVED",
                                     connection_epoch=edge, raw_hex=frame.hex()))
                if len(set(epochs)) == 1 and source == "vehicle":
                    rows.append(dict(type="kwp_local_discovery_result", status="SUPPORTED",
                                     scan_role="DISCOVERY", command="21DF", connection_epoch=epochs[0],
                                     raw_hex=kwp_frame(bytes.fromhex("61DF0001")).hex()))
                    rows.append(dict(type="kwp_block", command="21B2", status="RAW_RECEIVED",
                                     connection_epoch=epochs[0], raw_hex=kwp_frame(bytes.fromhex("61B2FF")).hex()))
                return json.dumps({"schema_version": 1, "events": rows})
            with ZipFile(archive, "w") as z:
                z.writestr("simulation.json", session("synthetic", [1, 1, 1]))
                z.writestr("split.json", session("vehicle", [1, 2, 1]))
                z.writestr("one.json", session("vehicle", [3, 3, 3]))
            self.assertEqual(("one.json", 3), select_recording(archive)[:2])
            packets = select_recording(archive, "one.json", 3)[2]
            self.assertEqual([28, 45, 26], [len(physical_payload(packets[key][0])) - 2 for key in FIELD_FRAMES])
            self.assertEqual(1, len(physical_payload(packets["21B2"][1])) - 2)
            self.assertEqual(bytes.fromhex("61DF0001"), physical_payload(packets["21DF"][0]))
            for wrong in ("simulation.json", "split.json"):
                with self.assertRaises(ValueError):
                    select_recording(archive, wrong)
            with self.assertRaises(ValueError):
                strict_reply(FIELD_FRAMES["21B2"].hex(), "21B1")

    def test_brc_metadata_skips_identity_fields_and_tolerates_truncated_candidates(self):
        def string(s):
            b = s.encode()
            return bytes([len(b)]) + b
        header = b"\x10CARSCANNERRECORD" + (2).to_bytes(4, "little")
        identity = string("hidden-vin") + string("test model") + string("adapter address")
        boundary = b"\x90\x61\xd5\x00"
        record = boundary + (42).to_bytes(4, "little") + string("RPM") + string("engine_rpm")
        result = list(brc_metadata(header + identity + bytes(8) + record + record + boundary))
        self.assertEqual([dict(record_format_version=2, pid_record_number=42, name="RPM", internal_name="engine_rpm")], result)


if __name__ == "__main__":
    unittest.main()
