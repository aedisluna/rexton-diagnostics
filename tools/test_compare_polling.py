import unittest
from compare_polling import car_scanner_sessions


def frame(block):
    payload=[0x61,block]+[0]*(28 if block==0xB0 else 45);data=[0x80|len(payload),0xF1,0x10]+payload
    return bytes(data+[sum(data)&255]).hex().upper()


class ComparePollingTest(unittest.TestCase):
    def test_uses_adjacent_validated_pairs_with_timed_boundaries(self):
        text="===== LOG STARTED: 20.11.2026 12:00:00=====\r>21B01\r"+frame(0xB0)+"\r>21B11\r"+frame(0xB1)+"\r===== DISCONNECTED AT: 20.11.2026 12:00:02"
        row=car_scanner_sessions(text.encode())["sessions"][0]
        self.assertEqual(1,row["adjacent_fast_pairs"]);self.assertEqual(.5,row["average_pair_hz_including_init_and_pauses"])
    def test_missing_boundaries_never_produces_a_rate(self):
        self.assertEqual([],car_scanner_sessions(("21B01\r"+frame(0xB0)+"\r21B11\r"+frame(0xB1)).encode())["sessions"])
    def test_intervening_commands_and_bad_checksum_do_not_make_pairs(self):
        for middle in ["ATI\rOK\r21B11\r"+frame(0xB1),"21B11\r"+frame(0xB1)[:-2]+"FF"]:
            text="LOG STARTED: 20.11.2026 12:00:00\r21B01\r"+frame(0xB0)+"\r"+middle+"\rDISCONNECTED AT: 20.11.2026 12:00:02"
            self.assertEqual([],car_scanner_sessions(text.encode())["sessions"])
    def test_ignores_report_and_unfinished_connection(self):
        text="LOG STARTED: 20.11.2026 12:00:00\r21B01\r"+frame(0xB0)+"\r21B11\r"+frame(0xB1)+"\rCONTACT DEVELOPER REPORT\rDISCONNECTED AT: 20.11.2026 12:00:02"
        self.assertEqual([],car_scanner_sessions(text.encode())["sessions"])
