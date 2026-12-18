import { configurationLocked, parseRingBattery, runBoundedPool, validateConfig } from './protocol.js';
import { pickNearbySensorId, readRingBatteryLocal } from './transport.js';
import { setupSettings, setupRingQuery, setupCard } from './preferences.js';
import { setupBatch, progressText, cleanupWarning, uploadedText } from './batch.js';

const $ = selector => document.querySelector(selector);
const dialog = $('#device-dialog');
const rows = [];
let sports = [], activeConfig;
const phases = { idle: '可连接', recording: '采集中', ready: '已就绪', saving: '保存中',
  connecting: '连接中', opening: '校准中', closing: '校准中', aligned: '已校准', configuring: '配置中' };
let selected, mode, refreshBatch, polling = false;

async function api(endpoint, body) {
  const res = await fetch('./api/' + endpoint, body ? {
    method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body),
  } : { cache: 'no-store' });
  const result = await res.json();
  if (!res.ok || !result.ok) throw new Error(result.error || '请求失败');
  return result;
}

function feedback(text = '', error = false) {
  $('#feedback').textContent = text;
  $('#feedback').className = error ? 'bad' : '';
}

function render(row) {
  const { tr, state, config, job, busy, error } = row;
  const cells = tr.cells;
  const mark = tr.querySelector('.status');
  const active = busy || job?.busy;

  const value = (cell, text) => {
    cell.textContent = text || '—';
    cell.className = text ? '' : 'empty';
  };
  const checking = busy === '查找中';
  mark.textContent = checking ? '查找中' : row.note || (state && (phases[state.state] || state.state)) || '未查找';
  mark.className = 'status ' + (checking ? 'busy' : row.note === '查找失败' ? 'bad' : state ? 'ok' : '');
  mark.title = row.note === '查找失败' ? error : state?.firmware || '';
  const files = tr.querySelector('[data-op=files]');
  files.textContent = job?.busy ? job.text.split(' · ')[0] : '传输';
  const warning = Object.values(job?.details || {}).map(info => cleanupWarning(info.receipt)).find(Boolean);
  files.title = job?.busy ? job.text : job?.error || warning || '';
  files.classList.toggle('bad', !!warning || (!!job?.error && !job.offline));
  const battery = state?.battery;
  value(cells[3], Number.isFinite(battery?.percent) ? battery.percent + '%' : '');
  cells[3].title = battery?.runtime_min != null ? battery.runtime_min + ' 分钟' : '';
  value(cells[4], state?.sd && (state.sd === 'ready' ? '正常' : '异常'));
  value(cells[5], config?.polar_id || (config && '未绑定'));
  value(cells[6], config?.ring_id || (config && '未绑定'));
  const ring = tr.querySelector('[data-op=battery]');
  const percent = row.percent ?? parseRingBattery(state, null, config?.ring_id).percent;
  ring.textContent = row.reading ? '查询中' : row.ringError ? '未读到' :
    percent != null ? percent + '%' : config?.ring_id ? '查询' : '—';
  ring.title = row.ringError || '直连戒指查询';
  ring.disabled = !!active || !config?.ring_id;
  for (const button of tr.querySelectorAll('.actions button')) {
    button.disabled = !!active && !(button.dataset.op === 'files' && job?.busy);
  }
  tr.querySelector('[data-op=check]').textContent = state ? '重查' : '查找';
}

function updatePairFields() {
  for (const button of document.querySelectorAll('[data-clear]')) {
    button.disabled = !$('#' + button.dataset.clear).value.trim();
  }
  $('#missing-pair').hidden = $('fieldset').disabled || !!($('#polar').value.trim() && $('#ring').value.trim());
}

function showEditor(row, fill = false) {
  if (selected !== row || mode !== 'edit') return;
  const locked = configurationLocked(row.state);
  const disabled = !row.config || locked || !!row.busy;
  $('fieldset').disabled = disabled;
  $('#save').disabled = disabled;
  $('#reload').disabled = !!row.busy;
  $('#identify').disabled = disabled;
  if (fill) {
    $('#polar').value = row.config?.polar_id || '';
    $('#ring').value = row.config?.ring_id || '';
  }
  updatePairFields();
  if (row.busy) feedback(row.busy);
  else if (row.error) feedback(row.error, true);
  else if (locked) feedback('设备忙，无法修改', true);
  else feedback();
}

async function batteryGroup(group, direct = false) {
  const id = group[0].config.ring_id;
  for (const row of group) {
    row.busy = '查询中';
    row.reading = true;
    row.ringError = '';
    render(row);
  }
  try {
    const { percent, ringId } = await readRingBatteryLocal(id, direct ? undefined : group[0].board);
    if (ringId !== id || !Number.isInteger(percent) || percent < 0 || percent > 100)
      throw new Error('戒指读数无效');
    for (const row of group) row.percent = percent;
  } catch (err) {
    for (const row of group) row.ringError = err.message;
  } finally {
    for (const row of group) {
      row.reading = false;
      row.busy = '';
      render(row);
    }
  }
}

async function operate(row, action, config) {
  if (row.busy || row.job?.busy) return;
  if (action === 'battery') return batteryGroup([row], true);
  row.busy = { check: '查找中', save: '保存中', identify: '响铃中' }[action];
  row.note = row.error = row.ringError = '';
  render(row);
  showEditor(row);
  try {
    const data = await api('device', { board: row.board, action, config });
    if (data.status.name !== 'Capsule-' + row.board) throw new Error('M5 编号不符');
    row.state = data.status;
    row.config = validateConfig(data.config);
    row.percent = null;
    row.note = '';
  } catch (err) {
    if (action === 'check' || action === 'save') row.state = row.percent = null;
    if (action === 'save') row.config = null;
    if (err.message.startsWith('未发现')) row.note = '未发现';
    else {
      row.error = err.message;
      if (action === 'check') row.note = '查找失败';
    }
  } finally {
    row.busy = '';
    render(row);
    showEditor(row, action === 'check');
    if (selected === row && mode === 'edit') {
      if (row.note === '未发现') feedback(row.note, true);
      if (action === 'save' && !row.error && row.state) dialog.close();
    }
  }
}

async function checkAll(batteries = false) {
  $('#ring-all').disabled = $('#check-all').disabled = true;
  $('#error').textContent = '';
  const targets = rows.filter(r => !r.busy && !r.job?.busy && selected !== r);
  const needsCheck = targets.filter(row => !batteries || !row.config || (row.state && configurationLocked(row.state)));
  const button = $('#ring-all');
  if (batteries) button.textContent = '查询中…';
  for (const row of needsCheck) {
    row.busy = '查找中';
    row.error = row.note = row.ringError = '';
    render(row);
  }
  try {
    const { names } = await api('discover', {});
    const nearby = [];
    for (const row of needsCheck) {
      if (names.includes('Capsule-' + row.board)) {
        nearby.push(row);
      } else {
        row.busy = '';
        row.state = row.percent = null;
        row.note = '未发现';
        render(row);
      }
    }
    await runBoundedPool(nearby, 3, row => {
      row.busy = '';
      return operate(row, 'check');
    });
    if (batteries) {
      const groups = new Map();
      for (const row of targets) {
        const id = row.config?.ring_id;
        if (!id || (row.state && configurationLocked(row.state)) || row.busy || row.job?.busy || selected === row) continue;
        if (!groups.has(id)) groups.set(id, []);
        groups.get(id).push(row);
        row.busy = '待查询';
        render(row);
      }
      if (groups.size) {
        await runBoundedPool(groups.values(), 3, group => batteryGroup(group));
        const missed = [...groups].filter(([id, group]) => group.every(row =>
          row.ringError && !/采集中|配对已更改|设备忙/.test(row.ringError) &&
          row.config?.ring_id === id && !row.busy && !row.job?.busy && row !== selected));
        if (missed.length) {
          button.textContent = '补查中…';
          await api('discover', {});
          await runBoundedPool(missed, 2, ([id, group]) => {
            if (group.every(row => row.config?.ring_id === id && !row.busy && !row.job?.busy && row !== selected))
              return batteryGroup(group);
          });
        }
      }
    }
  } catch (err) {
    $('#error').textContent = err.message;
    for (const row of targets) {
      if (['查找中', '待查询'].includes(row.busy)) { row.busy = ''; render(row); }
    }
  } finally {
    button.textContent = '戒指电量全部查询';
    $('#ring-all').disabled = $('#check-all').disabled = false;
  }
}

function duration(ms, estimated = false) {
  if (!Number.isFinite(ms)) return '时长未知';
  const s = estimated ? Math.round(ms / 1000) : Math.floor(ms / 1000);
  return (estimated ? '约 ' : '') + (s >= 3600 ? Math.floor(s / 3600) + ' 小时 ' : '') +
    (s >= 60 ? Math.floor(s / 60) % 60 + ' 分 ' : '') +
    String(s % 60).padStart(2, '0') + ' 秒';
}

function beijingToday() {
  return new Date(Date.now() + 8 * 3600000).toISOString().slice(0, 10);
}

function recordTitle(detail, i) {
  const { receipt, ring } = detail;
  // Legacy receipts without a known collection date only have the upload day.
  const day = receipt && receipt.time_source !== 'unknown' ? receipt.day : detail.day;
  return [String(i + 1).padStart(2,'0'), day, receipt?.sport, duration(detail.duration_ms, detail.duration_estimated),
    !day && ring && '戒指 ' + ring, detail.calibrations === 1 && '仅一次校准',
    receipt ? '已上传' : detail.calibrations !== 1 && '已完成'].filter(Boolean).join(' · ');
}

function selectedRecord() {
  return selected?.job?.details?.[$('#session').value] || {};
}

function changeRecord() {
  const job = selected.job;
  const info = selectedRecord();
  const receipt = info.receipt;
  const pending = job.retry || job.busy ? job.label : null;
  $('#classification').hidden = !$('#session').value || !!receipt;
  $('#cleanup-note').hidden = !$('#session').value || !!receipt || !!job.busy;
  const sport = $('#sport');
  sport.replaceChildren(new Option('请选择运动种类', ''), ...sports.map(s => new Option(s,s)));
  if (pending && !sports.includes(pending.sport)) sport.add(new Option(pending.sport,pending.sport));
  sport.value = pending?.sport || '';
  sport.disabled = !!pending;
  $('#day').value = pending?.day || info.day || beijingToday();
  $('#day').disabled = !!pending;
  $('#send').hidden = !!receipt;
  $('#send').disabled = !!job.busy || !sport.value || !$('#session').value;
  $('#send').textContent = job.retry ? '重试上传' : '上传至清华云盘';
  $('#card').disabled = !!job.busy || !!job.retry;
  $('#repair').parentElement.hidden = !!receipt || !!job.busy || !!job.retry || !$('#session').value;
  $('#stop-transfer').hidden = !job.busy || !job.labels;
  $('#stop-transfer').disabled = !!job.stopping;
  if (job.busy) feedback(progressText(job));
  else if (receipt) {
    if (job.offline) feedback('未连上 M5，仅显示本机上传记录 · ' + uploadedText(receipt), !!cleanupWarning(receipt));
    else if (cleanupWarning(receipt)) feedback(uploadedText(receipt), true);
    else if (receipt.calibrations === 1 && !receipt.cleared) feedback('已上传，SD 卡原件已保留');
    else feedback(uploadedText(receipt));
    const path = document.createElement('small');
    path.textContent = receipt.remote.slice(0,receipt.remote.lastIndexOf('/')+1);
    $('#feedback').append(path);
  } else if (job.error && (!job.session || job.session === $('#session').value)) feedback(job.error, true);
  else feedback($('#session').value ? '' : '暂无可上传记录');
}

function showFiles(row) {
  if (selected !== row || mode !== 'files') return;
  const job = row.job;
  const sessions = job.sessions || [];
  const select = $('#session');
  const prev = select.value;
  select.replaceChildren(...sessions.map((id,i) => new Option(recordTitle(job.details?.[id] || {},i), id)));
  if (sessions.includes(prev)) select.value = prev;
  if (job.session && sessions.includes(job.session)) select.value = job.session;
  select.disabled = !!job.busy || !!job.retry || !sessions.length;
  $('#list').disabled = !!job.busy;
  changeRecord();
}

$('#session').onchange = changeRecord;
$('#sport').onchange = () => { $('#send').disabled = !$('#sport').value; };

async function syncJobs() {
  if (polling) return;
  polling = true;
  try {
    do {
      const { jobs } = await api('jobs');
      for (const row of rows) {
        const job = jobs['Capsule-' + row.board];
        if (!job || row.starting) continue;
        if (row.job && !row.job.busy && row.job.id === job.id) continue;
        row.job = job;
        render(row);
        showFiles(row);
      }
      refreshBatch();
      if (!rows.some(r => r.job?.busy)) break;
      await new Promise(resolve => setTimeout(resolve, 800));
    } while (true);
  } catch (err) {
    $('#error').textContent = err.message;
    setTimeout(syncJobs, 3000);
  } finally {
    polling = false;
  }
}

async function start(row, action) {
  if (row.job?.busy) return;
  const session = action === 'list' ? null : $('#session').value;
  const sport = $('#sport').value;
  const day = $('#day').value;
  if (action === 'send' && (!sport || !session || selectedRecord().receipt)) return;
  if (action === 'send' && !$('#day').reportValidity()) return;
  if (session) {
    row.state = null;
    row.error = row.note = '';
  }
  row.starting = true;
  const previous = row.job;
  row.job = { ...previous, busy: true, session, text: '连接中', error: '',
              label: session ? {sport,day} : null };
  if (!session) row.job.sessions = [];
  render(row);
  showFiles(row);
  try {
    row.job = (await api('transfer', { board: row.board, action, session, sport, day,
      repair: action === 'send' && $('#repair').checked })).job;
  } catch (err) {
    row.job = { ...previous, session, busy: false, error: err.message };
  } finally {
    row.starting = false;
  }
  render(row);
  showFiles(row);
  if (row.job.busy) syncJobs();
}


function open(row, action) {
  selected = row;
  mode = action;
  $('#editor').hidden = mode !== 'edit';
  $('#files').hidden = mode !== 'files';
  $('#target').textContent = 'M5 ' + row.number + ' · ' + row.board;
  feedback();
  dialog.showModal();
  if (mode === 'edit') {
    showEditor(row, true);
    if (!row.state) operate(row, 'check');
    else if (!configurationLocked(row.state)) $('#polar').focus();
  } else if (row.job?.busy || row.job?.retry) showFiles(row);
  else start(row, 'list');
}

$('#close').onclick = () => dialog.close();
dialog.onclose = () => { selected = null; };
$('#check-all').onclick = () => checkAll();
$('#list').onclick = () => start(selected, 'list');
$('#send').onclick = () => start(selected, selected.job.retry ? 'retry' : 'send');
$('#stop-transfer').onclick = async () => {
  const row = selected;
  if (!confirm('停止这台 M5 所选记录的自动传输？已下载部分会保留，正在上传的文件会完成校验。')) return;
  try {
    await api('transfer', { board:row.board, action:'stop', job_id:row.job.id });
    syncJobs();
  } catch (err) { feedback(err.message, true); }
};
$('#reload').onclick = () => operate(selected, 'check');
$('#identify').onclick = () => operate(selected, 'identify');
$('#editor').oninput = updatePairFields;
for (const button of document.querySelectorAll('[data-clear]')) {
  button.onclick = () => {
    const input = $('#' + button.dataset.clear);
    input.value = '';
    input.focus();
    updatePairFields();
  };
}
$('#editor').onsubmit = event => {
  event.preventDefault();
  try {
    const config = validateConfig({ revision: selected.config.revision,
      polar_id: $('#polar').value, ring_id: $('#ring').value });
    operate(selected, 'save', config);
  } catch (err) { feedback(err.message, true); }
};
for (const button of document.querySelectorAll('[data-pick]')) {
  button.hidden = !navigator.bluetooth;
  button.onclick = async () => {
    const role = button.dataset.pick;
    const row = selected;
    try {
      const { id } = await pickNearbySensorId(role);
      if (selected === row && mode === 'edit') {
        $('#' + role).value = id;
        updatePairFields();
      }
    } catch (err) {
      if (err.name !== 'NotFoundError') feedback(err.message, true);
    }
  };
}

function applySettings(data) {
  const { roster, pairings, sports: categories } = data;
  activeConfig = configKey(data);
  sports = categories;
  const previous = new Map(rows.map(r => [r.board, r]));
  rows.length = 0;
  $('tbody').replaceChildren();
  for (const [board, number] of Object.entries(roster.numbers).sort((a, b) => a[1] - b[1])) {
    const row = previous.get(board) || { board, tr: $('#row').content.firstElementChild.cloneNode(true) };
    const tr = row.tr;
    tr.cells[0].textContent = number;
    tr.cells[1].textContent = board;
    row.number = number;
    if (pairings?.[board]) {
      const config = validateConfig(pairings[board]);
      if (!row.config || row.config.revision < config.revision || !row.state) {
        if (row.config && (row.config.revision !== config.revision || row.config.ring_id !== config.ring_id ||
                           row.config.polar_id !== config.polar_id)) {
          row.percent = row.state = null;
          row.note = row.error = row.ringError = '';
        }
        row.config = config;
      }
    }
    tr.onclick = event => {
      const action = event.target.closest('button')?.dataset.op;
      if (action === 'battery' || action === 'check') operate(row, action);
      if (action === 'edit' || action === 'files') open(row, action);
    };
    rows.push(row);
    $('tbody').append(tr);
    render(row);
  }
  $('#count').textContent = rows.length + ' 台';
  $('#settings').disabled = false;
  $('#batch').disabled = !rows.length;
  $('#ring-all').disabled = false;
  $('#check-all').disabled = !rows.length;
}
function configKey(data) {
  return JSON.stringify([data.revision, data.pairings]);
}

function showSync(data) {
  const sync = data.sync;
  $('#sync-ok').hidden = !sync?.sequence || !!sync.error || !!sync.pending;
  if (!sync) return;
  const notice = $('#sync-state');
  notice.textContent = sync.error ? (sync.sequence ? '使用本地缓存 · ' : '') + sync.error :
    sync.pending ? '配对同步中' : '';
}

async function refreshTeam() {
  if (document.hidden) return;
  const key = activeConfig;
  try {
    const data = await api('roster');
    if (key !== activeConfig) return;
    showSync(data);
    if (configKey(data) === key) return;
    // Never replace a draft or change the selected board under a user's cursor.
    if (document.querySelector('dialog[open]') || rows.some(row => row.busy || row.job?.busy || row.starting)) {
      $('#sync-ok').hidden = true;
      $('#sync-state').textContent ||= '共享配置已更新，操作结束后刷新';
      return;
    }
    applySettings(data);
  } catch {
    $('#sync-ok').hidden = true;
    $('#sync-state').textContent = '工作台连接中断，正在重连';
  }
}

async function init() {
  setupCard(api, () => selected, duration, render);
  refreshBatch = setupBatch({ rows, categories: () => sports, today: beijingToday, recordTitle, render, syncJobs, api });
  setupSettings(api, applySettings);
  setupRingQuery(readRingBatteryLocal, rows, render, () => checkAll(true));
  const data = await api('roster');
  applySettings(data);
  if (data.sync) {
    showSync(data);
    setInterval(refreshTeam, 2500);
    document.addEventListener('visibilitychange', refreshTeam);
    document.addEventListener('close', refreshTeam, true);
  }
  syncJobs();
}
init().catch(err => { $('#error').textContent = err.message; });
