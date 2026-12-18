"""Capsule + R1 download, verified cloud upload and per-record SD and Flash cleanup."""
import asyncio
import hashlib
import json
import os
from contextlib import suppress, asynccontextmanager
from datetime import date, datetime, timedelta, timezone
from pathlib import Path
import shutil
import struct
import time
from zipfile import ZipFile, ZipInfo, ZIP_DEFLATED

from bleak import BleakClient
from bleak.exc import BleakError

from motion_cloud import Cloud, pinned_id
import ring_recovery
from workbench_settings import sport_name

BASE = Path(__file__).resolve().parents[1]
CAPSULE = BASE / "m5-capsule-capture"
CACHE = BASE / "captures" / "motion_collection"
from capsule_ble import Board, Download, FILES, STREAM, SESSION, ota_sign, sha256
from capsule_formats import calibration_stages, offline_samples, records

RX = "6e400002-b5a3-f393-e0a9-e50e24dcca9e"
TX = "6e400003-b5a3-f393-e0a9-e50e24dcca9e"


class MissingRingRecord(LookupError):
    """The ring explicitly returned -ENOENT."""


class Ring:
    def __init__(self, client):
        self.client = client
        self.sequence = 0
        self.queue = asyncio.Queue()

    async def _send(self, op, payload):
        self.sequence += 1
        header = struct.pack("<BBBBI", 0x3a, op, 2, 0, self.sequence)
        async with asyncio.timeout(10):
            await self.client.write_gatt_char(RX, header + payload, response=False)
        return bytes([0x3a, op | 128]) + header[2:]

    async def _receive(self, expected):
        while True:
            reply = await self.queue.get()
            if reply.startswith(expected) and len(reply) >= 10:
                break
        error, = struct.unpack_from("<h", reply, 8)
        if error == -2:
            raise MissingRingRecord("戒指中未找到对应场次")
        if expected[1] == 0x95 and error:
            raise ValueError(f"戒指拒绝清理（{error}），请核对固件及设备授权")
        if expected[1] == 0x94:
            if error in (-134, -95):  # ENOTSUP on earlier capture firmware
                raise NotImplementedError
            if error in (-116, -110, -12):  # bounded burst deadline / TX queue full
                raise TimeoutError
        if error:
            raise RuntimeError(f"戒指读取失败（{error}）")
        return reply

    async def call(self, op, payload=b""):
        for attempt in range(3):
            expected = await self._send(op, payload)
            try:
                async with asyncio.timeout(5):
                    return await self._receive(expected)
            except TimeoutError:
                if attempt < 2:
                    continue
                raise TimeoutError("戒指读取超时")

    async def _window(self, sid, pos, size, width, count):
        return await self._send(20, struct.pack("<IIIBB", sid, pos, size, width, count))

    @staticmethod
    def _block(reply, sid, size, limit):
        if not 23 < len(reply) <= 23 + limit:
            raise ValueError("戒指数据长度异常")
        identity, offset, total, status = struct.unpack_from("<IIIB", reply, 10)
        if (identity, total, status) != (sid, size, 1):
            raise ValueError("戒指记录已变化")
        return offset, reply[23:]

    async def blocks(self, sid, pos, size):
        while pos < size:
            async for block in self._blocks(sid, pos, size):
                pos += len(block)
                yield block

    async def _blocks(self, sid, pos, size):
        # ATT overhead (3) + capture response header (23). One transaction
        # per burst, with a fresh ID on retry so late notifications are harmless.
        width = min(221, self.client.mtu_size - 26)
        if width < 1:
            raise ValueError("戒指蓝牙 MTU 过小，请重新连接")
        window, pending = 32, None
        legacy = False
        while pos < size and window:
            expected = pending or await self._window(sid, pos, size, width, window)
            pending = None
            end = min(size, pos + width * window)
            try:
                while pos < end:
                    async with asyncio.timeout(2):
                        reply = await self._receive(expected)
                    want = min(width, size-pos)
                    offset, block = self._block(reply, sid, size, want)
                    if offset != pos or len(block) != want:
                        raise TimeoutError
                    pos += len(block)
                    yield block
                    # The ring serializes commands. Queue just one burst ahead
                    # after support is confirmed. Do not prefetch during recovery.
                    if pending is None and window == 32 and end < size:
                        pending = await self._window(sid, end, size, width, window)
                window = min(32, window * 2)
            except NotImplementedError:
                legacy = True
                break
            except TimeoutError:
                # Discard the speculative transaction. Late replies have old IDs.
                pending = None
                window //= 4

        # A transient gap must not leave a long session permanently in single-packet mode.
        return_to_burst = time.monotonic() + 15
        while pos < size:
            want = min(180, width, size-pos)
            reply = await self.call(5, struct.pack("<IIIH", sid, pos, size, want))
            offset, block = self._block(reply, sid, size, want)
            if offset != pos:
                raise ValueError("戒指数据偏移异常")
            pos += len(block)
            yield block
            if not legacy and time.monotonic() >= return_to_burst:
                break

    async def save(self, folder, meta, progress):
        sid = int(meta["ring_flash_id"])
        async with asyncio.timeout(10):
            await self.client.start_notify(TX, lambda _, data: self.queue.put_nowait(bytes(data)))
        if (await self.call(12))[10]:
            raise ConnectionError("戒指正在采集，等待结束")
        for index in range(256):
            item = await self.call(4, bytes([index]))
            identity, status, mode, size = struct.unpack_from("<IBBI", item, 10)
            if identity == sid:
                break
        else:
            raise LookupError("未找到戒指记录")
        if mode != 8 or status != 1 or not 0 < size <= 64 * 1024 * 1024:
            raise ValueError("戒指记录未完成或格式不符")
        part = folder / f"ring-{sid}-{size}.part"
        if part.is_symlink() or (part.exists() and part.stat().st_size > size):
            raise ValueError("戒指断点异常")
        pos = part.stat().st_size if part.exists() else 0
        start, started = pos, time.monotonic()
        with part.open("ab") as output:
            async for block in self.blocks(sid, pos, size):
                output.write(block)
                pos += len(block)
                elapsed = time.monotonic() - started
                rate = f" · {(pos-start)/elapsed/1000:.1f} KB/s" if elapsed >= 0.5 else ""
                progress(f"戒指 {pos * 100 // size}%{rate}")
        try:
            await asyncio.to_thread(validate_ring, part, meta)
        except ValueError:
            part.replace(part.with_suffix(".bad"))
            raise
        part.replace(folder / "ring.rfc4")


def validate_ring(path, meta):
    with path.open("rb") as source:
        for _ in offline_samples(source, meta):
            pass


def metadata(folder):
    lines = (folder / "session.txt").read_text(encoding="utf-8").splitlines()
    meta = dict(line.split("=", 1) for line in lines if "=" in line)
    if meta.get("format") != "1" or not (folder / "frames.bin").stat().st_size:
        raise ValueError("M5 场次数据不完整")
    with (folder / "frames.bin").open("rb") as file:
        for _ in records(file):
            pass
    if meta.get("ring_storage") == "rfc4":
        if meta.get("ring_stop_confirmed") != "1" or not meta.get("ring_id"):
            raise ValueError("缺少戒指编号或结束确认")
    return meta


BEIJING = timezone(timedelta(hours=8))


def summary(raw):
    fields = dict(line.split("=", 1) for line in raw.decode("utf-8").splitlines() if "=" in line)
    duration = fields.get("duration_ms", "")
    result = {"duration_ms": int(duration) if duration.isdecimal() and len(duration) < 13 else None,
              "ring": fields.get("ring_id", ""), "sha": hashlib.sha256(raw).hexdigest()}
    stages = calibration_stages(fields)
    if stages and len(stages) == 1 and fields.get("format") == "1":
        result.update(calibrations=1, calibration_stage=stages[0])
    if result["duration_ms"] is None:
        # Legacy firmware stored sample totals but omitted elapsed time.
        ecg = fields.get("samples_ecg_acc_imu_ppg", "").split(",")[0]
        if fields.get("ecg_hz") == "130" and ecg.isdecimal() and len(ecg) < 11 and int(ecg):
            result.update(duration_ms=round(int(ecg) * 1000 / 130), duration_estimated=True)
    # Only an explicitly recorded Unix timestamp is a wall-clock reference.
    start = fields.get("start_unix_ms", "")
    if start.isdecimal() and len(start) == 13:
        result["day"] = datetime.fromtimestamp(int(start)/1000, BEIJING).date().isoformat()
    return result


def label_for(info, sport, day):
    try:
        if date.fromisoformat(day).isoformat() != day:
            raise ValueError
    except (TypeError, ValueError) as exc:
        raise ValueError("请选择有效的采集日期") from exc
    quality = {}
    if info.get("calibrations") == 1:
        quality.update(calibrations=1, calibration_stage=info["calibration_stage"],
                       alignment="offset_only", drift_corrected=False)
    if info.get("duration_estimated"):
        quality["duration_estimated"] = True
    return {**quality, "sport": sport_name(sport), "duration_ms": info.get("duration_ms"),
            "sha": info["sha"], "day": day,
            "time_source": "device" if info.get("day") == day else "manual"}


def save_receipt(folder, receipt):
    path = folder / "uploaded.json"
    tmp = path.with_suffix(".json.tmp")
    with tmp.open("w", encoding="utf-8") as out:
        json.dump(receipt, out, ensure_ascii=False, indent=2)
        out.flush()
        os.fsync(out.fileno())
    tmp.replace(path)


def read_receipt(folder, info):
    path = folder / "uploaded.json"
    if path.exists():
        receipt = json.loads(path.read_text(encoding="utf-8"))
        if receipt["sha"] == info["sha"]:
            return receipt
    return None


def previous_uploads(name):
    details = {}
    for folder in (CACHE / name).glob("S*"):
        if not SESSION.fullmatch(folder.name) or folder.is_symlink() or not (folder / "uploaded.json").is_file():
            continue
        try:
            info = summary((folder / "session.txt").read_bytes())
            receipt = read_receipt(folder, info)
            if receipt and receipt.get("sport") and isinstance(receipt.get("remote"), str):
                details[folder.name] = dict(info, receipt=receipt)
        except (OSError, ValueError, KeyError, TypeError):
            continue
    return dict(sorted(details.items(), key=lambda item: item[1]["receipt"].get("day", ""), reverse=True))


def estimated_durations(name):
    """Locally audited display hints for interrupted recordings with no footer."""
    try:
        entries = json.loads((CACHE / name / "duration_estimates.json").read_text(encoding="utf8"))
    except (OSError, ValueError):
        return {}
    if not isinstance(entries, dict):
        return {}
    return {sid: e["duration_ms"] for sid, e in entries.items()
            if SESSION.fullmatch(sid) and isinstance(e, dict) and type(e.get("duration_ms")) is int
            and 0 < e["duration_ms"] < 2**32}


def excluded_from_upload(name, session, notes_sha):
    # Bind exclusions to the board and exact recording, not a reused folder ID.
    path = CACHE / name / "excluded_uploads.json"
    if not path.exists():
        return False
    entries = json.loads(path.read_text(encoding="utf8"))
    return entries.get(session) == notes_sha


def archive(folder, offline, label):
    # Fixed timestamps make a retried upload byte-identical.
    dest = folder.parent / f"{folder.parent.name}_{folder.name}.zip"
    with ZipFile(dest.with_suffix(".tmp"), "w") as out:
        out.writestr(ZipInfo(f"{folder.name}/activity.json"),
                     json.dumps(label, ensure_ascii=False, indent=2, sort_keys=True).encode("utf-8"))
        for name in (*FILES, "ring.rfc4") if offline else FILES:
            info = ZipInfo(f"{folder.name}/{name}")
            info.compress_type = ZIP_DEFLATED
            with (folder / name).open("rb") as src, out.open(info, "w") as dst:
                shutil.copyfileobj(src, dst)
    dest.with_suffix(".tmp").replace(dest)
    return dest


class MotionDownload(Download):
    async def list_records(self, name):
        partials = {}
        card_ids = [s async for s in self.sessions(partials)]
        # Prefer completed sessions in the picker. On older firmware, inspect
        # the small session notes to distinguish partial recordings.
        candidates = [s for s in card_ids if not s.endswith(".partial")]
        candidates.extend(s for s in card_ids if s.endswith(".partial") and
                          (partials[s]["calibrations"] == 1 or not self.can_delete_manual))
        details = {}
        for i, session in enumerate(candidates, 1):
            self.progress(f"读取记录 {i}/{len(candidates)}")
            size, digest = await self.describe(session, "session.txt")
            if not 0 < size <= 1024 * 1024:
                if session.endswith(".partial"):
                    continue
                raise ValueError("采集摘要长度异常")
            raw = b"".join([part async for part in self.stream(session, "session.txt", 0, size)])
            info = summary(raw)
            if len(raw) != size or info["sha"] != digest:
                raise ValueError("采集摘要校验失败")
            if excluded_from_upload(name, session, digest):
                continue
            if session.endswith(".partial"):
                if info.get("calibrations") != 1:
                    continue
                partials[session].update(info)
            info["receipt"] = read_receipt(CACHE / name / session, info)
            details[session] = info
        return {"sessions": list(details), "details": details, "card_ids": card_ids, "partials": partials,
                "can_delete": self.can_delete, "listed_at": time.monotonic()}

    async def stream(self, session, file, pos, size):
        async for block in super().stream(session, file, pos, size):
            pos += len(block)
            if file == "frames.bin":
                self.progress(f"M5 {pos * 100 // size}%")
            yield block

    async def verified_folder(self, name, session):
        folder = CACHE / name / session
        if not folder.exists():
            return await self.save(name, session, CACHE)
        for file in FILES:
            size, digest = await self.describe(session, file)
            path = folder / file
            if path.stat().st_size != size or await asyncio.to_thread(sha256, path) != digest:
                raise ValueError("M5 同名场次与本地副本不符")
        return folder


@asynccontextmanager
async def file_link(manager, name, progress):
    target = await manager.find(name)
    async with manager.sem, BleakClient(target, timeout=12, winrt={"use_cached_services": False}) as client:
        job = MotionDownload(Board(client))
        job.progress = progress
        if not client.services.get_characteristic(STREAM):
            raise ConnectionError("未找到 M5 传输服务，请检查是否使用 0.4.3 或更高版本")
        key = ota_sign.load(BASE / ".tools/capsule-ota.dpapi", CAPSULE / "include/ota_public_key.h")
        try:
            await job.authorize(name, key)
            yield job, key
        finally:
            if client.is_connected:
                with suppress(Exception):
                    await asyncio.wait_for(job.board.call("files.close"), 3)


async def with_ring(manager, job, ring, folder, progress, action, *, cleanup=False):
    async with manager.lock(ring), manager.ring_slot:
        attempts = job["attempts"].get(folder.name, 0)
        sources = job.setdefault("ring_sources", {})
        address = sources.get(folder.name) or ring_recovery.known_address(manager, ring)
        for attempt in range(3):
            progress(("核对戒指 Flash · " if cleanup else "连接 ") + ring)
            opts = {"address_type": "random", "use_cached_services": attempt == 0}
            device = None
            try:
                mac = None
                if address and attempt != 2:
                    mac = await ring_recovery.resolve(manager, job, ring, address, progress,
                                                      check_conflict=not cleanup and bool(attempt or attempts))
                if mac is not None:
                    client = ring_recovery.direct_client(BleakClient, address, mac, opts)
                else:
                    device = await manager.ring_download_device(ring, fresh=attempt == 2)
                    client = BleakClient(device, timeout=32, winrt=opts)
                async with manager.sem, client as candidate:
                    if candidate.name != ring or (address and candidate.address.upper() != address):
                        raise ValueError("戒指编号不符")
                    if not all(candidate.services.get_characteristic(uuid) for uuid in (RX, TX)):
                        raise BleakError("未找到戒指数据服务 " + ring)
                    await action(Ring(candidate))
                    if not cleanup:
                        sources[folder.name] = candidate.address.upper()
                return
            except (TimeoutError, BleakError, OSError, LookupError, ValueError) as exc:
                getattr(manager, "nearby", {}).pop(ring, None)
                manager.device_cache.pop(device.address.upper() if device else address, None)
                if (attempt == 2 or isinstance(exc, (ValueError, InterruptedError))
                        or (not cleanup and isinstance(exc, ConnectionError))):
                    raise
                await asyncio.sleep(0.6)


async def download_ring(manager, job, ring, folder, meta, progress):
    await with_ring(manager, job, ring, folder, progress,
                    lambda peer: peer.save(folder, meta, progress))


async def transfer(manager, name, session, progress, label=None):
    if session is None:
        progress("连接 M5")
        async with file_link(manager, name, progress) as (job, _):
            return await job.list_records(name)
    task = manager.jobs[name]
    folder = CACHE / name / session
    expected = task.setdefault("m5_hashes", {}).get(session)
    if not label or excluded_from_upload(name, session, label["sha"]):
        raise ValueError("该片段已排除上传")
    if expected:
        progress("校验 M5 本地副本")
        if await asyncio.to_thread(sha256, folder / "frames.bin") != expected:
            raise ValueError("M5 本地文件校验不符")
    else:
        progress("连接 M5")
        async with file_link(manager, name, progress) as (job, _):
            progress("读取 M5")
            folder = await job.verified_folder(name, session)
    if sha256(folder / "session.txt") != label["sha"]:
        raise ValueError("采集记录已变化，请重新读取")
    if not expected:
        task["m5_hashes"][session] = await asyncio.to_thread(sha256, folder / "frames.bin")
        manager.transfers.save()
    meta = await asyncio.to_thread(metadata, folder)
    if session.endswith(".partial") and (label.get("calibrations") != 1 or
            calibration_stages(meta) != [label.get("calibration_stage")]):
        raise ValueError("未找到完整的单次校准，未上传")
    offline = meta.get("ring_storage") == "rfc4"
    if offline:
        ring_file = folder / "ring.rfc4"
        if ring_file.exists():
            await asyncio.to_thread(validate_ring, ring_file, meta)
        else:
            if meta["ring_id"] != task["details"][session].get("ring"):
                raise ValueError("戒指编号与所选场次不符")
            progress("等待戒指连接")
            await download_ring(manager, task, "RR_" + meta["ring_id"], folder, meta, progress)
    progress("打包")
    path = await asyncio.to_thread(archive, folder, offline, label)
    task["archives"][session] = await asyncio.to_thread(sha256, path)
    manager.transfers.save()
    return await upload(manager, folder, label, progress)


async def upload(manager, folder, label, progress):
    from sd_cleanup import archive_hashes, clear_verified
    import ring_cleanup
    progress("上传云盘")
    path = folder.parent / f"{folder.parent.name}_{folder.name}.zip"
    notes, frames, archive_digest = await asyncio.to_thread(archive_hashes, path, folder.name)
    task = manager.jobs[folder.parent.name]
    if task["archives"].get(folder.name) != archive_digest:
        raise ValueError("本机压缩包校验不符")
    if task.get("m5_hashes", {}).get(folder.name, frames) != frames:
        raise ValueError("M5 文件已变化，请重新读取")
    if task["library"] != pinned_id():
        raise ValueError("云盘资料库已变更，请核对后重新选择")
    if excluded_from_upload(folder.parent.name, folder.name, notes):
        raise ValueError("该片段已排除上传")
    if notes != label["sha"]:
        raise ValueError("本机压缩包与采集记录不符")
    sid = folder.name
    if task["labels"].get(sid) != label or task["session"] != sid:
        raise ValueError("当前任务与所选记录不符")
    target = await asyncio.to_thread(ring_cleanup.archive_target, path, sid, label,
                                     task["details"][sid].get("ring"))
    cloud = await asyncio.to_thread(Cloud)
    if task["library"] and task["library"] != cloud.library:
        raise ValueError("云盘资料库已变更")
    remote = await asyncio.to_thread(cloud.upload, path, label["sport"], label["day"], progress, archive_digest)
    if remote != ring_cleanup.LIBRARY + ring_cleanup.remote_path(path, label):
        raise ValueError("云端回执路径与所选记录不符")
    if archive_digest != await asyncio.to_thread(sha256, path):
        raise ValueError("上传期间本机压缩包发生变化")
    receipt = dict(label, remote=remote, frames_sha=frames, archive_sha=archive_digest, library=cloud.library)
    if target:
        receipt["ring_pending"] = {"job": task["id"]}
    save_receipt(folder, receipt)
    progress("清理 SD 卡")
    try:
        if task.get("stopping") or task["library"] != pinned_id():
            raise ValueError("已停止清理")
        await clear_verified(manager, folder.parent.name, folder.name, (notes, frames),
                             single=label.get("calibrations") == 1)
        receipt["cleared"] = True
    except Exception as exc:
        receipt["cleanup_error"] = (str(exc) or "未确认清理结果，请重新读取 SD 卡")[:140]
    with suppress(OSError):
        save_receipt(folder, receipt)
    if target:
        task["details"][sid]["receipt"] = receipt
        await ring_cleanup.complete(manager, folder, task, receipt, progress, target)
    return {"remote": remote, "receipt": receipt}
