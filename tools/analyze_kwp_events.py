"""Bounded local analysis of fuel-field disagreements, raw tail transitions and DTC observations."""
import argparse
from collections import Counter
from datetime import datetime
import hashlib
import json
from pathlib import Path
import re
from analyze_kwp_fields import frame
from analyze_fuel_balance import residual_tenths
from session_events import events

LIMIT = 100

def milliseconds(value):
    t = datetime.fromisoformat(value.replace("Z", "+00:00"))
    if t.tzinfo is None:
        raise ValueError("timestamp_without_timezone")
    return int(t.timestamp() * 1000)

def dtc_codes(text):
    replies = []
    for line in text.splitlines():
        raw = bytes.fromhex(re.sub(r"\s+", "", line))
        if len(raw) < 6 or raw[0] & 192 != 128 or raw[1:3] != b"\xf1\x10":
            raise ValueError("unverified_dtc_header")
        size = raw[0] & 63
        head = 3
        if not size:
            size, head = raw[3], 4
        if len(raw) != head + size + 1 or sum(raw[:-1]) & 255 != raw[-1]:
            raise ValueError("unverified_dtc_frame")
        payload = raw[head:-1]
        if payload == b"\x7f\x18\x78":
            continue
        if len(payload) < 2 or payload[0] != 0x58 or len(payload) != 2 + payload[1] * 3:
            raise ValueError("unverified_dtc_count")
        replies.append(payload)
    if not replies or len(set(replies)) != 1:
        raise ValueError("ambiguous_dtc_list")
    p = replies[0]
    return sorted((f'{"PCBU"[a >> 6]}{(a >> 4) & 3}{a & 15:X}{b:02X}', f"{status:02X}") for a, b, status in zip(p[2::3], p[3::3], p[4::3]))

def analyze(source):
    sessions = {}
    for document, e in source:
        if e.get("type") == "session_start":
            sessions[document] = {"eligible":e.get("data_source") == "vehicle" and e.get("transport", "").startswith(("BLE ", "Classic SPP ")), "counts":Counter(), "contexts":Counter(), "pressure":Counter(), "prev":None, "b0":None, "codes":None, "codes_time":None, "code_epoch":None, "top":[], "tail":[], "dtc":[], "limited":False}
        s = sessions.get(document)
        if not s or not s["eligible"] or e.get("type") not in ("kwp_block", "dtc_result"):
            continue
        try:
            t = milliseconds(e["timestamp"])
            epoch = e.get("connection_epoch")
            epoch = epoch if isinstance(epoch, int) and not isinstance(epoch, bool) and epoch > 0 else None
            if e["type"] == "dtc_result":
                if e.get("status") != "LIST_RECEIVED" or e.get("command") != "1802FF00":
                    continue
                codes = dtc_codes(e.get("raw_hex", ""))
                s["counts"]["verified_dtc_reads"] += 1
                if codes != s["codes"] or epoch != s["code_epoch"]:
                    change = {"time_ms":t,"timestamp":e["timestamp"],"epoch":epoch,"previous_read_ms":s["codes_time"] if epoch is not None and epoch == s["code_epoch"] else None,"before":s["codes"] if epoch is not None and epoch == s["code_epoch"] else None,"after":codes,"time_is_detection_not_onset":True}
                    if len(s["dtc"]) < LIMIT:s["dtc"].append(change)
                    else:s["limited"] = True
                s["codes"], s["codes_time"], s["code_epoch"] = codes, t, epoch
                continue
            command = e.get("command", "")
            if command not in ("21B0", "21B01", "21B1", "21B11"):
                continue
            if e.get("status") != "RAW_RECEIVED":
                s["prev"] = None
                s["counts"]["unconfirmed_blocks"] += 1
                continue
            parsed = [frame(line) for line in e.get("raw_hex", "").splitlines() if line.strip()]
            if not parsed or len(set(parsed)) != 1:
                raise ValueError("ambiguous_frames")
            block, data = parsed[0]
            if "21" + block != command[:4] or len(data) != (28 if block == "B0" else 45):
                raise ValueError("request_or_layout_mismatch")
            if block == "B0":
                s["b0"] = (t, epoch, data)
                continue
            s["counts"]["verified_b1"] += 1
            paired=s["b0"]
            if paired is not None and epoch is not None and paired[1]==epoch and 0 <= t-paired[0] <= 1000:
                if data[7]!=255 and paired[2][3]!=255:
                    s["pressure"][data[7]-paired[2][3]] += 1
                else:s["counts"]["pressure_ff_unverified"] += 1
            residual = residual_tenths(data)
            previous = s["prev"]
            adjacent = previous is not None and epoch is not None and previous[1] == epoch and 0 < t - previous[0] <= 1000
            if residual is not None:
                outlier = abs(residual) > 5
                s["counts"]["fuel_samples"] += 1
                s["counts"]["same_frame_outside_rounding_hypothesis"] += int(outlier)
                if adjacent and residual_tenths(previous[2]) is not None:
                    old = previous[2]
                    if abs(residual_tenths(old)) > 5:
                        s["counts"]["outliers_with_adjacent_next_frame"] += 1
                        s["counts"]["outliers_followed_by_agreement"] += int(not outlier)
                    if outlier:
                        s["counts"]["outliers_with_adjacent_previous_frame"] += 1
                        lag = data[2] * 5 - old[19] - old[20] * 5
                        s["counts"]["previous_main_and_pilot_fit_current_total"] += int(abs(lag) <= 5)
                        direction = "total_rises" if data[2] > old[2] else "total_falls" if data[2] < old[2] else "total_unchanged"
                        s["contexts"][direction] += 1
                if outlier:
                    b0 = s["b0"]
                    near = b0 is not None and epoch is not None and b0[1] == epoch and 0 <= t - b0[0] <= 1000
                    sample = {"time_ms":t,"timestamp":e["timestamp"],"epoch":epoch,"residual_tenths":residual,"b1_data_hex":data.hex().upper(),"rpm_raw":data[3],"fuel_raw":[data[i] for i in (2,19,20)],"b0_age_ms":t-b0[0] if near else None,"pedal_b0_4_raw":b0[2][4] if near else None}
                    s["top"].append(sample);s["top"].sort(key=lambda r:abs(r["residual_tenths"]), reverse=True);del s["top"][20:]
            else:
                s["counts"]["fuel_ff_unverified"] += 1
            if adjacent:
                old = previous[2]
                before = [int.from_bytes(old[i:i+2], "big") for i in range(35,45,2)]
                after = [int.from_bytes(data[i:i+2], "big") for i in range(35,45,2)]
                if before != after:
                    transition = {"time_ms":t,"timestamp":e["timestamp"],"epoch":epoch,"sample_gap_ms":t-previous[0],"before_be":before,"after_be":after,"before_le":[int.from_bytes(old[i:i+2],"little") for i in range(35,45,2)],"after_le":[int.from_bytes(data[i:i+2],"little") for i in range(35,45,2)],"positions_changed":[i+1 for i in range(5) if before[i] != after[i]]}
                    s["counts"]["adjacent_tail_changes"] += 1
                    if len(s["tail"]) < LIMIT:s["tail"].append(transition)
                    else:s["limited"] = True
            s["prev"] = (t, epoch, data)
        except (ValueError, KeyError) as error:
            s["counts"]["rejected_" + str(error)] += 1
            s["prev"] = None
    output = []
    for s in sessions.values():
        if not s["eligible"]:continue
        for transition in s["tail"]:
            near = [c for c in s["dtc"] if transition["epoch"] is not None and c["epoch"] == transition["epoch"] and abs(c["time_ms"]-transition["time_ms"]) <= 15000]
            near.sort(key=lambda c:abs(c["time_ms"]-transition["time_ms"]))
            transition["dtc_matches_total"] = len(near)
            transition["dtc_observations_within_15s"] = [{"delta_ms":c["time_ms"]-transition["time_ms"],"before":c["before"],"after":c["after"]} for c in near[:5]]
            if len(near)>5:s["limited"] = True
        output.append({"ordinal":len(output)+1,"counts":dict(s["counts"]),"outlier_total_change_context":dict(s["contexts"]),"paired_pressure_b1_7_minus_b0_3_raw_histogram":dict(sorted(s["pressure"].items())),"largest_residual_examples":s["top"],"tail_transitions":s["tail"],"dtc_observations":s["dtc"],"event_lists_limited":s["limited"]})
    return {"schema_version":1,"private":True,"interpretation":"Local hypotheses only. Lag checks do not repair data; tail positions are not cylinder IDs; DTC time is detection, not exact onset. No physical fuel, pressure or injector-health claim.","rounding_hypothesis_bound_mg":0.55,"sessions":output}

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("sources", nargs="+", type=Path)
    parser.add_argument("--output-dir", type=Path, default=Path("dist/kwp-events-private"))
    args = parser.parse_args();args.output_dir.mkdir(parents=True,exist_ok=True)
    for path in args.sources:
        hasher=hashlib.sha256()
        with path.open("rb") as stream:
            for chunk in iter(lambda:stream.read(1024*1024), b""):hasher.update(chunk)
        digest=hasher.hexdigest();report={"source_sha256":digest,**analyze(events(path))}
        (args.output_dir/(digest[:12]+".json")).write_text(json.dumps(report,ensure_ascii=False,indent=2)+"\n",encoding="utf-8")
        print(digest[:12],[s["counts"] for s in report["sessions"]],flush=True)

if __name__ == "__main__":main()
