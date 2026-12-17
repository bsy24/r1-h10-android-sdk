"""Verified removal of individual M5 SD recordings over an authenticated BLE link."""
import asyncio
import hashlib
import re
import secrets
import time
from zipfile import ZipFile

from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import ec

from motion_transfer import FILES, SESSION, estimated_durations, file_link, previous_uploads, sha256

CARD_ID = re.compile(r"S[0-9a-fA-F]{8}(?:\.partial)?")


def archive_hashes(path, session):
    if not SESSION.fullmatch(session):
        raise ValueError("采集编号无效")
    with ZipFile(path) as archive:
        digests = []
        for name in FILES:
            member = f"{session}/{name}"
            if archive.namelist().count(member) != 1:
                raise ValueError("压缩包内文件缺失或重复")
            with archive.open(member) as f:
                digests.append(hashlib.file_digest(f, "sha256").hexdigest())
    return *digests, sha256(path)


def require_support(job):
    if not job.can_delete:
        raise ValueError("清理 SD 卡需要 M5 固件 0.4.4 或以上版本")


async def request_delete(job, key, name, sid, *, digests):
    if not CARD_ID.fullmatch(sid):
        raise ValueError("片段编号无效")
    target = bytes.fromhex(name[8:]) + job.nonce + sid.encode("ascii")
    if digests is None:
        if not job.can_delete_manual:
            raise ValueError("手动删除需要 M5 固件 0.4.5 或以上版本")
        op, signed = "files.delete_manual", b"M5M1" + target
    else:
        op, signed = "files.delete", b"M5D1" + target + digests
    signature = key.sign(signed, ec.ECDSA(hashes.SHA256())).hex()
    result = await job.board.call(op, {"session":sid, "sig":signature})
    if result.get("deleted") != sid:
        raise RuntimeError("清理结果未确认，请重新读取 SD 卡")


async def clear_verified(manager, name, sid, expected, *, single=False):
    partial = sid.endswith(".partial")
    if not SESSION.fullmatch(sid) or (partial and not single):
        raise ValueError("未完成片段不能自动清理")
    async with file_link(manager, name, lambda _: None) as (job, key):
        if partial and not job.can_delete_single:
            raise ValueError("单次校准自动清理需要 0.4.6，SD 卡原件已保留")
        require_support(job)
        digests = b""
        for file, digest in zip(FILES, expected, strict=True):
            _, actual = await job.describe(sid, file)
            if digest != actual:
                raise ValueError("片段已变化，未删除")
            digests += bytes.fromhex(actual)
        await request_delete(job, key, name, sid, digests=digests)


def preview(ids, details):
    # Directory entries only. Reuse display hints from the transfer view.
    # They are never deletion authorizations.
    items = []
    for sid in ids:
        if not CARD_ID.fullmatch(sid):
            continue
        info = details.get(sid, {})
        receipt = info.get("receipt")
        items.append(dict(id=sid, partial=sid.endswith(".partial"), duration_ms=info.get("duration_ms"),
                          duration_estimated=info.get("duration_estimated", False),
                          calibrations=info.get("calibrations"),
                          ring=info.get("ring"), uploaded=bool(receipt),
                          day=receipt and receipt.get("day"), sport=receipt and receipt.get("sport")))
    return items


async def manage_card(manager, name, body):
    action = body.get("action")
    if action == "progress":
        active = manager.card_progress.get(name)
        return {"text":active[1] if active and active[0] == body.get("token") else ""}
    if manager.lock(name).locked() or manager.jobs.get(name, {}).get("busy"):
        raise RuntimeError("设备忙")
    async with manager.lock(name):
        if action == "preview":
            manager.card_views.pop(name, None)
            prior = manager.jobs.get(name, {})
            if (body.get("listing_id") and prior.get("id") == body["listing_id"]
                    and prior.get("action") == "list" and prior.get("can_delete")
                    and "card_ids" in prior and time.monotonic() - prior["listed_at"] < 120):
                ids = prior["card_ids"]
                partials = prior.get("partials", {})
            else:
                partials = {}
                async with file_link(manager, name, lambda _: None) as (job, _):
                    require_support(job)
                    ids = [sid async for sid in job.sessions(partials)]
            details = prior.get("details", {}).copy()
            if any(sid not in details and SESSION.fullmatch(sid) for sid in ids):
                saved = await asyncio.to_thread(previous_uploads, name)
                details = {**saved, **details}
            for sid, fields in partials.items():
                details[sid] = {**fields, **details.get(sid, {})}
            if any(details.get(sid, {}).get("duration_ms") is None for sid in ids):
                estimates = await asyncio.to_thread(estimated_durations, name)
                for sid in ids:
                    info = details.get(sid, {})
                    if sid in estimates and info.get("duration_ms") is None:
                        details[sid] = dict(info, duration_ms=estimates[sid], duration_estimated=True)
            items = preview(ids, details)
            token = secrets.token_hex(16)
            manager.card_views[name] = (token, time.monotonic(), {i["id"] for i in items})
            return {"items":items, "token":token}
        if action != "delete" or body.get("confirm") is not True:
            raise ValueError("请确认清理片段")
        view = manager.card_views.get(name)
        if not view or view[0] != body.get("token") or time.monotonic()-view[1] > 600:
            raise ValueError("请重新读取 SD 卡")
        ids = body.get("sessions")
        if (not isinstance(ids, list) or not ids or
                any(not isinstance(s, str) or s not in view[2] for s in ids) or len(set(ids)) != len(ids)):
            raise ValueError("请重新选择片段")
        manager.card_views.pop(name)
        deleted, error = [], ""
        def progress(text):
            manager.card_progress[name] = (view[0], text)
        progress("连接 M5…")
        try:
            async with file_link(manager, name, lambda _: None) as (job, key):
                require_support(job)
                for index, sid in enumerate(ids, 1):
                    progress(f"删除片段 {index}/{len(ids)}")
                    await request_delete(job, key, name, sid, digests=None)
                    deleted.append(sid)
        except Exception as exc:
            error = (str(exc) or "清理结果未确认，请重新读取 SD 卡")[:140]
        finally:
            manager.card_progress.pop(name, None)
            prior = manager.jobs.get(name)
            if prior and not prior.get("retry"):
                manager.jobs.pop(name, None)
        return {"deleted":deleted, "warning":error}
