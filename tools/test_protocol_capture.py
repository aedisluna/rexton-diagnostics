from io import BytesIO, StringIO
import json
import struct
import unittest

from protocol_capture import elm_stream, hobdrive
from rexton_data.hci_capture import GattChunk, btsnoop, json_fields, parse_ws, pdml_fields

def kwp(s):
    data = bytes.fromhex(s)
    frame = bytes([0x80 | len(data), 0xF1, 0x10]) + data
    return (frame + bytes([sum(frame) & 255])).hex().upper().encode()


class TraceCaptureTest(unittest.TestCase):
    def test_publisher_trace_multiline_echo_dumps_and_confirmed_session(self):
        lines = [
            "[TRACE] 09.06.2017 8:09:31.353[OBD2Engine] SendCommand:ATZ",
            "[DUMP ] 09.06.2017 8:09:31.355[OBD2Engine] BUFFER: ATZ",
            "[TRACE] 09.06.2017 8:09:31.356[OBD2Engine] HandleReply: ATZ",
            "ELM327 v2.1",
            "[TRACE] 09.06.17 8:09:31.359[OBD2Engine] SendCommand:ATSP5",
            "[TRACE] 09.06.17 8:09:31.363[OBD2Engine] HandleReply: OK",
            "[TRACE] 09.06.17 8:09:31.365[OBD2Engine] SendCommand:1081",
            "[TRACE] 09.06.17 8:09:31.366[OBD2Engine] -> SENSOR_ACK",
            "[TRACE] 09.06.17 8:09:31.375[OBD2Engine] HandleReply: " + kwp("5081").decode(),
            "[TRACE] 09.06.17 8:09:31.400[OBD2Engine] SendCommand:21B2",
            "[TRACE] 09.06.17 8:09:31.402[OBD2Engine] HandleReply: 5361B2FF",
        ]
        rows = list(hobdrive(lines))
        self.assertEqual(["ATZ", "ATSP5", "1081", "21B2"], [r["request"] for r in rows])
        self.assertTrue(rows[0]["echo_seen"])
        self.assertEqual("ATZ\nELM327 v2.1", rows[0]["response_text"])
        self.assertIsNone(rows[0]["prompt_seen"])
        self.assertIsNone(rows[0]["rx_hex"])
        self.assertEqual(10.0, rows[2]["latency_ms"])
        self.assertNotEqual(rows[2]["session_id_after"], rows[2]["session_id"])
        self.assertEqual("1081", rows[3]["diagnostic_session"])
        self.assertEqual([], rows[3]["frames"])
        self.assertEqual([], rows[3]["positive_evidence"])

    @staticmethod
    def chunks(transcript):
        return [GattChunk(i * 1000, "test-0", direction, value) for i, (direction, value) in enumerate(transcript)]

    def test_response_pending_and_final_on_same_request_then_error_and_repetition(self):
        raw = self.chunks([
            ("TX", b"ATSP5\r"), ("RX", b"OK\r>"), ("TX", b"31"), ("TX", b"B3\r"),
            ("RX", b"31B3\r"), ("RX", kwp("7F3178") + b"\r>"),
            ("RX", kwp("71B3") + b"\r>"),
            ("TX", b"31B3\r"), ("RX", kwp("7F3122") + b"\r>"),
            ("TX", b"32B3\r"), ("RX", kwp("72B4") + b"\r>"),
            ("TX", b"33B3\r"), ("RX", kwp("73B3").lower()[:-2] + b"00\r>"),
        ])
        rows = list(elm_stream(raw, "test"))
        self.assertEqual(["ADAPTER_MESSAGE", "KWP_RESPONSE_PENDING", "KWP_POSITIVE", "KWP_NEGATIVE",
                          "KWP_UNMATCHED_PAYLOAD", "INVALID_KWP_FRAME"], [r["status"] for r in rows])
        self.assertEqual(rows[1]["tx_hex"], rows[2]["tx_hex"])
        self.assertEqual(rows[1]["tx_micros"], rows[2]["tx_micros"])
        self.assertEqual("78", rows[1]["negative_response_codes"][0]["nrc"])
        self.assertTrue(rows[1]["echo_seen"])
        self.assertEqual("routine_start_candidate", rows[1]["procedure_role_candidate"])
        self.assertEqual("routine_stop_candidate", rows[4]["procedure_role_candidate"])
        self.assertEqual("routine_result_candidate", rows[5]["procedure_role_candidate"])
        self.assertEqual(2, rows[3]["consecutive_request_number"])

    def test_wakeup_configuration_and_disconnection_dont_create_ecu_transmissions(self):
        rows = list(elm_stream(self.chunks([
            ("TX", b"ATWM3E\r"), ("RX", b"OK\r>"), ("TX", b"ATSW00\r"), ("RX", b"OK\r>"),
            ("RX", kwp("7E") + b"\r>"), ("TX", b"21B2\r"), ("RX", b"9CF11061"), ("END", b""),
        ]), "test"))
        self.assertEqual({"message": "3E", "interval_hex": "00"}, rows[1]["wakeup_after"])
        self.assertFalse(rows[2]["auto_wakeup_candidate"])
        self.assertEqual("UNSOLICITED_RX", rows[2]["status"])
        self.assertEqual("TRANSPORT_DISCONNECTED", rows[3]["status"])
        self.assertFalse(rows[3]["prompt_seen"])
        self.assertEqual(b"9CF11061".hex().upper(), rows[3]["rx_hex"])

    def test_headerless_and_interrupted_pending_keep_lower_evidence(self):
        rows = list(elm_stream(self.chunks([
            ("TX", b"ATSP5\r"), ("RX", b"OK\r>"), ("TX", b"ATH0\r"), ("RX", b"OK\r>"),
            ("TX", b"1A80\r"), ("RX", b"7F1A78\r>"), ("TX", b"1A81\r"),
            ("RX", b"5A8101\r>")
        ]), "test"))
        self.assertEqual(["KWP_RESPONSE_PENDING", "PENDING_INTERRUPTED_BY_TX", "KWP_POSITIVE"],
                         [r["status"] for r in rows[2:]])
        self.assertEqual([{"nrc": "78", "evidence": "headerless"}], rows[2]["negative_response_codes"])
        self.assertEqual(["headerless"], rows[-1]["positive_evidence"])
        self.assertEqual([], rows[-1]["frames"])

    def test_btsnoop_filters_handles_reassembles_acl_and_terminal_split(self):
        def l2cap(opcode, handle, value):
            att = bytes([opcode]) + struct.pack("<H", handle) + value
            return struct.pack("<HH", len(att), 4) + att

        def record(at, flags, packet):
            return struct.pack(">IIIIQ", len(packet), len(packet), flags, 0, at) + packet

        def acl(at, dir_, data, fragment=False):
            word = (0x1000 if fragment else 0x2000) | 7
            return record(at, dir_, b"\x02" + struct.pack("<HH", word, len(data)) + data)

        tx = l2cap(0x52, 0x25, b"21B0\r")
        reply = kwp("61B001") + b"\r"
        snoop = (b"btsnoop\x00" + struct.pack(">II", 1, 1002) +
                 acl(1000, 0, tx[:6]) + acl(1300, 0, tx[6:], True) +
                 acl(1500, 1, l2cap(0x1B, 0x45, b"unrelated")) +
                 acl(2400, 1, l2cap(0x1B, 0x28, reply)) +
                 acl(3000, 1, l2cap(0x1B, 0x28, b">")) +
                 record(3500, 1, b"\x04\x05\x04\x00\x07\x00\x13"))
        rows = list(elm_stream(btsnoop(BytesIO(snoop), 0x25, 0x28), "btsnoop_micros"))
        self.assertEqual(1, len(rows))
        self.assertEqual("KWP_POSITIVE", rows[0]["status"])
        self.assertEqual(1.7, rows[0]["latency_ms"])
        self.assertEqual((reply + b">").hex().upper(), rows[0]["rx_hex"])

    def test_wireshark_pdml_and_json_agree(self):
        fields = [
            {"frame.time_epoch": "200.00100", "btatt.opcode": "0x52", "btatt.handle": "0x25",
             "btatt.value": b"21B0\r".hex()},
            {"frame.time_epoch": "200.01100", "btatt.opcode": "0x1b", "btatt.handle": "0x28",
             "btatt.value": (kwp("61B001") + b"\r>").hex()},
        ]
        js = StringIO(json.dumps([{"_source": {"layers": {"btatt": f}}} for f in fields]))
        xml = "<pdml>" + "".join("<packet>" + "".join(
            f'<field name="{k}" {"value" if k == "btatt.value" else "show"}="{v}"/>' for k, v in f.items())
            + "</packet>" for f in fields) + "</pdml>"
        left = list(elm_stream(parse_ws(json_fields(js), 0x25, 0x28), "unix_micros"))
        right = list(elm_stream(parse_ws(pdml_fields(StringIO(xml)), 0x25, 0x28), "unix_micros"))
        self.assertEqual(left, right)
        self.assertEqual(10.0, left[0]["latency_ms"])
        self.assertEqual("KWP_POSITIVE", left[0]["status"])


if __name__ == "__main__":
    unittest.main()
