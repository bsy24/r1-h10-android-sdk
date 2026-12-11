import { UUID, parseResponse, LineDecoder } from './protocol.js';
const delay = ms => new Promise(resolve => setTimeout(resolve, ms));

export class BleTransport {
  constructor(onDisconnect = () => {}) { this.onDisconnect = onDisconnect; }
  async connect() {
    if (!globalThis.isSecureContext) throw new Error('蓝牙需要 HTTPS 或 localhost 安全页面。');
    if (!navigator.bluetooth) throw new Error('此浏览器不支持 Web Bluetooth，请使用 Windows/安卓 Chrome；PC 也可用 USB。');
    this.device = await navigator.bluetooth.requestDevice({ filters: [{ services: [UUID.service] }] });
    this.lost = () => { this.closed = true; this.onDisconnect(); };
    this.device.addEventListener('gattserverdisconnected', this.lost);
    try {
      const server = await this.device.gatt.connect();
      const service = await server.getPrimaryService(UUID.service);
      this.command = await service.getCharacteristic(UUID.command);
      this.response = await service.getCharacteristic(UUID.response);
      this.closed = false;
      // Clear a partial command from a previously interrupted client.
      await this.command.writeValueWithResponse(new Uint8Array([10]));
      return this.device.name || 'Capsule';
    } catch (error) { await this.close(); throw error; }
  }
  async exchange(bytes, id) {
    if (this.closed) throw new Error('M5 已断开连接。');
    try {
      // MTU 23 works too: never assume Android/Windows negotiated a larger MTU.
      for (let offset = 0; offset < bytes.length; offset += 20)
        await this.command.writeValueWithResponse(bytes.slice(offset, offset + 20));
      const deadline = Date.now() + 12000;
      while (!this.closed && Date.now() < deadline) {
        const value = await this.response.readValue();
        const message = parseResponse(new TextDecoder().decode(value), id);
        if (message) return message;
        await delay(100);
      }
      throw new Error('M5 响应超时，连接已关闭；请重连并读取配置确认是否保存。');
    } catch (error) {
      // Clear ambiguous framing/state after a failed write, timeout, or lost link.
      await this.close();
      throw error;
    }
  }
  async close() {
    this.closed = true;
    this.device?.removeEventListener('gattserverdisconnected', this.lost);
    this.device?.gatt?.disconnect();
    this.onDisconnect();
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
