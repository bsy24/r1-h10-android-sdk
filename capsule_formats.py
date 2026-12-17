"""Validate M5 frames, motion anchors and R1 offline samples."""
import struct
import zlib

HEADER = struct.Struct("<BBHQ")


def records(file):
    """按 12 字节小端头 (<BBHQ) 顺序迭代解析 frames.bin，产出 (stream, m5_rx_us, payload)，遇截断或非法头直接抛错。"""
    while header := file.read(HEADER.size):
        if len(header) != HEADER.size:
            raise ValueError("Truncated frame header")
        stream, version, length, rx = HEADER.unpack(header)
        if version != 1 or stream not in range(1, 6) or not 2 <= length <= 244:
            raise ValueError("Invalid Capsule frame header")
        data = file.read(length)
        if len(data) != length:
            raise ValueError("Truncated BLE frame")
        yield stream, rx, data


def calibration_stages(meta):
    """Only count complete motion anchors for the same window. RTT is not an anchor."""
    modern = meta.get("sync_reference") == "m5" or any(
        k.endswith(("_ring_m5_anchor_ns", "_polar_m5_anchor_ns")) for k in meta)
    keys = ("ring_m5_anchor_ns", "polar_m5_anchor_ns") if modern else ("anchor_ns",)
    stages = []
    for stage in ("opening", "closing"):
        entries = [meta.get(f"{stage}_{k}") for k in keys]
        if all(entry is None for entry in entries):
            continue
        for entry in entries:
            parts = entry.split(",") if entry else []
            if len(parts) not in (2, 4) or not all(v.isdecimal() and 0 < int(v) < 2**63 for v in parts[:2]):
                return None
        stages.append(stage)
    return stages


def offline_samples(file, meta):
    """Decode mode-8 RFC4 in the same unwrapped uptime domain as the motion anchors."""
    sequence = 0
    total = {8: 0, 9: 0}
    previous = {8: -1, 9: -1}
    closed = False
    while header := file.read(24):
        if len(header) != 24 or closed:
            raise ValueError("Truncated or trailing RFC4 header")
        magic, version, kind, size, n, seq, tick, period, flags, crc = struct.unpack("<HBBHHIIHHI", header)
        if (magic, version, seq, flags) != (0x4852, 4, sequence, 0) or size > 1800:
            raise ValueError("Invalid RFC4 header or sequence")
        body = file.read(size)
        if len(body) != size or zlib.crc32(header[:20] + body) != crc:
            raise ValueError("Truncated RFC4 record or CRC mismatch")
        sequence += 1
        if seq == 0:
            if (kind, size, n, period) != (1, 32, 1, 0):
                raise ValueError("Missing RFC4 configuration")
            mode, schema, axes, pd, key, epoch, hz, ppg, scale, gyro, duration, _ = struct.unpack("<BBBBQIHHHHII", body)
            if ((mode, schema, axes, pd, hz, ppg, scale, gyro) != (8, 4, 6, 1, 100, 25, 2048, 2000)
                    or not key or key != int(meta["ring_session_key"], 16)
                    or epoch != tick or epoch != int(meta["ring_start_ms"])
                    or duration != int(meta["ring_limit_ms"])):
                raise ValueError("RFC4 session or configuration mismatch")
        elif kind in total:
            stride, step, maximum = (14, 10, 16) if kind == 8 else (7, 40, 25)
            if not 1 <= n <= maximum or period != step or size != 4 + n * stride or int.from_bytes(body[:4], "little") != total[kind]:
                raise ValueError("Invalid RFC4 sample block")
            for i in range(n):
                delta, *values = struct.unpack_from("<H6h" if kind == 8 else "<HiB", body, 4 + i * stride)
                elapsed = (tick + delta - epoch) & 0xffffffff
                if (i == 0 and delta) or not previous[kind] < elapsed <= duration + 15000:
                    raise ValueError("Invalid RFC4 timestamp")
                previous[kind] = elapsed
                total[kind] += 1
                yield 3 if kind == 8 else 4, (epoch + elapsed) * 1000000, seq, "" if kind == 8 else values.pop(), values
        elif kind == 6 and (size, n, period) == (5, 1, 0):
            code, value = struct.unpack("<Bi", body)
            yield 0, (epoch + ((tick - epoch) & 0xffffffff)) * 1000000, seq, code, [value]
        elif kind == 7 and (size, n, period) == (24, 1, 0):
            status, error, ni, np, drops, _ = struct.unpack("<B3xiIIII", body)
            if (status, error, ni, np, drops) != (1, 0, total[8], total[9], 0) or not ni or not np:
                raise ValueError("Interrupted RFC4 or sample count mismatch")
            closed = True
        else:
            raise ValueError("Unknown RFC4 record")
    if not closed:
        raise ValueError("Missing RFC4 trailer")
