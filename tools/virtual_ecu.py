"""Replay checksum-verified Rexton KWP frames over a local TCP ELM interface."""
import argparse
from bisect import bisect_right
from collections import Counter, defaultdict
from contextlib import nullcontext
from dataclasses import dataclass, replace
from datetime import datetime
import json
from pathlib import Path
import re
import socket
import socketserver
from time import monotonic_ns, sleep, time_ns
from zipfile import ZipFile

from rexton_data.kwp import physical_payload
from rexton_data.sessions import events

BLOCKS = {"B0", "B1", "B2"}
IDENTIFICATION = {"1A80", "1A81", "1A90", "1A91", "1A9A"}
INIT = "ATZ ATE0 ATL0 ATH1 ATS0 ATSP5 ATAL ATSH8110F1 ATST32 ATSW00 ATIB10 ATFI 1081 3E".split()
BRC_MAGIC = b"\x10CARSCANNERRECORD"
BRC_PID_BOUNDARY = b"\x90\x61\xd5\x00"


@dataclass(frozen=True)
class RecordedReply:
    frame: bytes
    received_ns: int | None = None
    command_id: int | None = None
    event_index: int | None = None


def strict_reply(text, command, negative=False):
    request = bytes.fromhex(command)
    pending = bytes([0x7F, request[0], 0x78])
    frames = {bytes.fromhex(line) for line in text.splitlines() if line.strip()}
    terminal = {frame: physical_payload(frame) for frame in frames}
    terminal = {frame: payload for frame, payload in terminal.items() if payload != pending}
    if len(terminal) != 1:
        raise ValueError("absent or conflicting frames")
    frame, payload = terminal.popitem()
    if negative:
        valid = len(payload) == 3 and payload[:2] == pending[:2]
    elif command == "1802FF00":
        valid = len(payload) >= 2 and payload[0] == 0x58 and len(payload) == 2 + payload[1] * 3
    else:
        valid = payload[:2] == bytes([request[0] + 0x40, request[1]])
    if not valid:
        raise ValueError("response SID or identifier mismatch")
    return frame


def select_recording(path, document=None, epoch=None, scan_id=None):
    """Select one physical session and connection epoch with all three blocks."""
    sources = {}
    event_indices = Counter()
    recorded = defaultdict(lambda: defaultdict(list))
    scan_records = defaultdict(lambda: defaultdict(lambda: defaultdict(list)))
    for name, row in events(path):
        event_index = event_indices[name]
        event_indices[name] += 1
        if document is not None and name != document:
            continue
        if row.get("type") == "session_start":
            sources[name] = row.get("data_source")
        if sources.get(name) != "vehicle" or row.get("data_source", "vehicle") != "vehicle":
            continue
        mode = row.get("type")
        command = row.get("command", "")
        status = row.get("status")
        timed = mode == "kwp_block" or mode == "dtc_result"
        if mode == "kwp_block" and status == "RAW_RECEIVED":
            command = command[:4]
            if command not in ("21B0", "21B1", "21B2"):
                continue
        elif mode == "dtc_result" and status == "LIST_RECEIVED":
            if command != "1802FF00":
                continue
        elif mode == "kwp_local_discovery_result" and status in ("SUPPORTED", "NEGATIVE_RESPONSE"):
            if row.get("scan_role") not in ("DISCOVERY", "IDENTIFICATION") or not read_command(command):
                continue
        else:
            continue
        seen_epoch = row.get("connection_epoch")
        if epoch is not None and seen_epoch != epoch:
            continue
        try:
            frame = strict_reply(row.get("raw_hex") or "", command, status == "NEGATIVE_RESPONSE")
            stamp = row.get("response_received_at") or row.get("timestamp")
            received = round(datetime.fromisoformat(stamp).timestamp() * 1_000_000_000) if timed and stamp else None
        except ValueError:
            continue
        key = name, seen_epoch
        reply = RecordedReply(frame, received, row.get("command_id"), event_index)
        if timed:
            recorded[key][command].append(reply)
        else:
            scan_records[key][row.get("scan_id")][command].append(reply)
    for name, token in dict.fromkeys([*recorded, *scan_records]):
        key = name, token
        scans = scan_records[key]
        if scan_id is not None and scan_id not in scans:
            continue
        selected = scans[scan_id] if scan_id is not None else max(scans.values(), key=len, default={})
        blocks = dict(selected | recorded[key])
        if all("21" + identifier in blocks for identifier in BLOCKS):
            for command, replies in blocks.items():
                timed_replies = [reply for reply in replies if reply.received_ns is not None]
                if timed_replies:
                    blocks[command] = sorted(timed_replies, key=lambda reply: reply.received_ns)
            return name, token, dict(blocks)
    raise ValueError("No matching vehicle session/epoch with verified B0, B1 and B2")


def read_command(command):
    return re.fullmatch(r"21[0-9A-F]{2}", command) is not None or command in IDENTIFICATION


def byte_patch(text):
    spec = re.fullmatch(r"(B[012]):([0-9]{1,3})=([0-9A-F]{2})", text.upper())
    if not spec:
        raise argparse.ArgumentTypeError("expected BLOCK:decimal_offset=hex_byte, e.g. B2:0=8C")
    block, offset, value = spec.groups()
    return "21" + block, int(offset), int(value, 16)


def patched(frame, replacements):
    head = 3 if frame[0] & 0x3F else 4
    result = bytearray(frame)
    for index, value in replacements.items():
        position = head + 2 + index
        if position >= len(frame) - 1:
            raise ValueError(f"Data offset {index} lies outside the recorded frame")
        result[position] = value
    result[-1] = sum(result[:-1]) & 255
    return bytes(result)


def kwp_frame(payload):
    length = len(payload)
    head = bytes([0x80 | length, 0xF1, 0x10]) if length <= 63 else bytes([0x80, 0xF1, 0x10, length])
    raw = head + payload
    return raw + bytes([sum(raw) & 255])


class VirtualElm:
    def __init__(self, packets, patches=(), freeze=False, now=monotonic_ns):
        self.packets = {
            command: [sample if isinstance(sample, RecordedReply) else RecordedReply(sample) for sample in samples]
            for command, samples in packets.items()
        }
        self.modified = set()
        self.freeze = freeze
        self.now = now
        for command, index, value in patches:
            self.packets[command] = [replace(sample, frame=patched(sample.frame, {index: value}))
                                     for sample in self.packets[command]]
            self.modified.add(command)
        self.times = {command: [sample.received_ns for sample in samples]
                      for command, samples in self.packets.items() if samples[0].received_ns is not None}
        # Anchor to telemetry, even if a DTC result happens to precede the first poll.
        self.capture_start = min((points[0] for command, points in self.times.items()
                                  if command in ("21B0", "21B1", "21B2")), default=0)
        self.reset()

    def reset(self):
        self.echo = self.spaces = True
        self.linefeeds = self.headers = self.ready = self.session = False
        self.user_protocol = 0
        self.playback_started = None
        self.last_samples = {}

    def replay_reply(self, command):
        samples = self.packets.get(command)
        if not samples:
            return None, 0
        timestamps = self.times.get(command)
        if timestamps is None:
            # One selected scan may have repeated identical replies. Conflicts are unknown.
            if len({sample.frame for sample in samples}) != 1 and command not in ("21B0", "21B1", "21B2"):
                return None, 0
            return samples[0], 0
        if self.freeze:
            return samples[0], 0
        if self.playback_started is None:
            self.playback_started = self.now()
        virtual_now = self.capture_start + self.now() - self.playback_started
        index = bisect_right(timestamps, virtual_now) - 1
        if index >= 0:
            return samples[index], 0
        # The first response can arrive at its recorded relative time.
        wait_ns = timestamps[0] - virtual_now
        return (samples[0], wait_ns) if wait_ns <= 2_000_000_000 else (None, 0)

    def adapter(self, cmd):
        if cmd in ("ATZ", "ATWS", "ATI"):
            if cmd != "ATI":
                self.reset()
            return "ELM327 v2.3"
        if cmd == "ATD":
            self.reset()
            return "OK"
        if cmd == "AT@1":
            return "Rexton Virtual ECU"
        if cmd == "ATDP":
            return "ISO 14230-4 KWP (FAST INIT)"
        if cmd == "ATDPN":
            return "A5" if not self.user_protocol else "5"
        if cmd == "ATRV":
            data = physical_payload(self.packets["21B0"][0].frame)[2:]
            return f"{data[18] / 10:.1f}V" if len(data) == 28 and data[18] != 0xFF else "?"
        flags = {"E": "echo", "L": "linefeeds", "S": "spaces", "H": "headers"}
        if re.fullmatch(r"AT[ELSH][01]", cmd):
            setattr(self, flags[cmd[2]], cmd[3] == "1")
            return "OK"
        if cmd in ("ATSP0", "ATSP5", "ATTP5"):
            self.user_protocol = int(cmd[-1])
            self.ready = self.session = False
            return "OK"
        if cmd == "ATFI":
            self.ready = True
            return "BUS INIT: OK"
        if cmd in ("ATAL", "ATNL", "ATIB10", "ATSH8110F1", "ATSH8210F1") or re.fullmatch(r"AT(?:(?:ST|SW)[0-9A-F]{2}|AT[012]|DLC[01])", cmd):
            return "OK"
        return "?"

    def exchange(self, raw):
        cmd = "".join(raw.decode("ascii", "replace").upper().split())
        echo = self.echo
        origin = "adapter_simulation"
        frame = None
        sample = None
        wait_ns = 0
        if cmd.startswith("AT"):
            answer = self.adapter(cmd)
        elif cmd == "1081" and self.ready:
            if not self.session:
                self.playback_started = None
                self.last_samples.clear()
            self.session = True
            frame = kwp_frame(b"\x50\x81")
        elif cmd in ("3E", "3E01") and self.session:
            frame = kwp_frame(b"\x7e")
        else:
            request = cmd[:-1] if re.fullmatch(r"21[0-9A-F]{2}[1-9]", cmd) else cmd
            if (read_command(request) or request == "1802FF00") and self.session:
                sample, wait_ns = self.replay_reply(request)
                if sample is not None:
                    frame = sample.frame
                    origin = "patched_replay" if request in self.modified else "recorded_vehicle_replay"
                else:
                    answer = "NO DATA"
                    origin = "unsupported_by_replay"
            else:
                answer = "NO DATA" if read_command(request) or re.fullmatch(r"01[0-9A-F]{2}", cmd) else "?"
        payload = physical_payload(frame) if frame else None
        if frame:
            output = (frame if self.headers else payload).hex().upper()
            answer = " ".join(output[i:i+2] for i in range(0, len(output), 2)) if self.spaces else output
        separator = b"\r\n" if self.linefeeds else b"\r"
        rx = (raw.rstrip(b"\r\n") + separator if echo else b"") + answer.encode("ascii") + separator + b">"
        row = dict(data_source="virtual_ecu", time_ns=time_ns(), command=cmd, response_origin=origin,
                   tx_hex=raw.hex().upper(), rx_hex=rx.hex().upper(),
                   frame_hex=frame.hex().upper() if frame else None,
                   payload_hex=payload.hex().upper() if payload else None, response=answer)
        if sample is not None:
            row.update(recorded_event_index=sample.event_index, recorded_command_id=sample.command_id,
                       recorded_received_ns=sample.received_ns, delay_ns=wait_ns,
                       repeated_sample=self.last_samples.get(request) == sample)
            self.last_samples[request] = sample
        return rx, row


class ElmHandler(socketserver.StreamRequestHandler):
    def handle(self):
        adapter = VirtualElm(self.server.packets, self.server.patches, self.server.freeze)
        self.request.settimeout(30)
        buf = bytearray()
        try:
            while value := self.rfile.read(1):
                if value == b"\r":
                    if buf:
                        response, info = adapter.exchange(bytes(buf) + value)
                        if info.get("delay_ns"):
                            sleep(info["delay_ns"] / 1_000_000_000)
                        info.update(recorded_document=self.server.document, recorded_epoch=self.server.epoch)
                        if self.server.journal:
                            self.server.journal.write(json.dumps(info) + "\n")
                            self.server.journal.flush()
                        self.wfile.write(response)
                        buf.clear()
                elif value != b"\n":
                    if len(buf) >= 64:
                        self.wfile.write(b"?\r>")
                        return
                    buf.extend(value)
        except (ConnectionError, TimeoutError):
            return


def serve(args):
    document, epoch, packets = select_recording(args.source, args.document, args.epoch, args.scan_id)
    VirtualElm(packets, args.set, args.freeze)  # Reject out-of-range edits before binding.
    dest = args.journal.open("x", encoding="utf-8") if args.journal else nullcontext()
    with dest as journal, socketserver.TCPServer((args.host, args.port), ElmHandler) as server:
        server.packets, server.patches, server.freeze, server.journal = packets, args.set, args.freeze, journal
        server.document, server.epoch = document, epoch
        print(f"Virtual ECU {server.server_address[0]}:{server.server_address[1]}", flush=True)
        try:
            server.serve_forever()
        except KeyboardInterrupt:
            pass


def probe(args):
    commands = [s.upper() for s in args.read] if args.read else ["21B0", "21B1", "21B2"]
    if not all(read_command(s) for s in commands):
        raise ValueError("probe accepts only 21XX and documented 1A options")
    with socket.create_connection((args.host, args.port), timeout=5) as conn, conn.makefile("rb") as reader:
        for command in INIT + commands:
            conn.sendall((command + "\r").encode("ascii"))
            info = bytearray()
            while b">" not in info and len(info) < 10_000:
                part = reader.read(1)
                if not part:
                    raise ValueError("TCP connection ended before ELM prompt")
                info.extend(part)
            if info[-1:] != b">":
                raise ValueError("Overlong ELM response")
            print(json.dumps({"command": command, "rx_hex": info.hex().upper()}))


def analyze(files):
    baseline = {}
    for file_index, path in enumerate(files):
        summary = defaultdict(Counter)
        payloads = defaultdict(list)
        with path.open(encoding="utf-8") as journal:
            for line in journal:
                row = json.loads(line)
                if row.get("data_source") != "virtual_ecu":
                    raise ValueError("Expected Virtual ECU journal")
                summary[row["command"]][row["response_origin"]] += 1
                if row["payload_hex"]:
                    payloads[row["command"]].append(bytes.fromhex(row["payload_hex"]))
        for command, rows in sorted(summary.items()):
            ps = payloads[command]
            size = max(map(len, ps), default=0)
            positive = [p for p in ps if p[0] in (0x61, 0x5A)]
            values_by_offset = {i - 2: sorted({p[i] for p in positive if len(p) > i}) for i in range(2, size)}
            changes = {i: values for i, values in values_by_offset.items() if len(values) > 1}
            first = positive[0][2:] if positive else None
            if file_index == 0:
                baseline[command] = first
            reference = baseline.get(command)
            diff = {i: [before, after] for i, (before, after) in enumerate(zip(reference, first))
                    if before != after} if reference is not None and first is not None and len(reference) == len(first) else None
            print(json.dumps(dict(journal=path.name, command=command, exchanges=rows,
                                  payload_lengths=sorted({len(p) for p in ps}), varying_data_offsets=changes,
                                  data_offsets_changed_from_baseline=diff)))


def brc_metadata(data):
    def length_string(offset):
        if offset >= len(data) or offset + 1 + data[offset] > len(data):
            raise ValueError("truncated BRC string")
        end = offset + 1 + data[offset]
        return data[offset+1:end].decode("utf-8"), end

    if not data.startswith(BRC_MAGIC) or len(data) < 32:
        raise ValueError("not a supported BRC recording")
    version = int.from_bytes(data[17:21], "little")
    _, offset = length_string(21)  # VIN is intentionally not exported.
    _, offset = length_string(offset)
    _, offset = length_string(offset)
    offset += 8
    seen = set()
    while (start := data.find(BRC_PID_BOUNDARY, offset)) >= 0:
        offset = start + len(BRC_PID_BOUNDARY)
        try:
            if len(data) < offset + 4:
                break
            number = int.from_bytes(data[offset:offset+4], "little")
            name, following = length_string(offset + 4)
            internal, end = length_string(following)
        except (ValueError, UnicodeDecodeError):
            continue
        if not (name and internal and all(ch.isprintable() for ch in name + internal)):
            continue
        offset = end
        entry = (number, name, internal)
        if entry not in seen:
            seen.add(entry)
            yield dict(record_format_version=version, pid_record_number=number, name=name, internal_name=internal)


def pid_metadata(path):
    if path.is_dir():
        yield from (row for member in sorted(path.rglob("*.brc")) for row in brc_metadata(member.read_bytes()))
    elif path.suffix.lower() == ".zip":
        with ZipFile(path) as backup:
            for member in backup.infolist():
                if member.filename.lower().endswith(".brc"):
                    yield from brc_metadata(backup.read(member))
    else:
        yield from brc_metadata(path.read_bytes())


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="action", required=True)
    server = sub.add_parser("serve")
    server.add_argument("source", type=Path)
    server.add_argument("--document", help="exact ZIP member name")
    server.add_argument("--epoch", type=int)
    server.add_argument("--scan-id", help="use one exact recorded discovery pass")
    server.add_argument("--host", default="127.0.0.1")
    server.add_argument("--port", type=int, default=35000)
    server.add_argument("--set", type=byte_patch, action="append", default=[])
    server.add_argument("--freeze", action="store_true", help="use each block's first captured frame")
    server.add_argument("--journal", type=Path)
    client = sub.add_parser("probe")
    client.add_argument("--host", default="127.0.0.1")
    client.add_argument("--port", type=int, default=35000)
    client.add_argument("--read", action="append", default=[])
    inspect = sub.add_parser("analyze")
    inspect.add_argument("journal", nargs="+", type=Path)
    metadata = sub.add_parser("pids")
    metadata.add_argument("source", type=Path, help="Car Scanner BRC recording, backup ZIP or directory")
    args = parser.parse_args()
    try:
        if args.action == "serve":
            serve(args)
        elif args.action == "probe":
            probe(args)
        elif args.action == "analyze":
            analyze(args.journal)
        else:
            for row in pid_metadata(args.source):
                print(json.dumps(row, ensure_ascii=False))
    except (OSError, ValueError) as error:
        parser.exit(1, f"{error}\n")


if __name__ == "__main__":
    main()
