import test from 'node:test';
import assert from 'node:assert/strict';
import { validateConfig, configurationLocked, encodeRequest, parseResponse, RpcClient, LineDecoder, UUID } from '../protocol.js';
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
