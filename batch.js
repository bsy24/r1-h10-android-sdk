import { runBoundedPool } from './protocol.js';

const $ = selector => document.querySelector(selector);
const dialog = $('#batch-dialog');
const trigger = $('#batch');
const sport = $('#batch-sport');
const day = $('#batch-day');
const items = $('#batch-items');
const count = $('#batch-count');
const all = $('#batch-all');
const back = $('#batch-back');
const next = $('#batch-next');

export function setupBatch({ rows, categories, today, recordTitle, render, syncJobs, api }) {
  let phase = 'idle';
  let entries = [];
  let submitting = false;

  function item(title, note = '', error = false, check = null) {
    const line = document.createElement('div');
    line.className = 'batch-item';
    const name = document.createElement(check ? 'label' : 'strong');
    name.textContent = title;
    if (check) name.prepend(check);
    const status = document.createElement('span');
    status.textContent = note;
    status.classList.toggle('bad', error);
    line.append(name, status);
    items.append(line);
    return {name, status};
  }

  function checkbox(checked = false, disabled = false) {
    const box = document.createElement('input');
    box.type = 'checkbox';
    box.checked = checked;
    box.disabled = disabled;
    return box;
  }

  function updateSelection() {
    const available = [...items.querySelectorAll('input:enabled')];
    const n = available.filter(box => box.checked).length;
    all.disabled = !available.length;
    all.checked = n > 0 && n === available.length;
    all.indeterminate = n > 0 && !all.checked;
    const choosing = phase === 'devices';
    count.textContent = '已选 ' + n + (choosing ? ' 台' : ' 条');
    next.disabled = !n || !sport.value || !day.validity.valid;
  }

  function resetList() {
    items.replaceChildren();
    items.scrollTop = 0;
    all.parentElement.hidden = false;
    next.hidden = false;
    back.hidden = phase === 'devices';
    sport.disabled = day.disabled = phase !== 'devices';
  }

  function choose(keep = false) {
    const previous = new Set(keep ? entries.map(entry => entry.row.board) : []);
    phase = 'devices';
    resetList();
    next.textContent = '读取记录';
    back.textContent = '重选设备';
    sport.replaceChildren(new Option('请选择运动种类',''), ...categories().map(s => new Option(s,s)));
    if (!keep) day.value = today();
    else sport.value = entries[0]?.sport || '';
    entries = rows.map(row => {
      const unavailable = row.busy || row.job?.busy ? '忙碌中' : row.job?.retry ? '待重试上传' : '';
      const check = checkbox(!unavailable && previous.has(row.board), !!unavailable);
      const {name} = item('M5 ' + row.number, unavailable, false, check);
      const board = document.createElement('small');
      board.textContent = row.board;
      name.append(board);
      return {row, check};
    });
    updateSelection();
  }

  function review() {
    phase = 'review';
    resetList();
    next.textContent = '上传至清华云盘';
    for (const entry of entries) {
      const {row, job} = entry;
      const title = 'M5 ' + row.number;
      const error = entry.error || job?.error;
      entry.records = [];
      if (error) {
        item(title, job?.offline || error.startsWith('未发现') ? '未发现设备' : error, true);
        continue;
      }
      const pending = job.sessions.filter(id => !job.details[id].receipt);
      const ids = pending.filter(id => !job.details[id].day || job.details[id].day === day.value);
      if (!ids.length) {
        item(title, pending.length ? '日期不符' : job.sessions.length ? '已全部上传' : '无记录');
        continue;
      }
      for (const id of ids) {
        const check = checkbox(ids.length === 1);
        entry.records.push({id, check});
        const text = recordTitle(job.details[id], job.sessions.indexOf(id));
        item(title + '　' + text, '', false, check);
      }
    }
    updateSelection();
  }

  function progressView() {
    resetList();
    all.parentElement.hidden = true;
    back.hidden = next.hidden = true;
    for (const entry of entries) {
      entry.status = item('M5 ' + entry.row.number, '排队中').status;
    }
  }

  function refresh() {
    if (phase !== 'reading' && phase !== 'sending') return;
    const sending = phase === 'sending';
    let finished = 0, failed = 0, warnings = 0;
    for (const entry of entries) {
      const current = entry.row.job;
      if (entry.job && current?.id === entry.job.id) entry.job = current;
      const {job, status} = entry;
      if (!job && !entry.error) continue;
      const error = entry.error || job?.error;
      const n = job?.batch?.length || 0;
      const done = job?.batch?.filter(id => job.details[id].receipt).length || 0;
      if (job?.busy) {
        status.textContent = (n > 1 ? (job.batch.indexOf(job.session) + 1) + '/' + n + ' · ' : '') + job.text;
        continue;
      }
      finished++;
      const receipts = (job?.batch || []).map(id => job.details[id].receipt);
      const warning = receipts.find(r => r?.cleanup_error)?.cleanup_error;
      if (warning && !error) warnings++;
      if (error) failed++;
      status.classList.toggle('bad', !!error || !!warning);
      if (error && n > 1 && job.failures) {
        const failures = Object.entries(job.failures).map(([id, reason]) =>
          '记录 ' + (job.sessions.indexOf(id) + 1) + ' · ' + reason);
        status.textContent = ['已上传 ' + done + '/' + n, ...failures].join('\n');
      } else if (warning && !error) {
        status.textContent = '已上传，清理待确认 · ' + warning;
      } else if (sending && !error && receipts.length && receipts.every(r => r?.cleared)) {
        status.textContent = '已上传并清理 SD 卡';
      } else if (sending && !error && receipts.some(r => r?.calibrations === 1 && !r.cleared)) {
        status.textContent = '已上传，单次校准原件已保留';
      } else {
        status.textContent = error || (sending ? '已上传' : '已读取');
      }
    }
    const tally = finished + '/' + entries.length + ' 台';
    count.textContent = tally;
    trigger.textContent = (sending ? '传输 ' : '读取 ') + tally;
    if (submitting || finished !== entries.length) return;
    trigger.textContent = '批量传输';
    if (!sending) return review();
    phase = 'done';
    count.textContent = '完成 ' + (finished - failed) + ' 台' + (failed ? ' · 异常 ' + failed + ' 台' : '') +
      (warnings ? ' · 清理待确认 ' + warnings + ' 台' : '');
    next.hidden = next.disabled = false;
    next.textContent = '完成';
    back.hidden = false;
    back.textContent = '新建批次';
    if (!dialog.open) trigger.textContent = '批量传输 · 查看结果';
  }

  async function submit() {
    const sending = phase === 'review';
    if (sending) {
      for (const entry of entries) entry.ids = entry.records.filter(r => r.check.checked).map(r => r.id);
      entries = entries.filter(e => e.ids.length);
    } else {
      entries = entries.filter(e => e.check.checked);
      for (const entry of entries) entry.sport = sport.value;
    }
    phase = sending ? 'sending' : 'reading';
    submitting = true;
    progressView();
    for (const entry of entries) {
      const { row } = entry;
      entry.listing = entry.job?.id;
      entry.job = null;
      if (row.busy || row.job?.busy || row.job?.retry) {
        entry.error = '设备忙，请稍后重试';
        continue;
      }
      row.busy = '排队中';
      row.starting = true;
      render(row);
    }
    await runBoundedPool(entries, 4, async entry => {
      if (entry.error) return;
      const { row } = entry;
      try {
        const payload = sending ? {action:'batch', listing_id:entry.listing, session:entry.ids,
                                   sport:sport.value, day:day.value} : {action:'list'};
        const { job } = await api('transfer', {board:row.board, ...payload});
        entry.job = row.job = job;
        if (sending) {
          row.state = null;
          row.note = row.error = '';
        }
      } catch (err) {
        entry.error = err.message;
      } finally {
        row.starting = false;
        row.busy = '';
        render(row);
        refresh();
      }
    });
    submitting = false;
    refresh();
    if (entries.some(e => e.job?.busy)) syncJobs();
  }

  trigger.onclick = () => {
    if (phase === 'idle') choose();
    dialog.showModal();
  };
  dialog.onclose = () => {
    if (phase === 'devices' || phase === 'done') {
      phase = 'idle';
      trigger.textContent = '批量传输';
    }
  };
  all.onchange = () => {
    for (const box of items.querySelectorAll('input:enabled')) box.checked = all.checked;
    updateSelection();
  };
  items.onchange = sport.onchange = day.oninput = updateSelection;
  back.onclick = () => choose(phase === 'review');
  next.onclick = () => {
    if (phase === 'done') dialog.close();
    else if (!next.disabled && sport.reportValidity() && day.reportValidity()) submit();
  };
  return refresh;
}
