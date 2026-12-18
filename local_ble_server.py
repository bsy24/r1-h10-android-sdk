"""Local PC BLE companion web server for Capsule multi-device manager.

Serves the workbench UI on http://127.0.0.1:8766 and exposes local-only
REST endpoints powered by bleak so the browser can scan and manage 13+ nearby
M5 Capsules in one click without Chrome's single-device Bluetooth picker.
"""
import argparse
import asyncio
from contextlib import suppress
from copy import deepcopy
import json
import mimetypes
import re
import secrets
import site
import sys
import threading
import time
import webbrowser
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlparse

from bleak import BleakClient, BleakScanner
from bleak.exc import BleakError

ROOT = Path(__file__).resolve().parent
# The local PIO venv supplies bleak, the base Windows interpreter supplies
# cryptography, requests and pywin32 for the existing Capsule downloader.
if sys.platform == "win32" and Path(sys.prefix) == ROOT.parent / ".tools/pio":
    site.addsitedir(str(Path(sys.base_prefix) / "Lib" / "site-packages"))
from workbench_settings import load_settings as local_settings, save_settings
from team_sync import Team
from transfer_queue import TransferQueue
from motion_cloud import pinned_id
from urllib.request import urlopen

TEAM = None
PAIRINGS_FILE = ROOT / "local_m5_pairings.json"
RING_ADDR_FILE = ROOT / "local_ring_addresses.json"
SVC_UUID = "e0b00001-7a7b-4e84-a71e-313e76b8c001"
CMD_UUID = "e0b00002-7a7b-4e84-a71e-313e76b8c001"
RSP_UUID = "e0b00003-7a7b-4e84-a71e-313e76b8c001"
BATT_LEVEL_UUID = "00002a19-0000-1000-8000-00805f9b34fb"
NUS_RX = "6e400002-b5a3-f393-e0a9-e50e24dcca9e"
NUS_TX = "6e400003-b5a3-f393-e0a9-e50e24dcca9e"

ALLOWED_OPS = {"status.get", "config.get", "config.set", "ring.battery", "identify", "sd.error"}
POOL_CONCURRENCY = 4
ROSTER_LOCK = threading.Lock()


def ring_addresses():
    # Some WinRT advertisements lack a scan response. Only reuse addresses
    # confirmed by this workstation, and check the name again on connection.
    known = {}
    try:
        cached = json.loads(RING_ADDR_FILE.read_text(encoding="utf-8"))
        if isinstance(cached, dict):
            for addr, name in cached.items():
                if isinstance(addr, str) and isinstance(name, str) and name.startswith("RR_"):
                    known[addr.upper()] = name
    except (OSError, ValueError):
        pass
    for file in (ROOT.parent / ".tools").glob("????-031-verified.json"):
        try:
            record = json.loads(file.read_text(encoding="utf-8"))
            if record.get("confirmed") and record["name"] == "RR_" + file.name[:4]:
                known[record["address"].upper()] = record["name"]
        except (OSError, KeyError, ValueError):
            continue
    return known


def remember_ring_address(known: dict, address: str, name: str):
    if not address or not name or not name.startswith("RR_"):
        return
    addr = address.upper()
    if known.get(addr) == name:
        return
    known[addr] = name
    tmp = RING_ADDR_FILE.with_suffix(".json.tmp")
    with suppress(OSError):
        tmp.write_text(json.dumps(known, indent=2, sort_keys=True), encoding="utf-8")
        tmp.replace(RING_ADDR_FILE)


async def ring_percent(client):
    replies = asyncio.Queue()
    def receive(_, data):
        if data[:2] == b"\x29\x02":
            replies.put_nowait(bytes(data))
    subscribed = False
    try:
        await client.start_notify(NUS_TX, receive)
        subscribed = True
        await client.write_gatt_char(NUS_RX, b"\x29\x01", response=False)
        data = await asyncio.wait_for(replies.get(), 5)
        if (len(data) >= 11 and data[10] == 165 and data[4] <= 100 and (data[5] & 127) <= 2
                and 2000 < int.from_bytes(data[2:4], "little") < 5000):
            return data[4]
    except Exception:
        if not client.is_connected:
            raise
    finally:
        if subscribed and client.is_connected:
            with suppress(Exception):
                await asyncio.wait_for(client.stop_notify(NUS_TX), timeout=2)
    data = await client.read_gatt_char(BATT_LEVEL_UUID, use_cached=False)
    if len(data) != 1 or data[0] > 100:
        raise ValueError("戒指电量无效")
    return data[0]


def pairings():
    try:
        pairs = json.loads(PAIRINGS_FILE.read_text(encoding="utf-8"))
        return pairs if isinstance(pairs, dict) else {}
    except (OSError, ValueError):
        return {}


def load_settings():
    shared = TEAM and TEAM.snapshot()
    if shared:
        return shared
    data = dict(local_settings(), pairings=pairings())
    if TEAM:
        data["sync"] = dict(sequence=0, pending=0, error=TEAM.error)
    return data


def remember(name, config):
    with ROSTER_LOCK:
        pairs = pairings()
        board = name.removeprefix("Capsule-")
        if TEAM:
            TEAM.remember(board, config)
        if pairs.get(board) != config:
            pairs[board] = config
            tmp = PAIRINGS_FILE.with_suffix(".json.tmp")
            try:
                tmp.write_text(json.dumps(pairs, indent=2), encoding="utf-8")
                tmp.replace(PAIRINGS_FILE)
            except OSError:
                # A cache failure must not invalidate a verified device write.
                print("Could not cache pairings", flush=True)


def load_roster():
    return load_settings()["roster"]


class BleManager:
    def __init__(self, concurrency: int = POOL_CONCURRENCY, journal=ROOT / "local_transfers.json"):
        self.transfers = TransferQueue(self, journal)
        self.concurrency = max(1, min(concurrency, 6))
        self.loop = asyncio.new_event_loop()
        self.sem: asyncio.Semaphore | None = None
        self.scan_lock: asyncio.Lock | None = None
        self.device_cache: dict[str, object] = {}  # upper(addr) -> BLEDevice
        self.nearby = {}
        self.ring_addresses = ring_addresses()
        self.scanned = 0
        self.locks = {}
        self.jobs = {}
        self.card_views = {}
        self.card_progress = {}
        self.tasks = set()
        self.seq = secrets.randbelow(0x7fffffff)
        self._ready = threading.Event()
        self.thread = threading.Thread(target=self._run_loop, daemon=True)
        self.thread.start()
        self._ready.wait(timeout=5.0)

    def _run_loop(self):
        asyncio.set_event_loop(self.loop)
        self.sem = asyncio.Semaphore(self.concurrency)
        self.batch_slots = asyncio.Semaphore(min(2, self.concurrency))
        self.ring_slot = asyncio.Semaphore(1)
        self.scan_lock = asyncio.Lock()
        self._ready.set()
        self.loop.run_forever()

    def submit(self, coro, timeout: float = 90.0):
        future = asyncio.run_coroutine_threadsafe(coro, self.loop)
        try:
            return future.result(timeout=timeout)
        except TimeoutError:
            future.cancel()
            raise

    def lock(self, name):
        return self.locks.setdefault(name, asyncio.Lock())

    async def discover(self):
        started = time.monotonic()
        async with self.scan_lock:
            if self.scanned < started:
                devices = {}
                def accept(device, adv):
                    adv_name = (adv.local_name or "").strip()
                    if adv_name.startswith("RR_"):
                        remember_ring_address(self.ring_addresses, device.address, adv_name)
                    name = (adv_name or self.ring_addresses.get(device.address.upper()) or device.name or "").strip()
                    packet = getattr(device.details, "adv", None)
                    if name.startswith("RR_") and packet is not None and not packet.is_connectable:
                        return
                    if name.startswith(("Capsule-", "RR_")):
                        devices[name] = device
                        if name.startswith("RR_"):
                            self.device_cache[device.address.upper()] = device
                async with BleakScanner(accept):
                    await asyncio.sleep(3)
                self.nearby = devices
                self.scanned = time.monotonic()
        return list(self.nearby)

    def known_ring_address(self, name: str):
        for addr, mapped in getattr(self, "ring_addresses", {}).items():
            if mapped == name:
                return addr
        return None

    async def ring_download_device(self, name, fresh=False):
        if fresh:
            async with self.scan_lock:
                device = await BleakScanner.find_device_by_filter(
                    lambda d, a: (a.local_name or self.ring_addresses.get(d.address.upper()) or d.name) == name,
                    timeout=36)
            if not device:
                raise LookupError("未发现 " + name)
            return device
        target = await self.find(name)
        if not isinstance(target, str):
            return target
        # A bare address makes Bleak scan again on every connect. Save the
        # matching Windows device object and invalidate it on connection errors.
        key = target.upper()
        if key not in self.device_cache:
            device = await BleakScanner.find_device_by_address(target, timeout=22)
            if device is None:
                raise BleakError("未发现 " + name)
            self.device_cache[key] = device
        return self.device_cache[key]

    async def find(self, name):
        if name not in self.nearby or time.monotonic() - self.scanned > 90:
            if name.startswith("RR_"):
                known_addr = self.known_ring_address(name)
                if known_addr:
                    return known_addr
            await self.discover()
        if name not in self.nearby and name.startswith("RR_"):
            known_addr = self.known_ring_address(name)
            if known_addr:
                return known_addr
            def matches(device, adv):
                adv_name = (adv.local_name or "").strip()
                if adv_name.startswith("RR_"):
                    remember_ring_address(self.ring_addresses, device.address, adv_name)
                packet = getattr(device.details, "adv", None)
                if packet is not None and not packet.is_connectable:
                    return False
                return (adv_name or self.ring_addresses.get(device.address.upper()) or device.name) == name
            async with self.scan_lock:
                dev = await BleakScanner.find_device_by_filter(matches, timeout=15.0)
            if dev is not None:
                self.nearby[name] = dev
        if name not in self.nearby:
            raise LookupError("未发现 " + name)
        return self.nearby[name]

    async def device(self, name, action, config):
        if self.lock(name).locked():
            raise RuntimeError("设备忙")
        async with self.lock(name):
            target = await self.find(name)
            try:
                async with self.sem, asyncio.timeout(27 if action == "probe" else 16), BleakClient(target, timeout=7) as client:
                    async def call(op, params=None):
                        self.seq = (self.seq % 0xfffffffe) + 1
                        reply = await self._rpc_one(client, self.seq, op, params)
                        if not reply.get("ok"):
                            code = reply.get("error")
                            raise ValueError({"capture_busy": "采集中", "revision_conflict": "配置已变更，请重查",
                                              "invalid_config": "编号无效"}.get(code, code or "操作失败"))
                        return reply["result"]

                    await client.write_gatt_char(CMD_UUID, b"\n", response=True)
                    status = await call("status.get")
                    if status["name"] != name:
                        raise ValueError("M5 编号不符")
                    if action == "probe":
                        if status["state"] != "idle" or status.get("config_locked", True):
                            raise ValueError("采集中")
                        if (await call("config.get"))["ring_id"] != config["ring_id"]:
                            raise ValueError("配对已更改，请重查 M5")
                        probe = await call("ring.battery")
                        if not probe.get("probing") or probe.get("ring_id") != config["ring_id"]:
                            raise ValueError("戒指查询未启动")
                        for _ in range(19):
                            await asyncio.sleep(0.8)
                            current = await call("status.get")
                            if current["state"] != "idle":
                                raise ValueError("采集中")
                            battery = current.get("ring_bat") or {}
                            if battery.get("s") == "busy":
                                continue
                            if battery.get("s") == "ok" and battery.get("p") is not None and battery.get("a", 99) <= 3:
                                return {"ok": True, "ringId": config["ring_id"], "percent": battery["p"]}
                            break
                        raise LookupError("M5 未读到戒指")
                    if action == "identify":
                        await call("identify")
                    if action == "save":
                        if status["state"] != "idle" or status.get("config_locked", True):
                            raise ValueError("采集中，无法修改")
                        expected = dict(config, revision=config["revision"] + 1)
                        saved = await call("config.set", config)
                        status.pop("ring_bat", None)
                    actual = await call("config.get")
                    if action == "save" and (saved != expected or actual != expected):
                        raise ValueError("写入校验不符，请重查")
                    return {"status": status, "config": actual}
            except (TimeoutError, OSError):
                self.nearby.pop(name, None)
                raise RuntimeError("请重查配置" if action == "save" else "连接超时") from None

    async def snapshot(self):
        return deepcopy(self.jobs)

    async def start_transfer(self, name, action, session, sport=None, day=None, listing_id=None,
                             repair=False, job_id=None):
        if action == "stop":
            return self.transfers.stop(name, job_id)
        job = self.prepare_transfer(name, action, session, sport, day, listing_id, repair)
        return self.transfers.submit({name: job})[name]

    async def start_batch(self, selections, sport, day, repair=False):
        if not isinstance(selections, list) or not selections:
            raise ValueError("请选择采集记录")
        jobs = {}
        roster = load_roster()["numbers"]
        group = secrets.token_hex(8)
        for row in selections:
            board = row.get("board")
            if not isinstance(board, str) or board not in roster or "Capsule-" + board in jobs:
                raise ValueError("设备不在清单中或已重复选择")
            name = "Capsule-" + board
            jobs[name] = self.prepare_transfer(name, "batch", row.get("session"), sport, day,
                                               row.get("listing_id"), repair)
            jobs[name]["group"] = group
        return self.transfers.submit(jobs)

    def prepare_transfer(self, name, action, session, sport, day, listing_id, repair):
        from motion_transfer import SESSION, label_for
        previous = self.jobs.get(name, {})
        labels = {}
        if previous.get("busy") or self.lock(name).locked():
            raise RuntimeError("设备忙")
        if action == "list":
            queue = [None]
        elif action == "retry":
            if not isinstance(session, str) or previous.get("retry") != session or not previous.get("label"):
                raise ValueError("没有待重试的上传")
            queue = [session]
            labels[session] = previous["label"]
        elif action in ("send", "batch"):
            queue = session if action == "batch" else [session]
            if (not isinstance(queue, list) or not queue or
                    any(not isinstance(s, str) or not SESSION.fullmatch(s) for s in queue)
                    or len(set(queue)) != len(queue)):
                raise ValueError("采集记录无效或重复")
            if action == "batch" and (not listing_id or previous.get("id") != listing_id
                                      or previous.get("action") != "list" or previous.get("error")):
                raise ValueError("请重新读取采集记录")
            if sport not in load_settings()["sports"]:
                raise ValueError("请选择已设置的运动种类")
            for sid in queue:
                if sid not in previous.get("sessions", []):
                    raise ValueError("请先选择采集记录")
                info = previous["details"][sid]
                if sid.endswith(".partial") and info.get("calibrations") != 1:
                    raise ValueError("该片段没有可用的单次校准")
                if info.get("receipt"):
                    raise ValueError("该记录已上传")
                if action == "batch" and info.get("day") and day != info["day"]:
                    raise ValueError("采集日期不符")
                labels[sid] = label_for(info, sport, day)
        else:
            raise ValueError("操作无效")
        session = queue[0]
        job = {"id": secrets.token_hex(8), "busy": True, "text": "连接中", "action": action,
               "label": labels.get(session), "session": session,
               "details": deepcopy(previous.get("details", {})) if session else {},
               "sessions": previous.get("sessions", []) if session else []}
        if session:
            archives = previous.get("archives", {}) if action == "retry" else {}
            if action == "retry":
                for field in ("m5_hashes", "ring_sources"):
                    job[field] = dict(previous.get(field, {}))
            job.update(labels=labels, attempts={}, failures={}, archives=archives, library=pinned_id(),
                       repair=repair is True, unpaired=[], text="排队中")
        if action == "batch":
            job["batch"] = queue
        return job

    async def _rpc_one(self, client: BleakClient, req_id: int, op: str, params=None):
        msg = {"v": 1, "id": req_id, "op": op}
        if params is not None:
            msg["params"] = params
        raw_req = (json.dumps(msg, separators=(",", ":"), ensure_ascii=False) + "\n").encode("utf-8")
        if len(raw_req) > 385:
            raise ValueError("配置内容过长（超过 384 字节）。")
        step = max(20, min(180, client.mtu_size - 3))
        for i in range(0, len(raw_req), step):
            await client.write_gatt_char(CMD_UUID, raw_req[i:i + step], response=True)
        deadline = time.perf_counter() + 10.0
        read_errors = 0
        while time.perf_counter() < deadline:
            try:
                data = await client.read_gatt_char(RSP_UUID, use_cached=False)
                read_errors = 0
                text = data.decode("utf-8", "replace")
                reply = json.loads(text)
                if isinstance(reply, dict) and reply.get("v") == 1 and reply.get("id") == req_id:
                    return reply
            except ValueError:
                pass
            except Exception:
                read_errors += 1
                if not client.is_connected or read_errors > 3:
                    raise
                await asyncio.sleep(0.12)
                continue
            await asyncio.sleep(0.035)
        raise TimeoutError(f"M5 响应超时 ({op})")

    async def _resolve_device(self, addr: str):
        key = addr.upper()
        dev = self.device_cache.get(key)
        if dev is not None:
            return dev
        async with self.scan_lock:
            dev = self.device_cache.get(key)
            if dev is not None:
                return dev
            found = await BleakScanner.discover(timeout=3.5, return_adv=True)
            for a, (d, _) in found.items():
                self.device_cache[a.upper()] = d
            return self.device_cache.get(key) or addr

    async def run_rpc_batch(self, addr: str, ops: list[dict]):
        if not addr or not isinstance(ops, list) or not ops:
            raise ValueError("缺少设备地址或操作列表。")
        for item in ops:
            op = item.get("op")
            if op not in ALLOWED_OPS:
                raise ValueError(f"不支持的操作: {op}")

        target = await self._resolve_device(addr)
        async with self.sem:
            last_err = None
            attempts = 1 if any(item["op"] == "config.set" for item in ops) else 2
            for attempt in range(attempts):
                try:
                    async with BleakClient(target, timeout=9.0) as client:
                        await client.write_gatt_char(CMD_UUID, b"\n", response=True)
                        replies = []
                        for idx, item in enumerate(ops, 1):
                            reply = await self._rpc_one(client, idx, item["op"], item.get("params"))
                            replies.append(reply)
                        await asyncio.sleep(0.08)
                        return replies
                except Exception as exc:
                    last_err = exc
                    if attempt + 1 < attempts:
                        await asyncio.sleep(0.25)
            raise last_err

    async def scan_all(self, timeout: float = 5.0, probe_rings: bool = False):
        timeout = max(2.0, min(float(timeout), 12.0))
        async with self.scan_lock:
            found = await BleakScanner.discover(timeout=timeout, return_adv=True)

        caps = []
        rings = []
        polars = []
        for addr, (dev, adv) in found.items():
            key = addr.upper()
            name = (dev.name or adv.local_name or "").strip()
            uuids = [u.lower() for u in (adv.service_uuids or [])]
            if name.startswith("Capsule-") or SVC_UUID in uuids:
                self.device_cache[key] = dev
                caps.append((name or f"Capsule-{key.replace(':', '')}", key, adv.rssi, dev))
            elif name.startswith("RR_"):
                self.device_cache[key] = dev
                rings.append({"name": name, "id": name[3:].strip(), "addr": key, "rssi": adv.rssi})
            elif name.startswith("Polar H10 "):
                polars.append({"name": name, "id": name[10:].strip().upper(), "addr": key, "rssi": adv.rssi})

        caps.sort(key=lambda x: x[0])
        rings.sort(key=lambda x: x["name"])
        polars.sort(key=lambda x: x["name"])

        results = []

        async def inspect_one(name: str, addr: str, rssi: int, dev):
            async with self.sem:
                last_err = ""
                for attempt in range(2):
                    try:
                        async with BleakClient(dev, timeout=9.0) as client:
                            await client.write_gatt_char(CMD_UUID, b"\n", response=True)
                            st_reply = await self._rpc_one(client, 1, "status.get")
                            cf_reply = await self._rpc_one(client, 2, "config.get")
                            if not st_reply.get("ok") or not cf_reply.get("ok"):
                                raise RuntimeError(st_reply.get("error") or cf_reply.get("error") or "rpc_failed")
                            status = st_reply["result"]
                            config = cf_reply["result"]
                            if probe_rings and status.get("state") == "idle" and (
                                status.get("ring_bat") or status.get("ring_battery")
                            ) and config.get("ring_id"):
                                rb = status.get("ring_bat") or status.get("ring_battery") or {}
                                rb_state = rb.get("s") or rb.get("state")
                                if rb_state in ("idle", "miss", "err", None) or probe_rings is True:
                                    try:
                                        await self._rpc_one(client, 3, "ring.battery")
                                        st2 = await self._rpc_one(client, 4, "status.get")
                                        if st2.get("ok"):
                                            status = st2["result"]
                                    except Exception:
                                        pass
                            results.append({
                                "addr": addr,
                                "name": status.get("name") or name,
                                "rssi": rssi,
                                "ok": True,
                                "status": status,
                                "config": config,
                                "error": "",
                            })
                            await asyncio.sleep(0.08)
                            return
                    except Exception as exc:
                        last_err = f"{type(exc).__name__}: {exc}".strip(": ")
                        if attempt == 0:
                            await asyncio.sleep(0.28)
                results.append({
                    "addr": addr,
                    "name": name,
                    "rssi": rssi,
                    "ok": False,
                    "status": None,
                    "config": None,
                    "error": last_err[:80],
                })

        await asyncio.gather(*(inspect_one(n, a, r, d) for n, a, r, d in caps))
        results.sort(key=lambda x: x["name"])
        return {
            "ok": True,
            "concurrency": self.concurrency,
            "capsules": results,
            "rings": rings,
            "polars": polars,
            "ts": int(time.time() * 1000),
        }

    async def read_ring_battery_direct(self, ring_id: str, board=None):
        target_name = f"RR_{ring_id.strip()}"
        async with self.lock(target_name):
            if not board:
                try:
                    return await self._read_ring(target_name, ring_id, None)
                except (LookupError, BleakError, OSError):
                    # A stale Windows GATT cache can prevent the first connection.
                    await asyncio.sleep(0.35)
                    try:
                        return await self._read_ring(target_name, ring_id, None, refresh=True)
                    except TimeoutError as exc:
                        raise TimeoutError(f"{target_name} 连接超时") from exc
            name = f"Capsule-{board}"
            if name in self.nearby and board in load_roster()["numbers"]:
                try:
                    return await self.device(name, "probe", {"ring_id": ring_id})
                except ValueError:
                    raise
                except Exception:
                    pass
            return await self._read_ring(target_name, ring_id, board)

    async def _read_ring(self, target_name, ring_id, board, refresh=False):
        if board:
            dev = await self.find(target_name)
        else:
            dev = None if refresh else self.known_ring_address(target_name)
            if not dev:
                known = getattr(self, "ring_addresses", {})
                def matches(device, adv):
                    adv_name = (adv.local_name or "").strip()
                    if adv_name.startswith("RR_") and isinstance(known, dict):
                        remember_ring_address(known, device.address, adv_name)
                    packet = getattr(device.details, "adv", None)
                    if packet is not None and not packet.is_connectable:
                        return False
                    return (adv_name or known.get(device.address.upper())
                            or device.name) == target_name
                async with self.scan_lock:
                    dev = await BleakScanner.find_device_by_filter(matches, timeout=15)
                if not dev:
                    raise LookupError("未发现 " + target_name)
        options = {"address_type": "random", "use_cached_services": not refresh}
        async with self.sem:
            client = BleakClient(dev, timeout=22, winrt=options)
            try:
                await client.connect()
                if client.name != target_name:
                    raise ValueError("戒指编号不符")
                percent = await ring_percent(client)
            finally:
                if client.is_connected:
                    await client.disconnect()
            if client.is_connected:
                raise RuntimeError("戒指连接未释放")
            return {"ok": True, "name": target_name, "ringId": ring_id.strip(),
                    "percent": percent, "updatedAt": int(time.time() * 1000)}


BLE: BleManager | None = None


class Handler(BaseHTTPRequestHandler):
    def log_message(self, fmt, *args):
        print(f"[local-ble] {self.address_string()} - {fmt % args}", flush=True)

    def _send_json(self, payload: dict, status: int = 200):
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _read_json(self) -> dict:
        length = int(self.headers.get("Content-Length", "0") or "0")
        if length <= 0:
            return {}
        if length > 65536:
            raise ValueError("Request body too large")
        raw = self.rfile.read(length)
        return json.loads(raw.decode("utf-8"))

    def hosts(self):
        return {f"{host}:{self.server.server_port}" for host in ("127.0.0.1", "localhost")}

    def do_GET(self):
        if self.headers.get("Host", "") not in self.hosts():
            self.send_error(403)
            return
        path = urlparse(self.path).path
        if path == "/api/bindings":
            data = TEAM and TEAM.snapshot(history=True)
            self._send_json({"ok": True, "history": data["history"] if data else []})
            return
        if path == "/api/jobs":
            self._send_json({"ok": True, "jobs": BLE.submit(BLE.snapshot())})
            return
        if path == "/api/capabilities":
            self._send_json({
                "ok": True,
                "local_ble": True,
                "workbench": 1,
                "ring_read_window": 32,
                "ring_cleanup": 1,
                "auto_resume": True,
                "concurrency": BLE.concurrency if BLE else POOL_CONCURRENCY,
            })
            return
        if path in ("/api/roster", "/api/settings"):
            self._send_json({"ok": True, **load_settings()})
            return

        rel = "workbench.html" if path in ("", "/", "/index.html") else path.lstrip("/")
        if rel not in {"workbench.html", "workbench.js", "workbench.css", "preferences.js", "batch.js", "mobile.html",
                       "style.css", "app.js", "transport.js", "protocol.js", "icon.svg",
                       "manifest.webmanifest", "sw.js"}:
            self.send_error(HTTPStatus.NOT_FOUND)
            return
        file_path = (ROOT / rel).resolve()
        if not str(file_path).startswith(str(ROOT)) or not file_path.is_file():
            self.send_error(HTTPStatus.NOT_FOUND)
            return
        mime, _ = mimetypes.guess_type(str(file_path))
        if file_path.suffix == ".js":
            mime = "application/javascript; charset=utf-8"
        elif file_path.suffix == ".webmanifest":
            mime = "application/manifest+json; charset=utf-8"
        elif file_path.suffix in (".html", ".css", ".svg"):
            mime = f"{mime or 'text/plain'}; charset=utf-8"
        data = file_path.read_bytes()
        self.send_response(200)
        self.send_header("Content-Type", mime or "application/octet-stream")
        self.send_header("X-Frame-Options", "DENY")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_POST(self):
        path = urlparse(self.path).path
        try:
            host = self.headers.get("Host", "")
            if (host not in self.hosts()
                    or self.headers.get("Origin", f"http://{host}") != f"http://{host}"
                    or self.headers.get_content_type() != "application/json"):
                self._send_json({"ok": False, "error": "仅接受本地请求"}, 403)
                return
            body = self._read_json()
            if path == "/api/transfer-batch":
                jobs = BLE.submit(BLE.start_batch(body.get("selections"), body.get("sport"),
                                                  body.get("day"), body.get("repair")))
                self._send_json({"ok": True, "jobs": jobs})
                return
            if path == "/api/discover":
                names = BLE.submit(BLE.discover(), timeout=20)
                self._send_json({"ok": True, "names": names})
                return
            if path in ("/api/device", "/api/transfer", "/api/card"):
                board = str(body.get("board", ""))
                if not re.fullmatch("[0-9A-F]{12}", board) or board not in load_roster()["numbers"]:
                    raise ValueError("设备不在清单中")
                name = "Capsule-" + board
                action = body.get("action")
                if path == "/api/card":
                    from sd_cleanup import manage_card
                    result = BLE.submit(manage_card(BLE, name, body), timeout=3600 if action == "delete" else 600)
                elif path == "/api/transfer":
                    result = {"job": BLE.submit(BLE.start_transfer(name, action, body.get("session"),
                                                                   body.get("sport"), body.get("day"),
                                                                   body.get("listing_id"), body.get("repair"),
                                                                   body.get("job_id")))}
                elif action in ("check", "save", "identify"):
                    result = BLE.submit(BLE.device(name, action, body.get("config")), timeout=35)
                    remember(name, result["config"])
                else:
                    raise ValueError("操作无效")
                self._send_json({"ok": True, **result})
                return
            if path == "/api/scan-all":
                res = BLE.submit(
                    BLE.scan_all(
                        timeout=body.get("timeout", 5.0),
                        probe_rings=bool(body.get("probe_rings", False)),
                    ),
                    timeout=90.0,
                )
                self._send_json(res)
                return
            if path == "/api/rpc":
                # Old desktop tabs automatically poll all remembered addresses.
                # Do not let them consume every BLE slot after a server upgrade.
                ref = urlparse(self.headers.get("Referer", "")).path
                if ref in ("/", "/index.html"):
                    self._send_json({"ok": False, "error": "请刷新工作台"}, 410)
                    return
                replies = BLE.submit(
                    BLE.run_rpc_batch(str(body.get("addr") or ""), body.get("ops") or []),
                    timeout=45.0,
                )
                self._send_json({"ok": True, "replies": replies})
                return
            if path == "/api/ring-battery-direct":
                ring_id = str(body.get("ring_id") or "").strip().removeprefix("RR_")
                if not ring_id or len(ring_id.encode("utf-8")) > 32:
                    raise ValueError("请先提供戒指短编号。")
                res = BLE.submit(BLE.read_ring_battery_direct(ring_id, body.get("board")), timeout=60.0)
                self._send_json(res)
                return
            if path in ("/api/settings", "/api/roster"):
                active = BLE.submit(BLE.snapshot())
                if any(job.get("busy") and name[8:] not in body.get("roster", {}).get("numbers", {})
                       for name, job in active.items()):
                    raise ValueError("不能移除正在传输的设备")
                if TEAM:
                    if not TEAM.snapshot():
                        raise ValueError("共享配置未就绪，请检查云盘登录和资料库权限")
                    result = TEAM.sync(body)
                else:
                    result = dict(save_settings(body), pairings=pairings())
                self._send_json({"ok": True, **result})
                return
            self._send_json({"ok": False, "error": "Unknown API endpoint"}, status=404)
        except (ValueError, LookupError) as exc:
            self._send_json({"ok": False, "error": str(exc)}, status=400)
        except Exception as exc:
            self._send_json({"ok": False, "error": str(exc) or type(exc).__name__}, status=500)


def main():
    global BLE, TEAM
    parser = argparse.ArgumentParser(description="Capsule Local One-Click BLE Manager Server")
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=8766)
    parser.add_argument("--local-only", action="store_true", help="Skip team sync for isolated development")
    parser.add_argument("--concurrency", type=int, default=POOL_CONCURRENCY)
    parser.add_argument("--open", action="store_true", help="Open browser automatically")
    parser.add_argument("--update-on-start", action="store_true", help="Check Git before starting a new workbench")
    args = parser.parse_args()

    if args.host not in ("127.0.0.1", "localhost"):
        parser.error("工作台仅支持本机访问")
    # Windows SO_REUSEADDR may start a second server on the same port.
    if sys.platform == "win32":
        ThreadingHTTPServer.allow_reuse_address = False
    server = None
    bound_port = args.port
    for candidate in range(args.port, args.port + 20):
        try:
            server = ThreadingHTTPServer((args.host, candidate), Handler)
            bound_port = candidate
            break
        except OSError:
            url = f"http://{args.host}:{candidate}/"
            with suppress(OSError, ValueError):
                with urlopen(url + "api/capabilities", timeout=1) as existing:
                    if json.load(existing).get("workbench") == 1:
                        print("工作台已运行", url)
                        if args.open:
                            webbrowser.open(url)
                        return
    if server is None:
        raise RuntimeError(f"无法绑定端口 {args.port}..{args.port + 19}")
    if args.update_on_start:
        from workbench_update import update_on_start
        if update_on_start(ROOT):
            server.server_close()
            # Let the Windows launcher reload itself, dependencies and all Python modules.
            sys.exit(10)
    journal = ROOT / ("local_offline_transfers.json" if args.local_only else "local_transfers.json")
    if sys.platform == "win32":
        # A second port must not restore the same journal and append to the same .part.
        import msvcrt
        queue_lock = journal.with_suffix(".json.lock").open("a+b")
        try:
            msvcrt.locking(queue_lock.fileno(), msvcrt.LK_NBLCK, 1)
        except OSError:
            queue_lock.close()
            server.server_close()
            raise RuntimeError("本机已有工作台正在管理此传输队列") from None
    if not args.local_only:
        TEAM = Team()
        TEAM.start()
    BLE = BleManager(concurrency=args.concurrency, journal=journal)
    BLE.submit(BLE.transfers.restore())
    url = f"http://{args.host}:{bound_port}/"
    print(f"M5 工作台已启动: {url} ({BLE.concurrency} 路 BLE 并发池)", flush=True)
    if args.open:
        threading.Timer(0.6, lambda: webbrowser.open(url)).start()
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\n正在关闭服务...", flush=True)
    finally:
        server.server_close()
        if sys.platform == "win32":
            queue_lock.close()


if __name__ == "__main__":
    main()
