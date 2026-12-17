"""Two independent installations sharing a simulated Seafile directory."""
from copy import deepcopy
from pathlib import Path
import tempfile
import unittest
from unittest.mock import MagicMock

import local_ble_server  # load the same Windows dependencies as the app
from cryptography.hazmat.primitives.asymmetric import ec, rsa

import device_access as access
from team_sync import Store, Team, binding, validated

BOARD = "001122334455"
CONFIG = dict(revision=1, polar_id="01234567", ring_id="1234")


def state():
    now = "2026-01-01T00:00:00+00:00"
    return validated(dict(format=1, revision="0"*32, roster={"numbers": {BOARD: 1}}, sports=["射箭"],
                          saved_at=now, pairings={BOARD: CONFIG},
                          history=[dict(board=BOARD, at=now, config=CONFIG)]))


class Memory:
    library = "shared"
    offline = False

    def __init__(self):
        self.files = {1: state()}

    def latest(self):
        if self.offline:
            raise ConnectionError("offline")
        return max(self.files)

    def append(self, n, data):
        if n in self.files:
            return False
        self.files[n] = validated(deepcopy(data))
        return True

    def read(self, n):
        return deepcopy(self.files[n])


class TeamSync(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.store = Memory()
        self.a = Team(Path(tmp.name) / "a.json", self.store)
        self.b = Team(Path(tmp.name) / "b.json", self.store)
        self.a.sync()
        self.b.sync()

    def test_roster_and_pairing_survive_concurrent_edits(self):
        before = self.b.snapshot()
        changed = dict(CONFIG, revision=2, ring_id="0002")
        self.a.remember(BOARD, changed)
        self.a.sync()
        self.b.sync(dict(before, sports=["射箭", "未知"], roster={"numbers": {BOARD: 13}}))
        self.assertEqual(self.a.sync(), self.b.snapshot())
        self.assertEqual(self.a.snapshot()["pairings"][BOARD], changed)
        self.assertEqual(self.a.snapshot()["roster"]["numbers"][BOARD], 13)
        self.assertEqual([h["config"] for h in self.b.snapshot(True)["history"]], [CONFIG, changed])
        with self.assertRaisesRegex(ValueError, "其他电脑"):
            self.a.sync(before)

    def test_offline_binding_queue_survives_restart(self):
        self.store.offline = True
        self.a.remember(BOARD, dict(CONFIG, revision=2))
        with self.assertRaises(ConnectionError):
            self.a.sync()
        recovered = Team(self.a.path, self.store)
        self.assertEqual(recovered.snapshot()["sync"]["pending"], 1)
        self.store.offline = False
        recovered.sync()
        self.assertEqual(self.b.sync()["pairings"][BOARD]["revision"], 2)
        self.b.remember(BOARD, CONFIG)
        self.assertIn("冲突", self.b.sync()["sync"]["error"])
        self.assertEqual(self.b.snapshot()["pairings"][BOARD]["revision"], 2)

    def test_cleared_ids_sync_and_keep_history(self):
        changes = [dict(CONFIG, revision=2, polar_id=""),
                   dict(CONFIG, revision=3, ring_id=""),
                   dict(CONFIG, revision=4, polar_id="", ring_id="")]
        for change in changes:
            self.a.remember(BOARD, change)
            self.a.sync()
            self.assertEqual(self.b.sync()["pairings"][BOARD], change)
        self.assertEqual([e["config"] for e in self.b.snapshot(True)["history"]], [CONFIG, *changes])

    def test_removed_board_keeps_history(self):
        self.b.sync(dict(self.b.snapshot(), roster={"numbers": {}}))
        data = self.a.sync()
        self.assertEqual(data["roster"]["numbers"], {})
        self.assertEqual(data["pairings"][BOARD], CONFIG)
        self.assertEqual(self.a.snapshot(True)["history"][0]["board"], BOARD)

    def test_race_does_not_overwrite_winning_revision(self):
        append = self.store.append
        def concurrent(n, data):
            append(n, dict(state(), revision="e"*32, sports=["跑步"]))
            return append(n, data)
        self.store.append = concurrent
        with self.assertRaisesRegex(ValueError, "其他电脑"):
            self.a.sync(dict(self.a.snapshot(), sports=["篮球"]))
        self.assertEqual(self.a.snapshot()["sports"], ["跑步"])

    def test_directory_ignores_renamed_conflict(self):
        cloud = MagicMock()
        cloud.api.return_value = [{"name":name, "type":"file"} for name in
                                  ("config-000000000002.json", "config-000000000003 (1).json", ".DS_Store")]
        store = Store(cloud)
        self.assertEqual(store.latest(), 2)
        cloud.request.return_value.__enter__.return_value.json.return_value = [{"name":"renamed.json"}]
        self.assertFalse(store.append(3, state()))
        self.assertEqual(cloud.request.call_args.kwargs["data"]["replace"], "0")

    def test_invalid_remote_or_rollback_leaves_cache(self):
        before = self.a.snapshot()
        self.store.files[2] = dict(state(), pairings={BOARD:dict(CONFIG, polar_id="abc")})
        with self.assertRaises(ValueError):
            self.a.sync()
        self.assertEqual(before, self.a.snapshot())
        with self.assertRaises(ValueError):
            binding("../bad", CONFIG)
        self.store.files = {0:state()}
        with self.assertRaises(ValueError):
            self.a.sync()
        self.assertEqual(before, self.a.snapshot())

    def test_enrollment_validates_both_fingerprints_and_recipient(self):
        key = ec.generate_private_key(ec.SECP256R1())
        device = rsa.generate_private_key(public_exponent=65537, key_size=3072)
        request = access.request_bytes(device)
        check = access.fingerprint(access.public(key))
        with self.assertRaises(ValueError):
            access.seal(key, request, "wrong")
        packet = access.seal(key, request, access.fingerprint(request))
        with self.assertRaises(ValueError):
            access.unwrap(device, packet, "wrong")
        wrong = rsa.generate_private_key(public_exponent=65537, key_size=3072)
        with self.assertRaises(ValueError):
            access.unwrap(wrong, packet, check)
        copy = access.derive(access.unwrap(device, packet, check))
        self.assertEqual(access.public(key), access.public(copy))
