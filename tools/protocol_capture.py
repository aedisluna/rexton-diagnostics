"""Reconstruct ELM exchanges from HobDrive TRACE and BLE captures without sending commands."""
import argparse
from contextlib import nullcontext
from dataclasses import dataclass, field
from datetime import datetime, timedelta
import json
from pathlib import Path
import re
import sys

from rexton_data.hci_capture import btsnoop, json_fields, parse_ws, pdml_fields

SERVICE = {
    0x81: "start_communication", 0x82: "stop_communication",
    0x10: "start_diagnostic_session", 0x20: "stop_diagnostic_session",
    0x3E: "tester_present", 0x30: "io_control_by_local_identifier", 0x2F: "io_control_by_common_identifier",
    0x31: "routine_start_candidate", 0x32: "routine_stop_candidate", 0x33: "routine_result_candidate",
    0x1A: "read_ecu_identification", 0x21: "read_local_identifier",
}
CLOCK_EPOCH = datetime(1970, 1, 1)
TRACE_LINE = re.compile(r"^\s*\[(?:TRACE|DEBUG|DUMP\s*|INFO|WARN|ERROR)\]\s*(.*?)\s*\[([^\]]+)\]\s*(.*)$")


def hex_bytes(text):
    compact = re.sub(r"\s+", "", text).upper()
    if not re.fullmatch(r"(?:[0-9A-F]{2})+", compact):
        return None
    return bytes.fromhex(compact)


def physical_frame(raw):
    """Recognize physical KWP tester F1 and ECU 10 in either direction."""
    if len(raw) < 5 or raw[0] & 0xC0 != 0x80 or raw[1:3] not in (b"\xf1\x10", b"\x10\xf1"):
        return None
    length = raw[0] & 0x3F
    head = 3
    if length == 0:
        length, head = raw[3], 4
    checksum = len(raw) == head + length + 1 and sum(raw[:-1]) & 255 == raw[-1]
    return dict(raw_hex=raw.hex().upper(), header_hex=raw[:head].hex().upper(),
                destination=f"{raw[1]:02X}", source=f"{raw[2]:02X}",
                payload_hex=raw[head:-1].hex().upper() if checksum else None,
                payload_length=length if checksum else None, checksum_valid=checksum)


def request_hex(command):
    raw = hex_bytes(command)
    if raw is None and re.fullmatch(r"[0-9A-F]{4}[1-9]", command):
        raw = bytes.fromhex(command[:4])  # ELM count hint for a two-byte request.
    if not raw:
        return None
    physical = physical_frame(raw)
    if physical is not None and physical["destination"] == "10" and physical["checksum_valid"]:
        return bytes.fromhex(physical["payload_hex"])
    return None if physical is not None else raw


def trace_time(text):
    if not text:
        return None
    norm = re.sub(r"\s+", " ", text.strip())
    for fmt in ("%d.%m.%Y %H:%M:%S.%f", "%d.%m.%y %H:%M:%S.%f", "%Y-%m-%d %H:%M:%S.%f",
                "%Y-%m-%dT%H:%M:%S.%f", "%d.%m.%Y %H:%M:%S", "%d.%m.%y %H:%M:%S"):
        try:
            return (datetime.strptime(norm, fmt) - CLOCK_EPOCH) // timedelta(microseconds=1)
        except ValueError:
            continue
    return None


@dataclass
class Session:
    link: str
    clock: str
    mode: str | None = None
    kwp: bool = False
    headers: bool | None = None
    session: int = 0
    wakeup_message: str | None = None
    wakeup_interval: str | None = None
    last_request: str | None = None
    consecutive: int = 0
    tx: bytearray = field(default_factory=bytearray)
    rx: bytearray = field(default_factory=bytearray)
    pending: list = field(default_factory=list)
    rx_micros: int | None = None
    response_pending: bool = False

    def begin(self, value, stamp, original=None):
        command = re.sub(r"\s+", "", value).upper()
        if command == self.last_request:
            self.consecutive += 1
        else:
            self.last_request, self.consecutive = command, 1
        self.pending.append((command, value, stamp, original, self.consecutive))

    def result(self, body, stamp, *, prompt=None, raw=None, issue=None):
        owned = len(self.pending) == 1
        command, sent, at, original, repeats = self.pending.pop(0) if self.pending else (None, None, None, None, None)
        req = request_hex(command) if owned and command and not command.startswith("AT") else None
        frames, app_payloads = [], []
        echo = False
        lines = []
        for line in re.split(r"[\r\n]+", body.strip()):
            line = re.sub(r"^SEARCHING\.*\s*", "", line.strip(), flags=re.IGNORECASE)
            if not line:
                continue
            if command and re.sub(r"\s+", "", line).upper() == command:
                echo = True
                continue
            lines.append(line)
            value = hex_bytes(line)
            if value is None:
                continue
            frame = physical_frame(value)
            if frame is not None:
                frames.append(frame)
                if frame["checksum_valid"] and frame["source"] == "10":
                    self.kwp = True
                    app_payloads.append((bytes.fromhex(frame["payload_hex"]), "checksum_verified"))
            elif self.kwp and self.headers is not True:
                app_payloads.append((value, "headerless"))
        codes, positives = [], []
        if req:
            for payload, proof in app_payloads:
                if len(payload) == 3 and payload[:2] == bytes([0x7F, req[0]]):
                    codes.append(dict(nrc=f"{payload[2]:02X}", evidence=proof))
                elif req[0] in SERVICE and payload[:1] == bytes([req[0] | 0x40]):
                    echoed = 2 if req[0] == 0x2F else 1 if req[0] in (0x1A, 0x21, 0x30, 0x31, 0x32, 0x33) else 0
                    if len(req) > echoed and payload[1:1+echoed] == req[1:1+echoed]:
                        positives.append(proof)
        if issue is not None:
            status = issue
        elif not owned:
            status = "AMBIGUOUS_TX" if command else "UNSOLICITED_RX"
        elif "NO DATA" in lines:
            status = "ELM_NO_DATA"
        elif any(x["nrc"] != "78" for x in codes):
            status = "CONFLICTING_RESPONSE" if positives else "KWP_NEGATIVE"
        elif positives:
            status = "KWP_POSITIVE"
        elif codes:
            status = "KWP_RESPONSE_PENDING"
        elif any(not f["checksum_valid"] for f in frames):
            status = "INVALID_KWP_FRAME"
        elif req and app_payloads:
            status = "KWP_UNMATCHED_PAYLOAD"
        elif any(x in ("STOPPED", "?", "BUS ERROR", "UNABLE TO CONNECT") for x in lines):
            status = "ELM_ERROR"
        else:
            status = "ADAPTER_MESSAGE"
        phase = SERVICE.get(req[0]) if req and self.kwp else None
        config_before = dict(message=self.wakeup_message, interval_hex=self.wakeup_interval)
        previous_session = self.session
        previous_mode = self.mode
        if status == "KWP_POSITIVE" and "checksum_verified" in positives:
            if phase in ("start_communication", "start_diagnostic_session"):
                self.session += 1
                self.mode = sent
            elif phase in ("stop_communication", "stop_diagnostic_session"):
                self.session += 1
                self.mode = None
        self.response_pending = status == "KWP_RESPONSE_PENDING"
        if self.response_pending:
            self.pending.insert(0, (command, sent, at, original, repeats))
        if owned and command and command.startswith("AT") and status == "ADAPTER_MESSAGE":
            if command in ("ATZ", "ATWS"):
                self.session += 1
                self.mode = None
                self.kwp, self.headers = False, None
                self.wakeup_message, self.wakeup_interval = None, None
            if "OK" in lines:
                if command in ("ATH0", "ATH1"):
                    self.headers = command.endswith("1")
                elif command in ("ATSP5", "ATTP5"):
                    self.kwp = True
                elif re.fullmatch(r"AT(?:SP|TP)[0-9A-C]", command):
                    self.kwp = False
                elif command.startswith("ATWM"):
                    self.wakeup_message = command[4:] or None
                elif re.fullmatch(r"ATSW[0-9A-F]{2}", command):
                    self.wakeup_interval = command[4:]
            if command == "ATDPN" and lines and lines[-1] in ("5", "A5"):
                self.kwp = True
        matches_wakeup = not owned and command is None and self.wakeup_message is not None and self.wakeup_interval != "00" and any(
            frame["checksum_valid"] and (frame["raw_hex"] == self.wakeup_message or
            frame["payload_hex"] == self.wakeup_message) for frame in frames
        )
        return dict(clock=self.clock, link=self.link, tx_micros=at, rx_micros=stamp,
                    latency_ms=round((stamp-at)/1000, 3) if at is not None and stamp is not None and stamp >= at else None,
                    session_id=f"{self.link}:{previous_session}", session_id_after=f"{self.link}:{self.session}",
                    diagnostic_session=previous_mode, diagnostic_session_after=self.mode,
                    request=command, request_text=sent, tx_hex=original.hex().upper() if original else None,
                    rx_hex=raw.hex().upper() if raw is not None else None, response_text=body,
                    diagnosed_service=f"{req[0]:02X}" if req and self.kwp else None, procedure_role_candidate=phase,
                    request_payload_hex=req.hex().upper() if req and self.kwp else None,
                    consecutive_request_number=repeats, repeated_by_empty_cr=original == b"\r",
                    echo_seen=echo, prompt_seen=prompt, status=status,
                    frames=frames, positive_evidence=positives, negative_response_codes=codes,
                    headerless_payloads=[p.hex().upper() for p, proof in app_payloads if proof == "headerless"],
                    wakeup_before=config_before,
                    wakeup_after=dict(message=self.wakeup_message, interval_hex=self.wakeup_interval),
                    auto_wakeup_candidate=matches_wakeup)


def elm_stream(chunks, clock):
    links = {}
    for chunk in chunks:
        s = links.setdefault(chunk.link, Session(chunk.link, clock))
        if chunk.direction in ("END", "GAP"):
            yield from flush(s, "TRANSPORT_DISCONNECTED" if chunk.direction == "END" else "CAPTURE_GAP")
            del links[chunk.link]
        elif chunk.direction == "TX":
            for byte in chunk.value:
                if byte == 0x0A and not s.tx:
                    continue
                s.tx.append(byte)
                if byte == 0x0D:
                    tx = bytes(s.tx)
                    s.tx.clear()
                    command = tx[:-1].decode("ascii", "replace").strip() or s.last_request
                    if command:
                        if s.response_pending:
                            yield from flush(s, "PENDING_INTERRUPTED_BY_TX")
                        s.begin(command, chunk.micros, tx)
            if len(s.tx) > 262144:
                raise ValueError("Unframed TX exceeds capture buffer")
        else:
            for byte in chunk.value:
                s.rx.append(byte)
                s.rx_micros = chunk.micros
                if byte == 0x3E:
                    rx = bytes(s.rx)
                    s.rx.clear()
                    yield s.result(rx[:-1].decode("ascii", "replace"), chunk.micros, prompt=True, raw=rx)
            if len(s.rx) > 262144:
                raise ValueError("Unframed RX exceeds capture buffer")
    for s in links.values():
        yield from flush(s, "END_OF_CAPTURE")


def flush(s, cause):
    while s.pending or s.rx.strip():
        rx = bytes(s.rx)
        s.rx.clear()
        yield s.result(rx.decode("ascii", "replace"), s.rx_micros if rx else None, prompt=False, raw=rx, issue=cause)
    if s.tx.strip():
        tx = bytes(s.tx)
        s.tx.clear()
        s.begin(tx.decode("ascii", "replace"), None, tx)
        yield s.result("", None, prompt=False, issue="INCOMPLETE_TX")


def hobdrive(lines):
    session = Session("hobdrive", "hobdrive_local")
    reply = None
    reply_at = None
    for original in lines:
        line = original.rstrip("\r\n")
        match = TRACE_LINE.match(line)
        if not match:
            if reply is not None and line.strip() and not line.lstrip().startswith("["):
                reply.append(line)
            continue
        stamp, category, message = match.groups()
        if reply is not None:
            yield session.result("\n".join(reply), reply_at)
            reply = None
        if category != "OBD2Engine":
            continue
        at = trace_time(stamp)
        if message.startswith(("SendCommand:", "SendRaw:")):
            if session.pending:
                yield from flush(session, "PENDING_INTERRUPTED_BY_TX" if session.response_pending else "TRACE_REPLY_MISSING")
            session.begin(message.split(":", 1)[1].strip(), at)
        elif message.startswith("HandleReply:"):
            reply_at = at
            reply = [message.split(":", 1)[1].strip()]
    if reply is not None:
        yield session.result("\n".join(reply), reply_at)
    if session.pending:
        yield from flush(session, "TRACE_REPLY_MISSING")


def number(text):
    return int(text, 0)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    parser.add_argument("--format", required=True, choices=["hobdrive", "btsnoop", "json", "pdml"])
    parser.add_argument("--tx-handle", type=number)
    parser.add_argument("--rx-handle", type=number)
    parser.add_argument("--connection", type=number)
    parser.add_argument("--output", type=Path, help="write JSONL to a new UTF-8 file")
    args = parser.parse_args()
    if args.format != "hobdrive" and (
        args.tx_handle not in range(1, 65536) or args.rx_handle not in range(1, 65536)
    ):
        parser.error("Specify both GATT attribute handles, e.g. --tx-handle 0x25 --rx-handle 0x28")
    try:
        with (args.output.open("x", encoding="utf-8") if args.output else nullcontext(sys.stdout)) as output:
            if args.format == "hobdrive":
                with args.source.open(encoding="utf-8-sig", errors="replace") as stream:
                    for row in hobdrive(stream):
                        print(json.dumps(row, ensure_ascii=False), file=output)
            else:
                kwargs = dict(tx_handle=args.tx_handle, rx_handle=args.rx_handle, connection=args.connection)
                with args.source.open("rb") as stream:
                    if args.format == "btsnoop":
                        chunks, clock = btsnoop(stream, **kwargs), "btsnoop_micros"
                    else:
                        fields = json_fields(stream) if args.format == "json" else pdml_fields(stream)
                        chunks, clock = parse_ws(fields, **kwargs), "unix_micros"
                    for row in elm_stream(chunks, clock):
                        print(json.dumps(row, ensure_ascii=False), file=output)
    except (ValueError, KeyError, OSError) as error:
        parser.exit(1, f"{error}\n")


if __name__ == "__main__":
    main()
