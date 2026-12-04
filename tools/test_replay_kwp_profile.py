import json
from pathlib import Path
import tempfile
import unittest
from zipfile import ZipFile

from replay_kwp_profile import read_sessions, summarize
from rexton_data.profile import validate_map


B0 = "9EF11061B04D4D7C7D3536352F3065658686323232311A8C9337540105191167BCF6"
B1 = "AFF11061B17B00000232813E6369193197B2001B0000887E00007F7F7F7F7FD8177F7F7F7F7F030100680068006800680068A1"


def rows(session, source=None, epoch=None, cycle_epoch=None):
    metadata = dict(type="session_start", session_id=session)
    if source is not None:
        metadata["data_source"] = source
    for row in [metadata,
                dict(type="kwp_block", command="21B01", raw_hex=B0, command_id=8, connection_epoch=epoch,
                     timestamp="2026-12-04T15:52:11.123Z"),
                dict(type="kwp_block", command="21B11", raw_hex=B1, command_id=9, connection_epoch=epoch,
                     timestamp="2026-12-04T15:52:11.344Z"),
                dict(type="kwp_poll_cycle", status="COMPLETE", command_ids=[8, 9], connection_epoch=cycle_epoch)]:
        yield row


class ReplayTest(unittest.TestCase):
    def test_vehicle_only_and_safe_pairing_of_legacy_records(self):
        with tempfile.TemporaryDirectory() as directory:
            archive = Path(directory) / "mixed.zip"
            with ZipFile(archive, "w") as stream:
                for index, (session, source, epoch, cycle_epoch) in enumerate((
                        ("old", "vehicle", None, None), ("new", "vehicle", 3, 3),
                        ("wrong", "vehicle", 3, 4), ("sim", "synthetic", 3, 3),
                        ("replay", "recording", 3, 3), ("missing", None, 3, 3),
                        ("new", "vehicle", 3, 3))):
                    payload = "\n".join(json.dumps(row) for row in rows(session, source, epoch, cycle_epoch))
                    stream.writestr(f"{index}.jsonl", payload)
            packets, pairs, _, sources, rejected, duplicates, count = read_sessions([archive])
            self.assertEqual({"vehicle": 3, "synthetic": 1, "recording": 1, "unknown": 1}, sources)
            self.assertEqual(1, duplicates)
            self.assertEqual(28, count)
            self.assertEqual(3, len(packets["B0"]))
            self.assertEqual(["old", "new"], [a.session for a,_ in pairs])
            self.assertEqual(1, rejected["cycle_not_paired"])
            summary = summarize(packets, pairs)
            self.assertEqual({1: 3}, summary["compared_channels"]["B0[7]~B0[8]"]["absolute_difference_raw"])
            self.assertEqual(2, summary["rail_by_phase"]["STOPPING"]["n"])

    def test_experimental_map_checks_width_and_byte_order(self):
        field = {"example": ["B1", 43, 2, "little", True, 0.2, -127]}
        self.assertEqual(field, validate_map(field))
        field["example"][1] = 44
        with self.assertRaises(ValueError):
            validate_map(field)


if __name__ == "__main__":
    unittest.main()
