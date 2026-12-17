const $ = selector => document.querySelector(selector);
const dialog = $('#preferences');

function optionList(element, values) {
  element.replaceChildren(...values.map(value => new Option(value, value)));
}

export function setupSettings(api, applySettings) {
  let draft;
  function tab(devices) {
    $('#bindings').hidden = true;
    $('#bindings-tab').setAttribute('aria-pressed', 'false');
    $('#apply').hidden = false;
    $('#devices-tab').setAttribute('aria-pressed', String(devices));
    $('#sports-tab').setAttribute('aria-pressed', String(!devices));
    $('#devices-settings').hidden = !devices;
    $('#sports-settings').hidden = devices;
    $('#settings-error').textContent = '';
  }
  const message = error => { $('#settings-error').textContent = error.message || error; };
  function listItem(list, input, label) {
    const item = document.createElement('div');
    const remove = document.createElement('button');
    remove.textContent = '移除';
    remove.onclick = () => item.remove();
    item.append(input);
    if (label) {
      const span = document.createElement('span');
      span.textContent = label;
      item.append(span);
    }
    item.append(remove);
    list.append(item);
    return item;
  }
  function addBoard(board, number) {
    const input = document.createElement('input');
    input.type = 'number';
    input.min = '1';
    input.max = '9999';
    input.setAttribute('aria-label', board + ' 序号');
    input.value = number;
    const item = listItem($('#devices-list'), input, board);
    item.dataset.board = board;
    return item;
  }
  function addSport(value) {
    const input = document.createElement('input');
    input.maxLength = 40;
    input.value = value;
    input.setAttribute('aria-label', '运动名称');
    return listItem($('#sports-list'), input);
  }
  $('#devices-tab').onclick = () => tab(true);
  $('#sports-tab').onclick = () => tab(false);
  $('#bindings-tab').onclick = async () => {
    tab(false);
    $('#sports-settings').hidden = $('#apply').hidden = true;
    $('#sports-tab').setAttribute('aria-pressed', 'false');
    $('#bindings-tab').setAttribute('aria-pressed', 'true');
    $('#bindings').hidden = false;
    const list = $('#binding-items');
    list.textContent = '读取中…';
    try {
      const { history } = await api('bindings');
      list.replaceChildren();
      if (!history.length) list.textContent = '暂无共享记录';
      for (const { board, at, config } of history.reverse()) {
        const item = document.createElement('article');
        const n = draft.roster.numbers[board];
        const fields = [
          ['strong', n ? 'M5 ' + n : '已移除'],
          ['span', 'Polar ' + (config.polar_id || '—') + ' · 戒指 ' + (config.ring_id || '—')],
          ['small', board], ['small', new Date(at).toLocaleString('zh-CN',{hour12:false}) + ' 同步']
        ];
        for (const [tag, value] of fields) {
          const element = document.createElement(tag);
          element.textContent = value;
          item.append(element);
        }
        list.append(item);
      }
    } catch (err) { list.textContent = err.message; }
  };
  $('#settings').onclick = async () => {
    try {
      draft = await api('settings');
      $('#devices-list').replaceChildren();
      $('#sports-list').replaceChildren();
      $('#add-board').reset();
      $('#add-sport').reset();
      $('#nearby').replaceChildren();
      Object.entries(draft.roster.numbers).sort((a,b) => a[1]-b[1]).forEach(([id, n]) => addBoard(id, n));
      draft.sports.forEach(addSport);
      tab(true);
      dialog.showModal();
    } catch (err) { $('#error').textContent = err.message; }
  };
  const boardItems = () => Array.from($('#devices-list').children);
  $('#find-boards').onclick = async () => {
    const button = $('#find-boards');
    button.disabled = true;
    message('查找中…');
    try {
      const { names } = await api('discover', {});
      const ids = names.filter(n => /^Capsule-[A-F0-9]{12}$/.test(n)).map(n => n.slice(8))
        .filter(id => !boardItems().some(item => item.dataset.board === id));
      optionList($('#nearby'), ids);
      $('#new-board').value = ids[0] || '';
      $('#new-board').focus();
      message(ids.length ? '' : '未发现新设备');
    } catch (err) { message(err); } finally { button.disabled = false; }
  };
  $('#add-board').onsubmit = event => {
    event.preventDefault();
    const input = $('#new-board');
    const board = input.value.trim().toUpperCase().replace(/^CAPSULE-/, '').replaceAll(':', '');
    if (!/^[A-F0-9]{12}$/.test(board)) return message('请输入 12 位 M5 编号');
    const items = boardItems();
    if (items.some(item => item.dataset.board === board)) return message('该 M5 已在清单内');
    const taken = new Set(items.map(item => Number(item.firstChild.value)));
    let n = 1;
    while (taken.has(n)) n++;
    addBoard(board, n).scrollIntoView({ block: 'nearest' });
    input.value = '';
    message('');
  };
  $('#add-sport').onsubmit = event => {
    event.preventDefault();
    const input = $('#new-sport');
    if (!input.value.trim()) return message('请输入运动名称');
    addSport(input.value.trim()).scrollIntoView({ block: 'nearest' });
    input.value = '';
    message('');
  };
  $('#apply').onclick = async () => {
    const numbers = Object.fromEntries(boardItems().map(item => [item.dataset.board, Number(item.firstChild.value)]));
    const sports = Array.from(document.querySelectorAll('#sports-list input'), el => el.value.trim());
    if ($('#new-board').value.trim() || $('#new-sport').value.trim()) return message('请先添加或清空输入框');
    $('#apply').disabled = true;
    try {
      const data = await api('settings', { revision: draft.revision, sports,
        roster: { numbers, excluded: draft.roster.excluded } });
      applySettings(data);
      dialog.close();
    } catch (err) { message(err); } finally { $('#apply').disabled = false; }
  };
}

export function setupRingQuery(readRingBatteryLocal, rows, render, queryAll) {
  const view = $('#ring-dialog');
  const result = $('#ring-result');
  const input = $('#ring-number');
  const button = $('#ring-query button');
  const trigger = $('#ring-all');
  input.oninput = () => {
    result.textContent = '';
    const single = !!input.value.trim();
    button.textContent = single ? '查询' : '查询全部';
    button.disabled = !single && !rows.length;
  };
  trigger.onclick = () => {
    input.value = '';
    input.oninput();
    optionList($('#ring-ids'), [...new Set(rows.map(r => r.config?.ring_id).filter(Boolean))].sort());
    view.showModal();
    input.focus();
  };
  $('#ring-query').onsubmit = async event => {
    event.preventDefault();
    if (button.disabled) return;
    if (!input.value.trim()) {
      view.close();
      return queryAll();
    }
    const id = input.value.trim().replace(/^RR_/i, '').trim();
    if (!id) return;
    result.className = '';
    result.textContent = '查询中…';
    button.disabled = input.disabled = trigger.disabled = true;
    try {
      const data = await readRingBatteryLocal(id);
      if (data.ringId !== id) throw new Error('戒指编号不符');
      result.textContent = id + ' · ' + data.percent + '%';
      for (const row of rows.filter(row => row.config?.ring_id === id)) {
        row.percent = data.percent;
        row.ringError = '';
        render(row);
      }
    } catch (err) {
      result.className = 'bad';
      result.textContent = err.message;
    } finally { button.disabled = input.disabled = trigger.disabled = false; }
  };
}
document.querySelectorAll('button.dismiss').forEach(el => { el.onclick = () => el.closest('dialog').close(); });

export function setupCard(api, selected, duration, render) {
  const view = $('#card-dialog');
  const list = $('#card-items');
  const message = $('#card-message');
  const remove = $('#card-delete');
  const all = $('#card-all');
  const filter = $('#card-filter');
  const categories = ['已完成', '已上传', '仅一次校准', '未校准'];
  function category(info) {
    if (info.error) return '无法判断';
    if (info.uploaded) return '已上传';
    if (!info.partial) return '已完成';
    if (info.calibrations === 1) return '仅一次校准';
    if (info.calibrations === 0) return '未校准';
    return info.calibrations === 2 ? '收尾异常' : '无法判断';
  }
  function populate(items) {
    const counts = new Map(categories.map(key => [key, 0]));
    filter.replaceChildren(new Option('全部 (' + items.length + ')', ''));
    for (const [index, item] of items.entries()) {
      const key = category(item);
      counts.set(key, (counts.get(key) || 0) + 1);
      display(item, key, index);
    }
    for (const [key, n] of counts) {
      const option = new Option(key + ' (' + n + ')', key);
      option.disabled = !n;
      filter.add(option);
    }
  }
  filter.onchange = () => {
    for (const label of list.children) {
      label.hidden = !!filter.value && label.dataset.category !== filter.value;
      if (label.hidden) label.querySelector('input').checked = false;
    }
    updateSelection();
  };
  let row, token, changed, busy;
  const visible = () => [...list.querySelectorAll('label:not([hidden]) input')].filter(input => input.value);
  const checked = () => visible().filter(input => input.checked);
  function updateSelection() {
    const total = visible().length;
    const n = checked().length;
    $('#card-selection').hidden = !list.children.length;
    $('#card-count').textContent = '已选 ' + n + ' / ' + total;
    all.disabled = busy || !total;
    all.indeterminate = n > 0 && n < total;
    all.checked = n > 0 && n === total;
    remove.disabled = busy || !n;
  }
  function lock(value) {
    busy = value;
    filter.disabled = value;
    $('#card-close').disabled = value && changed;
    $('#card-refresh').disabled = value;
    for (const input of list.querySelectorAll('input')) input.disabled = value || !input.value;
    updateSelection();
  }
  function display(info, key, index) {
    const label = document.createElement('label');
    label.dataset.category = key;
    label.title = info.id;
    const input = document.createElement('input');
    input.type = 'checkbox';
    input.value = info.error ? '' : info.id;
    input.dataset.uploaded = String(!!info.uploaded);
    const data = document.createElement('span');
    data.textContent = [String(index + 1).padStart(2, '0'), info.day, info.sport,
      duration(info.duration_ms, info.duration_estimated), info.ring && '戒指 ' + info.ring].filter(Boolean).join(' · ');
    const detail = document.createElement('small');
    detail.textContent = info.error || (Number.isFinite(info.size) ? (info.size / 1048576).toFixed(2) + ' MB' : '');
    if (detail.textContent) data.append(detail);
    const state = document.createElement('strong');
    state.textContent = key;
    state.className = key === '已上传' ? 'saved' : key === '已完成' ? '' : key === '仅一次校准' ? 'once' : 'bad';
    label.append(input, data, state);
    list.append(label);
  }
  let generation = 0;
  async function read(reuse = false) {
    const id = ++generation;
    list.replaceChildren();
    message.className = '';
    message.textContent = '读取目录…';
    lock(true);
    try {
      const result = await api('card', {board:row.board, action:'preview',
        listing_id:reuse ? row.job?.id : undefined});
      if (id !== generation) return;
      token = result.token;
      populate(result.items);
      message.textContent = result.items.length ? '' : '没有记录';
    } catch (err) {
      if (id !== generation) return;
      message.textContent = err.message;
      message.className = 'bad';
    } finally { if (id === generation) lock(false); }
  }
  $('#card').onclick = () => {
    row = selected();
    changed = false;
    $('#card-title').textContent = 'M5 ' + row.number + ' · 清理 SD 卡';
    view.showModal();
    read(true);
  };
  view.oncancel = event => { if (busy && changed) event.preventDefault(); };
  $('#card-close').onclick = () => view.close();
  view.onclose = () => {
    generation++;
    if (changed) {
      row.job = null;
      render(row);
      $('#device-dialog').close();
    }
  };
  $('#card-refresh').onclick = () => read();
  list.onchange = updateSelection;
  all.onchange = () => {
    for (const box of visible()) box.checked = all.checked;
    updateSelection();
  };
  remove.onclick = async () => {
    const boxes = checked();
    if (!boxes.length || busy) return;
    const unsaved = boxes.filter(b => b.dataset.uploaded !== 'true').length;
    const warning = unsaved ? '其中 ' + unsaved + ' 段未确认上传，可能是唯一副本。\n' : '';
    if (!confirm('永久删除 M5 ' + row.number + ' SD 卡上的 ' + boxes.length + ' 个片段？\n' +
        warning + '无法撤销。保留电脑和云盘文件。')) return;
    changed = true;
    lock(true);
    const sessions = boxes.map(b => b.value);
    message.textContent = '连接 M5…';
    let timer;
    const poll = async () => {
      try {
        const state = await api('card', {board:row.board, action:'progress', token});
        if (timer && state.text) message.textContent = state.text;
      } catch { /* The delete response reports the definitive result. */ }
      if (timer) timer = setTimeout(poll, 900);
    };
    timer = setTimeout(poll, 900);
    try {
      const result = await api('card', {board:row.board, action:'delete', token,
        confirm:true, sessions});
      message.textContent = '已删除 ' + result.deleted.length + ' 个片段' + (result.warning ? ' · ' + result.warning : '');
      message.className = result.warning ? 'bad' : '';
    } catch (err) {
      message.textContent = err.message + '，请重新读取';
      message.className = 'bad';
    } finally {
      clearTimeout(timer);
      timer = null;
      list.replaceChildren();
      lock(false);
    }
  };
}
