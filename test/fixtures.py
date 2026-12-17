"""In-memory device protocol peer and synthetic sensor recordings."""
import pathlib
import zlib
from capsule_formats import HEADER
import hashlib
import hmac
import json
import struct
import tempfile
import unittest


try:
    import cryptography
except ImportError:
    raise unittest.SkipTest("BLE file tests require cryptography")
from cryptography.exceptions import InvalidSignature, InvalidTag
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.ciphers.aead import AESGCM


NAME = "Capsule-001122334455"
SESSION = "S123456AB"
KEY = ec.generate_private_key(ec.SECP256R1())


class Peer:
    def __init__(self, mtu=498, fault="", size=300001):
        self.client = self
        self.mtu = mtu
        self.fault = fault
        self.nonce = bytes(range(16))
        self.seq = 0
        self.calls = []
        self.data = {"session.txt": b"test\n", "frames.bin": (bytes(range(256)) * (size//256+1))[:size]}

    async def start_notify(self, uuid, callback):
        self.cb = callback

    async def call(self, op, params=None):
        if op == "status.get":
            return dict(name=NAME, state="idle", sd="ready", config_locked=False)
        if op == "files.hello":
            return dict(nonce=self.nonce.hex(), block=4096, window=262144)
        if op == "files.auth":
            raw = json.dumps(dict(v=1,id=502,op=op,params=params),separators=(",",":"))
            assert len(raw) <= 384
            client = bytes.fromhex(params["pub"])
            msg = b"M5F1" + bytes.fromhex("001122334455") + self.nonce + client
            KEY.public_key().verify(bytes.fromhex(params["sig"]), msg, ec.ECDSA(hashes.SHA256()))
            key = ec.generate_private_key(ec.SECP256R1())
            point = ec.EllipticCurvePublicKey.from_encoded_point(ec.SECP256R1(),client)
            secret = key.exchange(ec.ECDH(), point)
            prk = hmac.digest(self.nonce, secret, "sha256")
            self.aes = AESGCM(hmac.digest(prk, msg+b"\1", "sha256"))
            pub = key.public_key().public_bytes(serialization.Encoding.X962,serialization.PublicFormat.UncompressedPoint)
            self.payload = min(self.mtu, 498 if params["fast"] else 247) - 9
            return dict(pub=pub.hex(),mtu=self.mtu,payload=self.payload)
        if op == "files.list":
            return dict(name=None if params["index"] else SESSION)
        if op == "files.open":
            self.file = params["file"]
            return dict(size=len(self.data[self.file]))
        data = self.data[self.file]
        if op == "files.stat":
            return dict(hashed=len(data),sha=hashlib.sha256(data).hexdigest())
        assert op == "files.read"
        pos, window = params["offset"], params["window"]
        assert 0 < window <= 262144 and not window%4096
        if self.file == "frames.bin":
            self.calls.append((pos,window))
            if self.fault == "disconnect" and pos:
                raise ConnectionError
        end = min(len(data), pos+window)
        first = self.seq+1
        for start in range(pos,end,4096):
            self.seq += 1
            iv = struct.pack("<III", self.seq, start, len(data))
            path = f"/{SESSION}/{self.file}".encode()
            sealed = self.aes.encrypt(iv,data[start:start+4096],path)
            if self.fault == "badtag":
                sealed = sealed[:-1] + bytes([sealed[-1]^1])
            for i in range(0,len(sealed),self.payload):
                if self.fault == "gap" and start == 4096 and i == self.payload:
                    self.fault = ""
                    continue
                packet = struct.pack("<IH",self.seq,i)+sealed[i:i+self.payload]
                assert len(packet) <= self.mtu-3
                self.cb(None,packet)
        return dict(seq=first,n=end-pos)



def record(seq, kind, tick, period, n, data):
    h = struct.pack("<HBBHHIIHH", 0x4852, 4, kind, len(data), n, seq, tick, period, 0)
    return h + struct.pack("<I", zlib.crc32(h + data)) + data


class Offline(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.d = pathlib.Path(temp.name)
        self.out = self.d / "csv"
        self.file = self.d / "ring.rfc4"
        epoch = 2**32 - 5
        key = 0xfedcba9876543210
        anchor = epoch * 1000000
        self.meta = f"""format=1
sync_reference=m5
ring_storage=rfc4
ring_session_key={key:016x}
ring_start_ms={epoch}
ring_limit_ms=60000
ring_stop_confirmed=1
ring_imu_hz=100
m5_imu_hz=100
polar_acc_hz=100
opening_ring_m5_anchor_ns={anchor},1000000000
closing_ring_m5_anchor_ns={anchor+10000000000},11000000000
opening_polar_m5_anchor_ns=1000000000,1000000000
closing_polar_m5_anchor_ns=11000000000,11000000000
samples_ecg_acc_imu_ppg=1,2,2,1
samples_m5_imu=2
"""
        (self.d / "session.txt").write_text(self.meta)
        self.file.write_bytes(
            record(0, 1, epoch, 0, 1, struct.pack("<BBBBQIHHHHII", 8, 4, 6, 1, key, epoch, 100, 25, 2048, 2000, 60000, 1234567))
            + record(1, 8, epoch, 10, 2, struct.pack("<IH6hH6h", 0, 0, *range(6), 10, *range(6)))
            + record(2, 9, 5, 40, 1, struct.pack("<IHiB", 0, 0, -321, 2))
            + record(3, 7, 6, 0, 1, struct.pack("<B3xiIIII", 1, 0, 2, 1, 0, 11)))
        with (self.d / "frames.bin").open("wb") as out:
            for stream, data in [
                    (1, struct.pack("<BQB3s", 0, 1010000000, 0, bytes(3))),
                    (2, struct.pack("<BQB6h", 2, 1010000000, 1, *range(6))),
                    (5, struct.pack("<BBHBBQ12h", 81, 1, 0, 2, 0, 1010000, *range(12)))]:
                out.write(HEADER.pack(stream, 1, len(data), 1010000) + data)
