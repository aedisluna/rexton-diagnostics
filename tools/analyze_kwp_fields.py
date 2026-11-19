"""Offline byte statistics for full KWP B0/B1 replies; never sends vehicle commands."""
import argparse
from collections import Counter, defaultdict
import csv
from dataclasses import dataclass
import hashlib
import json
import math
from pathlib import Path
import re
import statistics

from build_vehicle_replays import documents, events_from


@dataclass(frozen=True)
class Sample:
    block: str
    data: bytes
    segment: int
    request_matched: bool


def frame(raw_hex):
    """Require a complete physical KWP frame, source 10, destination F1, checksum."""
    compact = re.sub(r"\s+", "", raw_hex).upper()
    if not re.fullmatch(r"(?:[0-9A-F]{2})+", compact):
        raise ValueError("invalid_hex")
    raw = bytes.fromhex(compact)
    if len(raw) < 7 or raw[0] & 0xC0 != 0x80 or raw[1:3] != bytes([0xF1, 0x10]):
        raise ValueError("unverified_header_or_address")
    size = raw[0] & 0x3F
    header = 3
    if size == 0:
        size = raw[3]
        header = 4
    if len(raw) != header + size + 1:
        raise ValueError("length_mismatch")
    if sum(raw[:-1]) & 255 != raw[-1]:
        raise ValueError("checksum_mismatch")
    payload = raw[header:-1]
    if len(payload) < 3 or payload[:2] not in (b"\x61\xb0", b"\x61\xb1"):
        raise ValueError("unexpected_service_or_empty_data")
    return f"{payload[1]:02X}", payload[2:]


def car_scanner(data):
    """Only the raw trace before the appended developer report, one full frame per line."""
    text = data.decode("utf-8", errors="replace").split("CONTACT DEVELOPER REPORT", 1)[0]
    samples, rejected = [], Counter()
    command = None
    segment = 0
    for original in re.split(r"\r\n|\r|\n", text):
        line = original.strip().lstrip(">").strip().upper()
        if re.fullmatch(r"21B[01]1?", line):
            command = line[2:4]
            continue
        if line.startswith("AT") or re.fullmatch(r"[0-9A-F]{2,6}", line):
            if line in ("ATZ", "ATFI"):
                segment += 1
            command = None
            continue
        # Target positive-frame candidates only. Other ECU services are outside this tool's scope.
        if not re.match(r"[0-9A-F]{2}F110(?:[0-9A-F]{2})?61B[01]", line):
            continue
        try:
            block, payload = frame(line)
        except ValueError as error:
            rejected[str(error)] += 1
            continue
        samples.append(Sample(block, payload, segment, command == block))
    return samples, rejected, 0


def rexton(path):
    samples, rejected, excluded = [], Counter(), 0
    for segment, document in enumerate(documents(path)):
        events = events_from(document)
        start = next((e for e in events if e.get("type") == "session_start"), {})
        if start.get("data_source", "vehicle") != "vehicle" or not start.get("transport", "").startswith(("BLE ", "Classic SPP ")):
            excluded += 1
            continue
        # Use only kwp_block, not wire/reply/kwp_reading, to avoid counting the same reply several times.
        for event in events:
            if event.get("type") != "kwp_block" or event.get("command") not in ("21B0", "21B1", "21B01", "21B11"):
                continue
            raw_frames = event.get("raw_hex", "").splitlines()
            if not raw_frames:
                rejected["missing_raw_frame"] += 1
            for raw in raw_frames:
                try:
                    block, payload = frame(raw)
                    if "21" + block != event["command"][:4]:
                        raise ValueError("response_request_mismatch")
                except ValueError as error:
                    rejected[str(error)] += 1
                    continue
                samples.append(Sample(block, payload, segment, True))
    return samples, rejected, excluded


def column(values):
    counts = Counter(values)
    return {"min": min(values), "max": max(values), "median": statistics.median(values),
            "distinct": len(counts), "zero_count": counts[0], "ff_count": counts[255],
            "top_values": [{"raw": n, "count": count} for n, count in sorted(counts.items(), key=lambda p: (-p[1], p[0]))[:5]]}


def compare(pairs, left, right):
    xs = [a.data[left] for a, _ in pairs]
    ys = [b.data[right] for _, b in pairs]
    if not xs:
        return {"left": f"B0[{left}]", "right": f"B1[{right}]", "pairs": 0}
    mx, my = statistics.mean(xs), statistics.mean(ys)
    denominator = math.sqrt(sum((x - mx) ** 2 for x in xs) * sum((y - my) ** 2 for y in ys))
    correlation = sum((x - mx) * (y - my) for x, y in zip(xs, ys)) / denominator if denominator else None
    exact = sum(x == y for x, y in zip(xs, ys))
    return {"left": f"B0[{left}]", "right": f"B1[{right}]", "pairs": len(xs), "exact_matches": exact,
            "equality_ratio": exact / len(xs), "mean_absolute_difference_raw": statistics.mean(abs(x - y) for x, y in zip(xs, ys)),
            "pearson_r": correlation}


def analyze(samples, rejected=None):
    groups = defaultdict(list)
    for sample in samples:
        groups[(sample.block, len(sample.data))].append(sample)
    blocks = []
    for (block, size), rows in sorted(groups.items()):
        columns = [column([row.data[i] for row in rows]) for i in range(size)]
        identical = [[a, b] for a in range(size) for b in range(a + 1, size)
                     if columns[a]["distinct"] > 1 and all(row.data[a] == row.data[b] for row in rows)]
        words = []
        if block == "B1" and size == 45:
            for i in range(35, 45, 2):
                words.append({"offset": i, "hex_example": rows[0].data[i:i + 2].hex().upper(),
                              "u16_be": column([int.from_bytes(row.data[i:i + 2], "big") for row in rows]),
                              "u16_le": column([int.from_bytes(row.data[i:i + 2], "little") for row in rows])})
        blocks.append({"block": block, "data_bytes": size, "frames": len(rows),
                       "columns": [{"offset": i, **c} for i, c in enumerate(columns)],
                       "identical_variable_columns": identical, "tail_word_hypotheses": words})
    pairs = [(a, b) for a, b in zip(samples, samples[1:]) if a.block == "B0" and b.block == "B1"
             and len(a.data) == 28 and len(b.data) == 45 and a.segment == b.segment
             and a.request_matched and b.request_matched]
    return {"schema_version": 1, "coordinate_system": "data[0] is the first byte after 61 B0 / 61 B1",
            "interpretation": "Raw statistics only; no ECU identity, physical calibration, sentinel or actuator-state claims",
            "accepted_frames": len(samples), "request_context_unconfirmed": sum(not s.request_matched for s in samples),
            "rejected": dict(sorted((rejected or {}).items())), "blocks": blocks,
            "adjacent_read_comparisons": [compare(pairs, a, b) for a, b in [(12, 5), (14, 6), (18, 0), (3, 7), (8, 9), (20, 10)]],
            "comparison_limit": "Adjacent accepted B0/B1 reads in one source segment; not simultaneous samples, elapsed time unknown; correlation does not prove meaning"}


def write_report(report, folder, name):
    folder.mkdir(parents=True, exist_ok=True)
    (folder / (name + ".json")).write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8", newline="\n")
    with (folder / (name + ".csv")).open("w", encoding="utf-8-sig", newline="") as stream:
        writer = csv.writer(stream)
        writer.writerow(["block", "data_bytes", "offset", "frames", "min_raw", "max_raw", "median_raw", "distinct", "zero_count", "ff_count"])
        for b in report["blocks"]:
            for c in b["columns"]:
                writer.writerow([b["block"], b["data_bytes"], c["offset"], b["frames"], c["min"], c["max"], c["median"], c["distinct"], c["zero_count"], c["ff_count"]])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("sources", nargs="+", type=Path, help="Car Scanner raw .txt or Rexton JSON/JSONL/ZIP")
    parser.add_argument("--output-dir", type=Path, default=Path("dist/kwp-field-analysis"))
    args = parser.parse_args()
    for path in args.sources:
        digest = hashlib.sha256(path.read_bytes()).hexdigest()
        if path.suffix.lower() == ".txt":
            kind = "carscanner"
            samples, rejected, excluded = car_scanner(path.read_bytes())
        elif path.suffix.lower() in (".zip", ".json", ".jsonl"):
            kind = "rexton"
            samples, rejected, excluded = rexton(path)
        else:
            raise ValueError("Unsupported input format")
        if not samples:
            raise ValueError("No verified positive KWP B0/B1 frames; no report written")
        report = {"source_kind": kind, "source_sha256": digest, "excluded_non_vehicle_sessions": excluded, **analyze(samples, rejected)}
        name = kind + "-" + digest[:12]
        write_report(report, args.output_dir, name)
        print(name + ": " + str(report["accepted_frames"]) + " verified frames; " + str(sum(rejected.values())) + " rejected")


if __name__ == "__main__":
    main()
