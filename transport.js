import { UUID, BLE_BATTERY, parseResponse, LineDecoder, extractSensorId } from './protocol.js';
const delay = ms => new Promise(resolve => setTimeout(resolve, ms));

export async function pickNearbySensorId(role) {
  if (!globalThis.isSecureContext) throw new Error('蓝牙点选需要 HTTPS 或 localhost 安全页面。');
  if (!navigator.bluetooth) throw new Error('当前浏览器不支持 Web Bluetooth，请手动输入设备编号。');
  const filters = role === 'polar' ? [{ namePrefix: 'Polar H10' }] : [{ namePrefix: 'RR_' }];
  const device = await navigator.bluetooth.requestDevice({ filters });
  const name = device?.name || '';
  const id = extractSensorId(role, name);
  if (!id) throw new Error(role === 'polar'
    ? `所选设备名称「${name || '未知'}」不含 8 位 Polar H10 编号。`
    : `所选设备名称「${name || '未知'}」不符合 RR_<编号> 格式。`);
  return { id, name };
}

export async function listAuthorizedCapsules() {
  if (!globalThis.isSecureContext || !navigator.bluetooth || typeof navigator.bluetooth.getDevices !== 'function') {
    return [];
  }
  try {
    const devices = await navigator.bluetooth.getDevices();
    return devices.filter(d => !d.name || /^Capsule-/i.test(d.name));
  } catch {
    return [];
  }
}

export async function readRingBatteryDirect(ringId = '') {
  if (!globalThis.isSecureContext) throw new Error('蓝牙读取戒指电量需要 HTTPS 或 localhost 安全页面。');
  if (!navigator.bluetooth) throw new Error('当前浏览器不支持 Web Bluetooth。');
  const trimmed = typeof ringId === 'string' ? ringId.trim() : '';
  const filters = trimmed ? [{ name: `RR_${trimmed}` }] : [{ namePrefix: 'RR_' }];
  const device = await navigator.bluetooth.requestDevice({
    filters,
    optionalServices: [BLE_BATTERY.service],
  });
  let server = null;
  try {
    server = await device.gatt.connect();
    const service = await server.getPrimaryService(BLE_BATTERY.service);
    const char = await service.getCharacteristic(BLE_BATTERY.level);
    const value = await char.readValue();
    if (!value || value.byteLength < 1) throw new Error('戒指未返回有效电量字节。');
    const percent = value.getUint8(0);
    if (percent > 100) throw new Error(`戒指返回异常电量值：${percent}`);
    const name = device.name || (trimmed ? `RR_${trimmed}` : 'RR_');
    const parsedId = extractSensorId('ring', name) || trimmed;
    return { name, ringId: parsedId, percent, updatedAt: Date.now() };
  } finally {
    try { server?.disconnect(); } catch {}
    try { device.gatt?.disconnect(); } catch {}
  }
}

export async function probeLocalBleServer() {
  if (typeof fetch !== 'function') return { available: false, concurrency: 4 };
  try {
    const res = await fetch('./api/capabilities', { cache: 'no-store' });
    if (!res.ok) return { available: false, concurrency: 4 };
    const data = await res.json();
    if (data?.ok && data?.local_ble === true) {
      return { available: true, concurrency: Number(data.concurrency) || 4 };
    }
  } catch {}
  return { available: false, concurrency: 4 };
}

export async function scanAllLocalCapsules({ timeout = 5.0, probeRings = false } = {}) {
  const res = await fetch('./api/scan-all', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ timeout, probe_rings: Boolean(probeRings) }),
  });
  const data = await res.json();
  if (!res.ok || !data?.ok) throw new Error(data?.error || '本地一键扫描失败。');
  return data;
}

export async function callLocalBleRpc(addr, ops) {
  const res = await fetch('./api/rpc', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ addr, ops }),
  });
  const data = await res.json();
  if (!res.ok || !data?.ok || !Array.isArray(data.replies)) {
    throw new Error(data?.error || '本地蓝牙 RPC 调用失败。');
  }
  return data.replies.map((reply, idx) => {
    const parsed = parseResponse(JSON.stringify(reply), idx + 1);
    if (!parsed || !('result' in parsed)) throw new Error('M5 响应格式不正确，请检查固件版本。');
    return parsed.result;
  });
}

export async function readRingBatteryLocal(ringId, board) {
  const res = await fetch('./api/ring-battery-direct', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ ring_id: ringId, board }),
  });
  const data = await res.json();
  if (!res.ok || !data?.ok) throw new Error(data?.error || '本地直读戒指电量失败。');
  return data;
}

export async function loadLocalRoster() {
  if (typeof fetch !== 'function') return null;
  try {
    const res = await fetch('./api/roster', { cache: 'no-store' });
    if (!res.ok) return null;
    const data = await res.json();
    return data?.ok && data?.roster ? data.roster : null;
  } catch {
    return null;
  }
}

export async function saveLocalRoster(roster) {
  if (typeof fetch !== 'function') return null;
  try {
    const res = await fetch('./api/roster', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ roster }),
    });
    if (!res.ok) return null;
    const data = await res.json();
    return data?.ok && data?.roster ? data.roster : null;
  } catch {
    return null;
  }
}

export async function pickCapsuleDevice() {
  if (!globalThis.isSecureContext) throw new Error('蓝牙需要 HTTPS 或 localhost 安全页面。');
  if (!navigator.bluetooth) throw new Error('此浏览器不支持 Web Bluetooth，请使用 Windows/安卓 Chrome；PC 也可用 USB。');
  return navigator.bluetooth.requestDevice({ filters: [{ services: [UUID.service] }] });
}

export class BleTransport {
  constructor(onDisconnect = () => {}, existingDevice = null) {
    this.onDisconnect = onDisconnect;
    this.device = existingDevice;
    this.closed = true;
  }
  async connect() {
    if (!globalThis.isSecureContext) throw new Error('蓝牙需要 HTTPS 或 localhost 安全页面。');
    if (!navigator.bluetooth) throw new Error('此浏览器不支持 Web Bluetooth，请使用 Windows/安卓 Chrome；PC 也可用 USB。');
    if (!this.device) {
      this.device = await navigator.bluetooth.requestDevice({ filters: [{ services: [UUID.service] }] });
    }
    this.lost = () => {
      if (this.closed) return;
      this.closed = true;
      this.onDisconnect();
    };
    this.device.addEventListener('gattserverdisconnected', this.lost);
    let lastError = null;
    for (let attempt = 0; attempt < 2; attempt++) {
      try {
        const server = await this.device.gatt.connect();
        const service = await server.getPrimaryService(UUID.service);
        this.command = await service.getCharacteristic(UUID.command);
        this.response = await service.getCharacteristic(UUID.response);
        this.closed = false;
        // Clear a partial command from a previously interrupted client.
        await this.command.writeValueWithResponse(new Uint8Array([10]));
        return this.device.name || 'Capsule';
      } catch (error) {
        lastError = error;
        try { this.device.gatt?.disconnect(); } catch {}
        if (attempt === 0) await delay(260);
      }
    }
    await this.close(true);
    throw lastError;
  }
  async exchange(bytes, id) {
    if (this.closed) throw new Error('M5 已断开连接。');
    try {
      // MTU 23 works too: never assume Android/Windows negotiated a larger MTU.
      for (let offset = 0; offset < bytes.length; offset += 20)
        await this.command.writeValueWithResponse(bytes.slice(offset, offset + 20));
      // Give the ESP32 loop a brief slice to populate the response before first Read Blob.
      await delay(35);
      const deadline = Date.now() + 12000;
      let readErrors = 0;
      while (!this.closed && Date.now() < deadline) {
        try {
          const value = await this.response.readValue();
          readErrors = 0;
          const message = parseResponse(new TextDecoder().decode(value), id);
          if (message) return message;
        } catch (readError) {
          const stillConnected = this.device?.gatt ? this.device.gatt.connected : true;
          if (!stillConnected || ++readErrors > 3) throw readError;
          await delay(120);
          continue;
        }
        await delay(100);
      }
      throw new Error('M5 响应超时，连接已关闭；请重连并读取配置确认是否保存。');
    } catch (error) {
      // Clear ambiguous framing/state after a failed write, timeout, or lost link.
      await this.close();
      throw error;
    }
  }
  async close(silent = false) {
    this.closed = true;
    this.device?.removeEventListener('gattserverdisconnected', this.lost);
    try { this.device?.gatt?.disconnect(); } catch {}
    if (!silent) this.onDisconnect();
  }
}

export class SerialTransport {
  constructor(onDisconnect = () => {}) { this.onDisconnect = onDisconnect; this.closed = true; }
  async connect() {
    if (!navigator.serial) throw new Error('此浏览器不支持 USB 串口，请在 PC Chrome/Edge 中使用，或改用蓝牙。');
    this.port = await navigator.serial.requestPort();
    try {
      await this.port.open({ baudRate: 115200 });
      this.writer = this.port.writable.getWriter();
      this.reader = this.port.readable.getReader();
      this.closed = false;
      this.decoder = new LineDecoder(line => {
        if (!this.pending) return;
        try {
          const message = parseResponse(line, this.pending.id);
          if (message) this.pending.resolve(message);
        } catch (error) { this.pending.reject(error); }
      });
      this.readTask = this.readLoop();
      await this.writer.write(new Uint8Array([10]));
      return 'Capsule · USB';
    } catch (error) { await this.close(); throw error; }
  }
  async readLoop() {
    try {
      while (!this.closed) {
        const { value, done } = await this.reader.read();
        if (done) break;
        this.decoder.push(value);
      }
    } catch (error) { this.pending?.reject(error); }
    finally {
      this.pending?.reject(new Error('USB 连接已断开。'));
      this.closed = true;
      this.reader.releaseLock();
      this.onDisconnect();
    }
  }
  async exchange(bytes, id) {
    if (this.closed) throw new Error('USB 已断开。');
    let timer;
    try {
      return await new Promise((resolve, reject) => {
        this.pending = { id, resolve, reject };
        timer = setTimeout(() => reject(new Error('USB 响应超时，请重连并读取配置确认。')), 12000);
        this.writer.write(bytes).catch(reject);
      });
    } catch (error) { await this.close(); throw error; }
    finally { clearTimeout(timer); this.pending = null; }
  }
  async close() {
    this.closed = true;
    this.pending?.reject(new Error('USB 连接已关闭。'));
    try { await this.reader?.cancel(); } catch {}
    try { await this.readTask; } catch {}
    try { this.writer?.releaseLock(); } catch {}
    try { await this.port?.close(); } catch {}
    this.onDisconnect();
  }
}
