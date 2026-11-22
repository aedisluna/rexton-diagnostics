"""Bounded streaming reader for Rexton line-oriented JSON/JSONL, gzip and multi-session ZIP exports."""
import gzip
import json
import re
import zipfile
from pathlib import Path

MAX_LINE = 4 * 1024 * 1024
HEADER = re.compile(r'^\{\s*"schema_version"\s*:\s*1\s*,\s*"events"\s*:\s*\[\s*$')

def _events(stream):
    wrapped = False
    ended = False
    first = True
    previous_comma = False
    array_items = 0
    while True:
        raw = stream.readline(MAX_LINE + 1)
        if not raw:
            break
        if len(raw) > MAX_LINE:
            raise ValueError("A single line exceeds 4 MiB; expected a line-oriented Rexton export")
        text = raw.decode("utf-8-sig" if first else "utf-8").strip()
        if not text:
            continue
        if ended:
            raise ValueError("Unexpected data after the JSON events array")
        if first and HEADER.fullmatch(text):
            wrapped = True
            first = False
            continue
        if wrapped and text == "]}":
            if previous_comma:
                raise ValueError("Trailing comma in JSON events array")
            ended = True
            continue
        first = False
        if wrapped:
            if array_items and not previous_comma:
                raise ValueError("Missing comma between JSON events")
            previous_comma = text.endswith(",")
            array_items += 1
        event = json.loads(text.removesuffix(",") if wrapped else text)
        if not isinstance(event, dict):
            raise ValueError("Expected an event object")
        if "events" in event:
            if wrapped or event.get("schema_version") != 1 or not isinstance(event["events"], list):
                raise ValueError("Invalid session wrapper")
            for item in event["events"]:
                if not isinstance(item, dict):
                    raise ValueError("Expected event objects")
                yield item
            ended = True
        else:
            yield event
    if wrapped and not ended:
        raise ValueError("Truncated JSON export: missing events array terminator")

def events(path):
    """Yield (document name, event), preserving session boundaries; no extraction to disk."""
    path = Path(path)
    if path.suffix.lower() == ".zip":
        with zipfile.ZipFile(path) as archive:
            entries = [e for e in archive.infolist() if e.filename.lower().endswith((".json", ".jsonl", ".jsonl.gz")) and not e.is_dir()]
            if not entries:
                raise ValueError("ZIP contains no JSON/JSONL sessions")
            for entry in entries:
                with archive.open(entry) as raw:
                    if entry.filename.lower().endswith(".gz"):
                        with gzip.GzipFile(fileobj=raw) as stream:
                            for event in _events(stream):
                                yield entry.filename, event
                    else:
                        for event in _events(raw):
                            yield entry.filename, event
    elif path.name.lower().endswith(".jsonl.gz"):
        with gzip.open(path, "rb") as stream:
            for event in _events(stream):
                yield path.name, event
    elif path.suffix.lower() in (".json", ".jsonl"):
        with path.open("rb") as stream:
            for event in _events(stream):
                yield path.name, event
    else:
        raise ValueError("Expected JSON, JSONL, JSONL.GZ or ZIP")
