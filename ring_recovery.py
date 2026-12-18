"""Windows-only recovery of an enrolled R1 data service. Never alter M5 bindings."""
import asyncio
import re
import sys

NUS = "6e400001-b5a3-f393-e0a9-e50e24dcca9e"


def known_address(manager, ring):
    addresses = [addr for addr, name in getattr(manager, "ring_addresses", {}).items()
                 if name == ring and re.fullmatch(r"(?:[0-9A-F]{2}:){5}[0-9A-F]{2}", addr)]
    return addresses[0] if len(addresses) == 1 else None


async def has_conflict(device, cached, shared):
    result = await device.get_gatt_services_async(cached)
    services = list(result.services)
    try:
        for service in services:
            if str(service.uuid).lower() == NUS:
                status = await service.open_async(shared)
                return status.name == "SHARING_VIOLATION"
        return False
    finally:
        for service in services:
            service.close()


async def recover_pairing(manager, job, ring, address, device, progress, cached, shared):
    mac = int(address.replace(":", ""), 16)
    if device.name != ring or device.bluetooth_address != mac:
        return None
    if ring not in job["unpaired"]:
        pairing = device.device_information.pairing
        if pairing.is_paired and await has_conflict(device, cached, shared):
            if job.get("repair") is not True:
                raise ConnectionError(f"{ring} 共享冲突，请断开占用或允许解除 Windows 配对")
            if job.get("stopping") or known_address(manager, ring) != address:
                return None
            progress("解除 Windows 配对 · " + ring)
            result = await pairing.unpair_async()
            if result.status.name not in ("UNPAIRED", "ALREADY_UNPAIRED"):
                raise ConnectionError(f"{ring} 共享冲突，Windows 未解除配对")
            job["unpaired"].append(ring)
            manager.transfers.save()
            print("Windows 蓝牙共享冲突，已解除本机配对", ring, flush=True)
            manager.device_cache.pop(address, None)
            manager.nearby.pop(ring, None)
            await asyncio.sleep(3)
    return mac


async def resolve(manager, job, ring, address, progress, check_conflict):
    """Only the selected ring, a unique known address and an explicit conflict qualify."""
    if sys.platform != "win32" or not address or not re.fullmatch(r"RR_[0-9]{4}", ring):
        return None
    from winrt.windows.devices.bluetooth import BluetoothLEDevice, BluetoothAddressType, BluetoothCacheMode
    from winrt.windows.devices.bluetooth.genericattributeprofile import GattSharingMode
    mac = int(address.replace(":", ""), 16)
    async with asyncio.timeout(20):
        device = await BluetoothLEDevice.from_bluetooth_address_async(mac, BluetoothAddressType.RANDOM)
        if not device:
            return None
        try:
            if check_conflict:
                return await recover_pairing(manager, job, ring, address, device, progress,
                                             BluetoothCacheMode.CACHED, GattSharingMode.SHARED_READ_AND_WRITE)
            return mac if device.name == ring and device.bluetooth_address == mac else None
        finally:
            device.close()


def direct_client(factory, address, mac, options):
    client = factory(address, timeout=40, winrt=options)
    # Bleak 1.1.1 scans again for a string address. Use only an address just
    # resolved and identity-checked by WinRT. On other versions fall back to scan.
    backend = getattr(client, "_backend", None)
    if hasattr(backend, "_device_info"):
        backend._device_info = mac
    return client
