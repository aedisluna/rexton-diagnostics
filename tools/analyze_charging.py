"""Measure observed OEM voltage while the engine is running in a Rexton export."""
import argparse
from dataclasses import dataclass
import hashlib
from itertools import groupby
import json
from operator import itemgetter
from pathlib import Path
from statistics import median

from rexton_data.measurements import (
    INTERRUPTIONS, OEM_DECODER, RUNNING_RPM, Sample, adjacent, elapsed, kwp_sample,
)
from rexton_data.sessions import events


THRESHOLDS = (12.5, 13.0, 13.5)
EPISODE_THRESHOLD = 13.0
MAX_REPORTED_EPISODES = 20


@dataclass(frozen=True)
class VoltagePoint:
    sample: Sample
    rpm_before: float
    rpm_after: float


def running_samples(rows, summary):
    """Yield groups of paired voltage samples separated by unknown intervals."""
    previous_rpm = None
    pending = []
    segment = 0

    for row in rows:
        kind = row.get("type")
        if kind == "session_start":
            summary.update((k, row.get(k)) for k in ("session_id", "app_version", "data_source"))
        if kind in ("session_start", "session_end", "kwp_poll_start", "kwp_poll_end") or (
                kind == "timeline_marker" and row.get("marker_kind") in INTERRUPTIONS):
            previous_rpm = None
            pending.clear()
            segment += 1
        if kind != "kwp_reading":
            continue

        metric = row.get("metric_id")
        if metric not in ("rpm", "voltage"):
            continue
        sample = kwp_sample(row)
        if metric == "voltage":
            if sample and previous_rpm and adjacent(previous_rpm.stamp, sample.stamp):
                pending.append(sample)
            else:
                pending.clear()
                segment += 1
            continue

        if (sample and previous_rpm and min(sample.value, previous_rpm.value) >= RUNNING_RPM
                and adjacent(previous_rpm.stamp, sample.stamp)):
            duration = elapsed(previous_rpm.stamp, sample.stamp)
            summary["observed_running_seconds"] += duration
            for voltage in pending:
                if 0 < elapsed(previous_rpm.stamp, voltage.stamp) <= duration:
                    yield segment, VoltagePoint(voltage, previous_rpm.value, sample.value)
        else:
            segment += 1
        previous_rpm = sample
        pending.clear()


def export_point(point):
    return point.sample.export() | {"rpm_before": point.rpm_before, "rpm_after": point.rpm_after}


def finish_episode(points, next_point):
    first, last = points[0].sample, points[-1].sample
    duration = elapsed(first.stamp, last.stamp)
    minimum = min(points, key=lambda p: p.sample.value)
    return {
        "first_low_at": first.stamp.text,
        "last_low_at": last.stamp.text,
        "sample_count": len(points),
        "seconds_between_low_samples": round(duration, 3),
        "minimum_observed": export_point(minimum),
        "subsequent_voltage_at_or_above_threshold": export_point(next_point) if next_point else None,
    }


def analyze_document(document, rows):
    summary = {"document": document, "observed_running_seconds": 0.0}
    paired = running_samples(rows, summary)
    buckets = {threshold: {"below": 0.0, "at_or_above": 0.0, "mixed_endpoints": 0.0}
               for threshold in THRESHOLDS}
    values, episodes = [], []
    observed_seconds = 0.0
    minimum = None
    for _, segment_points in groupby(paired, key=itemgetter(0)):
        previous = None
        low = []
        for _, point in segment_points:
            sample = point.sample
            values.append(sample.value)
            if minimum is None or sample.value < minimum.sample.value:
                minimum = point

            continuous = previous is not None and adjacent(previous.sample.stamp, sample.stamp)
            if continuous:
                duration = elapsed(previous.sample.stamp, sample.stamp)
                observed_seconds += duration
                for threshold, seconds in buckets.items():
                    a, b = previous.sample.value < threshold, sample.value < threshold
                    category = ("below" if a else "at_or_above") if a == b else "mixed_endpoints"
                    seconds[category] += duration

            if low and (not continuous or sample.value >= EPISODE_THRESHOLD):
                episodes.append(finish_episode(low, point if continuous else None))
                low = []
            if sample.value < EPISODE_THRESHOLD:
                low.append(point)
            previous = point
        if low:
            episodes.append(finish_episode(low, None))

    thresholds = []
    for threshold, seconds in buckets.items():
        thresholds.append({"volts": threshold, **{k + "_seconds": round(v, 3) for k, v in seconds.items()},
                           "below_percent_of_analyzed_time": round(100 * seconds["below"] / observed_seconds, 2)
                           if observed_seconds else None})
    running = summary["observed_running_seconds"]
    return summary | {
        "observed_running_seconds": round(running, 3),
        "analyzed_voltage_seconds": round(observed_seconds, 3),
        "coverage_percent_of_observed_running_time": round(100 * observed_seconds / running, 2)
        if running else None,
        "paired_samples": len(values),
        "median_voltage_observed": median(values) if values else None,
        "minimum_voltage_observed": export_point(minimum) if minimum else None,
        "thresholds": thresholds,
        "low_voltage_episode_threshold_volts": EPISODE_THRESHOLD,
        "low_voltage_episode_count": len(episodes),
        "longest_low_voltage_episodes": sorted(episodes, key=itemgetter("seconds_between_low_samples"),
                                               reverse=True)[:MAX_REPORTED_EPISODES],
    }


def analyze(source):
    return {
        "schema_version": 1,
        "analysis_version": "1",
        "decoder_id": OEM_DECODER,
        "voltage_source": "OEM_KWP_B0_18",
        "method": "Intervals require adjacent OEM RPM and voltage samples from the same uninterrupted connection.",
        "sessions": [analyze_document(name, (event for _, event in rows))
                     for name, rows in groupby(source, key=itemgetter(0))],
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
