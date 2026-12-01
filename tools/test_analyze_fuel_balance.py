import unittest
from analyze_fuel_balance import analyze, residual_tenths

def event(data, status="RAW_RECEIVED"):
    head = [0xAF, 0xF1, 0x10, 0x61, 0xB1] + list(data)
    raw = bytes(head + [sum(head) & 255]).hex().upper()
    return {"type":"kwp_block", "command":"21B11", "raw_hex":raw, "status":status}

def start(kind="vehicle"):
    return {"type":"session_start", "data_source":kind, "transport":"BLE synthetic-test-only"}

class FuelBalanceTest(unittest.TestCase):
    def test_same_frame_sum_and_quantization_residual(self):
        data=bytearray(45);data[2]=79;data[19]=20;data[20]=75
        self.assertEqual(0,residual_tenths(data))
        data[2]=15;data[19]=12;data[20]=12
        self.assertEqual(3,residual_tenths(data))
    def test_ff_is_not_zero_and_every_input_is_checked(self):
        for i in [2,19,20]:
            data=bytearray(45);data[i]=255
            self.assertIsNone(residual_tenths(data))
        self.assertEqual(0,residual_tenths(bytes(45)))
        with self.assertRaises(ValueError):residual_tenths(bytes(44))
    def test_rounding_hypothesis_is_not_a_health_result(self):
        data=bytearray(45);data[2]=1;data[19]=0;data[20]=0
        bad=bytearray(data);bad[19]=11
        rows=[("a",start()),("a",event(data)),("a",event(bad))]
        report=analyze(rows);result=report["sessions"][0]["all"]
        self.assertEqual(.5,result["fraction_within"])
        self.assertNotIn("diagnosis",report)
    def test_sessions_and_nonvehicle_inputs_are_not_combined(self):
        rows=[("a",start()),("a",event(bytes(45))),("b",start("synthetic")),("b",event(bytes(45))),("c",start()),("c",event(bytes(45)))]
        results=analyze(rows)["sessions"]
        self.assertEqual([1,1],[r["accepted_b1"] for r in results])
    def test_bad_checksum_wrong_address_status_and_ambiguous_frames_rejected(self):
        valid=event(bytes(45));bad=dict(valid,raw_hex=valid["raw_hex"][:-2]+"00")
        wrong=dict(valid,raw_hex=valid["raw_hex"].replace("F110","F111",1))
        ambiguous=dict(valid,raw_hex=valid["raw_hex"]+"\n"+event(bytes([1]*45))["raw_hex"])
        repeated = dict(valid, raw_hex=valid["raw_hex"] + "\n\n" + valid["raw_hex"])
        rows = [bad, wrong, ambiguous, event(bytes(45), "NO_DATA"), valid, repeated]
        report = analyze([("a", start())] + [("a", row) for row in rows])["sessions"][0]
        self.assertEqual(2, report["accepted_b1"])
        self.assertEqual(4, sum(report["rejected"].values()))
    def test_missing_frames_do_not_become_agreement(self):
        data=bytearray(45);data[2]=255
        result=analyze([("a",start()),("a",event(data))])["sessions"][0]
        self.assertEqual(1,result["ff_unverified"]);self.assertIsNone(result["all"]["fraction_within"])

if __name__=="__main__":unittest.main()
