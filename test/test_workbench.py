"""Synthetic round trip using a simulated Bluetooth peripheral."""
import asyncio
import json
from pathlib import Path
import struct
import sys
import tempfile
import unittest
from unittest.mock import patch, AsyncMock, MagicMock
from zipfile import ZipFile

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import local_ble_server as server
import motion_cloud
import motion_transfer as motion
import ring_cleanup
import sd_cleanup as card
import workbench_settings as settings
sys.path.insert(0, str(Path(__file__).resolve().parent))
import fixtures as ble


class Peripheral(ble.Peer):
    is_connected = True
    mtu_size = 247
    services = MagicMock()

    async def __aenter__(self):
        return self

    async def __aexit__(self, *args):
        pass

    async def call(self, op, params=None):
        if op == "files.open":
            self.opens.append((params["session"],params["file"]))
            self.file_session = params["session"]
        if op == "files.read":
            # The companion single-session fixture uses a fixed path for the authenticated data.
            with patch.object(ble, "SESSION", self.file_session):
                return await super().call(op, params)
        if op == "files.hello":
            return dict(await super().call(op, params), delete_v1=getattr(self,"supports_delete",True),
                        single_delete_v1=getattr(self,"single_delete",True),
                        manual_delete_v1=getattr(self,"manual",True))
        if op in ("files.delete", "files.delete_manual"):
            from cryptography.hazmat.primitives import hashes
            from cryptography.hazmat.primitives.asymmetric import ec
            import hashlib
            sid = params["session"]
            message = (b"M5D1" + bytes.fromhex(ble.NAME[8:]) + self.nonce + sid.encode()
                       + hashlib.sha256(self.data["session.txt"]).digest()
                       + hashlib.sha256(self.data["frames.bin"]).digest())
            if op == "files.delete_manual":
                message = b"M5M1" + bytes.fromhex(ble.NAME[8:]) + self.nonce + sid.encode()
            ble.KEY.public_key().verify(bytes.fromhex(params["sig"]),message,ec.ECDSA(hashes.SHA256()))
            self.deleted.append(sid)
            return {"deleted":sid}
        if op == "files.list" and hasattr(self, "listing"):
            i=params["index"]
            name = self.listing[i] if i < len(self.listing) else None
            summary = getattr(self, "summaries", {}).get(name, {}) if params.get("summary") else {}
            return {"name":name, **summary}
        if op == "files.close":
            return {}
        return await super().call(op, params)

    async def write_gatt_char(self, uuid, packet, response):
        assert uuid == motion.RX and not response
        if packet == b"\x2a\x01":
            version = getattr(self, "version", b"RG101_1.00.033-20261218-100101.zip")
            self.cb(None, b"\x2a\x02\x01\x02" + bytes(5) + bytes([len(version)]) + version)
            self.checking = True
            return
        op = packet[1]
        header = bytes((58, op | 128)) + packet[2:8] + bytes(2)
        if op == 12:
            payload = bytes([int(self.checking and self.fault == "active")]) + bytes(28)
        elif op == 4:
            entries = [(8, 2, 7, 100, 0, 500)]
            if not self.removed:
                entries.append((19, 1, 8, len(self.ring), 0, 900))
            if self.checking and self.fault == "duplicate":
                entries.append(entries[-1])
            if self.removed and self.fault == "changed_directory":
                entries.clear()
            if packet[8] >= len(entries):
                self.cb(None, header[:8] + struct.pack("<h", -2))
                return
            payload = struct.pack("<IBBIqI", *entries[packet[8]])
        elif op == 21:
            from cryptography.hazmat.primitives import hashes
            from cryptography.hazmat.primitives.asymmetric import ec, utils
            fields = packet[8:24]
            self.flash_commands.append(fields)
            assert len(packet) == 88 and not self.removed
            assert struct.unpack("<IIQ", fields) == (19, len(self.ring), struct.unpack_from("<Q", self.ring, 28)[0])
            signature = utils.encode_dss_signature(int.from_bytes(packet[24:56],"big"), int.from_bytes(packet[56:],"big"))
            ble.KEY.public_key().verify(signature, b"RFC4DEL1" + fields, ec.ECDSA(hashes.SHA256()))
            self.removed = True
            if self.fault == "lost_ack":
                raise ConnectionError("disconnect")
            payload = fields
        elif op == 20:
            if not getattr(self, "burst", False):
                self.cb(None, header[:8] + struct.pack("<h", -134))
                return
            sid, offset, size, width, window = struct.unpack_from("<IIIBB", packet, 8)
            assert sid == 19 and size == len(self.ring)
            assert 0 < width <= min(221, self.mtu_size - 26) and 0 < window <= 32
            self.offsets.append(offset)
            for i in range(window):
                if offset >= size:
                    break
                block = self.ring[offset:offset+width]
                reply = header + struct.pack("<IIIB", sid, offset, size, 1) + block
                if self.fault == "wrong_session":
                    reply = reply[:10] + bytes(4) + reply[14:]
                if self.fault != "gap" or i != 2 or len(self.offsets) != 1:
                    self.cb(None, reply)
                offset += len(block)
            return
        else:
            assert op == 5
            sid, offset, size, count = struct.unpack_from("<IIIH", packet, 8)
            assert sid == 19 and size == len(self.ring)
            if not self.checking:
                self.offsets.append(offset)
            if offset and self.interrupt:
                self.interrupt = False
                raise ConnectionError("disconnect")
            payload = struct.pack("<IIIB", sid, offset, size, 1) + self.ring[offset:offset+count]
            if self.checking and self.fault == "wrong_key":
                payload = payload[:41] + bytes(8) + payload[49:]
        self.cb(None, header + payload)


class Workbench(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        fixture = ble.Offline()
        fixture.setUp()
        self.addCleanup(fixture.doCleanups)
        self.peer = Peripheral()
        self.peer.name = "RR_0417"
        self.peer.address = "AA:BB:CC:DD:EE:FF"
        self.peer.deleted = []
        self.peer.flash_commands = []
        self.peer.removed = self.peer.checking = False
        self.peer.opens = []
        self.peer.data = {"session.txt": (fixture.meta + "ring_id=0417\nring_flash_id=19\n").encode(),
                          "frames.bin": (fixture.d / "frames.bin").read_bytes()}
        self.peer.ring = fixture.file.read_bytes()
        self.peer.offsets = []
        self.peer.interrupt = False
        self.manager = server.BleManager.__new__(server.BleManager)
        self.manager.device_cache = {}
        self.manager.sem = asyncio.Semaphore(2)
        self.manager.batch_slots = asyncio.Semaphore(2)
        self.manager.ring_slot = asyncio.Semaphore(1)
        # Exercise individual attempts here. Durable retry tests use a temporary journal.
        self.manager.transfers = server.TransferQueue(self.manager, None)
        self.manager.locks = {}
        self.manager.find = AsyncMock(return_value=self.peer)
        self.manager.seq = 300
        self.manager.jobs = {}
        self.manager.card_views = {}
        self.manager.card_progress = {}
        self.manager.tasks = set()
        self.cloud = MagicMock()
        self.cloud.library = motion.pinned_id() or "test"
        self.cloud.upload.side_effect = self.cloud_path
        for ctx in (patch.object(motion, "CACHE", self.root),
                    patch.object(motion, "BleakClient", return_value=self.peer),
                    patch.object(motion, "Board", side_effect=lambda x: x),
                    patch.object(motion.ota_sign, "load", return_value=ble.KEY),
                    patch.object(motion, "Cloud", return_value=self.cloud)):
            ctx.start()
            self.addCleanup(ctx.stop)

    @staticmethod
    def cloud_path(path, sport, day, *_):
        return f"motion_collection/{sport}/{day}/{path.name}"

    async def job(self, action):
        await self.manager.start_transfer(ble.NAME, action, ble.SESSION, "射箭" if action == "send" else None,
                                          "2026-12-16" if action == "send" else None)
        await asyncio.gather(*self.manager.tasks)
        return self.manager.jobs[ble.NAME]

    def enable_queue(self):
        self.journal = self.root / "pending.json"
        self.manager.transfers = server.TransferQueue(self.manager, self.journal)

    async def wait_retry(self):
        async with asyncio.timeout(4):
            while not self.manager.jobs[ble.NAME].get("retry_at"):
                await asyncio.sleep(.01)

    async def restart(self):
        for task in list(self.manager.tasks):
            task.cancel()
        await asyncio.gather(*self.manager.tasks, return_exceptions=True)
        self.assertIn(ble.NAME, json.loads(self.journal.read_text(encoding="utf8")))
        self.manager.jobs = {}
        self.enable_queue()
        await self.manager.transfers.restore()

    async def test_m5_disconnect_restarts_at_authenticated_block(self):
        self.enable_queue()
        self.peer.data["frames.bin"] *= 3000
        await self.job("list")
        self.peer.fault = "disconnect"
        await self.manager.start_transfer(ble.NAME, "send", ble.SESSION, "射箭", "2026-12-16")
        await self.wait_retry()
        self.cloud.upload.assert_not_called()
        self.assertEqual(self.peer.calls[-1][0], 262144)
        self.peer.fault = ""
        await self.restart()
        await asyncio.wait_for(asyncio.gather(*self.manager.tasks), 5)
        self.assertEqual(self.peer.calls[2][0], 262144)
        self.assertEqual((self.root/ble.NAME/ble.SESSION/"frames.bin").read_bytes(), self.peer.data["frames.bin"])
        self.cloud.upload.assert_called_once()

    async def test_restart_after_ring_disconnect_uses_verified_m5_and_exact_offset(self):
        self.enable_queue()
        await self.job("list")
        self.peer.interrupt = True
        await self.manager.start_transfer(ble.NAME, "send", ble.SESSION, "射箭", "2026-12-16")
        await self.wait_retry()
        self.assertTrue(self.manager.jobs[ble.NAME]["busy"])
        self.assertEqual(self.peer.offsets, [0, 180])
        self.manager.find.reset_mock()
        await self.restart()
        await asyncio.wait_for(asyncio.gather(*self.manager.tasks), 4)
        self.assertEqual(self.peer.offsets[2], 180)
        self.assertEqual(self.manager.find.await_args_list[0].args, ("RR_0417",))
        self.cloud.upload.assert_called_once()
        self.assertEqual(self.peer.deleted, [ble.SESSION])
        self.assertEqual(json.loads(self.journal.read_text()), {})

    async def test_cloud_outage_restores_only_zip_and_never_reuploads_receipt(self):
        self.enable_queue()
        await self.job("list")
        self.cloud.upload.side_effect = motion_cloud.CloudUnavailable("断网")
        await self.manager.start_transfer(ble.NAME, "send", ble.SESSION, "射箭", "2026-12-16")
        await self.wait_retry()
        self.assertFalse(self.peer.deleted)
        snapshot = self.journal.read_bytes()
        self.cloud.upload.side_effect = self.cloud_path
        self.manager.find.reset_mock()
        with patch.object(motion, "archive", side_effect=AssertionError("repack")):
            await self.restart()
            await asyncio.wait_for(asyncio.gather(*self.manager.tasks), 4)
        self.assertEqual([c.args[0] for c in self.manager.find.await_args_list], [ble.NAME, self.peer.name])
        self.assertEqual(self.peer.deleted, [ble.SESSION])
        self.journal.write_bytes(snapshot)
        await self.restart()
        await asyncio.gather(*self.manager.tasks)
        self.assertEqual(self.cloud.upload.call_count, 2)
        self.assertEqual(self.peer.deleted, [ble.SESSION])
        self.assertTrue(self.manager.jobs[ble.NAME]["receipt"])

    async def test_modified_archive_blocks_auto_retry(self):
        self.enable_queue()
        await self.job("list")
        self.cloud.upload.side_effect = motion_cloud.CloudUnavailable("断网")
        await self.manager.start_transfer(ble.NAME, "send", ble.SESSION, "射箭", "2026-12-16")
        await self.wait_retry()
        with ZipFile(self.cloud.upload.call_args.args[0], "a") as z:
            z.writestr("extra", "modified")
        await self.restart()
        await asyncio.gather(*self.manager.tasks)
        self.assertIn("校验不符", self.manager.jobs[ble.NAME]["error"])
        self.cloud.upload.assert_called_once()
        self.assertFalse(self.peer.deleted)

    async def test_transient_failures_requeue_without_occupying_slots_or_losing_sessions(self):
        self.enable_queue()
        ids = ["S00000001", "S00000002", "S00000003"]
        self.manager.jobs[ble.NAME] = dict(id="preview", action="list", sessions=ids,
            details={s:dict(sha="a"*64, ring="0417") for s in ids})
        calls = []
        async def fake(manager, name, sid, progress, label):
            calls.append(sid)
            if len(calls)==1:
                raise TimeoutError()
            if len(calls)==3:
                raise LookupError("未发现 RR_0417")
            return {"receipt": label}
        with patch.object(motion, "transfer", side_effect=fake):
            await self.manager.start_transfer(ble.NAME,"batch",ids[:2],"射箭","2026-12-16","preview")
            await self.wait_retry()
            self.assertEqual(calls,ids[:2])
            self.assertFalse(self.manager.batch_slots.locked())
            self.manager.transfers.wake[ble.NAME].set()
            await asyncio.wait_for(asyncio.gather(*self.manager.tasks), 2)
        self.assertEqual(calls, [ids[0],ids[1],ids[0],ids[0]])
        self.assertEqual(self.manager.jobs[ble.NAME]["failures"], {})
        self.assertNotIn("error", self.manager.jobs[ble.NAME])

    async def test_atomic_selection_and_stop_are_durable(self):
        self.enable_queue()
        names = [ble.NAME, "Capsule-AABBCCDDEEFF"]
        rows = []
        for name in names:
            self.manager.jobs[name] = dict(id=name, action="list", sessions=[ble.SESSION],
                                           details={ble.SESSION:dict(sha="b"*64)})
            rows.append(dict(board=name[8:],session=[ble.SESSION],listing_id=name))
        with patch.object(server, "load_roster",return_value={"numbers":{n[8:]:i for i,n in enumerate(names)}}):
            with self.assertRaises(ValueError):
                await self.manager.start_batch([rows[0],dict(rows[1],listing_id="stale")],"射箭","2026-12-16")
            self.assertFalse(self.manager.tasks)
            with patch.object(motion, "transfer", side_effect=TimeoutError()):
                jobs=await self.manager.start_batch(rows,"射箭","2026-12-16",True)
                self.assertEqual(set(json.loads(self.journal.read_bytes())),set(names))
                self.assertEqual(len({job["group"] for job in jobs.values()}),1)
                await self.wait_retry()
                with self.assertRaises(ValueError):
                    await self.manager.start_transfer(ble.NAME,"stop",None,job_id="stale")
                for name in names:
                    await self.manager.start_transfer(name,"stop",None,job_id=jobs[name]["id"])
                await asyncio.wait_for(asyncio.gather(*self.manager.tasks), 2)
        self.assertEqual(json.loads(self.journal.read_bytes()),{})
        self.assertIn("停止",self.manager.jobs[ble.NAME]["error"])

    async def test_invalid_session_never_loops_or_deletes(self):
        self.enable_queue()
        self.peer.burst=True
        self.peer.fault="wrong_session"
        await self.job("list")
        result=await asyncio.wait_for(self.job("send"), 3)
        self.assertIn("记录已变化",result["error"])
        self.assertFalse(self.peer.deleted)
        self.cloud.upload.assert_not_called()

    async def test_windows_repair_requires_exact_peer_conflict_and_permission_once(self):
        from ring_recovery import recover_pairing
        ring, addr = self.peer.name, self.peer.address
        self.manager.nearby = {ring:self.peer}
        self.manager.ring_addresses = {addr:ring}
        self.manager.device_cache[addr] = self.peer
        job = dict(repair=False, unpaired=[])
        device = MagicMock()
        device.bluetooth_address = int(addr.replace(":", ""),16)
        device.name = "RR_0000"
        service = MagicMock()
        service.uuid = motion.ring_recovery.NUS
        service.open_async = AsyncMock()
        service.open_async.return_value.name = "SHARING_VIOLATION"
        device.get_gatt_services_async = AsyncMock()
        device.get_gatt_services_async.return_value.services = [service]
        pairing = device.device_information.pairing
        pairing.is_paired = True
        pairing.unpair_async = AsyncMock()
        pairing.unpair_async.return_value.status.name = "UNPAIRED"
        async def recover():
            return await recover_pairing(self.manager,job,ring,addr,device,MagicMock(),1,3)
        self.assertIsNone(await recover())
        device.name = ring
        with self.assertRaisesRegex(ConnectionError,"共享冲突"):
            await recover()
        job["repair"] = True
        service.open_async.return_value.name = "ACCESS_DENIED"
        await recover()
        service.open_async.return_value.name = "SHARING_VIOLATION"
        self.manager.ring_addresses["11:22:33:44:55:66"] = ring
        self.assertIsNone(await recover())
        del self.manager.ring_addresses["11:22:33:44:55:66"]
        job["stopping"] = True
        self.assertIsNone(await recover())
        job["stopping"] = False
        pairing.unpair_async.assert_not_awaited()
        with patch("asyncio.sleep", new=AsyncMock()):
            await recover()
            await recover()
        self.assertEqual(job["unpaired"], [ring])
        pairing.unpair_async.assert_awaited_once()
        self.assertFalse(self.manager.device_cache)
        self.assertFalse(self.manager.nearby)
        self.assertEqual(service.close.call_count,5)

    async def test_ring_burst_gap_stale_packets_resume_and_small_mtu(self):
        self.peer.ring = bytes(range(256)) * 133
        self.peer.burst = True
        self.peer.fault = "gap"
        self.peer.mtu_size = 185
        r = motion.Ring(self.peer)
        await self.peer.start_notify(motion.TX, lambda _, data: r.queue.put_nowait(data))
        data = b"".join([b async for b in r.blocks(19, 71, len(self.peer.ring))])
        self.assertEqual(data, self.peer.ring[71:])
        self.assertEqual(self.peer.offsets[:3], [71, 71+32*159, 71+2*159])
        self.assertLess(r.sequence, 12)

    async def test_ring_download_reuses_discovery_and_rejects_wrong_peer(self):
        self.manager.nearby = {}
        self.manager.ring_addresses = {"AA:BB:CC:DD:EE:FF": "RR_0417"}
        self.manager.find.return_value = "AA:BB:CC:DD:EE:FF"
        with patch.object(server.BleakScanner, "find_device_by_address", new=AsyncMock(return_value=self.peer)) as scan:
            for _ in range(2):
                self.assertIs(await self.manager.ring_download_device("RR_0417"), self.peer)
            scan.assert_awaited_once()
            self.peer.name = "RR_0422"
            await self.job("list")
            self.assertIn("编号不符", (await self.job("send"))["error"])
            self.assertFalse(self.manager.device_cache)
            self.cloud.upload.assert_not_called()

    async def test_ring_burst_rejects_wrong_session(self):
        self.peer.burst = True
        self.peer.fault = "wrong_session"
        await self.job("list")
        self.assertIn("记录已变化", (await self.job("send"))["error"])
        self.cloud.upload.assert_not_called()
        self.assertFalse(self.peer.deleted)

    async def test_ring_burst_rfc4_end_to_end(self):
        self.peer.burst = True
        await self.job("list")
        self.assertIn("remote", await self.job("send"))
        self.assertEqual(self.peer.offsets, list(range(0, len(self.peer.ring), 221*32)))
        self.assertEqual((self.root / ble.NAME / ble.SESSION / "ring.rfc4").read_bytes(), self.peer.ring)

    async def test_encrypted_m5_and_interrupted_ring_then_cloud_retry(self):
        self.assertEqual((await self.job("list"))["sessions"], [ble.SESSION])
        self.peer.interrupt = True
        self.assertEqual((await self.job("send"))["error"], "disconnect")
        self.cloud.upload.assert_not_called()
        self.cloud.upload.side_effect = RuntimeError("cloud")
        self.assertEqual((await self.job("send"))["retry"], ble.SESSION)
        self.assertEqual(self.peer.deleted, [])
        self.assertEqual(self.peer.offsets[:3], [0, 180, 180])
        self.manager.find.assert_awaited_with("RR_0417")
        self.manager.find.reset_mock()
        self.cloud.upload.side_effect = self.cloud_path
        self.assertIn("remote", await self.job("retry"))
        self.assertEqual([c.args[0] for c in self.manager.find.await_args_list], [ble.NAME, self.peer.name])
        self.assertTrue(self.peer.removed)
        self.assertEqual(self.peer.deleted, [ble.SESSION])
        with ZipFile(self.cloud.upload.call_args.args[0]) as z:
            label = json.loads(z.read(ble.SESSION + "/activity.json"))
            self.assertEqual(label["sport"], "射箭")
            self.assertEqual(label["day"], "2026-12-16")
            self.assertNotIn("started", label)
            self.assertNotIn("ended", label)
            for name, content in {**self.peer.data, "ring.rfc4": self.peer.ring}.items():
                self.assertEqual(z.read(ble.SESSION + "/" + name), content)
        self.assertEqual(self.cloud.upload.call_args.args[1:3], ("射箭", "2026-12-16"))
        listed = await self.job("list")
        self.assertEqual(listed["details"][ble.SESSION]["receipt"]["sport"], "射箭")
        with self.assertRaisesRegex(ValueError, "已上传"):
            await self.job("send")
        self.manager.find.side_effect = LookupError("未发现 M5")
        cached = await self.job("list")
        self.assertTrue(cached["offline"])
        self.assertEqual(cached["details"], listed["details"])
        with self.assertRaisesRegex(ValueError, "已上传"):
            await self.job("send")

    async def test_automatic_cleanup_only_matching_files(self):
        await self.job("list")
        def change_card(*args):
            self.peer.data["frames.bin"] += b"changed"
            return self.cloud_path(*args)
        self.cloud.upload.side_effect = change_card
        job = await self.job("send")
        self.assertIn("cleanup_error",job["receipt"])
        self.assertNotIn("retry",job)
        self.assertFalse(self.peer.deleted)

    async def test_batch_cleanup_requires_remote_confirmation_and_durable_receipt(self):
        listing = await self.job("list")
        async def submit():
            await self.manager.start_transfer(ble.NAME, "batch", [ble.SESSION], "射箭", "2026-12-16", listing["id"])
            await asyncio.gather(*self.manager.tasks)
            return self.manager.jobs[ble.NAME]
        with patch.object(motion,"save_receipt",side_effect=OSError("no space")):
            self.assertIn("no space", (await submit())["error"])
        self.assertFalse(self.peer.deleted)
        self.assertFalse(self.peer.flash_commands)
        listing = await self.job("list")
        result = await submit()
        self.assertEqual(self.peer.deleted,[ble.SESSION])
        self.assertTrue(result["details"][ble.SESSION]["receipt"]["cleared"])
        self.assertTrue(result["details"][ble.SESSION]["receipt"]["ring_cleared"])
        self.assertTrue((self.root / ble.NAME / ble.SESSION / "frames.bin").is_file())
        self.assertTrue((self.root / ble.NAME / ble.SESSION / "ring.rfc4").is_file())

    async def test_cloud_mismatch_preserves_all_files(self):
        await self.job("list")
        self.cloud.upload.side_effect = RuntimeError("云盘同名文件校验不符")
        result = await self.job("send")
        self.assertIn("校验不符", result["error"])
        self.assertFalse(self.peer.deleted or self.peer.flash_commands)
        self.assertFalse((self.root / ble.NAME / ble.SESSION / "uploaded.json").exists())

    async def test_wrong_remote_path_never_deletes(self):
        await self.job("list")
        self.cloud.upload.side_effect = lambda *_: "motion_collection/wrong.zip"
        self.assertIn("回执路径", (await self.job("send"))["error"])
        self.assertFalse(self.peer.deleted or self.peer.flash_commands)

    async def test_legacy_ring_never_uses_unsigned_delete(self):
        await self.job("list")
        self.peer.version = b"RG101_1.00.032-20261217-100101.zip"
        result = await self.job("send")
        self.assertTrue(result["receipt"]["cleared"])
        self.assertIn("1.00.033", result["receipt"]["ring_cleanup_error"])
        self.assertFalse(self.peer.flash_commands)

    async def test_changed_or_busy_flash_never_deleted(self):
        for fault in ("wrong_key", "active", "duplicate"):
            with self.subTest(fault=fault):
                self.peer.fault = fault
                self.peer.checking = False
                await self.job("list")
                result = await self.job("send")
                self.assertIn("ring_cleanup_error", result["receipt"])
                self.assertNotIn("ring_cleared", result["receipt"])
                self.assertFalse(self.peer.flash_commands)
                (self.root / ble.NAME / ble.SESSION / "uploaded.json").unlink()

    async def test_lost_ack_rechecks_directory_without_resending(self):
        await self.job("list")
        self.peer.fault = "lost_ack"
        result = await self.job("send")
        self.assertTrue(result["receipt"]["ring_cleared"])
        self.assertEqual(len(self.peer.flash_commands), 1)
        self.cloud.upload.assert_called_once()

    async def test_directory_change_is_not_reported_as_success(self):
        await self.job("list")
        self.peer.fault = "changed_directory"
        receipt = (await self.job("send"))["receipt"]
        self.assertIn("回读目录不符", receipt["ring_cleanup_error"])
        self.assertNotIn("ring_cleared", receipt)
        self.assertEqual(len(self.peer.flash_commands), 1)

    async def test_interrupted_cleanup_revalidates_cloud_before_delete(self):
        self.enable_queue()
        await self.job("list")
        entered = asyncio.Event()
        async def paused(*args):
            entered.set()
            await asyncio.Event().wait()
        with patch.object(ring_cleanup, "finish", paused):
            await self.manager.start_transfer(ble.NAME,"send",ble.SESSION,"射箭","2026-12-16")
            await asyncio.wait_for(entered.wait(), 4)
        self.assertFalse(self.peer.flash_commands)
        self.cloud.verify.side_effect = RuntimeError("云盘文件校验不符")
        await self.restart()
        await asyncio.gather(*self.manager.tasks)
        result = self.manager.jobs[ble.NAME]
        self.assertIn("校验不符", result["receipt"]["ring_cleanup_error"])
        self.cloud.verify.assert_called_once()
        self.cloud.upload.assert_called_once()
        self.assertFalse(self.peer.flash_commands)
        self.assertEqual(self.peer.deleted, [ble.SESSION])

    async def test_restart_after_delete_rechecks_only(self):
        self.enable_queue()
        await self.job("list")
        entered = asyncio.Event()
        original = ring_cleanup.catalog
        async def paused(peer):
            if self.peer.removed:
                entered.set()
                await asyncio.Event().wait()
            return await original(peer)
        with patch.object(ring_cleanup, "catalog", paused):
            await self.manager.start_transfer(ble.NAME,"send",ble.SESSION,"射箭","2026-12-16")
            await asyncio.wait_for(entered.wait(), 4)
        await self.restart()
        await asyncio.gather(*self.manager.tasks)
        self.assertTrue(self.manager.jobs[ble.NAME]["receipt"]["ring_cleared"])
        self.cloud.verify.assert_called_once()
        self.cloud.upload.assert_called_once()
        self.assertEqual(len(self.peer.flash_commands), 1)

    async def test_flash_retry_rechecks_cloud_without_uploading_or_repeating_sd(self):
        self.enable_queue()
        await self.job("list")
        with patch.object(ring_cleanup, "finish", side_effect=TimeoutError()):
            await self.manager.start_transfer(ble.NAME,"send",ble.SESSION,"射箭","2026-12-16")
            await self.wait_retry()
            self.assertFalse(self.peer.flash_commands)
            self.assertIn("已上传", self.manager.jobs[ble.NAME]["text"])
        self.manager.transfers.wake[ble.NAME].set()
        await asyncio.wait_for(asyncio.gather(*self.manager.tasks), 4)
        self.cloud.upload.assert_called_once()
        self.cloud.verify.assert_called_once()
        self.assertEqual(self.peer.deleted, [ble.SESSION])
        self.assertEqual(len(self.peer.flash_commands), 1)
        self.assertTrue(self.manager.jobs[ble.NAME]["receipt"]["ring_cleared"])

    async def test_address_swap_after_upload_blocks_delete(self):
        await self.job("list")
        def switched(*args):
            self.peer.address = "AA:BB:CC:DD:EE:00"
            return self.cloud_path(*args)
        self.cloud.upload.side_effect = switched
        job = await self.job("send")
        self.assertIn("不符",job["receipt"]["ring_cleanup_error"])
        self.assertFalse(self.peer.flash_commands)

    async def test_stop_before_signing_never_deletes_flash(self):
        await self.job("list")
        original = ring_cleanup.catalog
        async def stopped(peer):
            result = await original(peer)
            self.manager.jobs[ble.NAME]["stopping"] = True
            return result
        with patch.object(ring_cleanup, "catalog", stopped):
            result = await self.job("send")
        self.assertFalse(self.peer.flash_commands)
        self.assertIn("ring_cleanup_error",result["receipt"])

    async def test_expired_preview_and_automatic_partial_rejection(self):
        view = await card.manage_card(self.manager,ble.NAME,{"action":"preview"})
        token, _, files = self.manager.card_views[ble.NAME]
        self.manager.card_views[ble.NAME] = (token, -1000, files)
        with self.assertRaisesRegex(ValueError,"重新读取"):
            await card.manage_card(self.manager,ble.NAME,dict(action="delete",token=view["token"],
                                                             sessions=[ble.SESSION],confirm=True))
        with self.assertRaisesRegex(ValueError,"未完成"):
            await card.clear_verified(self.manager,ble.NAME,ble.SESSION+".partial",())
        self.assertEqual(self.peer.deleted,[])

    async def test_old_board_preserves_files(self):
        self.peer.supports_delete = False
        await self.job("list")
        result = await self.job("send")
        self.assertIn("0.4.4",result["receipt"]["cleanup_error"])
        self.assertFalse(self.peer.deleted)

    async def test_single_anchor_offline_upload_retry_receipt_and_verified_cleanup(self):
        sid = ble.SESSION + ".partial"
        self.peer.listing = [sid, "S00000001.partial", "S00000002.partial"]
        self.peer.summaries = {sid:dict(calibrations=1), "S00000001.partial":dict(calibrations=0)}
        self.peer.data["session.txt"] = b"".join(line for line in self.peer.data["session.txt"].splitlines(True)
                                                   if not line.startswith(b"closing_"))
        listed = await self.job("list")
        self.assertEqual(listed["sessions"], [sid])
        self.assertEqual(listed["details"][sid]["calibrations"], 1)
        with self.assertRaisesRegex(ValueError, "选择"):
            await self.manager.start_transfer(ble.NAME, "send", "S00000001.partial","射箭","2026-12-16")
        self.cloud.upload.side_effect = RuntimeError("cloud")
        await self.manager.start_transfer(ble.NAME,"send",sid,"射箭","2026-12-16")
        await asyncio.gather(*self.manager.tasks)
        self.assertEqual(self.manager.jobs[ble.NAME]["retry"], sid)
        self.assertFalse(self.peer.deleted)
        self.peer.opens.clear()
        self.cloud.upload.side_effect = self.cloud_path
        await self.manager.start_transfer(ble.NAME,"retry",sid)
        await asyncio.gather(*self.manager.tasks)
        with ZipFile(self.cloud.upload.call_args.args[0]) as z:
            label = json.loads(z.read(sid+"/activity.json"))
            self.assertEqual(label["alignment"], "offset_only")
            self.assertFalse(label["drift_corrected"])
            self.assertEqual(z.read(sid+"/ring.rfc4"), self.peer.ring)
        self.assertEqual(self.peer.opens,[(sid,"session.txt"),(sid,"frames.bin")])
        self.assertEqual(self.peer.deleted,[sid])
        self.assertTrue(self.manager.jobs[ble.NAME]["receipt"]["cleared"])
        self.assertIn(sid, motion.previous_uploads(ble.NAME))
        await self.job("list")
        view = await card.manage_card(self.manager,ble.NAME,dict(action="preview"))
        self.assertTrue(view["items"][0]["uploaded"])
        with self.assertRaisesRegex(ValueError, "已上传"):
            await self.manager.start_transfer(ble.NAME,"send",sid,"射箭","2026-12-16")

    async def test_legacy_single_anchor_batch_and_incomplete_pair(self):
        sid = ble.SESSION + ".partial"
        self.peer.listing = [sid]
        self.peer.manual = False
        self.peer.single_delete = False
        self.peer.data["session.txt"] = b"format=1\nopening_ring_m5_anchor_ns=1,2\nopening_rtt_us=1,2,3\n"
        self.assertEqual((await self.job("list"))["sessions"],[])
        self.peer.data["session.txt"] = (b"format=1\nopening_anchor_ns=123,456,0.9,0.3\n"
                                         b"ecg_hz=130\nsamples_ecg_acc_imu_ppg=9052,14328,13900,1725\n")
        listed = await self.job("list")
        self.assertTrue(listed["details"][sid]["duration_estimated"])
        await self.manager.start_transfer(ble.NAME,"batch",[sid],"射箭","2026-12-16",listed["id"])
        await asyncio.gather(*self.manager.tasks)
        self.assertEqual(self.manager.jobs[ble.NAME]["receipt"]["calibrations"],1)
        self.assertIn("0.4.6",self.manager.jobs[ble.NAME]["receipt"]["cleanup_error"])
        self.assertFalse(self.peer.deleted)

    async def test_card_preview_reuses_recent_list_without_ble(self):
        self.peer.listing = [ble.SESSION,"S76543210.partial"]
        self.peer.summaries = {"S76543210.partial":dict(calibrations=1, duration_ms=348246)}
        listed = await self.job("list")
        self.manager.find.reset_mock()
        self.peer.opens.clear()
        view = await card.manage_card(self.manager,ble.NAME,{"action":"preview","listing_id":listed["id"]})
        self.manager.find.assert_not_awaited()
        self.assertEqual([item["id"] for item in view["items"]],self.peer.listing)
        self.assertEqual(view["items"][1]["calibrations"],1)
        self.assertEqual(view["items"][1]["duration_ms"],348246)
        self.assertEqual(self.peer.opens,[])

    async def test_partial_classification_never_guesses_from_missing_or_bad_notes(self):
        self.peer.listing = [f"S{i:08}.partial" for i in range(6)]
        self.peer.summaries = {sid:dict(calibrations=n) for sid,n in
                               zip(self.peer.listing,[0,1,2,False,3])}
        view = await card.manage_card(self.manager,ble.NAME,{"action":"preview"})
        self.assertEqual([i["calibrations"] for i in view["items"]], [0,1,2,None,None,None])
        self.assertEqual(self.peer.opens,[])

    async def test_estimate_is_display_only_and_cannot_override_device(self):
        a,b="S76543210.partial","S12345678.partial"
        self.peer.listing = [a,b]
        self.peer.summaries = {b:dict(duration_ms=1111, calibrations=0)}
        folder = self.root / ble.NAME
        folder.mkdir()
        (folder/"duration_estimates.json").write_text(json.dumps(
            {a:dict(duration_ms=228000), b:dict(duration_ms=6666)}))
        view = await card.manage_card(self.manager,ble.NAME,dict(action="preview"))
        self.assertEqual([(i["duration_ms"], i["duration_estimated"], i["calibrations"]) for i in view["items"]],
                         [(228000,True,None),(1111,False,0)])
        self.assertEqual(self.peer.opens,[])

    async def test_card_delete_scoped_confirmed_once_no_reads(self):
        partial = "S76543210.partial"
        self.peer.listing = [ble.SESSION,partial]
        async def preview():
            return await card.manage_card(self.manager,ble.NAME,{"action":"preview"})
        view = await preview()
        self.assertEqual(self.peer.opens,[])
        self.assertEqual([i["partial"] for i in view["items"]],[False,True])
        body = dict(action="delete",token=view["token"],sessions=[partial],confirm=True)
        for change in [dict(confirm=False),dict(token="wrong"),dict(sessions=["../outside"]),
                       dict(sessions=["S00000000"]),dict(sessions=[partial,partial])]:
            with self.assertRaises(ValueError):
                await card.manage_card(self.manager,ble.NAME,dict(body,**change))
        self.assertFalse(self.peer.deleted)
        self.manager.find.reset_mock()
        result = await card.manage_card(self.manager,ble.NAME,body)
        self.manager.find.assert_awaited_once_with(ble.NAME)
        self.assertEqual(self.peer.opens,[])
        self.assertEqual(self.manager.card_progress, {})
        self.assertEqual(result["deleted"],[partial])
        self.assertEqual(self.peer.deleted,[partial])
        with self.assertRaises(ValueError):
            await card.manage_card(self.manager,ble.NAME,body)

    async def test_old_manual_never_falls_back_to_file_scan(self):
        self.peer.manual = False
        view = await card.manage_card(self.manager,ble.NAME,{"action":"preview"})
        result = await card.manage_card(self.manager,ble.NAME,dict(action="delete",token=view["token"],
                                                                   sessions=[ble.SESSION],confirm=True))
        self.assertIn("0.4.5",result["warning"])
        self.assertFalse(self.peer.deleted)
        self.assertFalse(self.peer.opens)

    async def test_manual_uploaded_no_file_check(self):
        await self.job("list")
        await self.job("send")
        await self.job("list")
        self.peer.deleted.clear()
        self.peer.opens.clear()
        view = await card.manage_card(self.manager,ble.NAME,{"action":"preview"})
        self.assertTrue(view["items"][0]["uploaded"])
        result = await card.manage_card(self.manager,ble.NAME,dict(action="delete",token=view["token"],
                                                                   sessions=[ble.SESSION],confirm=True))
        self.assertEqual(result["deleted"],[ble.SESSION])
        self.assertFalse(self.peer.opens)

    async def test_card_all_no_file_reads(self):
        self.peer.listing = [ble.SESSION, "S56780123.partial"]
        view = await card.manage_card(self.manager,ble.NAME,{"action":"preview"})
        self.assertFalse(self.peer.opens)
        self.manager.find.reset_mock()
        result = await card.manage_card(self.manager,ble.NAME,dict(action="delete",token=view["token"],
                                                                   sessions=self.peer.listing,confirm=True))
        self.manager.find.assert_awaited_once_with(ble.NAME)
        self.assertEqual(self.peer.opens,[])
        self.assertEqual(result["deleted"],self.peer.listing)

    async def test_batch_pending_selection_and_failure_isolation(self):
        ids = ["S00000001", "S00000002", "S00000003"]
        info = {"sha": "aaa", "duration_ms": 1000}
        self.manager.jobs[ble.NAME] = dict(id="preview", action="list", sessions=ids,
            details={ids[0]: info, ids[1]: info, ids[2]: dict(info, receipt={"sport":"射箭"})})
        async def submit(queue, listing_id="preview"):
            return await self.manager.start_transfer(ble.NAME, "batch", queue, "射箭", "2026-12-16", listing_id)
        for queue in [[], ids, [ids[1], ids[1]], ["S00000004"]]:
            with self.assertRaises(ValueError):
                await submit(queue)
        with self.assertRaises(ValueError):
            await submit(ids[:2], "stale")
        with patch.object(motion, "transfer", side_effect=[TimeoutError(), {"receipt":{"sport":"射箭"}}]) as send:
            initial = await submit(ids[:2])
            with self.assertRaises(RuntimeError):
                await submit(ids[:2])
            await asyncio.gather(*self.manager.tasks)
        job = self.manager.jobs[ble.NAME]
        self.assertFalse(job["busy"])
        self.assertEqual(initial["failures"], {})
        self.assertEqual(job["failures"], {ids[0]:"操作超时"})
        self.assertEqual(job["details"][ids[1]]["receipt"]["sport"], "射箭")
        self.assertEqual([c.args[2] for c in send.call_args_list], ids[:2])
        for call in send.call_args_list:
            self.assertEqual(call.args[4]["day"], "2026-12-16")
            self.assertEqual(call.args[4]["sport"], "射箭")

    async def test_batch_concurrency(self):
        release = asyncio.Event()
        running = []
        async def transfer(manager, name, session, progress, label):
            running.append(name)
            await release.wait()
            return {"receipt": label}
        with patch.object(motion, "transfer", side_effect=transfer):
            for n in range(4):
                name = f"Capsule-{n:012X}"
                self.manager.jobs[name] = dict(id="preview", action="list", sessions=[ble.SESSION],
                                                details={ble.SESSION: {"sha":"aaa"}})
                await self.manager.start_transfer(name, "batch", [ble.SESSION], "射箭", "2026-12-16", "preview")
            await asyncio.sleep(0)
            self.assertEqual(len(running), 2)
            release.set()
            await asyncio.gather(*self.manager.tasks)
            self.assertEqual(len(running), 4)

    async def test_ring_only_retries_with_fresh_services(self):
        self.manager.scan_lock = asyncio.Lock()
        self.peer.name = "RR_0436"
        self.peer.connect = AsyncMock()
        self.peer.disconnect = AsyncMock(side_effect=lambda: setattr(self.peer, "is_connected", False))
        with patch.object(server.BleakScanner, "find_device_by_filter", new=AsyncMock(return_value=self.peer)) as scan, \
                patch.object(server, "BleakClient", side_effect=[TimeoutError(), self.peer]) as client, \
                patch.object(server, "ring_percent", new=AsyncMock(return_value=77)):
            result = await self.manager.read_ring_battery_direct("0436")
        self.assertEqual(result["percent"], 77)
        self.peer.disconnect.assert_awaited_once()
        self.assertEqual(scan.await_count, 2)
        self.assertFalse(client.call_args.kwargs["winrt"]["use_cached_services"])
        self.manager.find.assert_not_awaited()

    async def test_ring_unsubscribes_then_disconnects_even_on_read_failure(self):
        self.manager.scan_lock = asyncio.Lock()
        self.peer.name = "RR_0436"
        events = []
        async def connect():
            self.peer.is_connected = True
        async def disconnect():
            self.peer.is_connected = False
            events.append("disconnect")
        async def notify(uuid, callback):
            callback(None, bytes([41,2,0x04,0x10,75,0,0,0,0,0,165]))
        self.peer.connect = connect
        self.peer.disconnect = disconnect
        self.peer.start_notify = notify
        self.peer.stop_notify = AsyncMock(side_effect=lambda _:events.append("unsubscribe"))
        self.peer.write_gatt_char = AsyncMock()
        with patch.object(server.BleakScanner, "find_device_by_filter", new=AsyncMock(return_value=self.peer)), \
             patch.object(server,"BleakClient",return_value=self.peer):
            self.assertEqual((await self.manager.read_ring_battery_direct("0436"))["percent"],75)
            self.peer.write_gatt_char.side_effect = ValueError("read failed")
            self.peer.read_gatt_char = AsyncMock(return_value=b"")
            with self.assertRaisesRegex(ValueError, "电量无效"):
                await self.manager.read_ring_battery_direct("0436")
        self.assertEqual(events,["unsubscribe","disconnect"]*2)
        self.assertFalse(self.peer.is_connected)

    async def test_exclusions_skip_only_matching_record_and_block_retry(self):
        info=(await self.job("list"))["details"][ble.SESSION]
        self.cloud.upload.side_effect = RuntimeError("cloud")
        self.assertEqual((await self.job("send"))["retry"],ble.SESSION)
        self.cloud.upload.reset_mock()
        p = self.root / ble.NAME / "excluded_uploads.json"
        p.write_text(json.dumps({ble.SESSION:info["sha"]}))
        self.assertIn("排除", (await self.job("retry"))["error"])
        self.cloud.upload.assert_not_called()
        self.assertEqual((await self.job("list"))["sessions"],[])
        self.peer.data["session.txt"] += b"duration_ms=10000\n"
        self.assertEqual((await self.job("list"))["sessions"],[ble.SESSION])

    async def test_required_sport_and_valid_duration(self):
        self.peer.data["session.txt"] += b"duration_ms=2406482\n"
        info = (await self.job("list"))["details"][ble.SESSION]
        self.assertEqual(info["duration_ms"], 2406482)
        self.assertNotIn("day", info)
        for sport in [None, "", "../test", "未配置"]:
            with self.assertRaises(ValueError):
                await self.manager.start_transfer(ble.NAME, "send", ble.SESSION, sport, "2026-12-16")
        for day in [None, "", "2026-02-29", "2026-12-16T23:45:00", "20261216"]:
            with self.assertRaisesRegex(ValueError, "采集日期"):
                await self.manager.start_transfer(ble.NAME, "send", ble.SESSION, "射箭", day)
        self.assertFalse(self.cloud.upload.called)
        label = motion.label_for(info, "射箭", "2026-12-16")
        self.assertEqual(label["day"], "2026-12-16")
        self.assertEqual(motion.summary(b"start_unix_ms=1704124800000")["day"], "2024-01-02")

    def test_settings_isolation_and_persistence(self):
        with patch.object(settings, "SETTINGS", self.root / "settings.json"):
            original = settings.load_settings()
            body = dict(original, sports=["射箭", "攀岩"], roster={"numbers":{"ABCDEF012345":27}})
            saved = settings.save_settings(body)
            self.assertEqual(settings.load_settings(), saved)
            with self.assertRaises(ValueError):
                settings.save_settings(body)
            for sports in [[], ["../射箭"], ["A","a"]]:
                with self.assertRaises(ValueError):
                    settings.save_settings(dict(saved, sports=sports))
            with self.assertRaises(ValueError):
                settings.validate_settings({"numbers":{"ABCDEF012345":1,"ABCDEF012346":1}}, ["ok"])
            self.assertEqual(settings.load_settings(), saved)

    async def test_wrong_recording_cannot_be_uploaded(self):
        self.peer.data["session.txt"] = self.peer.data["session.txt"].replace(b"fedc", b"0000")
        await self.job("list")
        self.assertIn("mismatch", (await self.job("send"))["error"])
        self.cloud.upload.assert_not_called()

    async def test_legacy_firmware_and_untrusted_session(self):
        with self.assertRaises(ValueError):
            await self.manager.start_transfer(ble.NAME, "send", "../S12345678")
        with patch.object(self.peer.services, "get_characteristic", return_value=None):
            self.assertIn("0.4.3", (await self.job("list"))["error"])
        self.cloud.upload.assert_not_called()

    async def test_config_only_once_and_readback(self):
        calls = []
        config = dict(revision=6, polar_id="1234ABCD", ring_id="0417")
        saved = dict(config, revision=7)
        state = dict(name=ble.NAME, state="idle", config_locked=False)
        class Client(Peripheral):
            mtu_size = 247

            async def write_gatt_char(self, uuid, packet, response):
                if packet.strip():
                    self.req = json.loads(packet)
                    calls.append(self.req["op"])

            async def read_gatt_char(self, uuid, **kwargs):
                return json.dumps(dict(id=self.req["id"], v=1, ok=True,
                                       result=state if calls[-1]=="status.get" else saved)).encode()
        with patch.object(server, "BleakClient", return_value=Client()):
            self.assertEqual((await self.manager.device(ble.NAME, "save", config))["config"], saved)
            self.assertEqual(calls, ["status.get", "config.set", "config.get"])
            calls.clear()
            state["config_locked"] = True
            with self.assertRaises(ValueError):
                await self.manager.device(ble.NAME, "save", config)
            self.assertEqual(calls, ["status.get"])

    def test_upload_checks_remote_and_never_overwrites(self):
        cloud = motion_cloud.Cloud.__new__(motion_cloud.Cloud)
        cloud.root = motion_cloud.ORIGIN + "/api2/repos/test/"
        cloud.headers = {}
        path = self.root / "session.zip"
        path.write_bytes(b"hello")
        existing = [{"name": path.name, "type": "file"}]
        link = motion_cloud.ORIGIN + "/seafhttp/files/test"
        with patch.object(cloud, "directory", return_value="/射箭/2026-12-17"), patch.object(cloud, "api", side_effect=[[], link, link, existing, link]), \
                patch.object(motion_cloud.requests, "request") as request:
            response = request.return_value
            response.status_code = 200
            response.__enter__.return_value = response
            response.json.return_value = existing
            response.iter_content.return_value = [b"hello"]
            self.assertEqual(cloud.upload(path, "射箭", "2026-12-17", print), "motion_collection/射箭/2026-12-17/session.zip")
            response.iter_content.return_value = [b"different"]
            with self.assertRaises(RuntimeError):
                cloud.upload(path, "射箭", "2026-12-17", print)
            self.assertEqual([call.args[0] for call in request.call_args_list], ["POST", "GET", "GET"])
        with self.assertRaises(ValueError):
            cloud.request("https://example.invalid/file")
