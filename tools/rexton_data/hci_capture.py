"""Read the ELM GATT value bytes from Android BTSnoop or Wireshark exports."""
from dataclasses import dataclass
import json
import re
import struct
from xml.etree import ElementTree


@dataclass(frozen=True)
class GattChunk:
    micros: int
    link: str
    direction: str
    value: bytes = b""


def att_value(att, tx_handle, rx_handle, incoming=None):
    if len(att) < 3:
        return None
    opcode, handle = att[0], int.from_bytes(att[1:3], "little")
    if handle == tx_handle and opcode in (0x12, 0x52) and incoming is not True:
        return "TX", att[3:]
    if handle == rx_handle and opcode in (0x1B, 0x1D) and incoming is not False:
        return "RX", att[3:]
    return None


class AclReassembly:
    def __init__(self):
        self.partial = {}

    def add(self, handle, incoming, is_continuation, data):
        key = (handle, incoming)
        if is_continuation:
            previous = self.partial.pop(key, None)
            if previous is None:
                return None
            data = previous + data
        else:
            self.partial.pop(key, None)
        if len(data) < 4:
            self.partial[key] = data
            return None
        size, cid = struct.unpack_from("<HH", data)
        if len(data) < size + 4:
            self.partial[key] = data
            return None
        if cid == 4 and len(data) == size + 4:
            return data[4:]
        return None

    def reset(self, handle):
        for direction in (False, True):
            self.partial.pop((handle, direction), None)


def btsnoop(stream, tx_handle, rx_handle, connection=None):
    header = stream.read(16)
    if header != b"btsnoop\x00" + struct.pack(">II", 1, 1002):
        raise ValueError("Expected Android BTSnoop HCI H4 (version 1, datalink 1002)")
    acl = AclReassembly()
    epoch = {}
    while record := stream.read(24):
        if len(record) != 24:
            raise ValueError("Truncated BTSnoop record header")
        original, included, flags, _, stamp = struct.unpack(">IIIIQ", record)
        if included > 65540:
            raise ValueError("BTSnoop record exceeds HCI packet length")
        packet = stream.read(included)
        if len(packet) != included:
            raise ValueError("Truncated BTSnoop packet")
        if not packet:
            continue
        def name(handle):
            return f"hci-{handle:03X}-{epoch.get(handle, 0)}"

        if packet[0] == 4 and len(packet) >= 7 and packet[1:4] == b"\x05\x04\x00":
            handle = int.from_bytes(packet[4:6], "little") & 0xFFF
            acl.reset(handle)
            if connection is None or connection == handle:
                yield GattChunk(stamp, name(handle), "END")
            epoch[handle] = epoch.get(handle, 0) + 1
        if packet[0] != 2 or len(packet) < 5:
            continue
        word, size = struct.unpack_from("<HH", packet, 1)
        handle = word & 0xFFF
        if connection is not None and handle != connection:
            continue
        if included != original or len(packet) != size + 5:
            acl.reset(handle)
            yield GattChunk(stamp, name(handle), "GAP")
            continue
        incoming = bool(flags & 1)
        att = acl.add(handle, incoming, ((word >> 12) & 3) == 1, packet[5:])
        parsed = att_value(att, tx_handle, rx_handle, incoming) if att is not None else None
        if parsed and parsed[1]:
            yield GattChunk(stamp, name(handle), *parsed)


def number(text):
    return int(str(text).split()[0], 16 if str(text).lstrip().lower().startswith("0x") else 10)


def parse_ws(fields, tx_handle, rx_handle, connection=None):
    """Use decoded ATT values. The last fragment is decoded once by Wireshark."""
    epoch = {}
    for packet in fields:
        stamp = packet.get("frame.time_epoch")
        if stamp is None:
            continue
        seconds, _, decimal = stamp.partition(".")
        micros = int(seconds) * 1_000_000 + int((decimal + "000000")[:6])
        hci_handle = packet.get("bthci_acl.handle") or packet.get("bthci_evt.connection_handle")
        handle = number(hci_handle) if hci_handle is not None else None
        if connection is not None and handle != connection:
            continue
        link = f"wireshark-{handle if handle is not None else 'unspecified'}-{epoch.get(handle, 0)}"
        event = packet.get("bthci_evt.code")
        if event is not None and number(event) == 0x05:
            yield GattChunk(micros, link, "END")
            epoch[handle] = epoch.get(handle, 0) + 1
        opcode, attr, value = (packet.get(key) for key in ("btatt.opcode", "btatt.handle", "btatt.value"))
        if opcode is None or attr is None or value is None:
            continue
        data = bytes.fromhex(re.sub(r"[:-]", "", value))
        att = bytes([number(opcode)]) + number(attr).to_bytes(2, "little") + data
        parsed = att_value(att, tx_handle, rx_handle)
        if parsed and parsed[1]:
            yield GattChunk(micros, link, *parsed)


FIELDS = {
    "frame.time_epoch", "bthci_acl.handle", "bthci_evt.connection_handle",
    "bthci_evt.code", "btatt.opcode", "btatt.handle", "btatt.value",
}


def pdml_fields(stream):
    frames = ElementTree.iterparse(stream, events=("start", "end"))
    _, root = next(frames)
    for operation, node in frames:
        if operation != "end" or node.tag != "packet":
            continue
        result = {}
        for element in node.iter("field"):
            key = element.get("name")
            if key in FIELDS and key not in result:
                value = element.get("value") if key == "btatt.value" else element.get("show")
                if value is not None:
                    result[key] = value
        yield result
        root.remove(node)


def json_fields(stream):
    def collect(layer, result):
        if isinstance(layer, dict):
            for key, value in layer.items():
                if key in FIELDS:
                    candidates = value if isinstance(value, list) else [value]
                    if len(candidates) == 1 and isinstance(candidates[0], str):
                        result.setdefault(key, candidates[0])
                elif isinstance(value, (dict, list)):
                    collect(value, result)
        elif isinstance(layer, list):
            for value in layer:
                collect(value, result)

    packets = json.load(stream)
    if not isinstance(packets, list):
        raise ValueError("Expected Wireshark -T json packet array")
    for item in packets:
        fields = {}
        collect(item["_source"]["layers"], fields)
        yield fields
