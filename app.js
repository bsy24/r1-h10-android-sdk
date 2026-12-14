import {
  RpcClient, validateConfig, configurationLocked,
  estimateBattery, captureErrorMessage, formatCapsuleId, parseRingBattery,
} from './protocol.js';
import {
  BleTransport, SerialTransport, pickNearbySensorId,
  listAuthorizedCapsules, readRingBatteryDirect,
} from './transport.js';

const $ = id => document.getElementById(id);
const setText = (id, text) => { const el = $(id); if (el) el.textContent = text; };
const setHidden = (id, hidden) => { const el = $(id); if (el) el.hidden = hidden; };
const setDisabled = (id, disabled) => { const el = $(id); if (el) el.disabled = disabled; };

const STATE_LABELS = {
  idle: '待机', configuring: '保存配置', connecting: '配对连接中', ready: '配对成功',
  opening: '校准1中', recording: '正式采集中', closing: '校准2中', aligned: '已对时，继续采集', saving: '保存数据',
};
const STAGE_HINTS = {
  idle: '红光常亮待机（低电红慢闪）· 按第 1 下开机键开始配对',
  connecting: '红光快闪 · 正在搜索并连接 Polar 与戒指',
  ready: '黄光常亮 · 按第 2 下开机键开始校准1',
  opening: '黄光闪烁 · 校准1抖动完成后按第 3 下开机键',
  recording: '蓝光常亮 · 正式采集中，结束前按第 4 下开始校准2',
  closing: '蓝光闪烁 · 校准2抖动完成后按第 5 下保存（1 分钟未按自动回蓝光常亮）',
  saving: '红光快闪 · 正在停流写卡校验，完毕回红光常亮',
};

const sessions = new Map(); // key -> session object
let selectedKey = null;
let globalBusy = false;
let dirty = false;
let usbCounter = 0;
let supportsGetDevices = false;

const setMessage = (text, error = false) => {
  const el = $('message');
  if (!el) return;
  el.textContent = text;
  el.classList.toggle('error', error);
};

function getSelectedSession() {
  return selectedKey ? sessions.get(selectedKey) || null : null;
}

function connectedSessions() {
  return [...sessions.values()].filter(s => s.connected);
}

function anyOfflineBleSessions() {
  return [...sessions.values()].some(s => s.kind === 'ble' && !s.connected && s.device);
}

function capsuleIdOf(session) {
  return formatCapsuleId(session?.status?.name || session?.device?.name || session?.fallbackName || '');
}

function isSessionLocked(session) {
  if (!session || !session.connected || !session.status) return true;
  if (session.status.config_store !== 'ready') return true;
  return configurationLocked(session.status);
}

function batteryTone(info) {
  return !info.valid ? 'unknown' : info.level === 'critical' ? 'critical'
    : info.level === 'low' ? 'low' : info.enoughForSession ? 'ok' : 'warn';
}

function makeEl(tag, className, text) {
  const el = document.createElement(tag);
  if (className) el.className = className;
  if (text !== undefined) el.textContent = text;
  return el;
}

function renderFleetTable() {
  const tbody = $('fleet-tbody');
  if (!tbody) return;
  const list = [...sessions.values()];
  const online = list.filter(s => s.connected).length;

  setText('fleet-count', `${online} 台在线`);
  setText('fleet-summary', list.length
    ? `当前已连接 ${online} 台 M5（列表共 ${list.length} 台）。点击任意行切换下方单机详情与 Polar / 戒指配对目标。`
    : '当前已连接 0 台 M5。点击任意行可切换下方单机详情与 Polar / 戒指配对目标。');

  const conn = $('connection');
  if (conn) {
    conn.textContent = online > 0 ? `已连接 ${online} 台` : '未连接';
    conn.classList.toggle('connected', online > 0);
  }

  tbody.textContent = '';
  if (!list.length) {
    const tr = makeEl('tr', 'empty-row');
    const td = makeEl('td', '', '尚未连接 M5。点击上方「蓝牙添加 M5」加入设备后，将在此同时展示所有 M5 与对应戒指的电量。');
    td.colSpan = 7;
    tr.appendChild(td);
    tbody.appendChild(tr);
    return;
  }

  for (const s of list) {
    const idInfo = capsuleIdOf(s);
    const batt = estimateBattery(s.status?.battery);
    const m5Tone = batteryTone(batt);
    const polarId = s.config?.polar_id || '';
    const ringId = s.config?.ring_id || '';
    const ringBatt = parseRingBattery(s.status, s.localRingBattery, ringId);
    const isSel = s.key === selectedKey;

    const tr = makeEl('tr', `fleet-row${isSel ? ' is-selected' : ''}${s.connected ? '' : ' is-offline'}`);
    tr.dataset.key = s.key;
    tr.addEventListener('click', event => {
      if (event.target.closest('button')) return;
      selectSession(s.key);
    });

    // Col 1: Full 12-char M5 ID
    const tdId = document.createElement('td');
    const idMain = makeEl('div', 'cell-main');
    idMain.appendChild(makeEl('span', 'mono-id', idInfo.id));
    idMain.appendChild(makeEl('span', 'chip', s.kind === 'ble' ? 'BLE' : 'USB'));
    if (isSel) idMain.appendChild(makeEl('span', 'chip selected', '当前'));
    if (!idInfo.full && s.status?.name) idMain.appendChild(makeEl('span', 'chip legacy', '旧固件6位'));
    if (!s.connected) idMain.appendChild(makeEl('span', 'chip offline', '已断开'));
    tdId.appendChild(idMain);
    tdId.appendChild(makeEl('div', 'cell-sub', idInfo.colonId ? `${idInfo.displayName} (${idInfo.colonId})` : idInfo.displayName));
    tr.appendChild(tdId);

    // Col 2: M5 Battery
    const tdBatt = document.createElement('td');
    const bMain = makeEl('div', 'cell-main');
    bMain.appendChild(makeEl('span', `batt-pill ${m5Tone}`, batt.valid ? `${batt.percent}%` : '未知'));
    tdBatt.appendChild(bMain);
    tdBatt.appendChild(makeEl('div', 'cell-sub', batt.valid
      ? `${(batt.millivolts / 1000).toFixed(2)} V · 约 ${batt.runtimeMin} 分`
      : (s.connected ? '未读到有效电压' : '断开前无数据')));
    tr.appendChild(tdBatt);

    // Col 3: Paired Polar
    const tdPolar = document.createElement('td');
    tdPolar.appendChild(makeEl('span', polarId ? 'mono-id' : 'cell-sub', polarId || '未设置'));
    tr.appendChild(tdPolar);

    // Col 4: Paired Ring
    const tdRing = document.createElement('td');
    tdRing.appendChild(makeEl('span', ringId ? 'mono-id' : 'cell-sub', ringId ? `RR_${ringId}` : '未设置'));
    tr.appendChild(tdRing);

    // Col 5: Ring Battery
    const tdRingBatt = document.createElement('td');
    const rbMain = makeEl('div', 'cell-main');
    rbMain.appendChild(makeEl('span', `batt-pill ${ringBatt.tone}`, ringBatt.label));
    if (s.connected && ringId) {
      const btnProbe = makeEl('button', 'mini-btn', ringBatt.supported ? '测电量' : '网页直读');
      btnProbe.type = 'button';
      btnProbe.disabled = s.busy || globalBusy || (!ringBatt.supported && !(globalThis.isSecureContext && navigator.bluetooth));
      btnProbe.addEventListener('click', () => probeRingForSession(s));
      rbMain.appendChild(btnProbe);
    }
    tdRingBatt.appendChild(rbMain);
    tdRingBatt.appendChild(makeEl('div', 'cell-sub', ringBatt.detail));
    tr.appendChild(tdRingBatt);

    // Col 6: State / SD
    const tdState = document.createElement('td');
    const stText = s.connected ? (STATE_LABELS[s.status?.state] || '未知') : '已断开';
    const sdText = s.status?.sd === 'ready' ? 'SD 正常' : (s.status ? 'SD 未就绪' : '—');
    tdState.appendChild(makeEl('div', 'cell-main', stText));
    tdState.appendChild(makeEl('div', 'cell-sub', `${sdText}${s.status?.firmware ? ` · ${s.status.firmware}` : ''}`));
    tr.appendChild(tdState);

    // Col 7: Actions
    const tdAct = document.createElement('td');
    const actBox = makeEl('div', 'row-actions');

    const btnSel = makeEl('button', 'mini-btn', isSel ? '配对中' : '配置');
    btnSel.type = 'button';
    btnSel.addEventListener('click', () => {
      if (selectSession(s.key)) {
        $('config-section')?.scrollIntoView({ behavior: 'smooth', block: 'nearest' });
      }
    });
    actBox.appendChild(btnSel);

    if (s.connected) {
      const btnBeep = makeEl('button', 'mini-btn subtle', '响一声');
      btnBeep.type = 'button';
      btnBeep.disabled = s.busy || globalBusy;
      btnBeep.addEventListener('click', () => identifySession(s));
      actBox.appendChild(btnBeep);

      const btnDisc = makeEl('button', 'mini-btn danger', '断开');
      btnDisc.type = 'button';
      btnDisc.disabled = s.busy || globalBusy;
      btnDisc.addEventListener('click', () => disconnectSession(s));
      actBox.appendChild(btnDisc);
    } else {
      if (s.kind === 'ble' && s.device) {
        const btnRe = makeEl('button', 'mini-btn', '重连');
        btnRe.type = 'button';
        btnRe.disabled = s.busy || globalBusy;
        btnRe.addEventListener('click', () => reconnectBleSession(s));
        actBox.appendChild(btnRe);
      }
      const btnRm = makeEl('button', 'mini-btn subtle', '移除');
      btnRm.type = 'button';
      btnRm.addEventListener('click', () => removeSession(s.key));
      actBox.appendChild(btnRm);
    }

    tdAct.appendChild(actBox);
    tr.appendChild(tdAct);
    tbody.appendChild(tr);
  }
}

function renderSelectedBattery(battery) {
  const info = estimateBattery(battery);
  const tone = batteryTone(info);
  setText('battery', info.valid ? `约 ${info.percent}%` : '未知');
  setText('battery-runtime', info.valid ? `预计续航约 ${info.runtimeMin} 分钟` : '连接后估算可录时长');
  setText('voltage', info.valid
    ? `${(info.millivolts / 1000).toFixed(3)} V · 充电状态不可读`
    : '未取得有效电池电压');
  setText('battery-advice', info.advice);
  const badge = $('battery-badge');
  if (badge) { badge.textContent = info.label; badge.className = `battery-badge ${tone}`; }
  const bar = $('battery-bar');
  if (bar) { bar.style.width = `${info.valid ? info.percent : 0}%`; bar.className = `battery-fill ${tone}`; }
  const card = $('battery-card');
  if (card) card.dataset.level = tone;
  return info;
}

function renderSelectedRingBattery(session) {
  const ringId = session?.config?.ring_id || '';
  const rb = parseRingBattery(session?.status, session?.localRingBattery, ringId);
  setText('ring-battery', rb.valid ? `${rb.percent}%` : '—');
  setText('ring-battery-target', ringId ? `目标戒指：RR_${ringId}` : '尚未指定戒指');
  setText('ring-battery-detail', rb.detail);
  const badge = $('ring-battery-badge');
  if (badge) { badge.textContent = rb.label; badge.className = `battery-badge ${rb.tone}`; }
  const bar = $('ring-battery-bar');
  if (bar) { bar.style.width = `${rb.valid ? rb.percent : 0}%`; bar.className = `battery-fill ${rb.tone}`; }
  const card = $('ring-battery-card');
  if (card) card.dataset.level = rb.tone;
  const btn = $('check-ring-battery');
  if (btn) btn.textContent = rb.supported ? '刷新戒指电量' : '网页直读戒指';
  return rb;
}

function renderSelectedConfigInputs(session, forceResetInputs = false) {
  if (!session || !session.config) {
    setText('revision', '尚未读取配置');
    for (const role of ['polar', 'ring']) {
      const input = $(role + '-id');
      if (input) input.value = '';
      setText(role + '-state', '未读取');
    }
    dirty = false;
    return;
  }
  if (!dirty || forceResetInputs) {
    for (const role of ['polar', 'ring']) {
      const input = $(role + '-id');
      if (input) input.value = session.config[role + '_id'];
      setText(role + '-state', session.config[role + '_id'] ? '已设置默认设备' : '尚未设置');
    }
    dirty = false;
    setText('revision', `已读取配置 · 版本 ${session.config.revision}`);
  }
}

function renderSelectedDetail(forceResetInputs = false) {
  const s = getSelectedSession();
  if (!s) {
    setText('device-name', '请先连接并选中一台 Capsule');
    setText('selected-id-meta', '连接 M5 后显示完整 12 位编号、连接通道与单机操作。');
    setText('config-title', '指定单台 M5 的 Polar 与戒指编号');
    for (const id of ['battery', 'ring-battery', 'storage', 'capture-state']) setText(id, '—');
    setText('battery-runtime', '连接后估算可录时长');
    setText('battery-advice', '连接 M5 后查看电量、电压与预计可连续采集时长。');
    setText('voltage', '连接后读取电压');
    setText('ring-battery-target', '尚未指定戒指');
    setText('ring-battery-detail', '0.3.9+ 固件由 M5 自动探测上报；旧固件可点下方按钮网页直读。');
    for (const id of ['battery-badge', 'ring-battery-badge']) {
      const b = $(id); if (b) { b.textContent = '未读取'; b.className = 'battery-badge unknown'; }
    }
    for (const id of ['battery-bar', 'ring-battery-bar']) {
      const bar = $(id); if (bar) { bar.style.width = '0%'; bar.className = 'battery-fill unknown'; }
    }
    for (const id of ['battery-card', 'ring-battery-card']) {
      const card = $(id); if (card) delete card.dataset.level;
    }
    setText('firmware', '固件版本尚未读取');
    setText('capture-detail', '');
    setHidden('capture-detail', true);
    renderSelectedConfigInputs(null, true);
    return;
  }

  const idInfo = capsuleIdOf(s);
  setText('device-name', idInfo.displayName);
  const channelText = s.kind === 'ble' ? '蓝牙 BLE' : 'USB 串口';
  const idHint = idInfo.full
    ? `完整 12 位编号：${idInfo.id}（${idInfo.colonId}）· ${channelText}${s.connected ? '' : ' · 已断开'}`
    : `当前固件仅上报 ${idInfo.id.length} 位编号（${idInfo.id}），刷入 0.3.9+ 固件后显示完整 12 位 · ${channelText}`;
  setText('selected-id-meta', idHint);
  setText('config-title', `为 ${idInfo.id} 指定 Polar 与戒指编号`);

  if (s.status) {
    renderSelectedBattery(s.status.battery);
    renderSelectedRingBattery(s);
    setText('storage', s.status.sd === 'ready' ? '已识别' : '未就绪');
    setText('capture-state', s.connected ? (STATE_LABELS[s.status.state] || '未知状态') : '已断开');
    setText('firmware', `固件 ${s.status.firmware || '未知'}`);
    if (s.status.capture_supported === true) {
      setText('firmware-mode', '独立采集固件 · 多机总览 + 5 次短按流程');
    }
    const details = [];
    if (s.connected && STAGE_HINTS[s.status.state]) details.push(STAGE_HINTS[s.status.state]);
    const errMsg = captureErrorMessage(s.status.capture_error);
    if (errMsg) details.push(errMsg);
    if (Array.isArray(s.status.samples) && s.status.samples.some(n => Number(n) > 0)) {
      const [ecg = 0, acc = 0, imu = 0, ppg = 0, m5] = s.status.samples;
      const base = `样本 ECG ${ecg} · ACC ${acc} · IMU ${imu} · PPG ${ppg}`;
      details.push(m5 !== undefined ? `${base} · M5 ${m5}` : base);
    }
    const detailText = details.join(' ｜ ');
    setText('capture-detail', detailText);
    setHidden('capture-detail', !detailText);
    const locked = isSessionLocked(s);
    setText('lock-notice', locked
      ? (!s.connected ? '当前 M5 已断开，重连后可修改编号。'
        : s.status.config_store !== 'ready' ? 'M5 配置存储异常，不能保存设置。'
          : 'M5 当前状态不允许修改编号。结束采集并保存数据后可修改。')
      : '');
  }
  renderSelectedConfigInputs(s, forceResetInputs);
}

function updateControls() {
  const online = connectedSessions().length;
  const s = getSelectedSession();
  const sConnected = Boolean(s && s.connected);
  const sBusy = Boolean(globalBusy || s?.busy);
  const locked = isSessionLocked(s);
  const canBle = Boolean(globalThis.isSecureContext && navigator.bluetooth);

  setDisabled('connect-ble', globalBusy);
  setDisabled('connect-usb', globalBusy);
  const showAutoBtn = supportsGetDevices || anyOfflineBleSessions();
  setHidden('connect-all-ble', !showAutoBtn);
  setDisabled('connect-all-ble', globalBusy || !canBle);
  setDisabled('refresh-all', globalBusy || online === 0);
  setHidden('disconnect-all', online === 0);
  setDisabled('disconnect-all', globalBusy);

  setHidden('disconnect', !sConnected);
  setDisabled('disconnect', sBusy);
  for (const id of ['reload', 'identify', 'check-battery']) setDisabled(id, sBusy || !sConnected);
  const ringId = s?.config?.ring_id || '';
  const ringSupported = Boolean(s?.status && (s.status.ring_bat || s.status.ring_battery));
  setDisabled('check-ring-battery', sBusy || !sConnected || !ringId || (!ringSupported && !canBle));

  const fieldsDisabled = sBusy || locked || !sConnected || !s?.config;
  setDisabled('polar-fields', fieldsDisabled);
  setDisabled('ring-fields', fieldsDisabled);
  setDisabled('save', fieldsDisabled || !dirty);
  setDisabled('pick-polar', fieldsDisabled || !canBle);
  setDisabled('pick-ring', fieldsDisabled || !canBle);
  setHidden('lock-notice', !s || !locked);
}

function renderAll(forceResetInputs = false) {
  renderFleetTable();
  renderSelectedDetail(forceResetInputs);
  updateControls();
}

function selectSession(key) {
  if (key === selectedKey) return true;
  if (dirty && !confirm('当前选中的 M5 有未保存的编号修改，切换设备将放弃修改，继续吗？')) return false;
  selectedKey = key;
  dirty = false;
  renderAll(true);
  return true;
}

function removeSession(key) {
  const s = sessions.get(key);
  if (!s || s.connected) return;
  sessions.delete(key);
  if (selectedKey === key) {
    const next = connectedSessions()[0] || [...sessions.values()][0] || null;
    selectedKey = next ? next.key : null;
    dirty = false;
  }
  renderAll(true);
}

async function refreshSessionStatus(session, { alsoConfig = false, autoProbeRing = false } = {}) {
  if (!session.connected || !session.client) return null;
  const status = await session.client.call('status.get');
  session.status = status;
  if (alsoConfig || !session.config) {
    session.config = validateConfig(await session.client.call('config.get'));
  }
  if (session.localRingBattery && session.localRingBattery.ringId !== session.config?.ring_id) {
    session.localRingBattery = null;
  }
  if (autoProbeRing && !session.ringProbeAutoTriggered && status.state === 'idle' &&
      (status.ring_bat || status.ring_battery) && session.config?.ring_id) {
    const rb = parseRingBattery(status, null, session.config.ring_id);
    if (rb.state === 'idle') {
      session.ringProbeAutoTriggered = true;
      session.client.call('ring.battery').catch(() => {});
    }
  }
  return status;
}

function makeDisconnectHandler(session) {
  return () => {
    if (!session.connected) return;
    session.connected = false;
    session.busy = false;
    const idInfo = capsuleIdOf(session);
    if (session.kind === 'usb') {
      sessions.delete(session.key);
      if (selectedKey === session.key) {
        const next = connectedSessions()[0] || [...sessions.values()][0] || null;
        selectedKey = next ? next.key : null;
        dirty = false;
      }
    } else if (selectedKey === session.key) {
      dirty = false;
    }
    setMessage(`${idInfo.displayName} 已断开连接。其余已连 M5 不受影响。`);
    renderAll(selectedKey === session.key || !selectedKey);
  };
}

async function attachBleDevice(device) {
  const existing = device?.id ? sessions.get(`ble:${device.id}`) : null;
  if (existing && existing.connected) {
    selectSession(existing.key);
    await refreshSessionStatus(existing, { alsoConfig: true });
    renderAll(true);
    setMessage(`${capsuleIdOf(existing).displayName} 已在连接列表中，已为您选中并刷新。`);
    return existing;
  }

  const key = device?.id ? `ble:${device.id}` : `ble:${Date.now()}-${Math.random().toString(36).slice(2, 7)}`;
  const session = existing || {
    key,
    kind: 'ble',
    device,
    fallbackName: device?.name || 'Capsule',
    transport: null,
    client: null,
    connected: false,
    busy: true,
    status: null,
    config: null,
    localRingBattery: null,
    ringProbeAutoTriggered: false,
  };
  session.device = device;
  session.busy = true;
  session.ringProbeAutoTriggered = false;
  const transport = new BleTransport(makeDisconnectHandler(session), device);
  session.transport = transport;
  try {
    await transport.connect();
    // Resolve final key after requestDevice() populates transport.device.
    session.device = transport.device;
    const finalKey = transport.device?.id ? `ble:${transport.device.id}` : session.key;
    if (finalKey !== session.key && sessions.has(finalKey)) {
      const dup = sessions.get(finalKey);
      if (dup.connected) {
        await transport.close();
        selectSession(dup.key);
        setMessage(`${capsuleIdOf(dup).displayName} 已在连接列表中。`);
        return dup;
      }
      sessions.delete(finalKey);
    }
    session.key = finalKey;
    session.client = new RpcClient(transport);
    session.connected = true;
    sessions.set(session.key, session);
    if (!selectedKey || !dirty) selectedKey = session.key;

    await refreshSessionStatus(session, { alsoConfig: true, autoProbeRing: true });
    // Deduplicate if same physical Capsule name was previously tracked offline under another key.
    for (const [k, other] of sessions.entries()) {
      if (k !== session.key && !other.connected && other.status?.name && other.status.name === session.status?.name) {
        sessions.delete(k);
      }
    }
    session.busy = false;
    renderAll(selectedKey === session.key);
    return session;
  } catch (error) {
    session.busy = false;
    session.connected = false;
    try { await transport.close(); } catch {}
    renderAll(false);
    throw error;
  }
}

async function addBleCapsule() {
  if (globalBusy) return;
  globalBusy = true; updateControls();
  setMessage('请在浏览器蓝牙弹窗中选择一台 Capsule（可重复点击「蓝牙添加 M5」添加多台）…');
  try {
    const session = await attachBleDevice(null);
    const idInfo = capsuleIdOf(session);
    const batt = estimateBattery(session.status?.battery);
    const count = connectedSessions().length;
    if (isSessionLocked(session)) {
      setMessage(`已加入 ${idInfo.displayName}（共 ${count} 台在线）。该机正在采集中，编号只读。`);
    } else if (batt.valid && (batt.level === 'critical' || batt.level === 'low')) {
      setMessage(`已加入 ${idInfo.displayName}（${batt.label}，约 ${batt.runtimeMin} 分钟），共 ${count} 台在线，建议先充电。`, true);
    } else {
      setMessage(`已加入 ${idInfo.displayName}（共 ${count} 台在线）。可继续点「蓝牙添加 M5」同时连接其余板子。`);
    }
  } catch (error) {
    if (error?.name === 'NotFoundError') setMessage('已取消添加蓝牙设备。');
    else setMessage(error.message || String(error), true);
  } finally {
    globalBusy = false;
    renderAll(false);
  }
}

async function connectAllAuthorizedBle() {
  if (globalBusy) return;
  globalBusy = true; updateControls();
  try {
    const candidates = new Map();
    for (const s of sessions.values()) {
      if (s.kind === 'ble' && !s.connected && s.device) candidates.set(s.device.id || s.key, s.device);
    }
    for (const dev of await listAuthorizedCapsules()) {
      const k = dev.id ? `ble:${dev.id}` : '';
      if (k && sessions.get(k)?.connected) continue;
      candidates.set(dev.id || dev.name || Math.random().toString(), dev);
    }
    const list = [...candidates.values()];
    if (!list.length) {
      setMessage('暂无未连接的已授权 M5。请点「蓝牙添加 M5」逐台授权加入（支持同时在线）。');
      return;
    }
    setMessage(`正在并发重连 ${list.length} 台已授权 M5…`);
    const results = await Promise.allSettled(list.map(dev => attachBleDevice(dev)));
    const okCount = results.filter(r => r.status === 'fulfilled').length;
    const failCount = results.length - okCount;
    setMessage(okCount > 0
      ? `已并发连回 ${okCount} 台 M5${failCount ? `（另有 ${failCount} 台未在附近或未开机）` : ''}，当前共 ${connectedSessions().length} 台在线。`
      : `尝试重连 ${list.length} 台已授权 M5 均未成功，请确认设备已开机且在蓝牙范围内。`, okCount === 0);
  } finally {
    globalBusy = false;
    renderAll(false);
  }
}

async function addUsbCapsule() {
  if (globalBusy) return;
  globalBusy = true; updateControls();
  setMessage('请选择 USB 串口对应的 Capsule…');
  const key = `usb:${++usbCounter}`;
  const session = {
    key,
    kind: 'usb',
    device: null,
    fallbackName: `Capsule · USB #${usbCounter}`,
    transport: null,
    client: null,
    connected: false,
    busy: true,
    status: null,
    config: null,
    localRingBattery: null,
    ringProbeAutoTriggered: false,
  };
  const transport = new SerialTransport(makeDisconnectHandler(session));
  session.transport = transport;
  try {
    await transport.connect();
    session.client = new RpcClient(transport);
    session.connected = true;
    sessions.set(key, session);
    if (!selectedKey || !dirty) selectedKey = key;
    await refreshSessionStatus(session, { alsoConfig: true, autoProbeRing: true });
    session.busy = false;
    renderAll(selectedKey === key);
    setMessage(`已通过 USB 加入 ${capsuleIdOf(session).displayName}（当前共 ${connectedSessions().length} 台在线）。`);
  } catch (error) {
    session.busy = false;
    session.connected = false;
    sessions.delete(key);
    try { await transport.close(); } catch {}
    if (error?.name === 'NotFoundError') setMessage('已取消选择 USB 串口。');
    else setMessage(error.message || String(error), true);
  } finally {
    globalBusy = false;
    renderAll(false);
  }
}

async function reconnectBleSession(session) {
  if (session.busy || globalBusy || !session.device) return;
  setMessage(`正在重连 ${capsuleIdOf(session).displayName}…`);
  try {
    await attachBleDevice(session.device);
    setMessage(`已重新连接 ${capsuleIdOf(session).displayName}。`);
  } catch (error) {
    setMessage(`${capsuleIdOf(session).displayName} 重连失败：${error.message || error}`, true);
  }
}

async function disconnectSession(session) {
  if (!session || session.busy) return;
  session.busy = true; updateControls();
  try { await session.transport?.close(); } finally { session.busy = false; renderAll(false); }
}

async function disconnectAllSessions() {
  if (globalBusy) return;
  globalBusy = true; updateControls();
  try {
    await Promise.allSettled(connectedSessions().map(s => s.transport?.close()));
    setMessage('已断开所有 M5 连接。');
  } finally {
    globalBusy = false;
    renderAll(true);
  }
}

async function probeRingForSession(session) {
  if (!session?.connected || session.busy) return;
  const ringId = session.config?.ring_id || '';
  if (!ringId) { setMessage(`${capsuleIdOf(session).id} 尚未设置配对戒指编号。`, true); return; }

  const supportsM5Probe = Boolean(session.status && (session.status.ring_bat || session.status.ring_battery));
  session.busy = true; renderAll(false);
  try {
    if (supportsM5Probe) {
      const res = await session.client.call('ring.battery');
      await refreshSessionStatus(session);
      if (res?.probing) {
        setMessage(`已通知 ${capsuleIdOf(session).id} 探测戒指 RR_${ringId} 电量，约 2–5 秒自动更新…`);
        setTimeout(() => { if (session.connected && !session.busy) pollSingleSession(session); }, 2200);
        setTimeout(() => { if (session.connected && !session.busy) pollSingleSession(session); }, 5200);
      } else {
        const rb = parseRingBattery(session.status, session.localRingBattery, ringId);
        setMessage(rb.valid
          ? `${capsuleIdOf(session).id} 对应戒指 RR_${ringId} 电量：${rb.percent}%（${rb.detail}）。`
          : `${capsuleIdOf(session).id} 戒指电量状态：${rb.label}。`);
      }
    } else {
      setMessage(`请在浏览器蓝牙弹窗中选择戒指 RR_${ringId} 以直接读取电量（旧版 M5 固件兜底）…`);
      const reading = await readRingBatteryDirect(ringId);
      session.localRingBattery = reading;
      setMessage(`已直接读取戒指 ${reading.name} 电量：${reading.percent}%。`);
    }
  } catch (error) {
    if (error?.name === 'NotFoundError') setMessage('已取消选择戒指。');
    else setMessage(`${capsuleIdOf(session).id} 读取戒指电量失败：${error.message || error}`, true);
  } finally {
    session.busy = false;
    renderAll(false);
  }
}

async function identifySession(session) {
  if (!session?.connected || session.busy) return;
  session.busy = true; renderAll(false);
  try {
    await session.client.call('identify');
    setMessage(`已让 ${capsuleIdOf(session).displayName} 发出提示音。`);
  } catch (error) {
    setMessage(`${capsuleIdOf(session).id} 响一声失败：${error.message || error}`, true);
  } finally {
    session.busy = false;
    renderAll(false);
  }
}

async function refreshAllSessions() {
  const list = connectedSessions();
  if (!list.length || globalBusy) return;
  globalBusy = true; updateControls();
  setMessage(`正在并发刷新 ${list.length} 台 M5 的状态、电量与对应戒指电量…`);
  try {
    const results = await Promise.allSettled(list.map(async s => {
      if (s.busy) return;
      s.busy = true;
      try {
        const st = await refreshSessionStatus(s, { alsoConfig: !dirty || s.key !== selectedKey });
        if (st && st.state === 'idle' && (st.ring_bat || st.ring_battery) && s.config?.ring_id) {
          await s.client.call('ring.battery').catch(() => {});
          await refreshSessionStatus(s);
        }
      } finally {
        s.busy = false;
      }
    }));
    const ok = results.filter(r => r.status === 'fulfilled').length;
    setMessage(`已刷新 ${ok}/${list.length} 台 M5；支持自动探测的板子将在数秒内同步最新戒指电量。`);
    setTimeout(() => { pollAllSessions(); }, 2500);
  } finally {
    globalBusy = false;
    renderAll(false);
  }
}

async function runOnSelected(action) {
  const s = getSelectedSession();
  if (!s || !s.connected || s.busy || globalBusy) return;
  s.busy = true; renderAll(false);
  try { await action(s); }
  catch (error) { setMessage(error.message || String(error), true); }
  finally { s.busy = false; renderAll(false); }
}

async function pickSensor(role) {
  const s = getSelectedSession();
  if (!s || !s.connected) return;
  setMessage(role === 'polar' ? '请在浏览器蓝牙弹窗中选择 Polar H10…' : '请在浏览器蓝牙弹窗中选择 R1 戒指（RR_ 开头）…');
  try {
    const picked = await pickNearbySensorId(role);
    const input = $(role + '-id');
    if (input) input.value = picked.id;
    dirty = true;
    setText('revision', `有未保存的修改（目标：${capsuleIdOf(s).id}）`);
    setMessage(`已识别 ${picked.name}，填入编号 ${picked.id}；请点击“保存到此 M5”。`);
  } catch (error) {
    if (error?.name === 'NotFoundError') setMessage('已取消选择设备，也可直接手动输入编号。');
    else throw error;
  }
}

async function pollSingleSession(session) {
  if (!session.connected || session.busy || globalBusy) return;
  session.busy = true;
  try {
    await refreshSessionStatus(session);
  } catch {
    // Transport already marks disconnected on fatal loss.
  } finally {
    session.busy = false;
    renderAll(false);
  }
}

async function pollAllSessions() {
  if (globalBusy) return;
  const list = connectedSessions().filter(s => !s.busy);
  if (!list.length) return;
  await Promise.allSettled(list.map(s => pollSingleSession(s)));
}

$('connect-ble')?.addEventListener('click', addBleCapsule);
$('connect-all-ble')?.addEventListener('click', connectAllAuthorizedBle);
$('connect-usb')?.addEventListener('click', addUsbCapsule);
$('refresh-all')?.addEventListener('click', refreshAllSessions);
$('disconnect-all')?.addEventListener('click', disconnectAllSessions);
$('disconnect')?.addEventListener('click', () => { const s = getSelectedSession(); if (s) disconnectSession(s); });
$('identify')?.addEventListener('click', () => { const s = getSelectedSession(); if (s) identifySession(s); });
$('check-ring-battery')?.addEventListener('click', () => { const s = getSelectedSession(); if (s) probeRingForSession(s); });

$('check-battery')?.addEventListener('click', () => runOnSelected(async s => {
  await refreshSessionStatus(s);
  const batt = estimateBattery(s.status?.battery);
  if (batt.valid) {
    setMessage(`${capsuleIdOf(s).id} 电量：约 ${batt.percent}%（${(batt.millivolts / 1000).toFixed(3)} V），预计续航约 ${batt.runtimeMin} 分钟（${batt.label}）。`,
      batt.level === 'critical' || batt.level === 'low');
  } else {
    setMessage(`${capsuleIdOf(s).id} 已刷新状态，但未取得有效电池电压。`, true);
  }
}));

$('reload')?.addEventListener('click', () => runOnSelected(async s => {
  if (dirty && !confirm('重新读取会放弃尚未保存的修改，继续吗？')) return;
  await refreshSessionStatus(s, { alsoConfig: true });
  dirty = false;
  renderAll(true);
  setMessage(`已重新读取 ${capsuleIdOf(s).displayName} 的状态、电量与配置。`);
}));

$('pick-polar')?.addEventListener('click', () => runOnSelected(() => pickSensor('polar')));
$('pick-ring')?.addEventListener('click', () => runOnSelected(() => pickSensor('ring')));

$('config-form')?.addEventListener('input', () => {
  const s = getSelectedSession();
  dirty = true;
  setText('revision', s ? `有未保存的修改（目标：${capsuleIdOf(s).id}）` : '有未保存的修改');
  updateControls();
});

$('config-form')?.addEventListener('submit', event => {
  event.preventDefault();
  runOnSelected(async s => {
    const validated = validateConfig({
      revision: s.config.revision,
      polar_id: $('polar-id').value,
      ring_id: $('ring-id').value,
    });
    // Firmware's atomic lease closes the race with a physical capture button.
    await refreshSessionStatus(s);
    if (isSessionLocked(s)) throw new Error('M5 正在采集或保存数据，不能修改编号。');
    setMessage(`正在保存到 ${capsuleIdOf(s).id} 并读回确认…`);
    const saved = await s.client.call('config.set', validated);
    const verified = await s.client.call('config.get');
    const expected = { ...validated, revision: validated.revision + 1 };
    if (JSON.stringify(validateConfig(saved)) !== JSON.stringify(validateConfig(verified)) ||
        JSON.stringify(validateConfig(verified)) !== JSON.stringify(expected)) {
      throw new Error('保存后的配置发生变化，请重新读取确认。');
    }
    s.config = validateConfig(verified);
    if (s.localRingBattery && s.localRingBattery.ringId !== s.config.ring_id) s.localRingBattery = null;
    dirty = false;
    renderAll(true);
    setMessage(`已保存到 ${capsuleIdOf(s).displayName}，并读回确认。默认设备编号已更新。`);
    if ((s.status?.ring_bat || s.status?.ring_battery) && s.config.ring_id && s.status.state === 'idle') {
      s.client.call('ring.battery').catch(() => {});
      setTimeout(() => { if (s.connected && !s.busy) pollSingleSession(s); }, 2200);
    }
  });
});

if (!globalThis.isSecureContext) {
  setText('compatibility', '当前页面不是安全来源。手机/电脑蓝牙连接需要 HTTPS，或通过 localhost 打开。');
} else if (!navigator.bluetooth) {
  setText('compatibility', '当前浏览器没有 Web Bluetooth。请使用 Windows/安卓 Chrome，PC 也可直接用 USB。');
} else if (typeof navigator.bluetooth.getDevices === 'function') {
  supportsGetDevices = true;
}

if ('serviceWorker' in navigator && globalThis.isSecureContext) {
  navigator.serviceWorker.register('./sw.js').catch(() => {});
}

setInterval(() => { pollAllSessions(); }, 5000);
renderAll(true);
