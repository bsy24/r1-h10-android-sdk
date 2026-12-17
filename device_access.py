"""Offline enrollment of a trusted Windows operator for existing Capsule firmware."""
import argparse
import hashlib
import os
from pathlib import Path
import sys

if sys.platform == "win32" and Path(sys.prefix) == Path(__file__).resolve().parent.parent / ".tools/pio":
    import site
    site.addsitedir(str(Path(sys.base_prefix) / "Lib" / "site-packages"))

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec, padding, rsa

HOME = Path(os.environ.get("LOCALAPPDATA", Path.home())) / "M5Workbench"
BASE = Path(__file__).resolve().parent.parent
REQUEST = HOME / "recipient.dpapi"
IDENTITY = HOME / "device.dpapi"
LABEL = b"M5Workbench enrollment v1"


def public(key):
    return key.public_key().public_bytes(serialization.Encoding.X962,
                                         serialization.PublicFormat.UncompressedPoint)


def fingerprint(data):
    return hashlib.sha256(data).hexdigest()


def protect(path, data):
    import win32crypt
    path.parent.mkdir(parents=True, exist_ok=True)
    blob = win32crypt.CryptProtectData(data, "M5 Workbench", None, None, None, 1)
    with path.open("xb") as f:
        f.write(blob)


def unprotect(path):
    import win32crypt
    return win32crypt.CryptUnprotectData(path.read_bytes(), None, None, None, 1)[1]


def derive(raw):
    if len(raw) != 32:
        raise ValueError("授权文件无效")
    return ec.derive_private_key(int.from_bytes(raw, "big"), ec.SECP256R1())


def load(path, include):
    if path.is_file():
        key = derive(unprotect(path))
        header = ", ".join(f"0x{x:02x}" for x in public(key))
        if not include.is_file() or include.read_text(encoding="ascii").strip() != (
                "#pragma once\nstatic const unsigned char OTA_PUBLIC_KEY[] = {" + header + "};"):
            raise ValueError("设备授权与固件不匹配")
        return key
    if not IDENTITY.is_file():
        raise ValueError("本机尚未授权读卡，请按 README 完成一次电脑授权")
    return derive(unprotect(IDENTITY))


def recipient():
    if not REQUEST.exists():
        key = rsa.generate_private_key(public_exponent=65537, key_size=3072)
        protect(REQUEST, key.private_bytes(serialization.Encoding.DER,
                                          serialization.PrivateFormat.PKCS8,
                                          serialization.NoEncryption()))
    return serialization.load_der_private_key(unprotect(REQUEST), password=None)


def request_bytes(key):
    return key.public_key().public_bytes(serialization.Encoding.DER,
                                         serialization.PublicFormat.SubjectPublicKeyInfo)


def envelope():
    return padding.OAEP(mgf=padding.MGF1(hashes.SHA256()), algorithm=hashes.SHA256(), label=LABEL)


def seal(key, request, expected):
    if fingerprint(request) != expected.lower():
        raise ValueError("接收电脑指纹不符")
    target = serialization.load_der_public_key(request)
    if not isinstance(target, rsa.RSAPublicKey) or target.key_size != 3072:
        raise ValueError("无效的授权申请")
    return target.encrypt(key.private_numbers().private_value.to_bytes(32, "big"), envelope())


def unwrap(target, payload, expected):
    raw = target.decrypt(payload, envelope())
    if fingerprint(public(derive(raw))) != expected.lower():
        raise ValueError("授权方指纹不符")
    return raw


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=["request", "grant", "accept"])
    args = parser.parse_args()
    request = Path("computer.m5request")
    grant = Path("computer.m5grant")
    if args.action == "request":
        data = request_bytes(recipient())
        with request.open("xb") as f:
            f.write(data)
        print("申请指纹", fingerprint(data))
        print("把 computer.m5request 交给管理员，另行核对申请指纹。")
    elif args.action == "grant":
        print("现有固件共用读卡、删除和固件签名权限。接收方可再次授权，不能单独撤销。")
        print("只授权完全信任的电脑。请通过独立渠道向接收方核对指纹。")
        expected = input("输入接收方提供的申请指纹，回车取消 ").strip()
        if not expected:
            return
        key = load(BASE / ".tools/capsule-ota.dpapi", BASE / "m5-capsule-capture/include/ota_public_key.h")
        payload = seal(key, request.read_bytes(), expected)
        with grant.open("xb") as f:
            f.write(payload)
        print("授权方指纹", fingerprint(public(key)))
        print("将 computer.m5grant 交给申请人，另行提供授权方指纹。")
    else:
        if not REQUEST.is_file():
            raise ValueError("请在生成申请的 Windows 账号下接收授权")
        expected = input("输入管理员另行提供的授权方指纹 ").strip()
        raw = unwrap(recipient(), grant.read_bytes(), expected)
        protect(IDENTITY, raw)
        print("授权成功。请妥善保管电脑，仅本机当前 Windows 账号可使用此授权。")


if __name__ == "__main__":
    main()
