"""Report observed Rexton start attempts from a JSON, JSONL, GZIP or ZIP session export."""
import argparse
from collections import defaultdict
from dataclasses import dataclass, field
import hashlib
from itertools import groupby
import json
from operator import itemgetter
from pathlib import Path
from statistics import median

from rexton_data.kwp import dtc_codes
from rexton_data.measurements import (
    INTERRUPTIONS, MAX_SAMPLE_GAP_SECONDS, OEM_DECODER, RUNNING_RPM, Sample, Stamp,
    adjacent, elapsed, kwp_sample, monotonic_pair,
)
from rexton_data.sessions import events


ANALYSIS_VERSION = "1"
METRICS = {"rpm", "voltage", "coolant", "fuel", "intake_air"}
TEMPERATURES = ("coolant", "fuel", "intake_air")
MIN_RUNNING_SECONDS = 1.0
MIN_RUNNING_SAMPLES = 3
BASELINE_SECONDS = 15
BASELINE_VOLTAGE_SECONDS = 2
DTC_AFTER_SECONDS = 60


@dataclass(frozen=True)
class DtcRead:
    stamp: Stamp
    command_id: int | None
    codes: list

    def export(self, age):
        return {"timestamp": self.stamp.text, "command_id": self.command_id,
                "age_seconds": round(age, 3),
                "codes": [{"code": code, "status_hex": status} for code, status in self.codes]}


@dataclass
class Attempt:
    last_zero: Sample
    first_positive: Sample
    cranking: list[Sample] = field(default_factory=list)
    first_running: Sample | None = None
    running_since: Sample | None = None
    running_samples: int = 0


def find_attempts(rpm_samples):
    previous = current = None
    for sample in rpm_samples:
        interruption = sample is None or isinstance(sample, str)
        if interruption or (previous and not adjacent(previous.stamp, sample.stamp)):
            if current:
                reason = sample if isinstance(sample, str) else "COMMUNICATION_GAP"
                yield current, "INDETERMINATE", previous, reason
                current = None
            previous = None
            if interruption:
                continue

        if current is None and previous and previous.value == 0 and sample.value > 0:
            current = Attempt(previous, sample)

        if current:
            if sample.value == 0:
                failed = len(current.cranking) >= 2 and current.first_running is None
                reason = "RETURNED_TO_ZERO" if failed else "INSUFFICIENT_START_EVIDENCE"
                yield current, "FAILED" if failed else "INDETERMINATE", sample, reason
                current = None
            elif sample.value < RUNNING_RPM:
                current.cranking.append(sample)
                current.running_since = None
                current.running_samples = 0
            else:
                current.first_running = current.first_running or sample
                current.running_since = current.running_since or sample
                current.running_samples += 1
                if (current.running_samples >= MIN_RUNNING_SAMPLES
                        and elapsed(current.running_since.stamp, sample.stamp) >= MIN_RUNNING_SECONDS):
                    yield current, "SUCCESS", sample, "SUSTAINED_RUNNING_OBSERVED"
                    current = None

        previous = sample

    if current:
        yield current, "INDETERMINATE", previous, "END_OF_LOG"


def window(rows, start, lower, upper):
    return [row for row in rows
            if row.stamp.epoch == start.epoch and lower <= elapsed(start, row.stamp) <= upper]


def quality(rows):
    pairs = list(zip(rows, rows[1:]))
    intervals = [elapsed(a.stamp, b.stamp) for a, b in pairs]
    usable = [x for x in intervals if x > 0]
    source = {"monotonic" if monotonic_pair(a.stamp, b.stamp) else "wall_clock" for a, b in pairs}
    return {
        "sample_count": len(rows),
        "median_interval_seconds": round(median(usable), 3) if usable else None,
        "max_interval_seconds": round(max(usable), 3) if usable else None,
        "gap_count": sum(x > MAX_SAMPLE_GAP_SECONDS or x <= 0 for x in intervals),
        "interval_clock": next(iter(source)) if len(source) == 1 else "mixed" if source else None,
    }


def dtc_context(reads, start, end, next_start):
    before = [r for r in reads if r.stamp.epoch == start.epoch and elapsed(r.stamp, start) >= 0]
    after = window(reads, end, 0, DTC_AFTER_SECONDS) if end else []
    prior = before[-1] if before else None
    following = next((r for r in after if next_start is None or next_start.epoch != r.stamp.epoch
                      or elapsed(r.stamp, next_start) > 0), None)
    return {
        "before": prior.export(elapsed(prior.stamp, start)) if prior else None,
        "after": following.export(elapsed(end, following.stamp)) if following else None,
    }


def summarize_attempt(attempt, outcome, terminal, reason, samples, reads, start_id, next_start):
    start = attempt.last_zero.stamp
    first = attempt.first_positive
    end = attempt.running_since if outcome == "SUCCESS" else terminal
    crank = attempt.cranking
    volt_history = window(samples["voltage"], start, -BASELINE_VOLTAGE_SECONDS, 0)
    volt_during = window(samples["voltage"], start, 0, elapsed(start, end.stamp))
    volt_during = [v for v in volt_during if elapsed(start, v.stamp) > 0]
    baseline = median(s.value for s in volt_history) if volt_history else None
    voltage_min = min(volt_during, key=lambda s: s.value) if volt_during else None
    temperatures = {}
    for metric in TEMPERATURES:
        history = window(samples[metric], start, -BASELINE_SECONDS, 0)
        temperatures[metric] = history[-1].export() if history else None

    flags = []
    if not volt_history:
        flags.append("NO_PRE_START_VOLTAGE_BASELINE")
    if len(volt_during) < 2:
        flags.append("LOW_VOLTAGE_SAMPLE_COUNT")
    if len(crank) < 2:
        flags.append("LOW_CRANKING_SAMPLE_COUNT")
    if outcome == "INDETERMINATE":
        flags.append(reason)

    bounds = None
    if crank and outcome != "INDETERMINATE":
        bounds = {
            "first_to_last_cranking_sample_seconds": round(elapsed(crank[0].stamp, crank[-1].stamp), 3),
            "last_zero_to_outcome_transition_seconds": round(elapsed(start, end.stamp), 3),
        }
    return {
        "start_id": start_id,
        "connection_epoch": start.epoch,
        "outcome": outcome,
        "outcome_reason": reason,
        "rpm_event_coverage": "PARTIAL" if len(crank) < 2 or outcome == "INDETERMINATE" else "OBSERVED",
        "last_zero_rpm_before": attempt.last_zero.export(),
        "first_positive_rpm": first.export(),
        "first_running_rpm": attempt.first_running.export() if attempt.first_running else None,
        "last_observed_at": terminal.stamp.text,
        "outcome_observed_at": terminal.stamp.text if outcome != "INDETERMINATE" else None,
        "temperature_before": temperatures,
        "cranking_rpm": {
            "minimum_observed": min((s.value for s in crank), default=None),
            "median_observed": median(s.value for s in crank) if crank else None,
            "maximum_observed": max((s.value for s in crank), default=None),
            "duration_bounds": bounds,
            "quality": quality(crank),
        },
        "voltage": {
            "source": "OEM_KWP_B0_18",
            "baseline_median_observed": baseline,
            "minimum_observed": voltage_min.export() if voltage_min else None,
            "baseline_minus_minimum_observed": round(baseline - voltage_min.value, 3)
                if baseline is not None and voltage_min else None,
            "baseline_quality": quality(volt_history),
            "attempt_quality": quality(volt_during),
        },
        "dtc": dtc_context(reads, start, end.stamp if outcome != "INDETERMINATE" else None, next_start),
        "quality_flags": flags,
    }


def analyze_document(document, rows):
    metadata = {}
    samples = defaultdict(list)
    reads, rpm = [], []
    capture_events = defaultdict(int)
    for row in rows:
        kind = row.get("type")
        if kind == "session_start":
            metadata = row
        elif kind in ("cold_start_begin", "cold_start_phase", "cold_start_end"):
            capture_events[kind] += 1
        elif kind == "kwp_poll_end":
            rpm.append("POLLING_ENDED")
        elif kind == "timeline_marker" and row.get("marker_kind") in INTERRUPTIONS:
            rpm.append(None)
        elif kind == "kwp_reading" and row.get("metric_id") in METRICS:
            metric = row["metric_id"]
            sample = kwp_sample(row)
            if sample is not None:
                samples[metric].append(sample)
            if metric == "rpm":
                rpm.append(sample)
        elif kind == "dtc_result" and row.get("status") == "LIST_RECEIVED" and row.get("command") == "1802FF00":
            stamp, raw = Stamp.from_event(row), row.get("raw_hex")
            if stamp is not None and isinstance(raw, str):
                try:
                    codes = dtc_codes(raw)
                except ValueError:
                    continue
                reads.append(DtcRead(stamp, row.get("command_id"), codes))

    session_id = metadata.get("session_id")
    detected = list(find_attempts(rpm))
    attempts = []
    for index, (attempt, outcome, terminal, reason) in enumerate(detected):
        next_start = detected[index + 1][0].last_zero.stamp if index + 1 < len(detected) else None
        attempts.append(summarize_attempt(attempt, outcome, terminal, reason, samples, reads,
                                          f"{session_id or document}:{index + 1}", next_start))
    return {
        "document": document, "session_id": session_id, "app_version": metadata.get("app_version"),
        "data_source": metadata.get("data_source"),
        "start_capture_events": dict(capture_events),
        "valid_sample_counts": {metric: len(samples[metric]) for metric in sorted(METRICS)},
        "attempts": attempts,
    }


def analyze(source):
    return {
        "schema_version": 1,
        "analysis_version": ANALYSIS_VERSION,
        "decoder_id": OEM_DECODER,
        "method": "Recorded OEM readings; inferred RPM transitions and observed sample extrema.",
        "sessions": [
            analyze_document(document, (event for _, event in rows))
            for document, rows in groupby(source, key=itemgetter(0))
        ],
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    parser.add_argument("--output", type=Path, help="Create a new UTF-8 JSON report. Default: stdout.")
    args = parser.parse_args()
    try:
        with args.source.open("rb") as stream:
            digest = hashlib.file_digest(stream, "sha256").hexdigest()
        report = {"source_sha256": digest, **analyze(events(args.source))}
        encoded = json.dumps(report, ensure_ascii=False, indent=2, allow_nan=False) + "\n"
        if args.output:
            with args.output.open("x", encoding="utf-8", newline="\n") as out:
                out.write(encoded)
        else:
            print(encoded, end="")
    except (ValueError, OSError) as exc:
        parser.exit(2, f"{exc}\n")


if __name__ == "__main__":
    main()
