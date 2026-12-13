import { RpcClient, validateConfig, configurationLocked, estimateBattery, captureErrorMessage } from './protocol.js';
import { BleTransport, SerialTransport, pickNearbySensorId } from './transport.js';

const $ = id => document.getElementById(id);
const setText = (id, text) => { const el = $(id); if (el) el.textContent = text; };
const setHidden = (id, hidden) => { const el = $(id); if (el) el.hidden = hidden; };
const setDisabled = (id, disabled) => { const el = $(id); if (el) el.disabled = disabled; };

let transport = null, client = null, config = null, busy = false, dirty = false, locked = true;
const setMessage = (text, error = false) => {
  const el = $('message');
  if (!el) return;
  el.textContent = text;
  el.classList.toggle('error', error);
};

function renderBattery(battery) {
  const info = estimateBattery(battery);
  const tone = !info.valid ? 'unknown' : info.level === 'critical' ? 'critical'
    : info.level === 'low' ? 'low' : info.enoughForSession ? 'ok' : 'warn';
  setText('battery', info.valid ? `约 ${info.percent}%` : '未知');
  setText('battery-runtime', info.valid ? `预计续航约 ${info.runtimeMin} 分钟` : '连接后估算可录时长');
  setText('voltage', info.valid
    ? `${(info.millivolts / 1000).toFixed(3)} V · 充电状态不可读`
    : '未取得有效电池电压');
  setText('battery-advice', info.advice);
  const badge = $('battery-badge');
  if (badge) {
    badge.textContent = info.label;
    badge.className = `battery-badge ${tone}`;
  }
  const bar = $('battery-bar');
  if (bar) {
    bar.style.width = `${info.valid ? info.percent : 0}%`;
    bar.className = `battery-fill ${tone}`;
  }
  const card = $('battery-card');
  if (card) card.dataset.level = tone;
  return info;
}

function controls() {
  for (const id of ['connect-ble', 'connect-usb']) {
    setDisabled(id, busy);
    setHidden(id, !!client);
  }
  setHidden('disconnect', !client);
  setDisabled('disconnect', busy);
  for (const id of ['reload', 'identify', 'check-battery']) setDisabled(id, busy || !client);
  setDisabled('save', busy || locked || !client || !config || !dirty);
  const fieldsDisabled = busy || locked || !client || !config;
  setDisabled('polar-fields', fieldsDisabled);
  setDisabled('ring-fields', fieldsDisabled);
  const canPickBle = !fieldsDisabled && Boolean(globalThis.isSecureContext && navigator.bluetooth);
  setDisabled('pick-polar', !canPickBle);
  setDisabled('pick-ring', !canPickBle);
  const conn = $('connection');
  if (conn) {
    conn.textContent = client ? '已连接' : '未连接';
    conn.classList.toggle('connected', !!client);
  }
  setHidden('lock-notice', !client || !locked);
}

function disconnected() {
  client = null; config = null; dirty = false; locked = true;
  setText('device-name', '连接你的 Capsule');
  for (const id of ['battery', 'storage', 'capture-state']) setText(id, '—');
  setText('battery-runtime', '连接后估算可录时长');
  setText('battery-advice', '连接 M5 后查看电量、电压与预计可连续采集时长。');
  const badge = $('battery-badge');
  if (badge) { badge.textContent = '未读取'; badge.className = 'battery-badge unknown'; }
  const bar = $('battery-bar');
  if (bar) { bar.style.width = '0%'; bar.className = 'battery-fill unknown'; }
  const card = $('battery-card');
  if (card) delete card.dataset.level;
  setText('voltage', '连接后读取电压');
  setText('firmware', '固件版本尚未读取');
  setText('capture-detail', '');
  setHidden('capture-detail', true);
  setText('revision', '尚未读取配置');
  for (const role of ['polar', 'ring']) {
    const input = $(role + '-id');
    if (input) input.value = '';
    setText(role + '-state', '未读取');
  }
  setMessage('连接已断开。重新连接后可读取 M5 电量与已保存的编号。');
  controls();
}

async function run(action) {
  if (busy) return;
  busy = true; controls();
  try { await action(); } catch (error) { setMessage(error.message || String(error), true); }
  finally { busy = false; controls(); }
}

function renderConfig(value) {
  config = validateConfig(value);
  for (const role of ['polar', 'ring']) {
    const input = $(role + '-id');
    if (input) input.value = config[role + '_id'];
    setText(role + '-state', config[role + '_id'] ? '已设置默认设备' : '尚未设置');
  }
  dirty = false;
  setText('revision', `已读取 M5 配置 · 版本 ${config.revision}`);
}

async function refreshStatus() {
  locked = true;
  const status = await client.call('status.get');
  locked = configurationLocked(status);
  setText('device-name', status.name);
  const batt = renderBattery(status.battery);
  setText('storage', status.sd === 'ready' ? '已识别' : '未就绪');
  const states = {
    idle: '待机', configuring: '保存配置', connecting: '配对连接中', ready: '配对成功',
    opening: '校准1中', recording: '正式采集中', closing: '校准2中', aligned: '已对时，继续采集', saving: '保存数据',
  };
  const stageHints = {
    idle: '红光常亮待机（低电红慢闪）· 按第 1 下开机键开始配对',
    connecting: '红光快闪 · 正在搜索并连接 Polar 与戒指',
    ready: '黄光常亮 · 按第 2 下开机键开始校准1',
    opening: '黄光闪烁 · 校准1抖动完成后按第 3 下开机键',
    recording: '蓝光常亮 · 正式采集中，结束前按第 4 下开始校准2',
    closing: '蓝光闪烁 · 校准2抖动完成后按第 5 下保存（1 分钟未按自动回蓝光常亮）',
    saving: '红光快闪 · 正在停流写卡校验，完毕回红光常亮',
  };
  setText('capture-state', states[status.state] || '未知状态');
  setText('firmware', `固件 ${status.firmware}`);
  if (status.capture_supported === true) {
    setText('firmware-mode', '独立采集固件 · 5 次短按流程');
  }
  const details = [];
  if (stageHints[status.state]) details.push(stageHints[status.state]);
  const errMsg = captureErrorMessage(status.capture_error);
  if (errMsg) details.push(errMsg);
  if (Array.isArray(status.samples) && status.samples.some(n => Number(n) > 0)) {
    const [ecg = 0, acc = 0, imu = 0, ppg = 0, m5] = status.samples;
    const base = `样本 ECG ${ecg} · ACC ${acc} · IMU ${imu} · PPG ${ppg}`;
    details.push(m5 !== undefined ? `${base} · M5 ${m5}` : base);
  }
  const detailText = details.join(' ｜ ');
  setText('capture-detail', detailText);
  setHidden('capture-detail', !detailText);
  setText('lock-notice', locked ? 'M5 当前状态不允许修改编号。结束采集并保存数据后可修改。' : '');
  if (status.config_store !== 'ready') { locked = true; throw new Error('M5 配置存储异常，不能保存设置。'); }
  return { status, batt };
}

async function connect(kind) {
  if (transport) await transport.close();
  transport = kind === 'ble' ? new BleTransport(disconnected) : new SerialTransport(disconnected);
  setMessage('请选择 Capsule，然后等待连接。');
  try {
    await transport.connect();
    client = new RpcClient(transport);
    const { batt } = await refreshStatus();
    renderConfig(await client.call('config.get'));
    if (locked) {
      setMessage('已连接 M5。当前只读，结束采集后可修改编号。');
    } else if (batt.valid && (batt.level === 'critical' || batt.level === 'low')) {
      setMessage(`已连接 M5（${batt.label}，预计续航约 ${batt.runtimeMin} 分钟），建议先充电后再采集。`, true);
    } else {
      setMessage('已连接并读取 M5 状态、电量与默认编号。');
    }
  } catch (error) { await transport.close(); throw error; }
}

async function pickSensor(role) {
  setMessage(role === 'polar' ? '请在浏览器蓝牙弹窗中选择 Polar H10…' : '请在浏览器蓝牙弹窗中选择 R1 戒指（RR_ 开头）…');
  try {
    const picked = await pickNearbySensorId(role);
    const input = $(role + '-id');
    if (input) input.value = picked.id;
    dirty = true;
    setText('revision', '有未保存的修改');
    setMessage(`已识别 ${picked.name}，填入编号 ${picked.id}；请点击“保存到 M5”。`);
  } catch (error) {
    if (error?.name === 'NotFoundError') setMessage('已取消选择设备，也可直接手动输入编号。');
    else throw error;
  }
}

$('connect-ble')?.addEventListener('click', () => run(() => connect('ble')));
$('connect-usb')?.addEventListener('click', () => run(() => connect('usb')));
$('disconnect')?.addEventListener('click', () => run(async () => { await transport?.close(); transport = null; }));
$('check-battery')?.addEventListener('click', () => run(async () => {
  const { batt } = await refreshStatus();
  if (batt.valid) {
    setMessage(`已刷新电量：约 ${batt.percent}%（${(batt.millivolts / 1000).toFixed(3)} V），预计续航约 ${batt.runtimeMin} 分钟（${batt.label}）。`,
      batt.level === 'critical' || batt.level === 'low');
  } else {
    setMessage('已刷新状态，但未取得有效电池电压。', true);
  }
}));
$('reload')?.addEventListener('click', () => run(async () => {
  if (dirty && !confirm('重新读取会放弃尚未保存的修改，继续吗？')) return;
  await refreshStatus(); renderConfig(await client.call('config.get')); setMessage('已重新读取 M5 的状态、电量和配置。');
}));
$('pick-polar')?.addEventListener('click', () => run(() => pickSensor('polar')));
$('pick-ring')?.addEventListener('click', () => run(() => pickSensor('ring')));
$('config-form')?.addEventListener('input', () => { dirty = true; setText('revision', '有未保存的修改'); controls(); });
$('config-form')?.addEventListener('submit', event => {
  event.preventDefault();
  run(async () => {
    const validated = validateConfig({ revision: config.revision, polar_id: $('polar-id').value, ring_id: $('ring-id').value });
    // Firmware's atomic lease closes the race with a physical capture button.
    await refreshStatus();
    if (locked) throw new Error('M5 正在采集或保存数据，不能修改编号。');
    setMessage('正在保存并读回确认…');
    const saved = await client.call('config.set', validated);
    const verified = await client.call('config.get');
    const expected = { ...validated, revision: validated.revision + 1 };
    if (JSON.stringify(validateConfig(saved)) !== JSON.stringify(validateConfig(verified)) ||
        JSON.stringify(validateConfig(verified)) !== JSON.stringify(expected))
      throw new Error('保存后的配置发生变化，请重新读取确认。');
    renderConfig(verified); setMessage('已保存到 M5，并读回确认。默认设备编号已更新。');
  });
});
$('identify')?.addEventListener('click', () => run(async () => { await client.call('identify'); setMessage('已让 M5 发出提示音。'); }));

if (!globalThis.isSecureContext) setText('compatibility', '当前页面不是安全来源。手机/电脑蓝牙连接需要 HTTPS，或通过 localhost 打开。');
else if (!navigator.bluetooth) setText('compatibility', '当前浏览器没有 Web Bluetooth。请使用 Windows/安卓 Chrome，PC 也可直接用 USB。');
if ('serviceWorker' in navigator && globalThis.isSecureContext) {
  navigator.serviceWorker.register('./sw.js').catch(() => {});
}
// Status polling does not overwrite unsaved IDs; firmware always guards writes.
setInterval(() => { if (client && !busy) run(refreshStatus); }, 5000);
controls();
