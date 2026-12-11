"""Opt-in physical USB smoke test. Temporarily writes test IDs, then restores IDs.

Usage: python hardware_serial.py --port COM9 [--esptool /path/esptool.py]
Requires pyserial. No sensor commands, recording or filesystem erase operations.
"""
import argparse
import json
import subprocess
import sys
import time
import serial


class Device:
    def __init__(self, port):
        self.port = port
        self.serial = None
        self.request_id = 100

    def open(self):
        deadline = time.monotonic() + 15
        while True:
            try:
                self.serial = serial.Serial()
                self.serial.port = self.port
                self.serial.baudrate = 115200
                self.serial.timeout = 0.5
                self.serial.write_timeout = 3
                self.serial.dtr = False
                self.serial.rts = False
                self.serial.open()
                time.sleep(1)
                self.serial.write(b"\n")
                return
            except serial.SerialException:
                if time.monotonic() > deadline:
                    raise
                time.sleep(0.5)

    def close(self):
        if self.serial:
            self.serial.close()

    def call(self, op, params=None):
        self.request_id += 1
        request = {"v": 1, "id": self.request_id, "op": op}
        if params is not None:
            request["params"] = params
        self.serial.write((json.dumps(request, ensure_ascii=False) + "\n").encode())
        deadline = time.monotonic() + 8
        while time.monotonic() < deadline:
            line = self.serial.readline()
            try:
                response = json.loads(line)
            except (ValueError, UnicodeError):
                continue
            if response.get("v") == 1 and response.get("id") == self.request_id:
                return response
        raise TimeoutError(f"No response to {op}")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--port", required=True)
    parser.add_argument("--esptool")
    args = parser.parse_args()
    device = Device(args.port)
    device.open()
    original = None
    changed = False
    try:
        status = device.call("status.get")
        assert status["ok"] and not status["result"]["config_locked"], status
        print("STATUS", json.dumps(status["result"], ensure_ascii=False))
        original = device.call("config.get")["result"]
        test_config = {"revision": original["revision"], "polar_id": "ABCDEF12", "ring_id": "TEST-r1-001"}
        changed = True  # A timeout after submission is an uncertain write, restore anyway.
        saved = device.call("config.set", test_config)
        assert saved["ok"], saved
        expected = {**test_config, "revision": test_config["revision"] + 1}
        assert device.call("config.get")["result"] == expected
        print("PASS USB config write and readback")
        stale = device.call("config.set", test_config)
        assert stale.get("error") == "revision_conflict", stale
        invalid = device.call("config.set", {**expected, "polar_id": "WRONG"})
        assert invalid.get("error") == "invalid_config", invalid
        assert device.call("config.get")["result"] == expected
        print("PASS firmware validation and stale-write rejection")
        # Requests from a manager cannot start scanning, capture, or clear the lock.
        for op in ["scan.start", "capture.start", "state.set"]:
            assert device.call(op).get("error") == "unsupported_operation"
        print("PASS management API has no sensor scan or capture controls")
        if args.esptool:
            device.close()
            subprocess.run([sys.executable, args.esptool, "--chip", "esp32s3", "--port", args.port, "run"], check=True, capture_output=True)
            time.sleep(2)
            device.open()
            assert device.call("config.get")["result"] == expected
            print("PASS IDs persisted across hardware reset")
    finally:
        if changed and original is not None:
            try:
                if not device.serial.is_open:
                    device.open()
                current = device.call("config.get")["result"]
                restored = device.call("config.set", {**original, "revision": current["revision"]})
                assert restored["ok"], restored
                verified = device.call("config.get")["result"]
                assert verified["polar_id"] == original["polar_id"] and verified["ring_id"] == original["ring_id"]
                print("PASS original IDs restored (revision advanced)")
            finally:
                device.close()
        else:
            device.close()


if __name__ == "__main__":
    main()
