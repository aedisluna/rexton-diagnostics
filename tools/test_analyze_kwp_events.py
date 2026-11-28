import unittest
from analyze_kwp_events import analyze, dtc_codes

def start(kind="vehicle"):
    return {"type":"session_start","data_source":kind,"transport":"BLE synthetic-only"}
def physical(payload):
    raw=bytes([0x80|len(payload),0xF1,0x10])+bytes(payload)
    return (raw+bytes([sum(raw)&255])).hex().upper()
def b1(ms,total=10,main=10,pilot=0,word=100,epoch=1):
    d=bytearray(45);d[2]=total;d[19]=pilot;d[20]=main;d[3]=25;d[35:37]=word.to_bytes(2,"big")
    return {"type":"kwp_block","timestamp":f"2026-01-01T00:00:{ms//1000:02d}.{ms%1000:03d}Z","command":"21B11","connection_epoch":epoch,"status":"RAW_RECEIVED","raw_hex":physical(b"\x61\xb1"+d)}
def dtc(ms,epoch=1):
    return {"type":"dtc_result","timestamp":f"2026-01-01T00:00:{ms//1000:02d}.{ms%1000:03d}Z","command":"1802FF00","connection_epoch":epoch,"status":"LIST_RECEIVED","raw_hex":physical(bytes.fromhex("5801117160"))}
def report(rows,kind="vehicle"):
    return analyze([("a",start(kind))]+[("a",r) for r in rows])["sessions"]

class KwpEventsTest(unittest.TestCase):
    def test_outlier_settling_and_lag_are_hypotheses_not_data_repair(self):
        s=report([b1(0),b1(500,total=10,main=20),b1(900,total=20,main=20)])[0]
        self.assertEqual(1,s["counts"]["same_frame_outside_rounding_hypothesis"])
        self.assertEqual(1,s["counts"]["previous_main_and_pilot_fit_current_total"])
        self.assertEqual(1,s["counts"]["outliers_followed_by_agreement"])
        self.assertEqual(-50,s["largest_residual_examples"][0]["residual_tenths"])
    def test_epochs_gaps_and_unconfirmed_blocks_break_adjacency(self):
        for later in [b1(500,word=101,epoch=2),b1(1500,word=101)]:
            s=report([b1(0),later])[0];self.assertEqual([],s["tail_transitions"])
        invalid=dict(b1(200),status="NO_DATA")
        self.assertEqual([],report([b1(0),invalid,b1(500,word=101)])[0]["tail_transitions"])
    def test_dtc_frames_preserve_status_and_validate_checksum_count_and_address(self):
        raw=physical(bytes.fromhex("5801117160"));self.assertEqual([("P1171","60")],dtc_codes(raw))
        self.assertEqual([("P1171","60")],dtc_codes(physical(bytes.fromhex("7F1878"))+"\n"+raw))
        for bad in [raw[:-2]+"00",physical(bytes.fromhex("5802117160")),raw.replace("F110","F111",1)]:
            with self.assertRaises(ValueError):dtc_codes(bad)
    def test_tail_correlation_uses_positions_and_observation_time_without_cylinder_claim(self):
        s=report([dtc(0),b1(100),b1(500,word=101),dtc(800)])[0]
        transition=s["tail_transitions"][0];self.assertEqual([1],transition["positions_changed"])
        self.assertEqual(101,transition["after_be"][0]);self.assertEqual(25856,transition["after_le"][0])
        self.assertTrue(s["dtc_observations"][0]["time_is_detection_not_onset"])
        self.assertNotIn("cylinder",transition)
    def test_ff_rejections_and_nonvehicle_input_never_become_zero(self):
        self.assertEqual([],report([b1(0)],"synthetic"))
        bad=b1(0);bad["raw_hex"]=bad["raw_hex"][:-2]+"00"
        s=report([bad,b1(500,total=255)])[0]
        self.assertEqual(1,s["counts"]["fuel_ff_unverified"]);self.assertNotIn("same_frame_outside_rounding_hypothesis",s["counts"])
    def test_event_lists_and_examples_are_bounded(self):
        rows=[b1(i*10,word=100+(i%2),total=20) for i in range(150)]
        s=report(rows)[0];self.assertEqual(100,len(s["tail_transitions"]));self.assertTrue(s["event_lists_limited"]);self.assertEqual(20,len(s["largest_residual_examples"]))
    def test_pressure_pairs_need_fresh_b0_and_preserve_raw_zero(self):
        data=bytearray(28);data[3]=100
        b0={"type":"kwp_block","timestamp":"2026-01-01T00:00:00Z","command":"21B01","connection_epoch":1,"status":"RAW_RECEIVED","raw_hex":physical(b"\x61\xb0"+data)}
        row=b1(500);s=report([b0,row,b1(1500)])[0]
        self.assertEqual({-100:1},s["paired_pressure_b1_7_minus_b0_3_raw_histogram"])
    def test_nearby_dtc_links_are_bounded_and_report_total_count(self):
        rows=[b1(0),b1(100,word=101)]
        for i in range(8):
            e=dtc(200+i*50);e["raw_hex"]=physical(bytes([0x58,1,0x11,0x70+i,0x60]));rows.append(e)
        s=report(rows)[0];change=s["tail_transitions"][0]
        self.assertEqual(8,change["dtc_matches_total"]);self.assertEqual(5,len(change["dtc_observations_within_15s"]));self.assertTrue(s["event_lists_limited"])
    def test_new_connection_restarts_dtc_baseline_even_with_identical_codes(self):
        s=report([dtc(0),dtc(500,2)])[0]
        self.assertEqual(2,len(s["dtc_observations"]));self.assertIsNone(s["dtc_observations"][1]["before"])

if __name__=="__main__":unittest.main()
