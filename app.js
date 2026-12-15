import {
  RpcClient, validateConfig, configurationLocked,
  estimateBattery, captureErrorMessage, formatCapsuleId, parseRingBattery,
  formatAge, runBoundedPool,
  normalizeRoster, getCapsuleSerial, ensureRosterNumber, assignCapsuleSerial, compareByRoster,
} from './protocol.js';
import {
  BleTransport, SerialTransport, pickCapsuleDevice, pickNearbySensorId,
  listAuthorizedCapsules, readRingBatteryDirect,
  probeLocalBleServer, scanAllLocalCapsules, callLocalBleRpc, readRingBatteryLocal,
  loadLocalRoster, saveLocalRoster,
} from './transport.js';

const $ = id => document.getElementById(id);
const setText = (id, text) => { const el = $(id); if (el) el.textContent = text; };
const setHidden = (id, hidden) => { const el = $(id); if (el) el.hidden = hidden; };
const setDisabled = (id, disabled) => { const el = $(id); if (el) el.disabled = disabled; };

// <= 5 BLE Capsules stay continuously connected; > 5 auto-switch to a 4-slot
// bounded short-lived polling pool so PC (Intel AX200/AX201 ~7-10 slots) and
// Android (4-7 slots) can monitor 13-30+ M5 Capsules in one table reliably.
const MAX_LIVE_BLE = 5;
const POOL_CONCURRENCY = 4;
const LIVE_POLL_MS = 5000;
const POOL_POLL_MS = 10000;
const SLOT_COOLDOWN_MS = 90;

const delay = ms => new Promise(resolve => setTimeout(resolve, ms));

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
const ROSTER_STORAGE_KEY = 'capsule_m5_roster_v1';
let roster = loadRosterFromStorage();
let selectedKey = null;
let globalBusy = false;
let dirty = false;
let usbCounter = 0;
let supportsGetDevices = false;
let localBleAvailable = false;
let localBleConcurrency = POOL_CONCURRENCY;
let poolSweepRunning = false;
let sweepProgress = '';
let pollTimer = null;

// Priority semaphore capping concurrent physical BLE GATT links in Pool Mode.
let activeBleSlots = 0;
const slotWaiters = [];
function acquireBleSlot(priority = false) {
  if (activeBleSlots < POOL_CONCURRENCY) {
    activeBleSlots++;
    return Promise.resolve();
  }
  return new Promise(resolve => {
    if (priority) slotWaiters.unshift(resolve);
    else slotWaiters.push(resolve);
  });
}
function releaseBleSlot() {
  if (slotWaiters.length > 0) {
    const next = slotWaiters.shift();
    next();
  } else {
    activeBleSlots = Math.max(0, activeBleSlots - 1);
  }
}

const setMessage = (text, error = false) => {
  const el = $('message');
  if (!el) return;
  el.textContent = text;
  el.classList.toggle('error', error);
};

function loadRosterFromStorage() {
  try {
    const raw = globalThis.localStorage?.getItem(ROSTER_STORAGE_KEY);
    if (raw) return normalizeRoster(JSON.parse(raw));
  } catch {}
  return { numbers: {}, excluded: [] };
}

function persistRoster(syncServer = true) {
  roster = normalizeRoster(roster);
  try {
    globalThis.localStorage?.setItem(ROSTER_STORAGE_KEY, JSON.stringify(roster));
  } catch {}
  if (syncServer && localBleAvailable) {
    saveLocalRoster(roster).catch(() => {});
  }
}

function ensureSessionSerial(session) {
  const idInfo = capsuleIdOf(session);
  if (!idInfo.full) return;
  const { roster: next, changed } = ensureRosterNumber(roster, idInfo.id);
  if (changed) {
    roster = next;
    persistRoster(true);
  }
}

function serialOf(session) {
  return getCapsuleSerial(roster, capsuleIdOf(session).id);
}

function sortedSessions() {
  return [...sessions.values()].sort((a, b) => compareByRoster(roster, capsuleIdOf(a).id, capsuleIdOf(b).id));
}

function editSerialForSession(session) {
  const idInfo = capsuleIdOf(session);
  const current = serialOf(session);
  const hint = current.number !== null ? String(current.number) : '';
  const input = prompt(`设置 ${idInfo.id} 的固定序号（输入 1–9999 的数字；留空表示不编号）：`, hint);
  if (input === null) return;
  try {
    const trimmed = input.trim();
    roster = assignCapsuleSerial(roster, idInfo.id, trimmed === '' ? null : Number(trimmed));
    persistRoster(true);
    const updated = serialOf(session);
    setMessage(updated.number !== null
      ? `已将 ${idInfo.id} 固定设为 ${updated.label}，下次打开网页将保持不变并按序号排列。`
      : `已将 ${idInfo.id} 设为不编号（排在表格末尾）。`);
    renderAll(false);
  } catch (error) {
    setMessage(error.message || String(error), true);
  }
}

function bleSessions() {
  return [...sessions.values()].filter(s => s.kind === 'ble');
}

function localBleSessions() {
  return [...sessions.values()].filter(s => s.kind === 'local-ble');
}

function usbSessions() {
  return [...sessions.values()].filter(s => s.kind === 'usb');
}

function isPoolMode() {
  return bleSessions().length > MAX_LIVE_BLE || localBleSessions().length > 0;
}

function getSelectedSession() {
  return selectedKey ? sessions.get(selectedKey) || null : null;
}

function liveConnectedSessions() {
  return [...sessions.values()].filter(s => s.connected);
}

function manageableSessions() {
  const pool = isPoolMode();
  return [...sessions.values()].filter(s => {
    if (s.kind === 'usb') return s.connected;
    if (s.kind === 'local-ble') return Boolean(s.addr && localBleAvailable);
    return pool ? Boolean(s.device) : s.connected;
  });
}

function canActOnSession(session) {
  if (!session) return false;
  if (session.kind === 'usb') return session.connected;
  if (session.kind === 'local-ble') return Boolean(session.addr && localBleAvailable);
  return isPoolMode() ? Boolean(session.device) : session.connected;
}

function anyOfflineBleSessions() {
  if (isPoolMode()) return false;
  return bleSessions().some(s => !s.connected && s.device);
}

function capsuleIdOf(session) {
  return formatCapsuleId(session?.status?.name || session?.device?.name || session?.fallbackName || '');
}

function isSessionLocked(session) {
  if (!session || !session.status) return true;
  if (!canActOnSession(session)) return true;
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

function sessionAgeText(session) {
  if (!session.lastSyncAt) return '';
  const sec = Math.max(0, Math.round((Date.now() - session.lastSyncAt) / 1000));
  return formatAge(sec);
}

function renderFleetTable() {
  const tbody = $('fleet-tbody');
  if (!tbody) return;
  for (const s of sessions.values()) ensureSessionSerial(s);
  const list = sortedSessions();
  const pool = isPoolMode();
  const hasLocal = localBleSessions().length > 0;
  const usbOnline = usbSessions().filter(s => s.connected).length;
  const liveOnline = liveConnectedSessions().length;
  const readyCount = pool
    ? [...bleSessions(), ...localBleSessions()].filter(s => s.lastSyncAt && !s.lastError).length + usbOnline
    : liveOnline;

  if (pool) {
    const conc = hasLocal ? localBleConcurrency : POOL_CONCURRENCY;
    setText('fleet-count', sweepProgress || `共 ${list.length} 台 · ${conc}路池`);
    setText('fleet-summary', hasLocal
      ? `本地一键蓝牙模式共发现 ${list.length} 台 M5（${conc} 路并发轮询池，免浏览器单选弹窗；已成功读取 ${readyCount}/${list.length} 台）。点任意行可单独配置 Polar 与戒指。`
      : `当前共 ${list.length} 台 M5（已自动启用 ${POOL_CONCURRENCY} 路并发轮询池，避开蓝牙芯片 7–10 条硬件连接上限；已成功读取 ${readyCount}/${list.length} 台）。点任意行可单独配置 Polar 与戒指。`);
  } else {
    setText('fleet-count', `${liveOnline} 台在线`);
    setText('fleet-summary', list.length
      ? `当前已连接 ${liveOnline} 台 M5（列表共 ${list.length} 台；超过 ${MAX_LIVE_BLE} 台时自动切入 ${POOL_CONCURRENCY} 路轮询池以支持 13+ 台）。点击任意行切换单机配对。`
      : (localBleAvailable
        ? '本地一键蓝牙服务已连接。点击上方「一键扫描全部 M5」即可自动发现并读取周围全部 M5 与戒指电量。'
        : `当前已连接 0 台 M5。支持逐台添加 13+ 台（≤ ${MAX_LIVE_BLE} 台实时长连，> ${MAX_LIVE_BLE} 台自动启用 ${POOL_CONCURRENCY} 路轮询池）。`));
  }

  const conn = $('connection');
  if (conn) {
    if (pool) {
      conn.textContent = hasLocal ? `本地全扫 ${list.length} 台` : `轮询池 ${list.length} 台`;
      conn.classList.toggle('connected', true);
    } else {
      conn.textContent = liveOnline > 0 ? `已连接 ${liveOnline} 台` : (localBleAvailable ? '本地蓝牙就绪' : '未连接');
      conn.classList.toggle('connected', liveOnline > 0 || localBleAvailable);
    }
  }

  tbody.textContent = '';
  if (!list.length) {
    const tr = makeEl('tr', 'empty-row');
    const td = makeEl('td', '', '尚未连接 M5。点击上方「一键扫描全部 M5」或「蓝牙添加 M5」加入设备后，将按固定序号顺序展示所有 M5 与对应戒指的电量。');
    td.colSpan = 8;
    tr.appendChild(td);
    tbody.appendChild(tr);
    return;
  }

  for (const s of list) {
    const idInfo = capsuleIdOf(s);
    const serial = serialOf(s);
    const batt = estimateBattery(s.status?.battery);
    const m5Tone = batteryTone(batt);
    const polarId = s.config?.polar_id || '';
    const ringId = s.config?.ring_id || '';
    const ringBatt = parseRingBattery(s.status, s.localRingBattery, ringId);
    const isSel = s.key === selectedKey;
    const isPooledBle = s.kind === 'local-ble' || (pool && s.kind === 'ble');
    const isOfflineVisual = isPooledBle ? Boolean(s.lastError && !s.lastSyncAt) : !s.connected;

    const tr = makeEl('tr', `fleet-row${isSel ? ' is-selected' : ''}${isOfflineVisual ? ' is-offline' : ''}`);
    tr.dataset.key = s.key;
    tr.addEventListener('click', event => {
      if (event.target.closest('button')) return;
      selectSession(s.key);
    });

    // Col 0: Persistent Serial Number
    const tdSerial = document.createElement('td');
    const btnSerial = makeEl('button', `serial-btn${serial.number === null ? ' unnumbered' : ''}`, serial.label);
    btnSerial.type = 'button';
    btnSerial.title = '点击修改此 M5 的固定序号（留空设为不编号）';
    btnSerial.addEventListener('click', () => editSerialForSession(s));
    tdSerial.appendChild(btnSerial);
    tr.appendChild(tdSerial);

    // Col 1: Full 12-char M5 ID
    const tdId = document.createElement('td');
    const idMain = makeEl('div', 'cell-main');
    idMain.appendChild(makeEl('span', 'mono-id', idInfo.id));
    idMain.appendChild(makeEl('span', 'chip', s.kind === 'local-ble' ? '本地BLE' : (s.kind === 'ble' ? 'BLE' : 'USB')));
    if (isSel) idMain.appendChild(makeEl('span', 'chip selected', '当前'));
    if (!idInfo.full && s.status?.name) idMain.appendChild(makeEl('span', 'chip legacy', '旧固件6位'));
    if (s.syncState === 'syncing') {
      idMain.appendChild(makeEl('span', 'chip syncing', '读取中'));
    } else if (isPooledBle) {
      if (s.lastError) idMain.appendChild(makeEl('span', 'chip offline', '未响应'));
      else if (s.lastSyncAt) idMain.appendChild(makeEl('span', 'chip pooled', '池在线'));
      else idMain.appendChild(makeEl('span', 'chip', '待轮询'));
    } else if (!s.connected) {
      idMain.appendChild(makeEl('span', 'chip offline', '已断开'));
    }
    tdId.appendChild(idMain);
    const age = sessionAgeText(s);
    const subParts = [idInfo.colonId ? `${idInfo.displayName} (${idInfo.colonId})` : idInfo.displayName];
    if (Number.isFinite(s.rssi)) subParts.push(`${s.rssi} dBm`);
    if (isPooledBle && age) subParts.push(`更新 ${age}`);
    if (s.lastError) subParts.push(s.lastError);
    tdId.appendChild(makeEl('div', 'cell-sub', subParts.join(' · ')));
    tr.appendChild(tdId);

    // Col 2: M5 Battery
    const tdBatt = document.createElement('td');
    const bMain = makeEl('div', 'cell-main');
    bMain.appendChild(makeEl('span', `batt-pill ${m5Tone}`, batt.valid ? `${batt.percent}%` : (s.syncState === 'syncing' ? '读取中' : '未知')));
    tdBatt.appendChild(bMain);
    tdBatt.appendChild(makeEl('div', 'cell-sub', batt.valid
      ? `${(batt.millivolts / 1000).toFixed(2)} V · 约 ${batt.runtimeMin} 分`
      : (isPooledBle ? '等待轮询读取' : (s.connected ? '未读到有效电压' : '断开前无数据'))));
    tr.appendChild(tdBatt);

    // Col 3: Paired Polar
    const tdPolar = document.createElement('td');
    tdPolar.appendChild(makeEl('span', polarId ? 'mono-id' : 'cell-sub', polarId || (s.config ? '未设置' : '待读取')));
    tr.appendChild(tdPolar);

    // Col 4: Paired Ring
    const tdRing = document.createElement('td');
    tdRing.appendChild(makeEl('span', ringId ? 'mono-id' : 'cell-sub', ringId ? `RR_${ringId}` : (s.config ? '未设置' : '待读取')));
    tr.appendChild(tdRing);

    // Col 5: Ring Battery
    const tdRingBatt = document.createElement('td');
    const rbMain = makeEl('div', 'cell-main');
    rbMain.appendChild(makeEl('span', `batt-pill ${ringBatt.tone}`, ringBatt.label));
    if (canActOnSession(s) && ringId) {
      const btnProbe = makeEl('button', 'mini-btn', ringBatt.supported ? '测电量' : '网页直读');
      btnProbe.type = 'button';
      btnProbe.disabled = s.busy || (!ringBatt.supported && !localBleAvailable && !(globalThis.isSecureContext && navigator.bluetooth));
      btnProbe.addEventListener('click', () => probeRingForSession(s));
      rbMain.appendChild(btnProbe);
    }
    tdRingBatt.appendChild(rbMain);
    tdRingBatt.appendChild(makeEl('div', 'cell-sub', ringBatt.detail));
    tr.appendChild(tdRingBatt);

    // Col 6: State / SD
    const tdState = document.createElement('td');
    const stText = s.status
      ? (STATE_LABELS[s.status.state] || '未知')
      : (s.syncState === 'syncing' ? '读取中…' : (isPooledBle ? '待读取' : '已断开'));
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

    if (canActOnSession(s)) {
      const btnBeep = makeEl('button', 'mini-btn subtle', '响一声');
      btnBeep.type = 'button';
      btnBeep.disabled = s.busy;
      btnBeep.addEventListener('click', () => identifySession(s));
      actBox.appendChild(btnBeep);

      if (isPooledBle) {
        const btnRefresh = makeEl('button', 'mini-btn subtle', '刷新');
        btnRefresh.type = 'button';
        btnRefresh.disabled = s.busy;
        btnRefresh.addEventListener('click', () => manualRefreshSingle(s));
        actBox.appendChild(btnRefresh);

        const btnRm = makeEl('button', 'mini-btn danger', '移除');
        btnRm.type = 'button';
        btnRm.disabled = s.busy;
        btnRm.addEventListener('click', () => removeSession(s.key));
        actBox.appendChild(btnRm);
      } else {
        const btnDisc = makeEl('button', 'mini-btn danger', '断开');
        btnDisc.type = 'button';
        btnDisc.disabled = s.busy || globalBusy;
        btnDisc.addEventListener('click', () => disconnectSession(s));
        actBox.appendChild(btnDisc);
      }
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
  const serial = serialOf(s);
  const serialPrefix = serial.number !== null ? `${serial.label} · ` : '';
  setText('device-name', `${serialPrefix}${idInfo.displayName}`);
  const poolBle = s.kind === 'local-ble' || (isPoolMode() && s.kind === 'ble');
  const channelText = s.kind === 'local-ble' ? '本地一键蓝牙（4路并发池）'
    : (s.kind === 'ble' ? (poolBle ? '蓝牙 BLE（4路轮询池 · 按需直连）' : '蓝牙 BLE') : 'USB 串口');
  const age = sessionAgeText(s);
  const serialNote = serial.number !== null ? `固定序号 ${serial.label}` : (serial.excluded ? '未编号（备用）' : '未编号');
  const idHint = idInfo.full
    ? `${serialNote} · 完整 12 位编号：${idInfo.id}（${idInfo.colonId}）· ${channelText}${age ? ` · 更新 ${age}` : ''}`
    : `${serialNote} · 当前固件仅上报 ${idInfo.id.length} 位编号（${idInfo.id}），刷入 0.3.9+ 固件后显示完整 12 位 · ${channelText}`;
  setText('selected-id-meta', idHint);
  setText('config-title', serial.number !== null
    ? `为 ${serial.label}（${idInfo.id}）指定 Polar 与戒指编号`
    : `为 ${idInfo.id} 指定 Polar 与戒指编号`);

  if (s.status) {
    renderSelectedBattery(s.status.battery);
    renderSelectedRingBattery(s);
    setText('storage', s.status.sd === 'ready' ? '已识别' : '未就绪');
    setText('capture-state', canActOnSession(s) ? (STATE_LABELS[s.status.state] || '未知状态') : '已断开');
    setText('firmware', `固件 ${s.status.firmware || '未知'}`);
    if (s.status.capture_supported === true) {
      setText('firmware-mode', '独立采集固件 · 多机总览 + 5 次短按流程');
    }
    const details = [];
    if (canActOnSession(s) && STAGE_HINTS[s.status.state]) details.push(STAGE_HINTS[s.status.state]);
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
      ? (!canActOnSession(s) ? '当前 M5 已断开，重连后可修改编号。'
        : s.status.config_store !== 'ready' ? 'M5 配置存储异常，不能保存设置。'
          : 'M5 当前状态不允许修改编号。结束采集并保存数据后可修改。')
      : '');
  } else {
    for (const id of ['battery', 'ring-battery', 'storage', 'capture-state']) setText(id, '—');
    setText('firmware', s.syncState === 'syncing' ? '正在读取固件状态…' : '等待读取');
    setText('capture-detail', '');
    setHidden('capture-detail', true);
  }
  renderSelectedConfigInputs(s, forceResetInputs);
}

function updateControls() {
  const pool = isPoolMode();
  const totalCount = sessions.size;
  const usableCount = manageableSessions().length;
  const s = getSelectedSession();
  const sCanAct = canActOnSession(s);
  const sBusy = Boolean(s?.busy);
  const locked = isSessionLocked(s);
  const canBle = Boolean(globalThis.isSecureContext && navigator.bluetooth);

  setHidden('scan-all-local', !localBleAvailable);
  setDisabled('scan-all-local', globalBusy);
  setDisabled('connect-ble', globalBusy);
  setDisabled('connect-usb', globalBusy);
  const showAutoBtn = supportsGetDevices || anyOfflineBleSessions();
  setHidden('connect-all-ble', !showAutoBtn);
  setDisabled('connect-all-ble', globalBusy || !canBle);
  setDisabled('refresh-all', globalBusy || usableCount === 0);
  setHidden('disconnect-all', totalCount === 0);
  setDisabled('disconnect-all', globalBusy);
  const discAllBtn = $('disconnect-all');
  if (discAllBtn) discAllBtn.textContent = pool ? '清空全部' : '全部断开';

  const discBtn = $('disconnect');
  if (discBtn) {
    const isRemovable = s?.kind === 'local-ble' || (pool && s?.kind === 'ble');
    discBtn.textContent = isRemovable ? '移出列表' : '断开此台';
    setHidden('disconnect', !s || (!s.connected && !isRemovable));
    setDisabled('disconnect', sBusy || globalBusy);
  }
  for (const id of ['reload', 'identify', 'check-battery']) setDisabled(id, sBusy || !sCanAct);
  const ringId = s?.config?.ring_id || '';
  const ringSupported = Boolean(s?.status && (s.status.ring_bat || s.status.ring_battery));
  setDisabled('check-ring-battery', sBusy || !sCanAct || !ringId || (!ringSupported && !localBleAvailable && !canBle));

  const fieldsDisabled = sBusy || locked || !sCanAct || !s?.config;
  setDisabled('polar-fields', fieldsDisabled);
  setDisabled('ring-fields', fieldsDisabled);
  setDisabled('save', fieldsDisabled || !dirty);
  setDisabled('pick-polar', fieldsDisabled || !canBle);
  setDisabled('pick-ring', fieldsDisabled || !canBle);
  setHidden('lock-notice', !s || !s.status || !locked);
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

async function removeSession(key) {
  const s = sessions.get(key);
  if (!s) return;
  if (s.connected) {
    try { await s.transport?.close(true); } catch {}
    s.connected = false;
  }
  sessions.delete(key);
  if (selectedKey === key) {
    const next = manageableSessions()[0] || [...sessions.values()][0] || null;
    selectedKey = next ? next.key : null;
    dirty = false;
  }
  renderAll(true);
}

async function readStatusAndConfig(session, client, { alsoConfig = false, autoProbeRing = false } = {}) {
  const status = await client.call('status.get');
  session.status = status;
  if (alsoConfig || !session.config) {
    session.config = validateConfig(await client.call('config.get'));
  }
  if (session.localRingBattery && session.localRingBattery.ringId !== session.config?.ring_id) {
    session.localRingBattery = null;
  }
  session.lastSyncAt = Date.now();
  session.lastError = '';
  if (autoProbeRing && !session.ringProbeAutoTriggered && status.state === 'idle' &&
      (status.ring_bat || status.ring_battery) && session.config?.ring_id) {
    const rb = parseRingBattery(status, null, session.config.ring_id);
    if (rb.state === 'idle') {
      session.ringProbeAutoTriggered = true;
      await client.call('ring.battery').catch(() => {});
    }
  }
  return status;
}

function makeDisconnectHandler(session) {
  return () => {
    if (!session.connected) return;
    session.connected = false;
    session.busy = false;
    if (session.kind === 'usb') {
      const idInfo = capsuleIdOf(session);
      sessions.delete(session.key);
      if (selectedKey === session.key) {
        const next = manageableSessions()[0] || [...sessions.values()][0] || null;
        selectedKey = next ? next.key : null;
        dirty = false;
      }
      setMessage(`${idInfo.displayName} USB 已断开。其余设备不受影响。`);
      renderAll(true);
      return;
    }
    if (isPoolMode()) {
      renderAll(false);
      return;
    }
    const idInfo = capsuleIdOf(session);
    if (selectedKey === session.key) dirty = false;
    setMessage(`${idInfo.displayName} 已断开连接。其余已连 M5 不受影响。`);
    renderAll(selectedKey === session.key || !selectedKey);
  };
}

// Execute an RPC workflow against a session cleanly in Live Mode, Pool Mode, and Local BLE Mode.
async function withSessionClient(session, action, { priority = false } = {}) {
  if (!session) throw new Error('未选中设备。');
  if (session.kind === 'local-ble') {
    if (!session.addr || !localBleAvailable) throw new Error('本地蓝牙服务不可用。');
    session.syncState = 'syncing';
    renderAll(false);
    const localClient = {
      async call(op, params) {
        const [res] = await callLocalBleRpc(session.addr, [params !== undefined ? { op, params } : { op }]);
        return res;
      },
      callBatch(ops) {
        return callLocalBleRpc(session.addr, ops);
      },
    };
    try {
      const result = await action(localClient);
      session.lastError = '';
      return result;
    } catch (error) {
      session.lastError = (error?.message || String(error)).slice(0, 48);
      throw error;
    } finally {
      session.syncState = 'idle';
      renderAll(false);
    }
  }
  if (session.kind === 'usb') {
    if (!session.connected || !session.client) throw new Error('USB 设备未连接。');
    return action(session.client);
  }
  // If already live-connected (Live Mode), reuse existing client directly.
  if (!isPoolMode() && session.connected && session.client) {
    return action(session.client);
  }
  // Pool Mode (or temporary short-lived connect): acquire a bounded BLE slot,
  // connect -> run action -> silently disconnect to free controller slot.
  if (!session.device) throw new Error('缺少蓝牙设备句柄，请重新添加。');
  await acquireBleSlot(priority);
  const transport = new BleTransport(() => { session.connected = false; }, session.device);
  session.transport = transport;
  session.syncState = 'syncing';
  renderAll(false);
  try {
    await transport.connect();
    const client = new RpcClient(transport);
    session.client = client;
    session.connected = true;
    const result = await action(client);
    session.lastError = '';
    return result;
  } catch (error) {
    session.lastError = (error?.message || String(error)).slice(0, 48);
    throw error;
  } finally {
    session.connected = false;
    session.client = null;
    session.syncState = 'idle';
    try { await transport.close(true); } catch {}
    await delay(SLOT_COOLDOWN_MS);
    releaseBleSlot();
    renderAll(false);
  }
}

async function releaseHeldBleForPoolMode() {
  const held = bleSessions().filter(s => s.connected && s.transport);
  if (!held.length) return;
  await Promise.allSettled(held.map(async s => {
    s.connected = false;
    s.client = null;
    try { await s.transport.close(true); } catch {}
  }));
  await delay(220);
}

function registerBleDevice(device) {
  const key = device?.id ? `ble:${device.id}` : `ble:${Date.now()}-${Math.random().toString(36).slice(2, 7)}`;
  let session = sessions.get(key);
  if (!session) {
    // Also match by exact Capsule-12char name if previously tracked under another key
    if (device?.name) {
      for (const existing of bleSessions()) {
        if ((existing.status?.name || existing.device?.name) === device.name) {
          session = existing;
          break;
        }
      }
    }
  }
  if (session) {
    session.device = device;
    return { session, isNew: false };
  }
  session = {
    key,
    kind: 'ble',
    device,
    fallbackName: device?.name || 'Capsule',
    transport: null,
    client: null,
    connected: false,
    busy: false,
    syncState: 'idle',
    status: null,
    config: null,
    localRingBattery: null,
    lastSyncAt: 0,
    lastError: '',
    ringProbeAutoTriggered: false,
  };
  sessions.set(key, session);
  return { session, isNew: true };
}

async function connectKeepAliveBle(session) {
  session.busy = true;
  session.syncState = 'syncing';
  renderAll(false);
  const transport = new BleTransport(makeDisconnectHandler(session), session.device);
  session.transport = transport;
  try {
    await transport.connect();
    session.client = new RpcClient(transport);
    session.connected = true;
    await readStatusAndConfig(session, session.client, { alsoConfig: true, autoProbeRing: true });
    session.syncState = 'idle';
    session.busy = false;
    renderAll(selectedKey === session.key);
    return session;
  } catch (error) {
    session.busy = false;
    session.syncState = 'idle';
    session.connected = false;
    session.lastError = (error?.message || String(error)).slice(0, 48);
    try { await transport.close(true); } catch {}
    renderAll(false);
    throw error;
  }
}

async function syncLocalBleSession(session, { alsoConfig = false, autoProbeRing = false, triggerRingProbe = false } = {}) {
  if (!sessions.has(session.key) || session.busy || session.kind !== 'local-ble') return null;
  session.busy = true;
  try {
    return await withSessionClient(session, async client => {
      const ops = [{ op: 'status.get' }];
      const needConfig = alsoConfig || !session.config;
      if (needConfig) ops.push({ op: 'config.get' });
      const replies = await client.callBatch(ops);
      session.status = replies[0];
      if (needConfig && replies[1]) session.config = validateConfig(replies[1]);
      if (session.localRingBattery && session.localRingBattery.ringId !== session.config?.ring_id) {
        session.localRingBattery = null;
      }
      session.lastSyncAt = Date.now();
      session.lastError = '';
      const rb = session.status?.ring_bat || session.status?.ring_battery;
      const rbState = rb?.s || rb?.state;
      const shouldProbe = (triggerRingProbe || (autoProbeRing && !session.ringProbeAutoTriggered && rbState === 'idle')) &&
        session.status?.state === 'idle' && rb && session.config?.ring_id;
      if (shouldProbe) {
        session.ringProbeAutoTriggered = true;
        await client.callBatch([{ op: 'ring.battery' }]).catch(() => {});
      }
      return session.status;
    });
  } finally {
    session.busy = false;
    renderAll(selectedKey === session.key && !dirty);
  }
}

async function scanAllLocalM5s({ probeRings = true } = {}) {
  if (globalBusy || !localBleAvailable) return;
  globalBusy = true;
  sweepProgress = '扫描附近 M5…';
  renderAll(false);
  setMessage('正在通过本机蓝牙自动扫描附近全部 M5 并 4 路并发读取电量与配对（约 8–15 秒，无需弹窗）…');
  try {
    const data = await scanAllLocalCapsules({ timeout: 5.0, probeRings });
    const seenKeys = new Set();
    let okCount = 0;
    const probingSessions = [];
    for (const cap of (data.capsules || [])) {
      const addr = String(cap.addr || '').toUpperCase();
      if (!addr) continue;
      const key = `local:${addr}`;
      seenKeys.add(key);
      let s = sessions.get(key);
      if (!s) {
        s = {
          key,
          kind: 'local-ble',
          addr,
          rssi: cap.rssi,
          device: null,
          fallbackName: cap.name || `Capsule-${addr.replace(/:/g, '')}`,
          transport: null,
          client: null,
          connected: false,
          busy: false,
          syncState: 'idle',
          status: null,
          config: null,
          localRingBattery: null,
          lastSyncAt: 0,
          lastError: '',
          ringProbeAutoTriggered: false,
        };
        sessions.set(key, s);
      }
      s.rssi = cap.rssi;
      if (cap.name) s.fallbackName = cap.name;
      if (cap.ok && cap.status && cap.config) {
        okCount++;
        s.status = cap.status;
        s.config = validateConfig(cap.config);
        s.lastSyncAt = Date.now();
        s.lastError = '';
        if (s.localRingBattery && s.localRingBattery.ringId !== s.config.ring_id) s.localRingBattery = null;
        const rb = s.status.ring_bat || s.status.ring_battery;
        if (rb && (rb.s === 'busy' || rb.state === 'busy')) probingSessions.push(s);
      } else {
        s.lastError = (cap.error || '读取失败').slice(0, 48);
      }
    }
    for (const s of localBleSessions()) {
      if (!seenKeys.has(s.key)) s.lastError = '本次未扫到广播';
    }
    if (!selectedKey && sessions.size > 0) {
      selectedKey = sortedSessions()[0].key;
    }
    const totalFound = (data.capsules || []).length;
    const ringCount = (data.rings || []).length;
    setMessage(totalFound > 0
      ? `一键扫描完成：发现 ${totalFound} 台 M5，已成功读取 ${okCount}/${totalFound} 台${ringCount ? `（另发现 ${ringCount} 枚广播中戒指）` : ''}。`
      : '未扫描到附近的 M5 Capsule，请确认设备已开机且未被其他网页长连占用。', totalFound === 0 || okCount === 0);
    if (probingSessions.length > 0) {
      setTimeout(() => {
        runBoundedPool(probingSessions, localBleConcurrency, s => syncLocalBleSession(s, { alsoConfig: false })).catch(() => {});
      }, 4200);
    }
  } catch (error) {
    setMessage(`本地一键扫描失败：${error.message || error}`, true);
  } finally {
    sweepProgress = '';
    globalBusy = false;
    renderAll(true);
    scheduleNextPoll();
  }
}

async function syncPooledBleSession(session, { alsoConfig = false, autoProbeRing = true, priority = false } = {}) {
  if (session.kind === 'local-ble') {
    return syncLocalBleSession(session, { alsoConfig, autoProbeRing });
  }
  if (!sessions.has(session.key) || session.busy) return null;
  session.busy = true;
  try {
    return await withSessionClient(session, async client => {
      const st = await readStatusAndConfig(session, client, { alsoConfig, autoProbeRing });
      return st;
    }, { priority });
  } finally {
    session.busy = false;
    renderAll(selectedKey === session.key && !dirty);
  }
}

async function addBleCapsule() {
  if (globalBusy) return;
  setMessage('请在浏览器蓝牙弹窗中选择一台 Capsule（可连续添加 13+ 台；超过 5 台自动切入 4 路轮询池）…');
  let device;
  try {
    device = await pickCapsuleDevice();
  } catch (error) {
    if (error?.name === 'NotFoundError') setMessage('已取消添加蓝牙设备。');
    else setMessage(error.message || String(error), true);
    return;
  }

  const wasPool = isPoolMode();
  const { session, isNew } = registerBleDevice(device);
  if (!selectedKey || !dirty) selectedKey = session.key;
  renderAll(selectedKey === session.key && !dirty);

  const nowPool = isPoolMode();
  globalBusy = true; updateControls();
  try {
    if (nowPool) {
      if (!wasPool) {
        setMessage(`列表已达 ${bleSessions().length} 台，自动切换为 ${POOL_CONCURRENCY} 路并发轮询池（避开蓝牙芯片并发上限），正在读取 ${capsuleIdOf(session).displayName}…`);
        await releaseHeldBleForPoolMode();
      } else {
        setMessage(`已将 ${capsuleIdOf(session).displayName} 加入总览表（共 ${sessions.size} 台），正在读取状态与电量…`);
      }
      try {
        await syncPooledBleSession(session, { alsoConfig: true, autoProbeRing: true, priority: true });
        const idInfo = capsuleIdOf(session);
        const batt = estimateBattery(session.status?.battery);
        setMessage(`已加入并读取 ${idInfo.displayName}（共 ${sessions.size} 台，${POOL_CONCURRENCY} 路轮询池运行中）${batt.valid ? ` · M5 电量约 ${batt.percent}%` : ''}。`,
          batt.valid && (batt.level === 'critical' || batt.level === 'low'));
      } catch (error) {
        // Keep the device in the table so subsequent sweeps can pick it up!
        setMessage(`${capsuleIdOf(session).displayName} 已保留在总览表（共 ${sessions.size} 台），首次读取暂未成功（${error.message || error}），下轮轮询将自动重试。`, true);
      }
    } else if (!isNew && session.connected) {
      selectSession(session.key);
      await readStatusAndConfig(session, session.client, { alsoConfig: true });
      renderAll(true);
      setMessage(`${capsuleIdOf(session).displayName} 已在连接列表中，已为您选中并刷新。`);
    } else {
      await connectKeepAliveBle(session);
      const idInfo = capsuleIdOf(session);
      const batt = estimateBattery(session.status?.battery);
      const count = liveConnectedSessions().length;
      if (isSessionLocked(session)) {
        setMessage(`已加入 ${idInfo.displayName}（共 ${count} 台在线）。该机正在采集中，编号只读。`);
      } else if (batt.valid && (batt.level === 'critical' || batt.level === 'low')) {
        setMessage(`已加入 ${idInfo.displayName}（${batt.label}，约 ${batt.runtimeMin} 分钟），共 ${count} 台在线，建议先充电。`, true);
      } else {
        setMessage(`已加入 ${idInfo.displayName}（共 ${count} 台在线）。可继续点「蓝牙添加 M5」添加其余板子。`);
      }
    }
  } catch (error) {
    setMessage(`${capsuleIdOf(session).displayName} 连接失败（已保留在列表，可点重连）：${error.message || error}`, true);
  } finally {
    globalBusy = false;
    renderAll(false);
    scheduleNextPoll();
  }
}

async function connectAllAuthorizedBle() {
  if (globalBusy) return;
  globalBusy = true; updateControls();
  try {
    const granted = await listAuthorizedCapsules();
    for (const dev of granted) registerBleDevice(dev);
    const list = bleSessions();
    if (!list.length) {
      setMessage('暂无已授权 M5。请点「蓝牙添加 M5」逐台加入（支持 13+ 台自动轮询池）。');
      return;
    }
    if (!selectedKey) selectedKey = list[0].key;
    renderAll(true);

    if (isPoolMode()) {
      await releaseHeldBleForPoolMode();
      setMessage(`已加载 ${list.length} 台已授权 M5，正在以 ${POOL_CONCURRENCY} 路轮询池批量读取…`);
      const { ok, total } = await runPoolSweep({ alsoConfig: true, autoProbeRing: true, showProgress: true });
      setMessage(`已通过 ${POOL_CONCURRENCY} 路轮询池读取 ${ok}/${total} 台 M5，全部 ${list.length} 台已保留在总览表中。`, ok === 0);
    } else {
      const offline = list.filter(s => !s.connected && s.device);
      if (!offline.length) {
        setMessage(`全部 ${list.length} 台已授权 M5 均已在线。`);
        return;
      }
      setMessage(`正在并发连回 ${offline.length} 台已授权 M5…`);
      const results = await Promise.allSettled(offline.map(s => connectKeepAliveBle(s)));
      const ok = results.filter(r => r.status === 'fulfilled').length;
      setMessage(ok > 0
        ? `已连回 ${ok}/${offline.length} 台 M5，当前共 ${liveConnectedSessions().length} 台在线。`
        : `尝试重连 ${offline.length} 台已授权 M5 均未成功，请确认已开机并在蓝牙范围内。`, ok === 0);
    }
  } finally {
    globalBusy = false;
    renderAll(false);
    scheduleNextPoll();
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
    syncState: 'syncing',
    status: null,
    config: null,
    localRingBattery: null,
    lastSyncAt: 0,
    lastError: '',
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
    await readStatusAndConfig(session, session.client, { alsoConfig: true, autoProbeRing: true });
    session.busy = false;
    session.syncState = 'idle';
    renderAll(selectedKey === key);
    setMessage(`已通过 USB 加入 ${capsuleIdOf(session).displayName}（当前列表共 ${sessions.size} 台）。`);
  } catch (error) {
    session.busy = false;
    session.syncState = 'idle';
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
    if (isPoolMode()) await syncPooledBleSession(session, { alsoConfig: true, autoProbeRing: true, priority: true });
    else await connectKeepAliveBle(session);
    setMessage(`已重新连接并读取 ${capsuleIdOf(session).displayName}。`);
  } catch (error) {
    setMessage(`${capsuleIdOf(session).displayName} 重连失败：${error.message || error}`, true);
  }
}

async function disconnectSession(session) {
  if (!session || session.busy) return;
  if (session.kind === 'local-ble' || (isPoolMode() && session.kind === 'ble')) {
    await removeSession(session.key);
    setMessage(`已将 ${capsuleIdOf(session).displayName} 移出监控列表。`);
    return;
  }
  session.busy = true; updateControls();
  try { await session.transport?.close(); } finally { session.busy = false; renderAll(false); }
}

async function disconnectAllSessions() {
  if (globalBusy) return;
  globalBusy = true; updateControls();
  const pool = isPoolMode();
  try {
    await Promise.allSettled([...sessions.values()].map(s => s.transport?.close(true)));
    for (const s of sessions.values()) { s.connected = false; s.client = null; }
    if (pool) {
      sessions.clear();
      selectedKey = null;
      dirty = false;
      setMessage('已清空全部 M5 列表并释放连接。');
    } else {
      setMessage('已断开所有 M5 连接。');
    }
  } finally {
    globalBusy = false;
    renderAll(true);
  }
}

async function manualRefreshSingle(session) {
  if (!canActOnSession(session) || session.busy) return;
  setMessage(`正在优先刷新 ${capsuleIdOf(session).displayName}…`);
  try {
    await syncPooledBleSession(session, { alsoConfig: !dirty || session.key !== selectedKey, autoProbeRing: true, priority: true });
    const batt = estimateBattery(session.status?.battery);
    setMessage(`已刷新 ${capsuleIdOf(session).displayName}${batt.valid ? `：M5 约 ${batt.percent}%` : ''}。`);
  } catch (error) {
    setMessage(`${capsuleIdOf(session).id} 刷新失败：${error.message || error}`, true);
  }
}

async function probeRingForSession(session) {
  if (!canActOnSession(session) || session.busy) return;
  const ringId = session.config?.ring_id || '';
  if (!ringId) { setMessage(`${capsuleIdOf(session).id} 尚未设置配对戒指编号。`, true); return; }

  const supportsM5Probe = Boolean(session.status && (session.status.ring_bat || session.status.ring_battery));
  session.busy = true; renderAll(false);
  try {
    if (supportsM5Probe) {
      const res = await withSessionClient(session, async client => {
        if (client.callBatch) {
          const [r, st] = await client.callBatch([{ op: 'ring.battery' }, { op: 'status.get' }]);
          session.status = st;
          session.lastSyncAt = Date.now();
          return r;
        }
        const r = await client.call('ring.battery');
        await readStatusAndConfig(session, client);
        return r;
      }, { priority: true });
      if (res?.probing) {
        setMessage(`已通知 ${capsuleIdOf(session).id} 探测戒指 RR_${ringId} 电量，约 3–5 秒自动读回…`);
        setTimeout(() => {
          if (sessions.has(session.key) && !session.busy) {
            if (session.kind === 'local-ble' || (isPoolMode() && session.kind === 'ble')) {
              syncPooledBleSession(session, { autoProbeRing: false }).catch(() => {});
            } else {
              pollSingleLiveSession(session);
            }
          }
        }, 3800);
      } else {
        const rb = parseRingBattery(session.status, session.localRingBattery, ringId);
        setMessage(rb.valid
          ? `${capsuleIdOf(session).id} 对应戒指 RR_${ringId} 电量：${rb.percent}%（${rb.detail}）。`
          : `${capsuleIdOf(session).id} 戒指电量状态：${rb.label}。`);
      }
    } else if (localBleAvailable) {
      setMessage(`正在通过本地蓝牙直接读取戒指 RR_${ringId} 电量…`);
      const reading = await readRingBatteryLocal(ringId);
      session.localRingBattery = reading;
      setMessage(`已直接读取戒指 ${reading.name} 电量：${reading.percent}%。`);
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
  if (!canActOnSession(session) || session.busy) return;
  session.busy = true; renderAll(false);
  try {
    await withSessionClient(session, client => client.call('identify'), { priority: true });
    setMessage(`已让 ${capsuleIdOf(session).displayName} 发出提示音。`);
  } catch (error) {
    setMessage(`${capsuleIdOf(session).id} 响一声失败：${error.message || error}`, true);
  } finally {
    session.busy = false;
    renderAll(false);
  }
}

async function runPoolSweep({ alsoConfig = false, autoProbeRing = true, triggerRingProbe = false, showProgress = false } = {}) {
  if (poolSweepRunning) return { ok: 0, total: 0 };
  poolSweepRunning = true;
  const targets = [
    ...localBleSessions().filter(s => s.addr && localBleAvailable),
    ...bleSessions().filter(s => s.device),
  ];
  const total = targets.length;
  const conc = localBleSessions().length > 0 ? localBleConcurrency : POOL_CONCURRENCY;
  let done = 0, ok = 0;
  try {
    if (showProgress) { sweepProgress = `轮询 0/${total}`; renderFleetTable(); }
    await runBoundedPool(targets, conc, async s => {
      if (!sessions.has(s.key) || s.busy) { done++; return; }
      if (s.kind === 'local-ble') {
        try {
          await syncLocalBleSession(s, {
            alsoConfig: alsoConfig || !s.config || (!dirty && s.key !== selectedKey),
            autoProbeRing,
            triggerRingProbe,
          });
          ok++;
        } finally {
          done++;
          if (showProgress) sweepProgress = `轮询 ${done}/${total}`;
          renderAll(false);
        }
        return;
      }
      s.busy = true;
      try {
        await withSessionClient(s, async client => {
          const st = await readStatusAndConfig(s, client, {
            alsoConfig: alsoConfig || !s.config || (!dirty && s.key !== selectedKey),
            autoProbeRing,
          });
          if (triggerRingProbe && st.state === 'idle' && (st.ring_bat || st.ring_battery) && s.config?.ring_id) {
            await client.call('ring.battery').catch(() => {});
          }
        }, { priority: false });
        ok++;
      } finally {
        s.busy = false;
        done++;
        if (showProgress) sweepProgress = `轮询 ${done}/${total}`;
        renderAll(false);
      }
    });
    // Also refresh any live USB Capsules alongside the BLE pool.
    await Promise.allSettled(usbSessions().filter(s => s.connected && !s.busy).map(s => pollSingleLiveSession(s)));
    return { ok, total };
  } finally {
    poolSweepRunning = false;
    sweepProgress = '';
    renderAll(false);
  }
}

async function refreshAllSessions() {
  const usable = manageableSessions();
  if (!usable.length || globalBusy) return;
  if (localBleAvailable && localBleSessions().length > 0 && bleSessions().length === 0) {
    await scanAllLocalM5s({ probeRings: true });
    return;
  }
  globalBusy = true; updateControls();
  try {
    if (isPoolMode()) {
      const bleTotal = bleSessions().length;
      setMessage(`正在以 ${POOL_CONCURRENCY} 路轮询池批量刷新全部 ${bleTotal} 台蓝牙 M5 与对应戒指电量…`);
      const { ok, total } = await runPoolSweep({ alsoConfig: true, autoProbeRing: true, triggerRingProbe: true, showProgress: true });
      setMessage(`全量轮询完成：${ok}/${total} 台蓝牙 M5 已更新（新触发的戒指电量探测将在下一轮自动同步）。`, ok === 0 && total > 0);
    } else {
      setMessage(`正在并发刷新 ${usable.length} 台 M5 的状态、电量与对应戒指电量…`);
      const results = await Promise.allSettled(usable.map(async s => {
        if (s.busy) return;
        s.busy = true;
        try {
          const st = await readStatusAndConfig(s, s.client, { alsoConfig: !dirty || s.key !== selectedKey });
          if (st && st.state === 'idle' && (st.ring_bat || st.ring_battery) && s.config?.ring_id) {
            await s.client.call('ring.battery').catch(() => {});
            await readStatusAndConfig(s, s.client);
          }
        } finally {
          s.busy = false;
        }
      }));
      const ok = results.filter(r => r.status === 'fulfilled').length;
      setMessage(`已刷新 ${ok}/${usable.length} 台 M5；支持自动探测的板子将在数秒内同步最新戒指电量。`);
      setTimeout(() => { if (!isPoolMode()) pollLiveSessions(); }, 2800);
    }
  } finally {
    globalBusy = false;
    renderAll(false);
    scheduleNextPoll();
  }
}

async function runOnSelected(action) {
  const s = getSelectedSession();
  if (!s || !canActOnSession(s) || s.busy) return;
  s.busy = true; renderAll(false);
  try { await action(s); }
  catch (error) { setMessage(error.message || String(error), true); }
  finally { s.busy = false; renderAll(false); }
}

async function pickSensor(role) {
  const s = getSelectedSession();
  if (!s || !canActOnSession(s)) return;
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

async function pollSingleLiveSession(session) {
  if (!session.connected || !session.client || session.busy) return;
  session.busy = true;
  try {
    await readStatusAndConfig(session, session.client);
  } catch {
    // Transport handles fatal disconnect.
  } finally {
    session.busy = false;
    renderAll(false);
  }
}

async function pollLiveSessions() {
  if (globalBusy || isPoolMode()) return;
  const list = liveConnectedSessions().filter(s => !s.busy);
  if (!list.length) return;
  await Promise.allSettled(list.map(s => pollSingleLiveSession(s)));
}

function scheduleNextPoll() {
  if (pollTimer) clearTimeout(pollTimer);
  const wait = isPoolMode() ? POOL_POLL_MS : LIVE_POLL_MS;
  pollTimer = setTimeout(async () => {
    try {
      if (!globalBusy) {
        if (isPoolMode()) {
          if (bleSessions().length > 0 || localBleSessions().length > 0) {
            await runPoolSweep({ alsoConfig: false, autoProbeRing: true, showProgress: true });
          }
        } else {
          await pollLiveSessions();
        }
      }
    } finally {
      scheduleNextPoll();
    }
  }, wait);
}

$('scan-all-local')?.addEventListener('click', () => scanAllLocalM5s({ probeRings: true }));
$('connect-ble')?.addEventListener('click', addBleCapsule);
$('connect-all-ble')?.addEventListener('click', connectAllAuthorizedBle);
$('connect-usb')?.addEventListener('click', addUsbCapsule);
$('refresh-all')?.addEventListener('click', refreshAllSessions);
$('disconnect-all')?.addEventListener('click', disconnectAllSessions);
$('disconnect')?.addEventListener('click', () => { const s = getSelectedSession(); if (s) disconnectSession(s); });
$('identify')?.addEventListener('click', () => { const s = getSelectedSession(); if (s) identifySession(s); });
$('check-ring-battery')?.addEventListener('click', () => { const s = getSelectedSession(); if (s) probeRingForSession(s); });

$('check-battery')?.addEventListener('click', () => runOnSelected(async s => {
  await withSessionClient(s, async client => {
    if (client.callBatch) {
      const [st] = await client.callBatch([{ op: 'status.get' }]);
      s.status = st;
      s.lastSyncAt = Date.now();
    } else {
      await readStatusAndConfig(s, client);
    }
  }, { priority: true });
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
  await withSessionClient(s, async client => {
    if (client.callBatch) {
      const [st, cf] = await client.callBatch([{ op: 'status.get' }, { op: 'config.get' }]);
      s.status = st;
      s.config = validateConfig(cf);
      s.lastSyncAt = Date.now();
    } else {
      await readStatusAndConfig(s, client, { alsoConfig: true });
    }
  }, { priority: true });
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
    setMessage(`正在向 ${capsuleIdOf(s).id} 保存并读回确认…`);
    const verified = await withSessionClient(s, async client => {
      if (client.callBatch) {
        const ops = [
          { op: 'status.get' },
          { op: 'config.set', params: validated },
          { op: 'config.get' },
        ];
        if ((s.status?.ring_bat || s.status?.ring_battery) && validated.ring_id) {
          ops.push({ op: 'ring.battery' });
        }
        const replies = await client.callBatch(ops);
        s.status = replies[0];
        s.lastSyncAt = Date.now();
        const saved = replies[1];
        const readBack = replies[2];
        const expected = { ...validated, revision: validated.revision + 1 };
        if (JSON.stringify(validateConfig(saved)) !== JSON.stringify(validateConfig(readBack)) ||
            JSON.stringify(validateConfig(readBack)) !== JSON.stringify(expected)) {
          throw new Error('保存后的配置发生变化，请重新读取确认。');
        }
        return validateConfig(readBack);
      }
      // Firmware's atomic lease closes the race with a physical capture button.
      await readStatusAndConfig(s, client);
      if (isSessionLocked(s)) throw new Error('M5 正在采集或保存数据，不能修改编号。');
      const saved = await client.call('config.set', validated);
      const readBack = await client.call('config.get');
      const expected = { ...validated, revision: validated.revision + 1 };
      if (JSON.stringify(validateConfig(saved)) !== JSON.stringify(validateConfig(readBack)) ||
          JSON.stringify(validateConfig(readBack)) !== JSON.stringify(expected)) {
        throw new Error('保存后的配置发生变化，请重新读取确认。');
      }
      if ((s.status?.ring_bat || s.status?.ring_battery) && validated.ring_id && s.status.state === 'idle') {
        await client.call('ring.battery').catch(() => {});
      }
      return validateConfig(readBack);
    }, { priority: true });
    s.config = verified;
    if (s.localRingBattery && s.localRingBattery.ringId !== s.config.ring_id) s.localRingBattery = null;
    dirty = false;
    renderAll(true);
    setMessage(`已保存到 ${capsuleIdOf(s).displayName}，并读回确认。默认设备编号已更新。`);
    if ((s.status?.ring_bat || s.status?.ring_battery) && s.config.ring_id && s.status.state === 'idle') {
      setTimeout(() => {
        if (sessions.has(s.key) && !s.busy) {
          if (s.kind === 'local-ble' || (isPoolMode() && s.kind === 'ble')) {
            syncPooledBleSession(s, { autoProbeRing: false }).catch(() => {});
          } else {
            pollSingleLiveSession(s);
          }
        }
      }, 3500);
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

renderAll(true);
scheduleNextPoll();

probeLocalBleServer().then(async cap => {
  if (!cap.available) return;
  localBleAvailable = true;
  localBleConcurrency = cap.concurrency;
  const serverRoster = await loadLocalRoster();
  if (serverRoster) {
    const norm = normalizeRoster(serverRoster);
    if (Object.keys(norm.numbers).length > 0 || norm.excluded.length > 0) {
      roster = norm;
      persistRoster(false);
    } else if (Object.keys(roster.numbers).length > 0 || roster.excluded.length > 0) {
      persistRoster(true);
    }
  }
  const bleBtn = $('connect-ble');
  if (bleBtn) {
    bleBtn.classList.remove('primary');
    bleBtn.textContent = '蓝牙单选添加';
  }
  setText('compatibility', `本地一键蓝牙服务已连接（${cap.concurrency} 路并发池，免 Chrome 单选弹窗）：直接点「一键扫描全部 M5」即可按固定序号一次读齐附近所有 M5 与对应戒指电量。`);
  if (sessions.size === 0) {
    setMessage('本地一键蓝牙模式已就绪，点击上方「一键扫描全部 M5」即可自动拉取附近全部设备。');
  }
  renderAll(false);
});
