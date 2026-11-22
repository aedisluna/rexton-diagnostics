"""Convert Rexton JSON/JSONL/ZIP exports into deidentified, strict ELM transcripts."""
import argparse
import hashlib
import gzip
import json
from pathlib import Path
import re
import zipfile

# Same read requests and adapter/session setup as the app; no VIN, arbitrary OEM IDs or ECU writes.
COMMANDS = set("""ATZ ATE0 ATL0 ATS0 ATH1 ATSP0 ATI AT@1 ATDP ATDPN
03 07 0A ATSP5 ATAL ATSH8110F1 ATST32 ATSW00 ATIB10 ATFI 1081 3E 21B0 21B1 21B01 21B11""".split())
STATUSES = {"OK", "NO_DATA", "STOPPED", "VEHICLE_UNREACHABLE", "ADAPTER_ERROR", "NEGATIVE_RESPONSE"}


def documents(path):
    if path.suffix.lower() == ".zip":
        with zipfile.ZipFile(path) as archive:
            for entry in sorted(archive.infolist(), key=lambda item: item.filename):
                if entry.filename.lower().endswith((".json", ".jsonl")):
                    if entry.file_size > 32 * 1024 * 1024:
                        raise ValueError("Session exceeds 32 MiB")
                    yield archive.read(entry)
    elif path.name.lower().endswith(".jsonl.gz"):
        with gzip.open(path,"rb") as stream:
            data=stream.read(32*1024*1024+1)
        if len(data)>32*1024*1024:
            raise ValueError("Session exceeds 32 MiB")
        yield data
    else:
        yield path.read_bytes()


def events_from(data):
    text = data.decode("utf-8-sig")
    try:
        document = json.loads(text)
    except json.JSONDecodeError:
        events = [json.loads(line) for line in text.splitlines() if line.strip()]
    else:
        if not isinstance(document, dict) or document.get("schema_version") != 1:
            raise ValueError("Expected a schema_version=1 JSON export")
        events = document.get("events")
    if not isinstance(events, list) or not events or not all(isinstance(e, dict) for e in events):
        raise ValueError("Expected nonempty session events")
    return events


def convert(data):
    events = events_from(data)
    start = next((e for e in events if e.get("type") == "session_start"), None)
    if start is None:
        raise ValueError("Missing session_start")
    if start.get("data_source", "vehicle") != "vehicle" or not start.get("transport", "").startswith(("BLE ", "Classic SPP ")):
        return None  # Synthetic and replay exports must never become vehicle evidence.
    kind = "kwp" if any(e.get("type") == "kwp_probe_start" for e in events) else (
        "inventory" if any(e.get("type") == "inventory_start" for e in events) else "standard")
    rows = []
    pending = None

    def raw(event):
        value = event.get("raw_hex")
        if not isinstance(value, str) or not re.fullmatch(r"(?:[0-9A-Fa-f]{2})+", value):
            raise ValueError("Missing or invalid wire hex")
        return bytes.fromhex(value)

    for event in events:
        if event.get("type") == "wire":
            direction = event.get("direction")
            if direction == "TX":
                if pending is not None:
                    raise ValueError("Unfinished exchange or retry; v1 requires one TX per reply")
                wire = raw(event).decode("ascii")
                if not wire.endswith("\r") or "\r" in wire[:-1]:
                    raise ValueError("Expected one CR-terminated command")
                command = wire[:-1]
                if command not in COMMANDS and not re.fullmatch(r"01[0-9A-F]{2}", command):
                    raise ValueError("Command outside the app read-only profile")
                pending = {"command": command, "id": event.get("command_id"),
                           "at": event["monotonic_nanos"], "fragments": []}
                if pending["id"] is None:
                    raise ValueError("TX has no command_id")
            elif direction == "RX":
                if pending is None or event.get("command_id") != pending["id"]:
                    raise ValueError("Unmatched RX; cannot safely assign it to a command")
                offset = (event["monotonic_nanos"] - pending["at"]) // 1000
                fragments = pending["fragments"]
                if not 0 <= offset <= 60_000_000 or (fragments and offset < fragments[-1][0]):
                    raise ValueError("Invalid monotonic timing")
                fragments.append((offset, raw(event)))
            else:
                raise ValueError("Unknown wire direction")
        elif event.get("type") == "reply":
            if pending is None or event.get("command_id") != pending["id"] or event.get("command") != pending["command"]:
                raise ValueError("Reply does not match TX")
            if event.get("attempt") != 1:
                raise ValueError("Retry capture is not supported by replay v1")
            fragments = pending["fragments"]
            wire_reply = b"".join(chunk for _, chunk in fragments)
            # Complete prompt is required; a partial/timeout capture cannot masquerade as success.
            if wire_reply.count(b">") != 1 or not wire_reply.rstrip(b"\r\n ").endswith(b">"):
                raise ValueError("Missing, multiple or trailing prompt")
            if event.get("status") not in STATUSES or not isinstance(event.get("raw_text"), str):
                raise ValueError("Missing reply expectation")
            cells = [pending["command"], event["status"], event["raw_text"].encode("utf-8").hex().upper(),
                     "|".join(str(at) + ":" + chunk.hex().upper() for at, chunk in fragments)]
            rows.append("\t".join(cells))
            pending = None
    if pending is not None:
        raise ValueError("Unfinished final exchange")
    if not rows:
        raise ValueError("No complete exchanges")
    digest = hashlib.sha256(data).hexdigest()
    # No transport addresses, session IDs, wall-clock times, diagnostics or original filenames.
    content = "# rexton-replay-v1\n# kind=" + kind + "\n" + "\n".join(rows) + "\n"
    return kind, digest, content


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("sources", nargs="+", type=Path, help="App JSON, JSONL or ZIP exports")
    parser.add_argument("--output", type=Path, default=Path("test-data/replays"))
    args = parser.parse_args()
    recordings = {}
    skipped = 0
    # Validate the whole batch before creating output.
    for source in args.sources:
        for data in documents(source):
            result = convert(data)
            if result is None:
                skipped += 1
                continue
            kind, digest, content = result
            name = kind + "-" + digest[:12] + ".tsv"
            recordings[name] = (kind, digest, content)
    if not recordings:
        raise ValueError("No physical-adapter sessions found; output unchanged")
    index = args.output / "index.tsv"
    entries = {}
    if index.exists():
        for line in index.read_text(encoding="utf-8").splitlines():
            name, kind, digest = line.split("\t")
            entries[name] = (kind, digest)
    for name, (kind, digest, content) in recordings.items():
        target = args.output / name
        if target.exists() and target.read_text(encoding="utf-8") != content:
            raise ValueError("Existing fixture differs; output unchanged: " + name)
        entries[name] = (kind, digest)
    args.output.mkdir(parents=True, exist_ok=True)
    for name, (_, _, content) in recordings.items():
        (args.output / name).write_text(content, encoding="utf-8", newline="\n")
    index.write_text("".join(name + "\t" + kind + "\t" + digest + "\n"
                             for name, (kind, digest) in sorted(entries.items())), encoding="utf-8", newline="\n")
    print(f"Prepared {len(recordings)} recordings; skipped {skipped} synthetic/replay sessions; indexed {len(entries)}")


if __name__ == "__main__":
    main()
