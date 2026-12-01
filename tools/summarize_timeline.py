"""Export event markers and their recorded telemetry snapshots without loading the full session."""
import argparse
import csv
import json
from pathlib import Path
from rexton_data.sessions import events

COLUMNS = ["document", "timestamp", "connection_epoch", "marker_id", "marker_kind", "related_marker_id", "detail", "dtc_snapshot_status", "known_dtcs", "telemetry", "candidate_fields", "related_command_ids"]

def summarize(source, directory):
    directory = Path(directory)
    directory.mkdir(parents=True, exist_ok=True)
    json_tmp, csv_tmp = directory / "timeline.json.tmp", directory / "timeline.csv.tmp"
    count = 0
    try:
        with json_tmp.open("w", encoding="utf-8") as output, csv_tmp.open("w", encoding="utf-8-sig", newline="") as table:
            writer = csv.DictWriter(table, fieldnames=COLUMNS)
            writer.writeheader()
            output.write('{"schema_version":1,"markers":[\n')
            for document, event in events(source):
                if event.get("type") != "timeline_marker":
                    continue
                record = {"document": document, **event}
                if count:
                    output.write(",\n")
                output.write(json.dumps(record, ensure_ascii=False, separators=(",", ":")))
                row = {}
                for key in COLUMNS:
                    value = record.get(key)
                    if isinstance(value, (dict, list)):
                        value = json.dumps(value, ensure_ascii=False, separators=(",", ":"))
                    if isinstance(value, str) and value.lstrip().startswith(("=", "+", "-", "@")):
                        value = "'" + value
                    row[key] = value
                writer.writerow(row)
                count += 1
            output.write("\n]}\n")
        json_tmp.replace(directory / "timeline.json")
        csv_tmp.replace(directory / "timeline.csv")
    except Exception:
        json_tmp.unlink(missing_ok=True)
        csv_tmp.unlink(missing_ok=True)
        raise
    return count

if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    print("Markers:", summarize(args.source, args.out))
