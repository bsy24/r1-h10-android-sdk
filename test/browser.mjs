// Run with PLAYWRIGHT_MODULE pointing to playwright/index.mjs, server on :8765.
// This simulates BLE responses; it does NOT claim a physical hardware test.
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
      const config = { revision: 0, polar_id: '', ring_id: '' };
      const test = window.__capsuleTest = { phase: 'idle', requests: [], config, race: false, writes: [] };
      let response = '{}', input = '';
      const decoder = new TextDecoder();
      const command = { async writeValueWithResponse(bytes) {
        test.writes.push(bytes.length); input += decoder.decode(bytes, { stream: true });
        if (!input.endsWith('\n')) return;
        const line = input.trim(); input = ''; if (!line) return;
        const q = JSON.parse(line); test.requests.push(q.op);
        let result, error;
        if (q.op === 'status.get') result = {
          name: 'Capsule-TEST', firmware: '0.1.0-test-fixture', state: test.phase,
          config_locked: test.phase !== 'idle', config_store: 'ready', sd: 'ready',
          battery: { percent: 65, millivolts: 3930, estimated: true },
        };
        else if (q.op === 'config.get') result = { ...config };
        else if (q.op === 'config.set') {
          if (test.race) test.phase = 'recording';
          if (test.phase !== 'idle') error = 'capture_busy';
          else if (q.params.revision !== config.revision) error = 'revision_conflict';
          else { Object.assign(config, q.params); config.revision++; result = { ...config }; }
        } else if (q.op === 'identify') result = { identified: true };
        else throw new Error('Unexpected operation: ' + q.op);
        response = JSON.stringify({ v: 1, id: q.id, ok: !error, ...(error ? { error } : { result }) });
      } };
      const reply = { async readValue() { return new DataView(new TextEncoder().encode(response).buffer); } };
      const device = {
        name: 'Capsule-TEST', addEventListener() {}, removeEventListener() {},
        gatt: { disconnect() {}, async connect() { return {
          async getPrimaryService() { return { async getCharacteristic(id) { return id.startsWith('e0b00002') ? command : reply; } }; },
        }; } },
      };
      Object.defineProperty(navigator, 'bluetooth', { value: { async requestDevice() { return device; } }, configurable: true });
    });
    await page.goto('http://localhost:8765');
    assert.equal(await page.locator('#save').isDisabled(), true);
    assert.equal(await page.getByRole('button', { name: '开始扫描' }).count(), 0);
    await page.locator('#connect-ble').click();
    await page.waitForFunction(() => document.querySelector('#ring-id').disabled === false && !document.querySelector('#ring-fields').disabled);
    await page.locator('#polar-id').fill('abcdef12');
    await page.locator('#ring-id').fill('r1-1234');
    await page.locator('#save').click();
    await page.waitForFunction(() => document.querySelector('#message').textContent.includes('默认设备编号已更新'));
    assert.equal(await page.locator('#polar-id').inputValue(), 'ABCDEF12');
    assert.equal(await page.locator('#ring-id').inputValue(), 'r1-1234');
    await page.screenshot({ path: new URL(`../test-results/manager-${viewport.width}-simulated.png`, import.meta.url).pathname.replace(/^\/([A-Z]:)/, '$1'), fullPage: true });
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true);
    // Read-only while capture runs; existing IDs remain visible.
    await page.evaluate(() => { window.__capsuleTest.phase = 'recording'; });
    await page.locator('#reload').click();
    await page.waitForFunction(() => document.querySelector('#capture-state').textContent === '采集中');
    assert.equal(await page.locator('#ring-id').isDisabled(), true);
    assert.equal(await page.locator('#save').isDisabled(), true);
    assert.equal(await page.locator('#lock-notice').isVisible(), true);
    // End capture, then simulate start between the status read and config write.
    await page.evaluate(() => { window.__capsuleTest.phase = 'idle'; });
    await page.locator('#reload').click();
    await page.waitForFunction(() => !document.querySelector('#ring-fields').disabled);
    await page.locator('#ring-id').fill('new-id');
    await page.evaluate(() => { window.__capsuleTest.race = true; });
    await page.locator('#save').click();
    await page.waitForFunction(() => document.querySelector('#message').textContent.includes('不能修改编号'));
    assert.equal(await page.evaluate(() => window.__capsuleTest.config.ring_id), 'r1-1234');
    assert.ok(await page.evaluate(() => window.__capsuleTest.writes.every(n => n <= 20)));
    assert.ok(await page.evaluate(() => window.__capsuleTest.requests.every(op => ['status.get', 'config.get', 'config.set', 'identify'].includes(op))));
    assert.deepEqual(errors, []);
    console.log(`PASS ${viewport.width}px: connect, ID read/write, capture lock, write race, no scan, no overflow`);
    await page.close();
  }
} finally { await browser.close(); }
