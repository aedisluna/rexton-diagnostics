"""Offline consistency check for candidate fuel quantities in verified B1; never diagnoses injectors."""
import argparse
from collections import Counter
import hashlib
import json
from pathlib import Path
from analyze_kwp_fields import frame
from session_events import events

OFFSETS = (2, 19, 20)

def residual_tenths(data):
    """Candidate total - pilot - main, in 0.1 mg/strk; no sentinel or physical-role proof."""
    if len(data) != 45:
        raise ValueError("unrecognized_layout")
    if any(data[i] == 255 for i in OFFSETS):
        return None
    return data[2] * 5 - data[19] - data[20] * 5


def analyze(source):
    sessions = {}
    for document, event in source:
        if event.get("type") == "session_start":
            sessions[document] = {"eligible": event.get("data_source") == "vehicle" and event.get("transport", "").startswith(("BLE ", "Classic SPP ")), "accepted": 0, "missing": 0, "rejected": Counter(), "histogram": Counter(), "moving_engine_histogram": Counter()}
        s = sessions.get(document)
        if not s or not s["eligible"] or event.get("type") != "kwp_block" or event.get("command") not in ("21B1", "21B11"):
            continue
        if event.get("status") != "RAW_RECEIVED":
            s["rejected"]["unconfirmed_block"] += 1
            continue
        try:
            parsed = [frame(raw) for raw in event.get("raw_hex", "").splitlines() if raw.strip()]
            if not parsed or len(set(parsed)) != 1:
                raise ValueError("ambiguous_or_missing_frames")
            block, data = parsed[0]
            if block != "B1":
                raise ValueError("response_request_mismatch")
            residual = residual_tenths(data)
        except ValueError as error:
            s["rejected"][str(error)] += 1
            continue
        s["accepted"] += 1
        if residual is None:
            s["missing"] += 1
        else:
            s["histogram"][residual] += 1
            if data[3] not in (0, 255):
                s["moving_engine_histogram"][residual] += 1
    def summary(histogram):
        count = sum(histogram.values())
        within = sum(n for residual, n in histogram.items() if abs(residual) <= 5)
        return {"samples": count, "within_quantization_bound": within, "fraction_within": within / count if count else None, "residual_tenths_histogram": dict(sorted(histogram.items()))}
    return {"schema_version": 1, "interpretation": "Candidate field consistency only. A matching sum is not physical calibration, ECU identity, measured fuel delivery or injector health.", "formulas": {"total": "B1[2] / 2", "pilot": "B1[19] / 10", "main": "B1[20] / 2"}, "unit_hypothesis": "mg/strk per cylinder", "rounding_bound_mg": 0.55, "rounding_assumption": "Independent rounding to nearest steps 0.5, 0.1, 0.5; exact residual has 0.1 resolution. This is a consistency hypothesis, not an ECU fault threshold.", "sessions": [{"ordinal": i + 1, "accepted_b1": s["accepted"], "ff_unverified": s["missing"], "rejected": dict(s["rejected"]), "all": summary(s["histogram"]), "nonzero_rpm_raw": summary(s["moving_engine_histogram"])} for i, s in enumerate(sessions.values()) if s["eligible"]]}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("sources", nargs="+", type=Path)
    parser.add_argument("--output-dir", type=Path, default=Path("dist/fuel-balance-private"))
    args = parser.parse_args()
    args.output_dir.mkdir(parents=True, exist_ok=True)
    for path in args.sources:
        hasher = hashlib.sha256()
        with path.open("rb") as source:
            for chunk in iter(lambda: source.read(1024 * 1024), b""):
                hasher.update(chunk)
        digest = hasher.hexdigest()
        report = {"private": True, "source_sha256": digest, **analyze(events(path))}
        target = args.output_dir / (digest[:12] + ".json")
        target.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        print(digest[:12], [(s["accepted_b1"], s["all"]["fraction_within"]) for s in report["sessions"]], flush=True)

if __name__ == "__main__":
    main()
