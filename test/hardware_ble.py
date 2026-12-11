"""Physical BLE management smoke test; use --name from USB status.get.

Only discovers the named Capsule management service. Temporarily writes test IDs
and restores them; never scans/connects to Polar or ring peripherals.
"""
import argparse
import asyncio
import json
from bleak import BleakClient, BleakScanner

SERVICE = "e0b00001-7a7b-4e84-a71e-313e76b8c001"
COMMAND = "e0b00002-7a7b-4e84-a71e-313e76b8c001"
RESPONSE = "e0b00003-7a7b-4e84-a71e-313e76b8c001"


async def main(name):
    device = await BleakScanner.find_device_by_filter(
        lambda device, advertisement: advertisement.local_name == name and SERVICE in advertisement.service_uuids,
        timeout=15,
    )
    if device is None:
        raise RuntimeError("Named Capsule management advertisement not found")
    print("PASS discovered", name)
    async with BleakClient(device, timeout=20) as client:
        request_id = 300

        async def call(op, params=None):
            nonlocal request_id
            request_id += 1
            request = {"v": 1, "id": request_id, "op": op}
            if params is not None:
                request["params"] = params
            data = (json.dumps(request, ensure_ascii=False) + "\n").encode()
            for i in range(0, len(data), 20):
                await client.write_gatt_char(COMMAND, data[i:i + 20], response=True)
            deadline = asyncio.get_running_loop().time() + 12
            while asyncio.get_running_loop().time() < deadline:
                raw = await client.read_gatt_char(RESPONSE, use_cached=False)
                try:
                    result = json.loads(raw)
                except (ValueError, UnicodeError):
                    result = {}
                if result.get("id") == request_id:
                    assert result["ok"], result
                    return result["result"]
                await asyncio.sleep(0.1)
            raise TimeoutError(op)

        await client.write_gatt_char(COMMAND, b"\n", response=True)
        status = await call("status.get")
        assert status["name"] == name and not status["config_locked"], status
        print("STATUS", json.dumps(status, ensure_ascii=False))
        original = await call("config.get")
        try:
            expected = {"revision": original["revision"], "polar_id": "ABCDEF12", "ring_id": "BLE-test-r1"}
            saved = await call("config.set", expected)
            expected["revision"] += 1
            assert saved == expected and await call("config.get") == expected
            print("PASS BLE fragmented write and full readback")
        finally:
            current = await call("config.get")
            restored = await call("config.set", {**original, "revision": current["revision"]})
            verified = await call("config.get")
            assert verified == restored
            assert verified["polar_id"] == original["polar_id"] and verified["ring_id"] == original["ring_id"]
            print("PASS original IDs restored after BLE test")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--name", required=True)
    asyncio.run(main(parser.parse_args().name))
