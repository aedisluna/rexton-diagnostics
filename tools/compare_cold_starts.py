"""Compare future Rexton cranking captures with a saved, explicitly labelled baseline."""
import argparse
from datetime import datetime
from itertools import groupby
import json
from operator import itemgetter
from pathlib import Path

from analyze_start_attempts import analyze_document
from rexton_data.kwp import unique_reply
from rexton_data.measurements import Stamp, elapsed
from rexton_data.sessions import events


def snapshot(path):
    attempts = []
    for name, group in groupby(events(path), key=itemgetter(0)):
        blocks, pairs = {}, []

        def observed():
            for _, row in group:
                kind = row.get("type")
                if kind == "kwp_block" and row.get("status") == "RAW_RECEIVED":
                    try:
                        decoded = unique_reply(row.get("raw_hex") or "")
                    except ValueError:
                        decoded = None
                    stamp = Stamp.from_event(row)
                    if decoded and stamp and len(decoded[1]) == {"B0": 28, "B1": 45}[decoded[0]]:
                        blocks[row.get("command_id")] = (*decoded, stamp)
                elif kind == "kwp_poll_cycle" and row.get("status") == "COMPLETE":
                    ids = row.get("command_ids", [])
                    if len(ids) == 2 and all(i in blocks for i in ids):
                        a, b = [blocks[i] for i in ids]
                        if (a[0], b[0]) == ("B0", "B1") and a[2].epoch == b[2].epoch and 0 <= elapsed(a[2], b[2]) <= 0.75:
                            pairs.append((a[1], b[1], b[2]))
                    blocks.clear()
                yield row

        report = analyze_document(name, observed())
        if report["data_source"] != "vehicle":
            continue
        for attempt in report["attempts"]:
            coolant = attempt["temperature_before"]["coolant"]
            if coolant is None:
                continue
            start = datetime.fromisoformat(attempt["first_positive_rpm"]["timestamp"])
            stop = datetime.fromisoformat(
                (attempt["first_running_rpm"] or {}).get("timestamp") or attempt["last_observed_at"]
            )
            rails = [(a[8] * 10, b[9] * 10) for a, b, stamp in pairs
                     if stamp.epoch == attempt["connection_epoch"] and start <= stamp.utc <= stop
                     and b[33] == 1 and 255 not in (a[8], b[9])]
            voltage = attempt["voltage"]
            attempts.append({
                "first_rpm_at_utc": start.isoformat(),
                "outcome": attempt["outcome"],
                "coolant_c": coolant["value"],
                "cranking_rpm_median": attempt["cranking_rpm"]["median_observed"],
                "cranking_duration": attempt["cranking_rpm"]["duration_bounds"],
                "voltage_before_v": voltage["baseline_median_observed"],
                "voltage_min_v": (voltage["minimum_observed"] or {}).get("value"),
                "rail_pair_count": len(rails),
                "rail_b0_8_bar_range": [min(a for a, _ in rails), max(a for a, _ in rails)] if rails else None,
                "rail_b1_9_bar_range": [min(b for _, b in rails), max(b for _, b in rails)] if rails else None,
            })
    return sorted(attempts, key=lambda a: a["first_rpm_at_utc"])


def compare(baseline, attempts, tolerance_c, starting_fluid):
    result = []
    for attempt in attempts:
        matches = [row for row in baseline["attempts"] if abs(row["coolant_c"] - attempt["coolant_c"]) <= tolerance_c]
        comparable = [row for row in matches if row.get("starting_fluid") == starting_fluid != "unknown"]
        result.append({
            **attempt,
            "starting_fluid": starting_fluid,
            "same_temperature_baseline": [row["first_rpm_at_utc"] for row in matches],
            "matched_temperature_and_aid": [
                {"baseline_utc": row["first_rpm_at_utc"], "outcome": row["outcome"],
                 "cranking_max_rail_change_bar": attempt["rail_b0_8_bar_range"][1] - row["rail_b0_8_bar_range"][1]
                 if attempt["rail_b0_8_bar_range"] and row["rail_b0_8_bar_range"] else None}
                for row in comparable
            ],
        })
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    parser.add_argument("--baseline", type=Path,
                        default=Path(__file__).parents[1] / "test-data" / "cold-start-before-c2i-2026-12-06.json")
    parser.add_argument("--tolerance-c", type=float, default=3.0)
    parser.add_argument("--starting-fluid", choices=("yes", "no", "unknown"), default="unknown",
                        help="Set only if this applies to every attempt in the supplied export.")
    options = parser.parse_args()
    if not 0 <= options.tolerance_c <= 15:
        parser.error("--tolerance-c must be between 0 and 15")
    baseline = json.loads(options.baseline.read_text(encoding="utf-8"))
    results = compare(baseline, snapshot(options.source), options.tolerance_c, options.starting_fluid)
    print(json.dumps({"baseline": baseline["label"], "candidate_pressures": ["B0[8] * 10", "B1[9] * 10"],
                      "temperature_tolerance_c": options.tolerance_c, "attempts": results},
                     ensure_ascii=False, indent=2, allow_nan=False))


if __name__ == "__main__":
    main()
