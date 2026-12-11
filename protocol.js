export const UUID = Object.freeze({
  service: 'e0b00001-7a7b-4e84-a71e-313e76b8c001',
  command: 'e0b00002-7a7b-4e84-a71e-313e76b8c001',
  response: 'e0b00003-7a7b-4e84-a71e-313e76b8c001',
});
const encoder = new TextEncoder();
export function validateConfig(config) {
  if (!config || !Number.isInteger(config.revision) || config.revision < 0 || config.revision >= 0xffffffff)
    throw new Error('请先读取 M5 中的配置。');
  const result = { revision: config.revision };
  for (const role of ['polar', 'ring']) {
    const source = config[`${role}_id`];
    if (typeof source !== 'string')
      throw new Error('设备配置格式不正确。');
    if (/[\x00-\x1f]/.test(source)) throw new Error('设备编号不能含控制字符。');
    const id = source.trim();
    if (encoder.encode(id).length > 32) throw new Error('设备编号最多 32 字节。');
    if (role === 'polar' && id && !/^[0-9A-F]{8}$/i.test(id)) throw new Error('Polar 编号应为 8 位十六进制字符。');
    result[`${role}_id`] = role === 'polar' ? id.toUpperCase() : id;
  }
  return result;
}

export function configurationLocked(status) {
  return !status || status.config_locked !== false || status.state !== 'idle';
}

export function encodeRequest(id, op, params) {
  const request = { v: 1, id, op };
  if (params !== undefined) request.params = params;
  const text = JSON.stringify(request);
  if (encoder.encode(text).length > 384) throw new Error('配置内容过长。');
  return encoder.encode(text + '\n');
}

const errors = {
  invalid_config: '设备拒绝了配置，请检查设备编号。',
  capture_busy: 'M5 正在采集或保存数据，不能修改编号。结束采集后再试。',
  revision_conflict: 'M5 配置已被其他连接修改，请重新读取后再保存。',
  storage_unavailable: 'M5 配置存储不可用，未保存。',
  storage_write_failed: 'M5 写入或读回失败，请重新读取配置确认状态。',
  config_corrupt: 'M5 中的配置损坏，需要维护，当前未覆盖原配置。',
  invalid_request: '通信数据不完整，请重新连接。',
};

export function parseResponse(text, id) {
  let message;
  try { message = JSON.parse(text); } catch { return null; }
  if (!message || message.v !== 1 || message.id !== id) return null;
  if (message.ok !== true) throw new Error(errors[message.error] || `M5 返回错误：${message.error || 'unknown'}`);
  return message;
}

// A failed RPC never poisons the queue; callers still receive the original error.
export class RpcClient {
  constructor(transport) {
    this.transport = transport;
    this.nextId = Math.floor(Math.random() * 0x7ffffffe) + 1;
    this.tail = Promise.resolve();
  }
  call(op, params) {
    const run = async () => {
      this.nextId = (this.nextId % 0xfffffffe) + 1;
      const id = this.nextId;
      const reply = await this.transport.exchange(encodeRequest(id, op, params), id);
      if (!reply || reply.v !== 1 || reply.id !== id || reply.ok !== true || !('result' in reply))
        throw new Error('M5 响应格式不正确，请检查固件版本。');
      return reply.result;
    };
    const result = this.tail.then(run);
    this.tail = result.catch(() => {});
    return result;
  }
}

export class LineDecoder {
  constructor(onLine, max = 2048) { this.onLine = onLine; this.max = max; this.line = ''; this.discard = false; this.decoder = new TextDecoder(); }
  push(bytes) {
    for (const character of this.decoder.decode(bytes, { stream: true })) {
      if (character === '\n') {
        if (!this.discard && this.line) this.onLine(this.line);
        this.line = ''; this.discard = false;
      } else if (!this.discard) {
        if (this.line.length >= this.max) { this.line = ''; this.discard = true; }
        else this.line += character;
      }
    }
  }
}
