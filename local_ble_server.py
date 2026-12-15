"""Local PC BLE companion web server for Capsule multi-device manager.

Serves the static manager UI on http://127.0.0.1:8765 and exposes local-only
REST endpoints powered by bleak so the browser can scan and manage 13+ nearby
M5 Capsules in one click without Chrome's single-device Bluetooth picker.
"""
import argparse
import asyncio
import json
import mimetypes
import threading
import time
import webbrowser
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlparse

from bleak import BleakClient, BleakScanner

ROOT = Path(__file__).resolve().parent
ROSTER_FILE = ROOT / "local_m5_roster.json"
SVC_UUID = "e0b00001-7a7b-4e84-a71e-313e76b8c001"
CMD_UUID = "e0b00002-7a7b-4e84-a71e-313e76b8c001"
RSP_UUID = "e0b00003-7a7b-4e84-a71e-313e76b8c001"
BATT_LEVEL_UUID = "00002a19-0000-1000-8000-00805f9b34fb"

ALLOWED_OPS = {"status.get", "config.get", "config.set", "ring.battery", "identify", "sd.error"}
POOL_CONCURRENCY = 4
ROSTER_LOCK = threading.Lock()


def normalize_roster(raw: dict) -> dict:
    numbers = {}
    src_nums = raw.get("numbers") if isinstance(raw, dict) else {}
    if isinstance(src_nums, dict):
        for k, v in src_nums.items():
            key = str(k).strip().upper()
            if key.startswith("CAPSULE-"):
                key = key[8:]
            if key and isinstance(v, int) and not isinstance(v, bool) and 1 <= v <= 9999:
                numbers[key] = v
    excluded = []
    src_ex = raw.get("excluded") if isinstance(raw, dict) else []
    if isinstance(src_ex, list):
        seen = set()
        for item in src_ex:
            key = str(item).strip().upper()
            if key.startswith("CAPSULE-"):
                key = key[8:]
            if key and key not in seen:
                seen.add(key)
                excluded.append(key)
                numbers.pop(key, None)
    return {"numbers": numbers, "excluded": excluded}


def load_roster() -> dict:
    with ROSTER_LOCK:
        if not ROSTER_FILE.is_file():
            return {"numbers": {}, "excluded": []}
        try:
            return normalize_roster(json.loads(ROSTER_FILE.read_text(encoding="utf-8")))
        except Exception:
            return {"numbers": {}, "excluded": []}


def save_roster(raw: dict) -> dict:
    clean = normalize_roster(raw)
    with ROSTER_LOCK:
        ROSTER_FILE.write_text(json.dumps(clean, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    return clean


class BleManager:
    def __init__(self, concurrency: int = POOL_CONCURRENCY):
        self.concurrency = max(1, min(concurrency, 6))
        self.loop = asyncio.new_event_loop()
        self.sem: asyncio.Semaphore | None = None
        self.scan_lock: asyncio.Lock | None = None
        self.device_cache: dict[str, object] = {}  # upper(addr) -> BLEDevice
        self._ready = threading.Event()
        self.thread = threading.Thread(target=self._run_loop, daemon=True)
        self.thread.start()
        self._ready.wait(timeout=5.0)

    def _run_loop(self):
        asyncio.set_event_loop(self.loop)
        self.sem = asyncio.Semaphore(self.concurrency)
        self.scan_lock = asyncio.Lock()
        self._ready.set()
        self.loop.run_forever()

    def submit(self, coro, timeout: float = 90.0):
        future = asyncio.run_coroutine_threadsafe(coro, self.loop)
        return future.result(timeout=timeout)

    async def _rpc_one(self, client: BleakClient, req_id: int, op: str, params=None):
        msg = {"v": 1, "id": req_id, "op": op}
        if params is not None:
            msg["params"] = params
        raw_req = (json.dumps(msg, separators=(",", ":"), ensure_ascii=False) + "\n").encode("utf-8")
        if len(raw_req) > 385:
            raise ValueError("配置内容过长（超过 384 字节）。")
        for i in range(0, len(raw_req), 20):
            await client.write_gatt_char(CMD_UUID, raw_req[i:i + 20], response=True)
        await asyncio.sleep(0.04)
        deadline = time.perf_counter() + 10.0
        read_errors = 0
        while time.perf_counter() < deadline:
            try:
                data = await client.read_gatt_char(RSP_UUID)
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
            await asyncio.sleep(0.08)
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
            for attempt in range(2):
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
                    if attempt == 0:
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

    async def read_ring_battery_direct(self, ring_id: str):
        target_name = f"RR_{ring_id.strip()}"
        async with self.scan_lock:
            found = await BleakScanner.discover(timeout=5.0, return_adv=True)
        match = None
        for addr, (dev, adv) in found.items():
            name = (dev.name or adv.local_name or "").strip()
            if name.lower() == target_name.lower():
                match = (name, addr.upper(), dev)
                break
        if not match:
            raise LookupError(f"未扫描到附近戒指 {target_name}（请确认已离开充电盒）。")
        name, addr, dev = match
        async with self.sem:
            async with BleakClient(dev, timeout=9.0) as client:
                val = await client.read_gatt_char(BATT_LEVEL_UUID)
                if not val or len(val) < 1 or val[0] > 100:
                    raise ValueError("戒指返回了无效的电量数据。")
                return {
                    "ok": True,
                    "name": name,
                    "ringId": name[3:].strip() if name.startswith("RR_") else ring_id.strip(),
                    "percent": int(val[0]),
                    "updatedAt": int(time.time() * 1000),
                }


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

    def do_GET(self):
        path = urlparse(self.path).path
        if path == "/api/capabilities":
            self._send_json({
                "ok": True,
                "local_ble": True,
                "concurrency": BLE.concurrency if BLE else POOL_CONCURRENCY,
            })
            return
        if path == "/api/roster":
            self._send_json({"ok": True, "roster": load_roster()})
            return

        rel = "index.html" if path in ("", "/") else path.lstrip("/")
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
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_POST(self):
        path = urlparse(self.path).path
        try:
            body = self._read_json()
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
                replies = BLE.submit(
                    BLE.run_rpc_batch(str(body.get("addr") or ""), body.get("ops") or []),
                    timeout=45.0,
                )
                self._send_json({"ok": True, "replies": replies})
                return
            if path == "/api/ring-battery-direct":
                ring_id = str(body.get("ring_id") or "").strip()
                if not ring_id:
                    raise ValueError("请先提供戒指短编号。")
                res = BLE.submit(BLE.read_ring_battery_direct(ring_id), timeout=30.0)
                self._send_json(res)
                return
            if path == "/api/roster":
                saved = save_roster(body.get("roster") if isinstance(body.get("roster"), dict) else body)
                self._send_json({"ok": True, "roster": saved})
                return
            self._send_json({"ok": False, "error": "Unknown API endpoint"}, status=404)
        except Exception as exc:
            self._send_json({"ok": False, "error": str(exc) or type(exc).__name__}, status=500)


def main():
    global BLE
    parser = argparse.ArgumentParser(description="Capsule Local One-Click BLE Manager Server")
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=8765)
    parser.add_argument("--concurrency", type=int, default=POOL_CONCURRENCY)
    parser.add_argument("--open", action="store_true", help="Open browser automatically")
    args = parser.parse_args()

    BLE = BleManager(concurrency=args.concurrency)
    server = None
    bound_port = args.port
    for candidate in range(args.port, args.port + 20):
        try:
            server = ThreadingHTTPServer((args.host, candidate), Handler)
            bound_port = candidate
            break
        except OSError:
            continue
    if server is None:
        raise RuntimeError(f"无法绑定端口 {args.port}..{args.port + 19}")
    url = f"http://{args.host}:{bound_port}/"
    print(f"Capsule 本地一键全扫管理台已启动: {url} ({BLE.concurrency} 路 BLE 并发池)", flush=True)
    if args.open:
        threading.Timer(0.6, lambda: webbrowser.open(url)).start()
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\n正在关闭服务...", flush=True)
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
