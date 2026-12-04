"""Replay a recorded Rexton KWP archive offline. No commands are sent to a vehicle."""
import argparse
from collections import Counter, defaultdict
import csv
from dataclasses import dataclass, replace
from datetime import datetime
import hashlib
from itertools import groupby
import json
from math import log2, sqrt
from operator import itemgetter
from pathlib import Path
from statistics import median

from analyze_start_attempts import analyze_document as rpm_start_report
from rexton_data.kwp import unique_reply
from rexton_data.profile import ACTUAL, FIELDS, MAP_ID, SIZES, STATES, TARGET, field_value, validate_map
from rexton_data.sessions import events


@dataclass(frozen=True, slots=True)
class Packet:
    block: str
    data: bytes
    session: str
    epoch: int | None
    command: int | None
    timestamp: str
    time: float
    source: str = "kwp_block_timestamp"
    nanos: int | None = None

    def delay_ms(self, other):
        if self.nanos is not None and other.nanos is not None:
            return (other.nanos - self.nanos) / 1e6
        return (other.time - self.time) * 1000


def get_packet(row, session, rejected):
    request = row.get("command", "")[:4]
    if request not in ("21B0", "21B1"):
        return None
    try:
        block, payload = unique_reply(row.get("raw_hex") or "") or ("", b"")
        if "21" + block != request or len(payload) != SIZES[block]:
            raise ValueError("request_or_layout")
        stamp = row.get("response_received_at") or row["timestamp"]
        dt = datetime.fromisoformat(stamp)
        if dt.utcoffset() is None:
            raise ValueError("missing_timezone")
        has_receive_time = bool(row.get("response_received_at"))
        nanos = row.get("response_received_monotonic_ns")
        return Packet(block, payload, session, row.get("connection_epoch"), row.get("command_id"), stamp, dt.timestamp(),
                      "kwp_block_response_received_at" if has_receive_time else "kwp_block_timestamp",
                      nanos if has_receive_time and type(nanos) is int else None)
    except (ValueError, KeyError) as error:
        rejected[str(error)] += 1
        return None


def read_sessions(paths):
    packets = {"B0": [], "B1": []}
    pairs, starts = [], []
    sources, rejected, seen = Counter(), Counter(), set()
    duplicates = event_count = 0
    for path in paths:
        for document, group in groupby(events(path), key=itemgetter(0)):
            rows = (row for _, row in group)
            first = next(rows, {})
            session = first.get("session_id") or document
            source = first.get("data_source") if first.get("type") == "session_start" else None
            if source not in ("vehicle", "synthetic", "recording"):
                source = "unknown"
            identity = (source, session)
            event_count += 1
            if identity in seen or source != "vehicle":
                event_count += sum(1 for _ in rows)
                if identity in seen:
                    duplicates += 1
                else:
                    sources[source] += 1
                    seen.add(identity)
                continue
            seen.add(identity)
            sources[source] += 1
            by_command, receive_times, ambiguous, cycles, analysis_rows = {}, {}, set(), [], [first]
            for row in rows:
                event_count += 1
                kind = row.get("type")
                if kind in {"kwp_reading", "kwp_poll_end", "timeline_marker", "dtc_result",
                            "cold_start_begin", "cold_start_phase", "cold_start_end"}:
                    analysis_rows.append(row)
                if kind == "kwp_reading" and row.get("metric_id") in ("rpm", "voltage") and row.get("response_received_at"):
                    observed = row["response_received_at"]
                    nanos = row.get("response_received_monotonic_ns")
                    if isinstance(observed, str):
                        receive_times[row.get("connection_epoch"), row.get("command_id")] = (
                            observed, nanos if type(nanos) is int else None)
                if kind == "kwp_block":
                    packet = get_packet(row, session, rejected)
                    if packet:
                        packets[packet.block].append(packet)
                        if (packet.epoch is None or type(packet.epoch) is int) and type(packet.command) is int:
                            key = (packet.epoch, packet.command)
                            if key in by_command:
                                ambiguous.add(key)
                            by_command[key] = packet
                elif kind == "kwp_poll_cycle" and row.get("status") == "COMPLETE":
                    ids = row.get("command_ids")
                    epoch = row.get("connection_epoch")
                    if not isinstance(ids, list) or len(ids) != 2 or not all(type(i) is int for i in ids):
                        rejected["invalid_cycle_ids"] += 1
                        continue
                    if epoch is not None and type(epoch) is not int:
                        rejected["invalid_cycle_epoch"] += 1
                        continue
                    cycles.append(tuple((epoch, i) for i in ids))
            for key, (stamp, nanos) in receive_times.items():
                packet = by_command.get(key)
                if packet is None or packet.source != "kwp_block_timestamp" or key in ambiguous:
                    continue
                try:
                    at = datetime.fromisoformat(stamp)
                    if at.utcoffset() is not None:
                        by_command[key] = replace(packet, timestamp=stamp, time=at.timestamp(),
                                                  source="kwp_reading_response_received_at", nanos=nanos)
                except ValueError:
                    rejected["invalid_receive_timestamp"] += 1
            paired = set()
            for keys in cycles:
                a, b = [by_command.get(key) for key in keys]
                if (a is None or b is None or (a.block, b.block) != ("B0", "B1") or
                        a.delay_ms(b) < 0 or any(key in paired or key in ambiguous for key in keys)):
                    rejected["cycle_not_paired"] += 1
                    continue
                pairs.append((a, b))
                paired.update(keys)
            report = rpm_start_report(document, analysis_rows)
            if report["attempts"]:
                starts.append({"session_id": session, "archive": path.name, "attempts": report["attempts"]})
    return packets, pairs, starts, sources, rejected, duplicates, event_count


def distribution(values):
    counts = Counter(values)
    size = counts.total()
    return {
        "min": min(counts, default=None), "max": max(counts, default=None), "unique": len(counts),
        "entropy_bits": round(-sum((n / size) * log2(n / size) for n in counts.values()), 6),
        "histogram": dict(sorted(counts.items())),
    }


def pearson(xs, ys):
    n = len(xs)
    if n < 2:
        return None
    sx, sy = sum(xs), sum(ys)
    xx = n * sum(x * x for x in xs) - sx * sx
    yy = n * sum(y * y for y in ys) - sy * sy
    if xx <= 0 or yy <= 0:
        return None
    xy = n * sum(x * y for x, y in zip(xs, ys)) - sx * sy
    return round(xy / sqrt(xx * yy), 6)


def byte_statistics(packets, block):
    stats = []
    transitions = [Counter() for _ in range(SIZES[block])]
    previous = None
    for packet in packets:
        if previous and (previous.session, previous.epoch) == (packet.session, packet.epoch):
            for i, (a, b) in enumerate(zip(previous.data, packet.data)):
                transitions[i][a ^ b] += 1
        previous = packet
    columns = list(zip(*(p.data for p in packets)))
    for i, values in enumerate(columns or [()] * SIZES[block]):
        row = distribution(values)
        row.update(offset=i, signed_min=min((x if x < 128 else x - 256 for x in row["histogram"]), default=None),
                   signed_max=max((x if x < 128 else x - 256 for x in row["histogram"]), default=None),
                   ones=[sum(n for v, n in row["histogram"].items() if v & (1 << bit)) for bit in range(8)],
                   bit_flips=[sum(n for v, n in transitions[i].items() if v & (1 << bit)) for bit in range(8)],
                   xor_histogram=dict(sorted(transitions[i].items())))
        stats.append(row)
    variable = [i for i, c in enumerate(stats) if c["unique"] > 1]
    matches = [[a, b] for j, a in enumerate(variable) for b in variable[j+1:] if columns[a] == columns[b]]
    return {"frames": len(packets), "bytes": stats, "identical_variable_offsets": matches}


def comparison(xs, ys):
    diffs = Counter(abs(a - b) for a, b in zip(xs, ys))
    return {"n": len(xs), "pearson_r": pearson(xs, ys), "absolute_difference_raw": dict(sorted(diffs.items()))}


def summarize(packets, pairs):
    a0 = [p.data for p in packets["B0"]]
    comparisons = {"B0[7]~B0[8]": comparison([a[7] for a in a0], [a[8] for a in a0])}
    for left, right in ((12, 5), (14, 6), (18, 0), (2, 7), (20, 10), (4, 1)):
        comparisons[f"B0[{left}]~B1[{right}]"] = comparison(
            [a.data[left] for a, _ in pairs], [b.data[right] for _, b in pairs])
    state_counts = Counter(p.data[33] for p in packets["B1"])
    state_data = defaultdict(list)
    idle = []
    for a, b in pairs:
        state_data[STATES.get(b.data[33], "UNKNOWN")].append((a, b))
        if b.data[33] == 2 and a.data[21] == b.data[1] == 0 and 20 <= b.data[3] <= 35:
            idle.append((a, b))
    rail = {}
    for state, group in state_data.items():
        actual = [a.data[7] * 10 for a, _ in group]
        target = [b.data[9] * 10 for _, b in group]
        rail[state] = {"n": len(group), "actual_median_bar": median(actual), "target_median_bar": median(target),
                       "actual_max_bar": max(actual), "target_max_bar": max(target),
                       "difference_within_bar_pct": {v: round(100 * sum(abs(a-b) <= v for a,b in zip(actual,target))/len(group), 4)
                                                     for v in (10, 30, 50, 100)}}
    references = {
        "rpm": [b.data[3] for _, b in pairs], "voltage": [a.data[18] for a, _ in pairs],
        "coolant": [a.data[12] for a, _ in pairs], "rail_actual_candidate": [a.data[7] for a, _ in pairs],
        "rail_target_candidate": [b.data[9] for _, b in pairs],
    }
    correlations = {}
    if pairs:
        for block, index in (("B0", 0), ("B1", 1)):
            for offset, values in enumerate(zip(*(pair[index].data for pair in pairs))):
                correlations[f"{block}[{offset}]"] = {name: pearson(values, ref) for name, ref in references.items()}
    return {"phase_counts_by_raw_state": dict(sorted(state_counts.items())), "rail_by_phase": rail,
            "rail_paired_pearson": pearson(references["rail_actual_candidate"], references["rail_target_candidate"]),
            "idle": {"selected": len(idle), "within_32": sum(abs(b.data[3]-b.data[27]) <= 1 for _, b in idle),
                     "hot_target_histogram_rpm": dict(sorted(Counter(b.data[27]*32 for _,b in idle if b.data[5] >= 110).items())),
                     "hot_b0_target_histogram_rpm": dict(sorted(Counter(b.data[27]*32 for a,b in idle if a.data[12] >= 110).items()))},
            "stopped_speed_raw": dict(sorted(Counter(a.data[21] for a, _ in state_data["STOPPED"]).items())),
            "phase_byte_ranges": {
                state: {block: [{"min": min(values), "max": max(values), "unique": len(set(values))} for values in
                                 zip(*(row[index].data for row in group))]
                        for block,index in (("B0",0),("B1",1))}
                for state, group in state_data.items() if group
            },
            "compared_channels": comparisons, "correlation_with_references": correlations}


def phase_start_episodes(pairs):
    """Report transitions in the candidate state byte; interrupted/closed cranks stay unknown."""
    episodes = []
    pending = []
    previous = None
    for a, b in pairs:
        continuous = previous and (b.session, b.epoch) == (previous.session, previous.epoch) and 0 < b.time - previous.time <= 2.5
        if pending and (not continuous or b.data[33] != 1):
            outcome = STATES.get(b.data[33], "UNKNOWN") if continuous else "UNKNOWN"
            episodes.append(episode(pending, outcome))
            pending = []
        if b.data[33] == 1:
            pending.append((a, b))
        previous = b
    if pending:
        episodes.append(episode(pending, "UNKNOWN"))
    return episodes


def episode(rows, outcome):
    a0, b0 = rows[0]
    return {"session": a0.session, "first_cranking_at": b0.timestamp, "then": outcome,
            "coolant_c": a0.data[12]-50, "cranking_samples": len(rows),
            "rpm_median": median(b.data[3]*32 for _, b in rows),
            "minimum_voltage_v": min(a.data[18] for a, _ in rows)/10,
            "maximum_actual_candidate_bar": max(a.data[7] for a, _ in rows)*10}


def write_csv(folder, packets, pairs, extra_map):
    with (folder / "paired.csv").open("x", encoding="utf-8", newline="") as stream:
        writer = csv.writer(stream)
        writer.writerow(["session", "epoch", "b0_at", "b1_at", "b0_id", "b1_id", "delta_ms", "b0_clock", "b1_clock", "state",
                         TARGET+"-actual_candidate", *FIELDS, *extra_map,
                         *(f"{b}[{i}]" for b, size in SIZES.items() for i in range(size))])
        for a,b in pairs:
            values = {"B0":a.data,"B1":b.data}
            decoded = {k:field_value(values[f[0]], f) for k,f in FIELDS.items()}
            difference = decoded[TARGET]-decoded[ACTUAL] if decoded[TARGET] is not None and decoded[ACTUAL] is not None else None
            writer.writerow([a.session,a.epoch,a.timestamp,b.timestamp,a.command,b.command,round(a.delay_ms(b),3),
                             a.source,b.source,STATES.get(b.data[33],"UNKNOWN"),difference,*decoded.values(),
                             *(field_value(values[f[0]], f) for f in extra_map.values()),*a.data,*b.data])
    with (folder / "frames.csv").open("x", encoding="utf-8", newline="") as stream:
        writer = csv.writer(stream)
        writer.writerow(["session","epoch","timestamp","command_id","block","payload_hex"])
        for rows in packets.values():
            writer.writerows((p.session,p.epoch,p.timestamp,p.command,p.block,p.data.hex()) for p in rows)


def write_plots(folder, pairs, selected):
    try:
        import matplotlib
        matplotlib.use("Agg")
        import matplotlib.pyplot as plt
    except ImportError as error:
        raise ValueError("Plots require matplotlib in the current Python environment") from error
    for number, session in enumerate(selected, 1):
        rows = [(a,b) for a,b in pairs if a.session == session]
        if not rows:
            raise ValueError("No paired vehicle data for plot: " + session)
        t0 = rows[0][0].time
        ta, tb = [[p.time-t0 for p in side] for side in zip(*rows)]
        actual = [field_value(a.data,FIELDS[ACTUAL]) for a,_ in rows]
        target = [field_value(b.data,FIELDS[TARGET]) for _,b in rows]
        figure, axes = plt.subplots(4, 1, sharex=True, figsize=(12, 7), layout="constrained")
        axes[0].plot(tb,[b.data[3]*32 for _,b in rows],label="B1 RPM")
        axes[1].plot(ta,[a.data[18]/10 for a,_ in rows],label="B0 voltage (V)")
        axes[2].plot(ta,actual,label="B0 actual candidate (bar)")
        axes[2].plot(tb,target,label="B1 target candidate (bar)")
        axes[3].plot(tb,[t-a if t is not None and a is not None else None for a,t in zip(actual,target)],
                     label="Target − actual (paired, sampled sequentially)")
        for ax in axes:
            ax.legend(loc="upper right")
            ax.grid(alpha=.25)
        axes[-1].set_xlabel("Seconds since first B0")
        figure.savefig(folder / f"session-{number}.png", dpi=150)
        plt.close(figure)


def word_def(text):
    block, offset = text.split(":")
    offset = int(offset)
    if block not in SIZES or not 0 <= offset < SIZES[block]-1:
        raise ValueError("Unknown 16-bit field location: " + text)
    return block, offset


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("sources", nargs="+", type=Path)
    parser.add_argument("--out", type=Path, required=True, help="New directory for generated files")
    parser.add_argument("--map", type=Path, help="Optional experimental JSON map with seven-field scalar definitions")
    parser.add_argument("--word", action="append", default=[], metavar="BLOCK:OFFSET")
    parser.add_argument("--plots", action="append", default=[], metavar="SESSION_ID")
    args = parser.parse_args()
    extra = validate_map(json.loads(args.map.read_text(encoding="utf-8"))) if args.map else {}
    if extra.keys() & FIELDS.keys():
        parser.error("Experimental map field IDs must be unique")
    locations = [(word_def(w)) for w in args.word] or [("B0",26),*(("B1",i) for i in range(35,45,2))]
    packets, pairs, starts, sources, rejected, duplicates, count = read_sessions(args.sources)
    words = {}
    for b,i in locations:
        words[f"{b}[{i}..{i+1}]"] = {f"{'i' if signed else 'u'}16_{endian}": distribution(
            int.from_bytes(p.data[i:i+2],endian,signed=signed) for p in packets[b])
            for endian in ("big","little") for signed in (False,True)}
    sources_sha = {}
    for p in args.sources:
        with p.open("rb") as stream:
            sources_sha[p.name] = hashlib.file_digest(stream, "sha256").hexdigest()
    report = {"schema_version":1,"map":MAP_ID,"acceptance":"explicit session_start data_source=vehicle only",
              "source_sha256":sources_sha,"sessions_by_source":sources,"duplicates":duplicates,"event_count":count,
              "rejected":rejected,"paired_cycles":len(pairs),"paired_sessions":len({a.session for a,_ in pairs}),
              "paired_without_epoch":sum(a.epoch is None for a,_ in pairs),
              "median_b0_to_b1_ms":round(median(a.delay_ms(b) for a,b in pairs),3) if pairs else None,
              "paired_clocks":Counter("monotonic_receive" if a.nanos is not None and b.nanos is not None
                                      else f"{a.source}/{b.source}" for a,b in pairs),
              "blocks":{b:byte_statistics(rows,b) for b,rows in packets.items()},"words":words,
              "candidate_state_cranking":phase_start_episodes(pairs),"recorded_rpm_start_report":starts,
              **summarize(packets,pairs)}
    args.out.mkdir(parents=True, exist_ok=False)
    (args.out / "report.json").write_text(json.dumps(report,indent=2,ensure_ascii=False)+"\n",encoding="utf-8")
    write_csv(args.out, packets, pairs, extra)
    if args.plots:
        write_plots(args.out, pairs, args.plots)
    print(f"{dict(sources)}; {len(pairs)} vehicle pairs; {count} events; {args.out}")


if __name__ == "__main__":
    main()
