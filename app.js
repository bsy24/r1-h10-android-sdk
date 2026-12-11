import { RpcClient, validateConfig, configurationLocked } from './protocol.js';
import { BleTransport, SerialTransport } from './transport.js';

const $ = id => document.getElementById(id);
let transport = null, client = null, config = null, busy = false, dirty = false, locked = true;
const setMessage = (text, error = false) => { $('message').textContent = text; $('message').classList.toggle('error', error); };

function controls() {
  for (const id of ['connect-ble', 'connect-usb']) { $(id).disabled = busy; $(id).hidden = !!client; }
  $('disconnect').hidden = !client; $('disconnect').disabled = busy;
  for (const id of ['reload', 'identify']) $(id).disabled = busy || !client;
  $('save').disabled = busy || locked || !client || !config || !dirty;
  $('polar-fields').disabled = $('ring-fields').disabled = busy || locked || !client || !config;
  $('connection').textContent = client ? '已连接' : '未连接';
  $('connection').classList.toggle('connected', !!client);
  $('lock-notice').hidden = !client || !locked;
}

function disconnected() {
  client = null; config = null; dirty = false; locked = true;
  $('device-name').textContent = '连接你的 Capsule';
  for (const id of ['battery', 'storage', 'capture-state']) $(id).textContent = '—';
  $('voltage').textContent = '连接后读取电压'; $('firmware').textContent = '固件版本尚未读取';
  $('revision').textContent = '尚未读取配置';
  for (const role of ['polar', 'ring']) { $(role + '-id').value = ''; $(role + '-state').textContent = '未读取'; }
  setMessage('连接已断开。重新连接后可读取 M5 中保存的编号。'); controls();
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
    $(role + '-id').value = config[role + '_id'];
    $(role + '-state').textContent = config[role + '_id'] ? '已设置默认设备' : '尚未设置';
  }
  dirty = false; $('revision').textContent = `已读取 M5 配置 · 版本 ${config.revision}`;
}

async function refreshStatus() {
  locked = true;
  const status = await client.call('status.get');
  locked = configurationLocked(status);
  $('device-name').textContent = status.name;
  $('battery').textContent = status.battery?.percent == null ? '未知' : `约 ${status.battery.percent}%`;
  $('voltage').textContent = status.battery?.millivolts == null ? '未取得有效电池电压' : `${(status.battery.millivolts / 1000).toFixed(3)} V · 充电状态不可读`;
  $('storage').textContent = status.sd === 'ready' ? '已识别' : '未就绪';
  const states = { idle: '待机', configuring: '保存配置', connecting: '连接设备', ready: '双设备已连接', opening: '起始校准', recording: '采集中', closing: '结束校准', aligned: '已对时，继续采集', saving: '保存数据' };
  $('capture-state').textContent = states[status.state] || '未知状态';
  $('firmware').textContent = `固件 ${status.firmware}`;
  $('lock-notice').textContent = locked ? 'M5 当前状态不允许修改编号。结束采集并保存数据后可修改。' : '';
  if (status.config_store !== 'ready') { locked = true; throw new Error('M5 配置存储异常，不能保存设置。'); }
}

async function connect(kind) {
  if (transport) await transport.close();
  transport = kind === 'ble' ? new BleTransport(disconnected) : new SerialTransport(disconnected);
  setMessage('请选择 Capsule，然后等待连接。');
  try {
    await transport.connect();
    client = new RpcClient(transport);
    await refreshStatus();
    renderConfig(await client.call('config.get'));
    setMessage(locked ? '已连接 M5。当前只读，结束采集后可修改编号。' : '已连接并读取 M5。可以设置或更改默认设备编号。');
  } catch (error) { await transport.close(); throw error; }
}

$('connect-ble').onclick = () => run(() => connect('ble'));
$('connect-usb').onclick = () => run(() => connect('usb'));
$('disconnect').onclick = () => run(async () => { await transport?.close(); transport = null; });
$('reload').onclick = () => run(async () => {
  if (dirty && !confirm('重新读取会放弃尚未保存的修改，继续吗？')) return;
  await refreshStatus(); renderConfig(await client.call('config.get')); setMessage('已重新读取 M5 的状态和配置。');
});
$('config-form').addEventListener('input', () => { dirty = true; $('revision').textContent = '有未保存的修改'; controls(); });
$('config-form').onsubmit = event => {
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
};
$('identify').onclick = () => run(async () => { await client.call('identify'); setMessage('已让 M5 发出提示音。'); });

if (!globalThis.isSecureContext) $('compatibility').textContent = '当前页面不是安全来源。蓝牙连接需要 HTTPS，或通过 localhost 打开。';
else if (!navigator.bluetooth) $('compatibility').textContent = '当前浏览器没有 Web Bluetooth。请使用 Windows/安卓 Chrome，PC 可尝试 USB。';
// Status polling does not overwrite unsaved IDs; firmware always guards writes.
setInterval(() => { if (client && !busy) run(refreshStatus); }, 5000);
controls();
