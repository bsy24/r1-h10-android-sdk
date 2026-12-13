export const UUID = Object.freeze({
  service: 'e0b00001-7a7b-4e84-a71e-313e76b8c001',
  command: 'e0b00002-7a7b-4e84-a71e-313e76b8c001',
  response: 'e0b00003-7a7b-4e84-a71e-313e76b8c001',
});
export const BATTERY_SPEC = Object.freeze({
  capacityMah: 250,
  captureCurrentMa: 125,
  targetSessionMin: 100,
  lowMv: 3650,
  criticalMv: 3450,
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

export function extractSensorId(role, deviceName) {
  if (typeof deviceName !== 'string') return null;
  const name = deviceName.trim();
  if (role === 'polar') {
    const match = /^Polar\s+H10\s+([0-9A-F]{8})$/i.exec(name);
    return match ? match[1].toUpperCase() : null;
  }
  if (role === 'ring') {
    const match = /^RR_(.+)$/.exec(name);
    if (!match) return null;
    const id = match[1].trim();
    if (!id || /[\x00-\x1f]/.test(id) || encoder.encode(id).length > 32) return null;
    return id;
  }
  return null;
}

export function estimateBattery(battery) {
  const mv = Number.isFinite(battery?.millivolts) ? battery.millivolts : null;
  const percent = Number.isFinite(battery?.percent) ? Math.max(0, Math.min(100, Math.round(battery.percent))) : null;
  if (mv === null || percent === null) {
    return {
      valid: false, millivolts: null, percent: null, runtimeMin: null,
      level: 'unknown', enoughForSession: false, label: '电量未知',
      advice: '未取得有效电池电压，请确认供电状态。',
    };
  }
  const runtimeMin = Number.isFinite(battery?.runtime_min)
    ? Math.max(0, Math.round(battery.runtime_min))
    : Math.round((percent * BATTERY_SPEC.capacityMah * 60) / (BATTERY_SPEC.captureCurrentMa * 100));
  const level = ['ok', 'low', 'critical'].includes(battery?.level)
    ? battery.level
    : (mv <= BATTERY_SPEC.criticalMv ? 'critical' : mv <= BATTERY_SPEC.lowMv ? 'low' : 'ok');
  const enoughForSession = level === 'ok' && runtimeMin >= BATTERY_SPEC.targetSessionMin;
  let label, advice;
  if (level === 'critical') {
    label = '极低电 · 禁止采集';
    advice = `预计仅剩约 ${runtimeMin} 分钟，固件已禁止新采集，请立即充电。`;
  } else if (level === 'low') {
    label = '低电预警 · 请先充电';
    advice = `预计可录约 ${runtimeMin} 分钟，明显不足 ${BATTERY_SPEC.targetSessionMin} 分钟场次，请先充电再采集。`;
  } else if (!enoughForSession) {
    label = '电量一般 · 建议补电';
    advice = `预计可录约 ${runtimeMin} 分钟，可能不足 ${BATTERY_SPEC.targetSessionMin} 分钟完整场次；若连续采集建议先充满。`;
  } else {
    label = '电量充足';
    advice = `预计可连续采集约 ${runtimeMin} 分钟，可覆盖 ${BATTERY_SPEC.targetSessionMin} 分钟典型场次（按 250 mAh / 125 mA 参考估算，插电充电时偏高）。`;
  }
  return { valid: true, millivolts: mv, percent, runtimeMin, level, enoughForSession, label, advice };
}

const captureErrors = {
  missing_ids: 'Polar 或戒指编号为空，请先保存两个设备编号',
  battery_critical: '电量极低，固件已拒绝启动采集，请先充电',
  low_battery: '采集中持续欠压（≤ 3.40 V），已自动安全保存为 .partial',
  polar_not_found: '未扫描到对应的 Polar H10',
  ring_not_found: '未扫描到对应的 R1 戒指',
  polar_connect: 'Polar H10 蓝牙连接失败',
  polar_pairing: 'Polar H10 蓝牙加密配对失败',
  polar_id_mismatch: '连到的 Polar H10 名称与保存编号不一致',
  ring_connect: 'R1 戒指蓝牙连接失败',
  ring_id_mismatch: '连到的戒指名称与保存编号不一致',
  mtu_too_small: '传感器 BLE MTU 小于 232，无法开启 200 Hz 推流',
  gatt_subscribe: '传感器 GATT 服务发现或通知订阅失败（请检查两台设备状态后重试）',
  ecg_settings_reply: 'Polar H10 PMD 设置查询无应答',
  fast_clock: '戒指时钟往返查询失败（请确认戒指为采集版固件）',
  m5_imu_start: 'M5 板载 BMI270 启动失败',
  m5_imu_read: 'M5 板载 BMI270 读取异常',
  opening_motion: '校准1未匹配，可重按第 2/3 下重试',
  opening_ring_motion: '校准1中戒指→M5 未匹配，可重按第 2/3 下重试',
  opening_polar_motion: '校准1中 Polar→M5 未匹配，可重按第 2/3 下重试',
  opening_m5_motion: '校准1中 M5 动作过弱或中断，可重按第 2/3 下重试',
  closing_motion: '校准2未匹配，可重按第 4/5 下重试',
  closing_ring_motion: '校准2中戒指→M5 未匹配或斜率超限，可重按第 4/5 下重试',
  closing_polar_motion: '校准2中 Polar→M5 未匹配或斜率超限，可重按第 4/5 下重试',
  closing_m5_motion: '校准2中 M5 动作过弱或中断，可重按第 4/5 下重试',
  sensor_disconnect: '采集中传感器断连，已停止并保留 .partial',
  stream_stalled: '采集中某路数据停流超时，已停止并保留 .partial',
  stop_drain_timeout: '停流排空尾包超时，已保留 .partial',
  ring_sequence_gap: '戒指数据包序号中断，已停止并保留 .partial',
  sd_missing: '未检测到 microSD 卡',
  sd_write: 'microSD 卡写入或校验失败',
  user_ended_incomplete: '用户长按中止了本场采集，已保留 .partial',
};
export function captureErrorMessage(code) {
  if (!code) return '';
  return captureErrors[code] || `固件诊断码：${code}`;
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
