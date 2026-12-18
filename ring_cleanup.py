"""Signed, single-session RFC4 cleanup. Never issue legacy or whole-storage commands."""
import asyncio
from dataclasses import dataclass
import hashlib
import json
import re
import secrets
import struct
from zipfile import ZipFile

from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import ec, utils

import motion_transfer as motion
from motion_cloud import LIBRARY


@dataclass(frozen=True)
class Target:
    name: str
    identity: int
    size: int
    key: int
    header: bytes


def archive_target(path, sid, label, selected_ring):
    """Validate the archived data itself, including retried ZIPs and cached downloads."""
    with ZipFile(path) as z:
        prefix = sid + "/"
        raw = z.read(prefix + "session.txt")
        if hashlib.sha256(raw).hexdigest() != label["sha"]:
            raise ValueError("压缩包内的场次摘要与所选记录不符")
        lines = raw.decode("utf8").splitlines()
        pairs = [line.split("=", 1) for line in lines if "=" in line]
        meta = dict(pairs)
        files = [prefix + f for f in (*motion.FILES, "activity.json")]
        offline = meta.get("ring_storage") == "rfc4"
        if offline:
            files.append(prefix + "ring.rfc4")
        if sorted(z.namelist()) != sorted(files) or json.loads(z.read(prefix + "activity.json")) != label:
            raise ValueError("压缩包内容与选定记录不符")
        if not offline:
            return None
        for field in ("ring_storage", "ring_flash_id", "ring_id", "ring_session_key", "ring_stop_confirmed",
                      "ring_start_ms", "ring_limit_ms"):
            if sum(k == field for k, _ in pairs) != 1:
                raise ValueError("戒指场次标识缺失或重复")
        identity = int(meta["ring_flash_id"])
        size = z.getinfo(prefix + "ring.rfc4").file_size
        if (meta.get("format") != "1" or meta["ring_stop_confirmed"] != "1"
                or not re.fullmatch("[0-9]{4}", meta["ring_id"]) or meta["ring_id"] != selected_ring
                or not 0 < identity < 2**32 or not 56 < size <= 64 * 1024 * 1024):
            raise ValueError("戒指场次与所选记录不符")
        with z.open(prefix + "ring.rfc4") as src:
            header = src.read(56)
            src.seek(0)
            for _ in motion.offline_samples(src, meta):
                pass
        return Target("RR_" + selected_ring, identity, size, int(meta["ring_session_key"], 16), header)


async def subscribe(peer):
    peer.sequence = secrets.randbits(30)
    async with asyncio.timeout(10):
        await peer.client.start_notify(motion.TX, lambda _, data: peer.queue.put_nowait(bytes(data)))
        await peer.client.write_gatt_char(motion.RX, b"\x2a\x01", response=False)
        while True:
            reply = await peer.queue.get()
            if reply.startswith(b"\x2a\x02"):
                break
    if len(reply) < 9 or reply[2:4] != b"\x01\x02":
        raise ValueError("无法识别戒指固件")
    offset = 9 + reply[8] * 5
    if offset >= len(reply) or offset + 1 + reply[offset] > len(reply):
        raise ValueError("戒指固件信息不完整")
    version = reply[offset+1:offset+1+reply[offset]]
    match = re.fullmatch(rb"RG101_1\.00\.([0-9]{3})-[0-9]{8}-[0-9]{6}\.zip", version)
    if not match or int(match[1]) < 33:
        raise ValueError("需要 RG101 1.00.033 或兼容新版固件，未删除")


async def catalog(peer):
    state = await peer.call(12)
    if len(state) != 39 or state[10]:
        raise ValueError("戒指忙或状态未知，未确认清理")
    entries = {}
    for index in range(256):
        try:
            reply = await peer.call(4, bytes([index]))
        except motion.MissingRingRecord:
            return entries
        if len(reply) != 32:
            raise ValueError("戒指目录不完整")
        identity, status, mode, size, start, duration = struct.unpack_from("<IBBIqI", reply, 10)
        if not identity or str(identity) in entries:
            raise ValueError("戒指场次编号异常或重复")
        entries[str(identity)] = [status, mode, size, start, duration]
    raise ValueError("戒指目录未读完")


def signed_payload(target):
    key = motion.ota_sign.load(motion.BASE / ".tools/capsule-ota.dpapi",
                               motion.CAPSULE / "include/ota_public_key.h")
    fields = struct.pack("<IIQ", target.identity, target.size, target.key)
    signature = key.sign(b"RFC4DEL1" + fields, ec.ECDSA(hashes.SHA256()))
    r, s = utils.decode_dss_signature(signature)
    return fields + r.to_bytes(32, "big") + s.to_bytes(32, "big")


async def clear_one(peer, target, pending, persist, guard, progress):
    address = peer.client.address.upper()
    if peer.client.name != target.name or pending.get("address", address) != address:
        raise ValueError("戒指身份不符")
    await subscribe(peer)
    entries = await catalog(peer)
    row = entries.pop(str(target.identity), None)
    if "others" in pending:
        # A disconnect may have hidden the response. Only inspect, never blindly resend.
        if row is None and entries == pending["others"]:
            return
        raise ValueError("删除指令已发送，戒指目录未确认")
    if not row or row[:3] != [1, 8, target.size]:
        raise ValueError("戒指场次不存在、未完成或长度不符")
    reply = await peer.call(5, struct.pack("<IIIH", target.identity, 0, target.size, 56))
    if peer._block(reply, target.identity, target.size, 56) != (0, target.header):
        raise ValueError("戒指场次密钥或文件头不符")
    progress("清理戒指 Flash · " + target.name)
    guard()
    payload = signed_payload(target)
    pending.update(address=address, others=entries)
    persist()  # Commit intent and the other directory entries before the single send.
    guard()
    expected = await peer._send(21, payload)
    reply = await asyncio.wait_for(peer._receive(expected), 12)
    if reply[10:] != payload[:16] or await catalog(peer) != entries:
        raise ValueError("戒指删除应答或回读目录不符")


async def finish(manager, folder, task, receipt, target, progress):
    sid = folder.name
    pending = receipt["ring_pending"]

    def guard():
        if (task.get("stopping") or manager.jobs.get(folder.parent.name) is not task
                or task["id"] != pending["job"] or task["session"] != sid
                or task["library"] != motion.pinned_id()
                or motion.excluded_from_upload(folder.parent.name, sid, receipt["sha"])
                or motion.read_receipt(folder, receipt) != receipt):
            raise ValueError("任务、回执或资料库已变化，已停止清理")

    async def run(peer):
        await clear_one(peer, target, pending, lambda: motion.save_receipt(folder, receipt), guard, progress)

    guard()
    await motion.with_ring(manager, task, target.name, folder, progress, run, cleanup=True)
    receipt["ring_cleared"] = True


def remote_path(path, label):
    return f"/{label['sport']}/{label['day']}/{path.name}"


async def resume(manager, folder, task, receipt, progress):
    """Only the interrupted job may resume its own pending, verified cleanup."""
    sid = folder.name
    label = task["labels"][sid]
    path = folder.parent / f"{folder.parent.name}_{sid}.zip"
    remote = remote_path(path, label)
    expected = task["archives"][sid]
    if (receipt["archive_sha"] != expected or receipt["remote"] != LIBRARY + remote
            or await asyncio.to_thread(motion.sha256, path) != expected):
        raise ValueError("清理回执或压缩包不符")
    target = await asyncio.to_thread(archive_target, path, sid, label, task["details"][sid]["ring"])
    if not target:
        raise ValueError("缺少已上传的戒指记录")
    progress("校验云端文件")
    cloud = await asyncio.to_thread(motion.Cloud)
    if cloud.library != receipt["library"]:
        raise ValueError("云盘资料库已变更")
    await asyncio.to_thread(cloud.verify, path, remote, expected)
    await finish(manager, folder, task, receipt, target, progress)


async def complete(manager, folder, task, receipt, progress, target=None):
    from transfer_queue import retryable
    try:
        if target is None:
            await resume(manager, folder, task, receipt, progress)
        else:
            await finish(manager, folder, task, receipt, target, progress)
    except Exception as exc:
        if manager.transfers.path is not None and not task.get("stopping") and retryable(exc):
            # The receipt is already persisted. Next pass only re-verifies and
            # resumes cleanup, outside the upload path and without repeating SD.
            raise ConnectionError("已上传，等待核对戒指 Flash · " + (str(exc) or "连接超时")) from exc
        receipt["ring_cleanup_error"] = (str(exc) or "未确认清理结果，请检查戒指连接")[:140]
    receipt.pop("ring_pending", None)
    try:
        motion.save_receipt(folder, receipt)
    except OSError:
        receipt["ring_cleanup_error"] = "清理状态未能写入本机回执"
