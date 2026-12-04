"""Versioned experimental D27DT-size KWP map, without an ECU identity claim."""
MAP_ID = "d27dt-b0-b1-research-v3"
STATES = {0: "STOPPED", 1: "CRANKING", 2: "RUNNING", 3: "STOPPING"}
SIZES = {"B0": 28, "B1": 45}

# Field: block, offset, width, byte order, signed, multiplier, additive offset.
FIELDS = {
    "rpm": ("B1", 3, 1, "big", False, 32, 0),
    "voltage": ("B0", 18, 1, "big", False, 0.1, 0),
    "coolant": ("B0", 12, 1, "big", False, 1, -50),
    "rail_pressure_actual_candidate": ("B0", 7, 1, "big", False, 10, 0),
    "rail_pressure_related_candidate": ("B0", 8, 1, "big", False, 10, 0),
    "rail_pressure_target_candidate": ("B1", 9, 1, "big", False, 10, 0),
    "target_idle_rpm_candidate": ("B1", 27, 1, "big", False, 32, 0),
    "engine_state_candidate": ("B1", 33, 1, "big", False, 1, 0),
}
ACTUAL = "rail_pressure_actual_candidate"
TARGET = "rail_pressure_target_candidate"


def field_value(data, field):
    _, offset, width, endian, signed, multiplier, shift = field
    chunk = data[offset:offset + width]
    if width == 1 and chunk[0] == 255:
        return None  # Measured data keeps the byte; the experimental decoded value is omitted.
    return round(int.from_bytes(chunk, endian, signed=signed) * multiplier + shift, 8)


def validate_map(source):
    if not isinstance(source, dict) or not source:
        raise ValueError("Expected an object mapping field IDs to seven-element definitions")
    for name, f in source.items():
        if not name or not isinstance(f, list) or len(f) != 7:
            raise ValueError("Invalid field definition: " + name)
        block, offset, width, endian, signed, multiplier, shift = f
        if (block not in SIZES or type(offset) is not int or type(width) is not int or
                width not in (1, 2) or not 0 <= offset <= SIZES[block] - width or
                endian not in ("little", "big") or type(signed) is not bool or
                any(type(x) not in (int, float) or not abs(x) <= 1e6 for x in (multiplier, shift))):
            raise ValueError("Invalid field definition: " + name)
    return source
