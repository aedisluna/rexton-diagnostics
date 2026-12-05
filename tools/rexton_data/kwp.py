"""Decode and validate recorded KWP telemetry and DTC replies."""
import re

_FUEL_OFFSETS = (2, 19, 20)


def physical_payload(raw):
    """Validate a physical response from ECU 10 to tester F1 and return the KWP payload."""
    if len(raw) < 5 or raw[0] & 0xC0 != 0x80 or raw[1:3] != bytes([0xF1, 0x10]):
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
    return raw[header:-1]


def frame(raw_hex):
    """Require a verified complete B0/B1 frame."""
    compact = re.sub(r"\s+", "", raw_hex).upper()
    if not re.fullmatch(r"(?:[0-9A-F]{2})+", compact):
        raise ValueError("invalid_hex")
    payload = physical_payload(bytes.fromhex(compact))
    if len(payload) < 3 or payload[:2] not in (b"\x61\xb0", b"\x61\xb1"):
        raise ValueError("unexpected_service_or_empty_data")
    return f"{payload[1]:02X}", payload[2:]


def unique_reply(raw_hex):
    """Return one verified block, or None for absent or conflicting replies."""
    replies = {frame(line) for line in raw_hex.splitlines() if line.strip()}
    if len(replies) == 1:
        return replies.pop()
    return None


def residual_tenths(data):
    """Candidate total - pilot - main, in 0.1 mg/strk; no sentinel or physical-role proof."""
    if len(data) != 45:
        raise ValueError("unrecognized_layout")
    if any(data[i] == 255 for i in _FUEL_OFFSETS):
        return None
    return data[2] * 5 - data[19] - data[20] * 5


def dtc_codes(text):
    replies = []
    for line in text.splitlines():
        raw = bytes.fromhex(re.sub(r"\s+", "", line))
        if len(raw) < 6 or raw[0] & 192 != 128 or raw[1:3] != b"\xf1\x10":
            raise ValueError("unverified_dtc_header")
        size = raw[0] & 63
        head = 3
        if not size:
            size, head = raw[3], 4
        if len(raw) != head + size + 1 or sum(raw[:-1]) & 255 != raw[-1]:
            raise ValueError("unverified_dtc_frame")
        payload = raw[head:-1]
        if payload == b"\x7f\x18\x78":
            continue
        if len(payload) < 2 or payload[0] != 0x58 or len(payload) != 2 + payload[1] * 3:
            raise ValueError("unverified_dtc_count")
        replies.append(payload)
    if not replies or len(set(replies)) != 1:
        raise ValueError("ambiguous_dtc_list")
    p = replies[0]
    return sorted((f'{"PCBU"[a >> 6]}{(a >> 4) & 3}{a & 15:X}{b:02X}', f"{status:02X}") for a, b, status in zip(p[2::3], p[3::3], p[4::3]))
