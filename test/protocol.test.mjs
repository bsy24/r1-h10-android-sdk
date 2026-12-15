import test from 'node:test';
import assert from 'node:assert/strict';
import { validateConfig, configurationLocked, encodeRequest, parseResponse, RpcClient, LineDecoder, UUID, estimateBattery, extractSensorId, captureErrorMessage, formatCapsuleId, parseRingBattery, runBoundedPool, normalizeRoster, getCapsuleSerial, ensureRosterNumber, assignCapsuleSerial, compareByRoster } from '../protocol.js';
import { BleTransport, SerialTransport } from '../transport.js';

const fixture = () => ({ revision: 3, polar_id: 'abcd1234', ring_id: 'R1-a001' });

test('normalizes Polar ID while preserving case-sensitive ring short ID', () => {
  const c = validateConfig(fixture());
  assert.equal(c.polar_id, 'ABCD1234'); assert.equal(c.ring_id, 'R1-a001');
});
test('rejects invalid IDs, revision and UTF-8 byte overflow', () => {
  for (const mutate of [
    c => c.polar_id = '123', c => c.ring_id = 2,
    c => c.revision = -1, c => c.ring_id = '戒'.repeat(11),
    c => c.polar_id = 'AA:BB:CC', c => c.ring_id = '\n',
  ]) { const c = fixture(); mutate(c); assert.throws(() => validateConfig(c)); }
});
test('empty descriptors explicitly clear defaults', () => {
  const c = { revision: 3, polar_id: '', ring_id: '' };
  assert.deepEqual(validateConfig(c), c);
});
test('wire format fits minimum MTU and round-trips UTF-8 configuration', () => {
  const bytes = encodeRequest(123, 'config.set', validateConfig({ ...fixture(), ring_id: '戒指一' }));
  assert.ok(bytes.length <= 385);
  const parts = []; for (let i = 0; i < bytes.length; i += 20) parts.push(bytes.slice(i, i + 20));
  const restored = new Uint8Array(parts.reduce((n, p) => n + p.length, 0));
  let i = 0; for (const p of parts) { restored.set(p, i); i += p.length; }
  assert.equal(JSON.parse(new TextDecoder().decode(restored)).params.ring_id, '戒指一');
  assert.throws(() => encodeRequest(1, 'x', 'x'.repeat(384)));
});
test('ignores stale replies and boot chatter, exposes save failures', () => {
  assert.equal(parseResponse('ESP-ROM log', 5), null);
  assert.equal(parseResponse('{"v":1,"id":4,"ok":true}', 5), null);
  assert.equal(parseResponse('{"v":2,"id":5,"ok":true}', 5), null);
  assert.throws(() => parseResponse('{"v":1,"id":5,"ok":false,"error":"revision_conflict"}', 5), /重新读取/);
});
test('serial decoder reassembles split UTF-8 and rejects a complete oversized line', () => {
  const lines = [], decoder = new LineDecoder(x => lines.push(x), 8), e = new TextEncoder();
  const bytes = e.encode('戒指\n'); for (const byte of bytes) decoder.push(new Uint8Array([byte]));
  decoder.push(e.encode('x'.repeat(30) + '\nOK\n'));
  assert.deepEqual(lines, ['戒指', 'OK']);
});
test('RPC serializes overlapping operations and recovers after an error', async () => {
  let running = 0, max = 0;
  const client = new RpcClient({ async exchange(bytes, id) {
    const request = JSON.parse(new TextDecoder().decode(bytes));
    max = Math.max(max, ++running); await new Promise(r => setTimeout(r, 5)); --running;
    if (request.op === 'fail') throw new Error('lost');
    return { v: 1, id, ok: true, result: request.op };
  } });
  const results = await Promise.allSettled([client.call('one'), client.call('fail'), client.call('three')]);
  assert.equal(max, 1); assert.equal(results[0].value, 'one');
  assert.equal(results[1].status, 'rejected'); assert.equal(results[2].value, 'three');
});
test('BLE transport uses write-with-response, <=20 byte chunks, and polls past stale data', async () => {
  const writes = [], transport = new BleTransport(); let reads = 0;
  transport.closed = false;
  transport.command = { async writeValueWithResponse(bytes) { writes.push(bytes); } };
  transport.response = { async readValue() {
    const id = ++reads > 1 ? 7 : 6;
    return new DataView(new TextEncoder().encode(JSON.stringify({ v: 1, id, ok: true, result: {} })).buffer);
  } };
  const bytes = encodeRequest(7, 'config.set', fixture());
  assert.equal((await transport.exchange(bytes, 7)).id, 7);
  assert.ok(writes.every(x => x.length <= 20));
  assert.equal(writes.reduce((n, x) => n + x.length, 0), bytes.length);
});
test('BLE write failure invalidates connection instead of continuing a partial request', async () => {
  let closed = false; const transport = new BleTransport(() => { closed = true; });
  transport.closed = false; transport.command = { async writeValueWithResponse() { throw new Error('radio lost'); } };
  await assert.rejects(transport.exchange(encodeRequest(1, 'status.get'), 1), /radio lost/);
  assert.equal(closed, true); assert.equal(transport.closed, true);
});
test('BLE readValue retries transient GATT errors while still connected', async () => {
  const transport = new BleTransport();
  transport.closed = false;
  transport.device = { gatt: { connected: true, disconnect() {} } };
  transport.command = { async writeValueWithResponse() {} };
  let attempts = 0;
  transport.response = { async readValue() {
    if (++attempts <= 2) throw new Error('GATT operation failed for unknown reason.');
    return new DataView(new TextEncoder().encode(JSON.stringify({ v: 1, id: 9, ok: true, result: { ok: 1 } })).buffer);
  } };
  const reply = await transport.exchange(encodeRequest(9, 'status.get'), 9);
  assert.equal(reply.id, 9);
  assert.equal(attempts, 3);
  assert.equal(transport.closed, false);
});
test('USB pending response is established before a fast reply arrives', async () => {
  const transport = new SerialTransport(); transport.closed = false;
  transport.writer = { async write() { transport.pending.resolve({ v: 1, id: 8, ok: true, result: {} }); } };
  const result = await transport.exchange(encodeRequest(8, 'status.get'), 8);
  assert.equal(result.id, 8); assert.equal(transport.pending, null);
});
test('browser uses the Capsule management v1 UUIDs and accepts 384-byte requests', () => {
  assert.deepEqual(UUID, {
    service: 'e0b00001-7a7b-4e84-a71e-313e76b8c001',
    command: 'e0b00002-7a7b-4e84-a71e-313e76b8c001',
    response: 'e0b00003-7a7b-4e84-a71e-313e76b8c001',
  });
  const emptySize = encodeRequest(1, 'x', '').length - 1; // Exclude LF.
  const payload = 'x'.repeat(384 - emptySize);
  assert.equal(encodeRequest(1, 'x', payload).length, 385);
  assert.throws(() => encodeRequest(1, 'x', payload + 'x'));
});

test('all capture phases and unknown states lock editing, only explicit idle unlocks', () => {
  assert.equal(configurationLocked({ state: 'idle', config_locked: false }), false);
  for (const state of ['connecting', 'opening', 'recording', 'closing', 'saving', 'configuring', 'unknown'])
    assert.equal(configurationLocked({ state, config_locked: false }), true);
  assert.equal(configurationLocked({ state: 'idle', config_locked: true }), true);
  assert.equal(configurationLocked({ state: 'idle' }), true);
  assert.equal(configurationLocked(null), true);
  assert.throws(() => parseResponse('{"v":1,"id":5,"ok":false,"error":"capture_busy"}', 5), /不能修改编号/);
});

test('estimates battery runtime from firmware or voltage fallback and flags 100-min readiness', () => {
  const full = estimateBattery({ millivolts: 4180, percent: 98, runtime_min: 118, level: 'ok' });
  assert.equal(full.valid, true);
  assert.equal(full.runtimeMin, 118);
  assert.equal(full.enoughForSession, true);
  assert.equal(full.level, 'ok');

  const mid = estimateBattery({ millivolts: 3918, percent: 62 });
  assert.equal(mid.runtimeMin, 74);
  assert.equal(mid.level, 'ok');
  assert.equal(mid.enoughForSession, false);

  const low = estimateBattery({ millivolts: 3600, percent: 10 });
  assert.equal(low.level, 'low');
  assert.equal(low.enoughForSession, false);

  const crit = estimateBattery({ millivolts: 3420, percent: 3, runtime_min: 4, level: 'critical' });
  assert.equal(crit.level, 'critical');
  assert.match(crit.label, /极低电/);

  const unknown = estimateBattery({ millivolts: null, percent: null });
  assert.equal(unknown.valid, false);
  assert.equal(unknown.level, 'unknown');
});

test('extracts Polar H10 and RR_ ring IDs from BLE advertisement names', () => {
  assert.equal(extractSensorId('polar', 'Polar H10 ab12cd34'), 'AB12CD34');
  assert.equal(extractSensorId('polar', 'Polar H10 123'), null);
  assert.equal(extractSensorId('ring', 'RR_S01a'), 'S01a');
  assert.equal(extractSensorId('ring', 'RR_'), null);
  assert.equal(extractSensorId('ring', 'OtherDevice'), null);
  assert.match(captureErrorMessage('low_battery'), /3\.40 V/);
  assert.match(captureErrorMessage('battery_critical'), /极低/);
  assert.match(captureErrorMessage('complete_with_gaps'), /ring_gaps\.csv/);
});

test('formats full 12-char M5 IDs and flags legacy 6-char firmware names', () => {
  const full = formatCapsuleId('Capsule-a1b2c3d4e5f6');
  assert.equal(full.id, 'A1B2C3D4E5F6');
  assert.equal(full.colonId, 'A1:B2:C3:D4:E5:F6');
  assert.equal(full.full, true);
  assert.equal(full.displayName, 'Capsule-A1B2C3D4E5F6');

  const legacy = formatCapsuleId('Capsule-A1B2C3');
  assert.equal(legacy.id, 'A1B2C3');
  assert.equal(legacy.full, false);

  const custom = formatCapsuleId('Capsule-TEST');
  assert.equal(custom.id, 'TEST');
  assert.equal(custom.full, false);
});

test('parses M5 compact ring_bat snapshots and browser direct fallback cleanly', () => {
  const ok = parseRingBattery({ ring_bat: { p: 82, a: 4, s: 'ok' } }, null, 'R001');
  assert.equal(ok.supported, true);
  assert.equal(ok.valid, true);
  assert.equal(ok.percent, 82);
  assert.equal(ok.tone, 'ok');
  assert.equal(ok.label, '82%');
  assert.equal(ok.detail, '刚刚');

  const low = parseRingBattery({ ring_bat: { p: 15, a: 75, s: 'ok' } }, null, 'R001');
  assert.equal(low.tone, 'low');
  assert.equal(low.detail, '1分前');

  const busy = parseRingBattery({ ring_bat: { p: null, a: null, s: 'busy' } }, null, 'R001');
  assert.equal(busy.state, 'busy');
  assert.equal(busy.valid, false);
  assert.match(busy.label, /检测中/);

  const miss = parseRingBattery({ ring_bat: { p: null, a: null, s: 'miss' } }, null, 'R001');
  assert.equal(miss.state, 'miss');
  assert.match(miss.label, /未扫到/);

  const empty = parseRingBattery({ ring_bat: { p: 80, a: 2, s: 'ok' } }, null, '');
  assert.equal(empty.state, 'empty');
  assert.equal(empty.valid, false);

  const fallback = parseRingBattery({ state: 'idle' }, { ringId: 'R002', percent: 50, updatedAt: Date.now() }, 'R002');
  assert.equal(fallback.supported, false);
  assert.equal(fallback.valid, true);
  assert.equal(fallback.percent, 50);
  assert.equal(fallback.source, 'web');

  const mismatch = parseRingBattery({ state: 'idle' }, { ringId: 'R002', percent: 50, updatedAt: Date.now() }, 'R001');
  assert.equal(mismatch.valid, false);
  assert.equal(mismatch.state, 'unsupported');
});

test('runBoundedPool processes 13+ M5 devices without exceeding concurrency limit', async () => {
  const items = Array.from({ length: 13 }, (_, i) => `M5-${i + 1}`);
  let active = 0, maxActive = 0;
  const results = await runBoundedPool(items, 4, async (item, idx) => {
    maxActive = Math.max(maxActive, ++active);
    await new Promise(r => setTimeout(r, 6 + (idx % 3) * 4));
    --active;
    if (idx === 5) throw new Error('simulated timeout');
    return `${item}:ok`;
  });
  assert.equal(results.length, 13);
  assert.ok(maxActive <= 4, `expected maxActive <= 4, got ${maxActive}`);
  assert.equal(maxActive, 4);
  assert.equal(results[5].status, 'rejected');
  assert.equal(results.filter(r => r.status === 'fulfilled').length, 12);
  assert.equal(results[12].value, 'M5-13:ok');
});

test('BleTransport silent close releases GATT without triggering unexpected disconnect callback', async () => {
  let disconnectCalls = 0;
  let gattDisconnected = false;
  const transport = new BleTransport(() => { disconnectCalls++; });
  transport.closed = false;
  transport.device = {
    removeEventListener() {},
    gatt: { disconnect() { gattDisconnected = true; } },
  };
  await transport.close(true);
  assert.equal(gattDisconnected, true);
  assert.equal(transport.closed, true);
  assert.equal(disconnectCalls, 0);
});

test('roster preserves fixed serial numbers, keeps excluded IDs unnumbered, and sorts ascending', () => {
  let roster = normalizeRoster({
    numbers: { 'Capsule-111111111111': 2, '222222222222': 1, '999999999999': 3 },
    excluded: ['999999999999'],
  });
  // Excluded ID must never hold a number
  assert.equal(getCapsuleSerial(roster, '999999999999').number, null);
  assert.equal(getCapsuleSerial(roster, '999999999999').excluded, true);
  assert.equal(ensureRosterNumber(roster, '999999999999').changed, false);

  // Unseen non-excluded ID auto-gets next free integer (#3)
  const added = ensureRosterNumber(roster, '333333333333');
  assert.equal(added.changed, true);
  roster = added.roster;
  assert.equal(getCapsuleSerial(roster, '333333333333').label, '#3');

  // Strict ascending numeric sort, with excluded ID at the end
  const ids = ['999999999999', '333333333333', '111111111111', '222222222222'];
  ids.sort((a, b) => compareByRoster(roster, a, b));
  assert.deepEqual(ids, ['222222222222', '111111111111', '333333333333', '999999999999']);

  // Swapping serial #1 and #2 keeps both unique
  roster = assignCapsuleSerial(roster, '111111111111', 1);
  assert.equal(getCapsuleSerial(roster, '111111111111').number, 1);
  assert.equal(getCapsuleSerial(roster, '222222222222').number, 2);
});
