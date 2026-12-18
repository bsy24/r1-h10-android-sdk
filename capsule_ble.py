"""List and download a Capsule session over BLE, with encrypted resumable blocks."""
import asyncio
import contextlib
import hashlib
import os
from pathlib import Path
import re
import struct
import time

from cryptography.exceptions import InvalidTag
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF

import json
import device_access as ota_sign

STREAM = "e0b00006-7a7b-4e84-a71e-313e76b8c001"
SESSION = re.compile(r"S[0-9a-fA-F]{8}(?:\.partial)?")
BLOCK = 4096
FILES = ("session.txt", "frames.bin")


def sha256(path):
    h = hashlib.sha256()
    with path.open("rb") as file:
        for buf in iter(lambda: file.read(256 * 1024), b""):
            h.update(buf)
    return h.hexdigest()


class Download:
    def __init__(self, board):
        self.board = board
        self.packets = asyncio.Queue(maxsize=4096)
        self.last_seq = 0

    def receive(self, _, data):
        if 6 < len(data) <= 495 and not self.packets.full():
            self.packets.put_nowait(bytes(data))

    async def authorize(self, name, key, fast=True):
        check(re.fullmatch(r"Capsule-[A-F0-9]{12}", name), "Invalid board name")
        status = await self.board.call("status.get")
        check(status["name"] == name, "Wrong board, busy or SD unavailable")
        if status["state"] != "idle" or status["sd"] != "ready" or status["config_locked"]:
            raise ConnectionError("M5 忙碌或 SD 卡暂未就绪")
        if status.get("firmware") in ("0.4.1-ota", "0.4.2-ota"):
            raise ValueError("Install 0.4.3-ota or newer before using BLE download")
        async with asyncio.timeout(12):
            await self.board.client.start_notify(STREAM, self.receive)
        hello = await self.board.call("files.hello")
        nonce = bytes.fromhex(hello["nonce"])
        self.can_delete = hello.get("delete_v1") is True
        self.can_delete_manual = hello.get("manual_delete_v1") is True
        self.can_delete_single = hello.get("single_delete_v1") is True
        self.nonce = nonce
        check(len(nonce) == 16 and hello["block"] == BLOCK, "Unsupported protocol")
        ephemeral = ec.generate_private_key(ec.SECP256R1())
        pub = ota_sign.public(ephemeral)
        info = b"M5F1" + bytes.fromhex(name[8:]) + nonce + pub
        sig = key.sign(info, ec.ECDSA(hashes.SHA256()))
        result = await self.board.call("files.auth", dict(pub=pub.hex(), sig=sig.hex(), fast=fast))
        payload = result["payload"]
        check(14 <= payload <= 489, "Bad MTU")
        check(hello["window"] >= BLOCK and not hello["window"] % BLOCK, "Invalid window")
        self.max_window = min(hello["window"], 64 * BLOCK if fast else 4 * BLOCK,
                              max(1, payload * 1500 // BLOCK) * BLOCK)
        self.window = self.max_window
        print("MTU", result["mtu"], "payload", payload, "window", self.window, flush=True)
        peer = ec.EllipticCurvePublicKey.from_encoded_point(ec.SECP256R1(), bytes.fromhex(result["pub"]))
        shared = ephemeral.exchange(ec.ECDH(), peer)
        self.aes = AESGCM(HKDF(hashes.SHA256(), 32, nonce, info).derive(shared))

    async def sessions(self, summaries=None):
        for index in range(65536):
            params = {"index": index}
            if summaries is not None:
                params["summary"] = True
            entry = await self.board.call("files.list", params)
            name = entry["name"]
            if name is None:
                return
            check(SESSION.fullmatch(name), "Invalid session returned")
            if summaries is not None and name.endswith(".partial"):
                count = entry.get("calibrations")
                duration = entry.get("duration_ms")
                summaries[name] = {
                    "calibrations": count if type(count) is int and 0 <= count <= 2 else None,
                    "duration_ms": duration if type(duration) is int and 0 <= duration < 2**32 else None,
                }
            yield name
        raise ValueError("Excessive session count")

    async def describe(self, session, file):
        opened = await self.board.call("files.open", dict(session=session, file=file))
        size = opened["size"]
        check(type(size) is int and 0 <= size <= 0xffffffff, "Invalid length")
        progress, last = -1, time.monotonic()
        while True:
            stat = await self.board.call("files.stat")
            if "sha" in stat:
                check(stat["hashed"] == size and re.fullmatch("[0-9a-f]{64}", stat["sha"]),
                      "Invalid SHA-256 result")
                return size, stat["sha"]
            if stat["hashed"] > progress:
                progress, last = stat["hashed"], time.monotonic()
            elif time.monotonic() - last > 20:
                raise TimeoutError("Card hashing stalled")
            await asyncio.sleep(.3)

    async def receive_block(self, seq, count):
        sealed = bytearray()
        deadline = time.monotonic() + 30
        while len(sealed) < count + 16:
            wait = min(4, deadline - time.monotonic())
            packet = (self.packets.get_nowait() if not self.packets.empty()
                      else await asyncio.wait_for(self.packets.get(), wait))
            number, offset = struct.unpack_from("<IH", packet)
            if number < seq or (number == seq and offset < len(sealed)):
                continue
            if number != seq or offset != len(sealed) or offset + len(packet) - 6 > count + 16:
                raise TimeoutError("Notification gap")
            sealed.extend(packet[6:])
        return bytes(sealed)

    async def stream(self, session, file, pos, size):
        path = f"/{session}/{file}".encode("ascii")
        failures = 0
        while pos < size:
            while not self.packets.empty():
                self.packets.get_nowait()
            header = await self.board.call("files.read", dict(offset=pos, window=self.window))
            seq = header["seq"]
            check(self.last_seq < seq <= 0xffffffff and header["n"] == min(self.window, size-pos),
                  "Bad window header")
            end = pos + header["n"]
            while pos < end:
                count = min(BLOCK, end-pos)
                self.last_seq = seq
                try:
                    sealed = await self.receive_block(seq, count)
                    plain = self.aes.decrypt(struct.pack("<III", seq, pos, size), sealed, path)
                except (asyncio.TimeoutError, InvalidTag):
                    failures += 1
                    if failures >= 4:
                        raise
                    self.window = max(BLOCK, self.window // (2*BLOCK) * BLOCK)
                    print("Retry from", pos, "window", self.window, flush=True)
                    break
                check(len(plain) == count, "Truncated block")
                yield plain
                pos += count
                seq += 1
                failures = 0
            else:
                self.window = min(self.max_window, 2*self.window)

    async def save(self, name, session, parent):
        check(SESSION.fullmatch(session) and re.fullmatch(r"Capsule-[A-F0-9]{12}", name),
              "Invalid board or session")
        parent = parent / name
        target = parent / session
        check(not target.exists(), f"Already exists: {target}")
        stage = parent / ("." + session + ".download")
        stage.mkdir(parents=True, exist_ok=True)
        check(not stage.is_symlink(), "Unexpected staging directory")
        expected = {}
        for file in FILES:
            size, digest = await self.describe(session, file)
            expected[file] = digest
            # Never append bytes from another board, session or SD file version.
            part = stage / f"{file}.{digest}.part"
            check(not part.is_symlink(), "Unexpected partial file")
            pos = part.stat().st_size if part.exists() else 0
            check(pos <= size, f"Oversized partial file: {part}")
            print(file, "resume", pos, "of", size, flush=True)
            with part.open("ab") as output:
                threshold = pos + 256 * 1024
                start_pos, start_time = pos, time.monotonic()
                async for block in self.stream(session, file, pos, size):
                    output.write(block)
                    pos += len(block)
                    if pos >= threshold:
                        output.flush()
                        rate = (pos - start_pos) / 1024 / max(.001, time.monotonic() - start_time)
                        print(file, pos, "/", size, f"{rate:.1f} KiB/s", flush=True)
                        threshold = pos + 256 * 1024
                output.flush()
                os.fsync(output.fileno())
            if sha256(part) != digest:
                quarantine = part.with_suffix(f".{time.time_ns()}.bad")
                part.rename(quarantine)
                raise ValueError(f"SHA-256 mismatch, set aside {quarantine}. Run again.")
            print(file, "SHA-256", digest, flush=True)
            if pos > start_pos:
                elapsed = max(.001, time.monotonic() - start_time)
                print(f"Received {pos-start_pos} bytes in {elapsed:.2f}s, {(pos-start_pos)/1024/elapsed:.1f} KiB/s")
        # Publish both files together. Keep staged data if the process is interrupted.
        publish = stage / "verified"
        publish.mkdir(exist_ok=True)
        check(not publish.is_symlink(), "Unexpected verification directory")
        for file, digest in expected.items():
            part = stage / f"{file}.{digest}.part"
            part.replace(publish / file)
        check(not target.exists(), "Destination exists")
        publish.rename(target)
        with contextlib.suppress(OSError):
            stage.rmdir()
        print("Saved", target)
        return target



COMMAND = "e0b00002-7a7b-4e84-a71e-313e76b8c001"
RESPONSE = "e0b00003-7a7b-4e84-a71e-313e76b8c001"


def check(ok, reason):
    if not ok:
        raise ValueError(reason)


class Board:
    def __init__(self, client):
        self.client = client
        self.seq = 500

    async def call(self, op, params=None, expect_error=None):
        self.seq += 1
        msg = dict(v=1, id=self.seq, op=op)
        if params is not None:
            msg["params"] = params
        line = (json.dumps(msg, separators=(",", ":")) + "\n").encode()
        check(len(line) <= 385, "Request too large")
        step = min(180, self.client.mtu_size - 3)
        for i in range(0, len(line), step):
            async with asyncio.timeout(15):
                await self.client.write_gatt_char(COMMAND, line[i:i+step], response=True)
        end = time.monotonic() + 15
        while time.monotonic() < end:
            async with asyncio.timeout(15):
                raw = await self.client.read_gatt_char(RESPONSE, use_cached=False)
            try:
                reply = json.loads(raw)
            except (ValueError, UnicodeError):
                reply = {}
            if reply.get("id") == self.seq:
                if expect_error:
                    check(not reply["ok"] and reply["error"] == expect_error, reply)
                    return
                check(reply["ok"], reply)
                return reply["result"]
            await asyncio.sleep(.04)
        raise TimeoutError(op)
