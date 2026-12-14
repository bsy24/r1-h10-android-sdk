// Run with PLAYWRIGHT_MODULE pointing to playwright/index.mjs, server on :8765.
// This simulates BLE responses for multiple M5 Capsules; it does NOT claim a physical hardware test.
import assert from 'node:assert/strict';
import { mkdir } from 'node:fs/promises';
const { chromium } = await import(process.env.PLAYWRIGHT_MODULE || 'playwright');
const browser = await chromium.launch({ channel: 'msedge', headless: true });
await mkdir(new URL('../test-results/', import.meta.url), { recursive: true });
try {
  for (const viewport of [{ width: 1280, height: 1000 }, { width: 390, height: 844 }]) {
    const page = await browser.newPage({ viewport });
    const errors = []; page.on('pageerror', e => errors.push(e.message));
    await page.addInitScript(() => {
      const makeMockCapsule = ({ id, name, mv, percent, polar_id, ring_id, ringPercent }) => {
        const state = {
          id, name, phase: 'idle', race: false,
          config: { revision: 1, polar_id, ring_id },
          ringBat: { p: ringPercent, a: 3, s: ringPercent !== null ? 'ok' : 'idle' },
          requests: [], writes: [],
        };
        let response = '{}', input = '';
        const decoder = new TextDecoder();
        const command = { async writeValueWithResponse(bytes) {
          state.writes.push(bytes.length); input += decoder.decode(bytes, { stream: true });
          if (!input.endsWith('\n')) return;
          const line = input.trim(); input = ''; if (!line) return;
          const q = JSON.parse(line); state.requests.push(q.op);
          let result, error;
          if (q.op === 'status.get') result = {
            name: state.name, firmware: '0.3.9-capture', state: state.phase,
            config_locked: state.phase !== 'idle', config_store: 'ready', sd: 'ready',
            battery: { percent, millivolts: mv, runtime_min: Math.round(percent * 1.2), level: 'ok', estimated: true },
            ring_bat: { ...state.ringBat },
          };
          else if (q.op === 'config.get') result = { ...state.config };
          else if (q.op === 'config.set') {
            if (state.race) state.phase = 'recording';
            if (state.phase !== 'idle') error = 'capture_busy';
            else if (q.params.revision !== state.config.revision) error = 'revision_conflict';
            else { Object.assign(state.config, q.params); state.config.revision++; result = { ...state.config }; }
          } else if (q.op === 'ring.battery') {
            state.ringBat = { p: ringPercent ?? 78, a: 0, s: 'ok' };
            result = { probing: true, ring_id: state.config.ring_id };
          } else if (q.op === 'identify') result = { identified: true };
          else throw new Error('Unexpected operation: ' + q.op);
          response = JSON.stringify({ v: 1, id: q.id, ok: !error, ...(error ? { error } : { result }) });
        } };
        const reply = { async readValue() { return new DataView(new TextEncoder().encode(response).buffer); } };
        const device = {
          id, name, addEventListener() {}, removeEventListener() {},
          gatt: {
            connected: true, disconnect() { this.connected = false; },
            async connect() {
              this.connected = true;
              return { async getPrimaryService() { return { async getCharacteristic(cid) { return cid.startsWith('e0b00002') ? command : reply; } }; } };
            },
          },
        };
        return { state, device };
      };

      const m1 = makeMockCapsule({ id: 'dev-1', name: 'Capsule-A1B2C3D4E5F6', mv: 4174, percent: 97, polar_id: 'ABCD1234', ring_id: 'R001', ringPercent: 84 });
      const m2 = makeMockCapsule({ id: 'dev-2', name: 'Capsule-112233445566', mv: 3930, percent: 65, polar_id: '', ring_id: 'R002', ringPercent: 52 });
      const queue = [m1.device, m2.device];
      window.__capsuleTest = { m1: m1.state, m2: m2.state };
      Object.defineProperty(navigator, 'bluetooth', {
        value: {
          async requestDevice() { return queue.shift() || m2.device; },
          async getDevices() { return [m1.device, m2.device]; },
        },
        configurable: true,
      });
    });

    await page.goto('http://localhost:8765');
    assert.equal(await page.locator('#save').isDisabled(), true);

    // Connect 1st and 2nd M5 simultaneously
    await page.locator('#connect-ble').click();
    await page.waitForFunction(() => document.querySelectorAll('#fleet-tbody tr.fleet-row').length === 1);
    await page.locator('#connect-ble').click();
    await page.waitForFunction(() => document.querySelectorAll('#fleet-tbody tr.fleet-row').length === 2);

    // Both full 12-char IDs, M5 batteries, and Ring batteries must appear simultaneously in the table
    const tableText = await page.locator('#fleet-table').textContent();
    assert.match(tableText, /A1B2C3D4E5F6/);
    assert.match(tableText, /112233445566/);
    assert.match(tableText, /97%/);
    assert.match(tableText, /65%/);
    assert.match(tableText, /84%/);
    assert.match(tableText, /52%/);
    assert.equal(await page.locator('#connection').textContent(), '已连接 2 台');

    // Currently selected is M5 #2 (112233445566); save Polar & Ring ID to M5 #2 only
    await page.locator('#polar-id').fill('abcdef12');
    await page.locator('#ring-id').fill('r1-1234');
    await page.locator('#save').click();
    await page.waitForFunction(() => document.querySelector('#message').textContent.includes('默认设备编号已更新'));
    assert.equal(await page.locator('#polar-id').inputValue(), 'ABCDEF12');
    assert.equal(await page.locator('#ring-id').inputValue(), 'r1-1234');
    // Verify M5 #1 config was untouched
    assert.equal(await page.evaluate(() => window.__capsuleTest.m1.config.polar_id), 'ABCD1234');
    assert.equal(await page.evaluate(() => window.__capsuleTest.m2.config.polar_id), 'ABCDEF12');

    // Switch to M5 #1 by clicking its table row and verify its config loads cleanly
    await page.locator('#fleet-tbody tr.fleet-row').first().click();
    await page.waitForFunction(() => document.querySelector('#polar-id').value === 'ABCD1234');
    assert.equal(await page.locator('#device-name').textContent(), 'Capsule-A1B2C3D4E5F6');

    await page.screenshot({ path: new URL(`../test-results/manager-${viewport.width}-simulated.png`, import.meta.url).pathname.replace(/^\/([A-Z]:)/, '$1'), fullPage: true });
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true);

    // Read-only while capture runs; existing IDs remain visible
    await page.evaluate(() => { window.__capsuleTest.m1.phase = 'recording'; });
    await page.locator('#reload').click();
    await page.waitForFunction(() => document.querySelector('#capture-state').textContent === '正式采集中');
    assert.equal(await page.locator('#ring-id').isDisabled(), true);
    assert.equal(await page.locator('#save').isDisabled(), true);
    assert.equal(await page.locator('#lock-notice').isVisible(), true);

    // End capture, then simulate start between the status read and config write
    await page.evaluate(() => { window.__capsuleTest.m1.phase = 'idle'; });
    await page.locator('#reload').click();
    await page.waitForFunction(() => !document.querySelector('#ring-fields').disabled);
    await page.locator('#ring-id').fill('new-id');
    await page.evaluate(() => { window.__capsuleTest.m1.race = true; });
    await page.locator('#save').click();
    await page.waitForFunction(() => document.querySelector('#message').textContent.includes('不能修改编号'));
    assert.equal(await page.evaluate(() => window.__capsuleTest.m1.config.ring_id), 'R001');
    assert.ok(await page.evaluate(() => window.__capsuleTest.m1.writes.every(n => n <= 20)));
    assert.ok(await page.evaluate(() => window.__capsuleTest.m2.writes.every(n => n <= 20)));
    assert.deepEqual(errors, []);
    console.log(`PASS ${viewport.width}px: dual M5 simultaneous BLE, 12-char IDs, M5+Ring battery table, per-M5 config, capture lock, no overflow`);
    await page.close();
  }
} finally { await browser.close(); }
