"""Time and validity helpers for recorded OEM telemetry."""
from dataclasses import dataclass
from datetime import datetime
import math


OEM_DECODER = "d27dt-b0-28-b1-45-v2"
RUNNING_RPM = 416
MAX_SAMPLE_GAP_SECONDS = 2.5
INTERRUPTIONS = {"connection_lost", "ecu_no_data", "reconnect_attempt"}


@dataclass(frozen=True)
class Stamp:
    utc: datetime
    text: str
    epoch: int | None
    nanos: int | None = None

    @classmethod
    def from_event(cls, event):
        text = event.get("response_received_at") or event.get("timestamp")
        if not isinstance(text, str):
            return None
        try:
            utc = datetime.fromisoformat(text)
        except ValueError:
            return None
        if utc.utcoffset() is None:
            return None
        nanos = event.get("response_received_monotonic_ns")
        return cls(utc, text, event.get("connection_epoch"), nanos if type(nanos) is int else None)


@dataclass(frozen=True)
class Sample:
    stamp: Stamp
    value: float
    command_id: int | None

    def export(self):
        return {"timestamp": self.stamp.text, "connection_epoch": self.stamp.epoch,
                "command_id": self.command_id, "value": self.value}


def monotonic_pair(start, end):
    return start.epoch == end.epoch and start.nanos is not None and end.nanos is not None


def elapsed(start, end):
    if monotonic_pair(start, end):
        return (end.nanos - start.nanos) / 1e9
    return (end.utc - start.utc).total_seconds()


def adjacent(start, end):
    return start.epoch == end.epoch and 0 < elapsed(start, end) <= MAX_SAMPLE_GAP_SECONDS


def kwp_sample(row):
    """Read an exported candidate value with its own time and command reference."""
    if (row.get("status") != "CANDIDATE_VALUE" or row.get("decoder_id") != OEM_DECODER
            or row.get("measurement_source", "OEM_KWP") != "OEM_KWP"):
        return None
    value = row.get("value")
    if type(value) not in (int, float) or not math.isfinite(value):
        return None
    if row.get("metric_id") in ("rpm", "voltage") and value < 0:
        return None
    stamp = Stamp.from_event(row)
    return Sample(stamp, value, row.get("command_id")) if stamp else None
