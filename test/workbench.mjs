import assert from 'node:assert/strict';
import { mkdir } from 'node:fs/promises';
const { chromium } = await import(process.env.PLAYWRIGHT_MODULE || 'playwright');
const browser = await chromium.launch({channel:'msedge',headless:true});
try {
  await mkdir('test-results', {recursive:true});
  const page = await browser.newPage({viewport:{width:1280,height:768}});
  page.setDefaultTimeout(5000);
  const errors = [], requests = [], jobs = {};
  const rings = [];
  const savedConfigs = [];
  let batching = false;
  const batchRequests = [];
  const cardRequests = [];
  page.on('pageerror', err => errors.push(String(err)));
  const url = process.env.WORKBENCH || 'http://127.0.0.1:8897/';
  const roster = {numbers: Object.fromEntries(Array.from({length:13}, (_, i) =>
    [(i+1).toString(16).toUpperCase().padStart(12, '0'), i+1])), excluded:[]};
  const seed = {roster, sports:['射箭'], revision:'initial'};
  let slow, first;
  const delayed = new Promise(resolve => slow = resolve);
  await page.route('**/api/**', async route => {
    const request = route.request();
    const path = new URL(request.url()).pathname;
    const body = request.postDataJSON() || {};
    const reply = data => route.fulfill({json:{ok:true,...data}});
    if (path === '/api/roster') {
      return reply(seed);
    }
    if (path === '/api/settings') return request.method() === 'GET' ? reply(seed) : reply(body);
    if (path === '/api/jobs') return reply({jobs});
    requests.push(path);
    if (path === '/api/ring-battery-direct') {
      if (body.ring_id === '0460') assert.equal(body.board,undefined);
      rings.push(body.ring_id);
      if (body.ring_id === '0123') return reply({ok:false,error:'未发现 RR_0123'});
      return reply({ringId:body.ring_id,percent:81});
    }
    if (path === '/api/discover') return reply({names:first.map(id => 'Capsule-'+id)});
    const name = 'Capsule-'+body.board;
    if (path === '/api/card') {
      cardRequests.push(body);
      if (body.action === 'preview') return reply({token:'preview',items:[
        {id:'S12345678',duration_ms:2406482,ring:'0417',uploaded:true,size:4800000},
        {id:'S99998888.partial',partial:true,calibrations:0,uploaded:false},
        {id:'S33334444.partial',partial:true,calibrations:1,duration_ms:348246},
        {id:'S00000002',uploaded:false},
        {id:'S00000003.partial',partial:true,calibrations:null},
        {id:'S00000004.partial',partial:true,calibrations:2}
      ]});
      return reply({deleted:body.sessions});
    }
    if (path === '/api/transfer-batch') {
      assert.equal(body.repair, true);
      assert.equal(body.selections.length,2);
      for (const selection of body.selections) {
        const name = 'Capsule-'+selection.board;
        batchRequests.push({...selection, action:'batch', sport:body.sport, day:body.day});
        jobs[name] = {...jobs[name],id:'run-'+selection.board,action:'batch',busy:true,group:'test',
          session:selection.session[0],batch:selection.session,text:'M5 25%',label:{sport:body.sport,day:body.day}};
      }
      return reply({jobs});
    }
    if (path === '/api/transfer' && batching) {
      batchRequests.push(body);
      if (body.action === 'list') {
        const details = {S00112233:{duration_ms:62000,ring:'0417'}};
        if (body.board === first[1]) details['S44556677.partial'] = {duration_ms:123000,ring:'0425',calibrations:1};
        if (body.board !== first[1]) details.S88990011 = {duration_ms:72000,receipt:{sport:'射箭'}};
        if (body.board === first[2]) delete details.S00112233;
        jobs[name] = {id:'list-'+body.board,action:'list',busy:false,sessions:Object.keys(details),details};
        if (!first.includes(body.board)) jobs[name].error = '未发现设备';
      }
      return reply({job:jobs[name]});
    }
    if (path === '/api/transfer') {
      assert.equal(body.board, first[0]);
      const info = {duration_ms:2406482,ring:'0417'};
      if (body.action === 'list') jobs[name] = {id:'a',busy:false,sessions:['S12345678'],details:{S12345678:info}};
      else {
        assert.equal(body.action, 'send');
        assert.equal(body.session, 'S12345678');
        assert.equal(body.sport,'射箭');
        assert.equal(body.day,'2026-12-16');
        assert.equal(body.started,undefined);
        info.receipt = {sport:body.sport,day:body.day,cleared:true,ring_cleared:true,remote:'motion_collection/射箭/2026-12-16/test.zip'};
        jobs[name] = {id:'b',busy:false,remote:info.receipt.remote,sessions:['S12345678'],details:{S12345678:info}};
      }
      return reply({job:jobs[name]});
    }
    assert.equal(path, '/api/device');
    if (body.board === first[1]) await delayed;
    if (body.action === 'save') savedConfigs.push(body.config);
    const config = body.config ? {...body.config,revision:body.config.revision+1} : {revision:3,polar_id:'ABCDEF00',ring_id:'0417'};
    const state = body.board === first[2] ? 'recording' : 'idle';
    return reply({status:{name,state,config_locked:state!=='idle',sd:'ready',battery:{percent:75},ring_bat:{p:66}},config});
  });
  await page.goto(url);
  const rows = page.locator('tbody tr');
  await rows.nth(12).waitFor();
  assert.equal(await rows.count(),13);
  assert.deepEqual(await page.locator('tbody td:first-child').allTextContents(),Array.from({length:13},(_,i)=>String(i+1)));
  assert.deepEqual(requests,[]);
  first = (await page.locator('tbody td:nth-child(2)').allTextContents()).slice(0,3);
  assert.ok(await rows.last().evaluate(tr=>tr.getBoundingClientRect().bottom <= window.innerHeight));
  assert.ok(!/场记|一屏掌控|USB|扫描全部/.test(await page.locator('body').innerText()));
  await page.screenshot({path:'test-results/workbench.png'});
  await page.click('#check-all');
  await rows.first().getByText('可连接').waitFor();
  await rows.first().getByText('修改').click();
  await page.fill('#polar','abcdef11');
  await page.fill('#ring','0123');
  slow();
  await rows.nth(1).getByText('可连接').waitFor();
  assert.equal(await page.inputValue('#ring'),'0123');
  await page.click('#save');
  await rows.first().getByText('0123').waitFor();
  assert.deepEqual(savedConfigs,[{revision:3,polar_id:'ABCDEF11',ring_id:'0123'}]);
  assert.equal(await rows.first().locator('.status').innerText(),'可连接');
  assert.equal(await rows.nth(1).locator('td').nth(6).textContent(),'0417');
  await rows.nth(2).getByText('修改').click();
  assert.ok(await page.isDisabled('#save'));
  assert.ok(await page.isDisabled('[data-clear=polar]'));
  assert.ok(await page.isDisabled('[data-clear=ring]'));
  await page.click('#close');
  await page.getByRole('button',{name:'戒指电量全部查询'}).click();
  assert.equal(await page.locator('#direct').count(),0);
  assert.deepEqual(rings,[]);
  await page.getByRole('button',{name:'查询全部'}).click();
  await rows.first().getByText('未读到').waitFor();
  await rows.nth(1).getByText('81%').waitFor();
  await page.waitForFunction(()=>!document.querySelector('#ring-all').disabled);
  assert.deepEqual(rings.sort(),['0123','0123','0417']);
  assert.equal(await rows.nth(2).locator('[data-op=battery]').textContent(),'66%');
  await rows.first().getByText('修改').click();
  await page.click('[data-clear=polar]');
  assert.equal(await page.inputValue('#ring'),'0123');
  assert.equal(await page.inputValue('#polar'),'');
  assert.ok(await page.isVisible('#missing-pair'));
  await page.click('#close');
  assert.equal(savedConfigs.length,1);
  await rows.first().getByText('修改').click();
  assert.equal(await page.inputValue('#polar'),'ABCDEF11');
  await page.click('[data-clear=ring]');
  assert.equal(await page.inputValue('#polar'),'ABCDEF11');
  assert.equal(await page.inputValue('#ring'),'');
  await page.click('#save');
  await rows.first().locator('td').nth(6).getByText('未绑定').waitFor();
  assert.deepEqual(savedConfigs.at(-1), {revision:4,polar_id:'ABCDEF11',ring_id:''});
  assert.ok(await rows.first().locator('[data-op=battery]').isDisabled());
  assert.equal(await rows.first().locator('[data-op=battery]').textContent(),'—');
  await rows.first().getByText('修改').click();
  await page.click('[data-clear=polar]');
  await page.click('#save');
  await rows.first().locator('td').nth(5).getByText('未绑定').waitFor();
  assert.deepEqual(savedConfigs.at(-1), {revision:5,polar_id:'',ring_id:''});
  rings.length = 0;
  await page.reload();
  await page.click('#ring-all');
  await page.click('#ring-query button');
  await rows.first().getByText('81%').waitFor();
  await rows.nth(1).getByText('81%').waitFor();
  assert.deepEqual(rings,['0417']);
  await rows.first().getByText('传输').click();
  assert.ok(await page.isDisabled('#send'));
  assert.match(await page.locator('#session option').innerText(),/40 分 06 秒/);
  await page.selectOption('#sport','射箭');
  const date = page.locator('#device-dialog').getByLabel('采集日期');
  assert.equal(await date.getAttribute('type'),'date');
  assert.equal(await date.inputValue(), new Intl.DateTimeFormat('sv-SE',{timeZone:'Asia/Shanghai'}).format(new Date()));
  assert.equal(await page.locator('input[type=datetime-local]').count(),0);
  await date.fill('2026-12-16');
  await page.click('#send');
  await page.getByText('motion_collection/射箭/2026-12-16/').waitFor();
  assert.match(await page.locator('#session option').innerText(),/2026-12-16 · 射箭/);
  assert.match(await page.innerText('#feedback'),/已上传并清理 SD 卡 和 戒指 Flash/);
  await page.click('#card');
  await page.locator('#card-items').getByText('仅一次校准').waitFor();
  assert.deepEqual(await page.locator('#card-items strong').allTextContents(),
    ['已上传','未校准','仅一次校准','已完成','无法判断','收尾异常']);
  assert.doesNotMatch(await page.innerText('#card-items'), /NaN|\.partial|S12345678/);
  assert.ok(await page.isDisabled('#card-delete'));
  assert.ok(!await page.isChecked('#card-all'));
  await page.check('#card-all');
  assert.equal(await page.locator('#card-items input:checked').count(),6);
  assert.equal(await page.innerText('#card-count'),'已选 6 / 6');
  assert.equal(cardRequests.length,1);
  await page.locator('#card-items input').first().uncheck();
  assert.ok(await page.locator('#card-all').evaluate(box => box.indeterminate));
  await page.click('#card-all');
  await page.uncheck('#card-all');
  assert.equal(await page.locator('#card-items input:checked').count(),0);
  assert.ok(await page.isDisabled('#card-delete'));
  await page.selectOption('#card-filter','仅一次校准');
  await page.check('#card-all');
  assert.equal(await page.innerText('#card-count'),'已选 1 / 1');
  await page.selectOption('#card-filter','未校准');
  assert.equal(await page.locator('#card-items input:checked').count(),0);
  assert.equal(await page.locator('#card-items label:visible').count(),1);
  await page.check('#card-all');
  page.once('dialog',async d=>{ assert.match(d.message(),/1 段未确认上传/); await d.dismiss(); });
  await page.click('#card-delete');
  assert.equal(cardRequests.length,1);
  page.once('dialog',async d=>d.accept());
  await page.click('#card-delete');
  await page.getByText('已删除 1 个片段').waitFor();
  assert.deepEqual(cardRequests[1],{action:'delete',board:first[0],token:'preview',sessions:['S99998888.partial'],confirm:true});
  await page.click('#card-close');
  assert.equal(await rows.first().locator('.status').innerText(),'未查找');
  await page.reload();
  await rows.nth(12).waitFor();
  assert.equal(await rows.first().locator('.status').innerText(),'未查找');
  const before = requests.length;
  await page.click('#ring-all');
  await page.fill('#ring-number','0460');
  assert.equal(await page.innerText('#ring-query button'),'查询');
  await page.click('#ring-query button');
  await page.getByText('0460 · 81%').waitFor();
  assert.deepEqual(requests.slice(before),['/api/ring-battery-direct']);
  await page.click('#ring-dialog .dismiss');
  batching = true;
  await page.click('#batch');
  const choices = page.locator('#batch-items input');
  assert.equal(await choices.count(),13);
  assert.ok(await page.locator('#batch-items').evaluate(d=>d.scrollHeight<=d.clientHeight));
  await page.check('#batch-all');
  assert.equal(await page.locator('#batch-items input:checked').count(),13);
  await page.uncheck('#batch-all');
  for (let n=0; n<4; n++) await choices.nth(n).check();
  assert.ok(await page.isDisabled('#batch-next'));
  await page.selectOption('#batch-sport','射箭');
  await page.fill('#batch-day','2026-12-15');
  await page.screenshot({path:'test-results/batch.png'});
  await page.click('#batch-next');
  await page.getByText('已全部上传').waitFor();
  await page.locator('#batch-items').getByText('未发现设备').waitFor();
  assert.equal(batchRequests.length,4);
  assert.equal(await choices.count(),3);
  await page.locator('#batch-items').getByText(/仅一次校准/).waitFor();
  assert.ok(await choices.first().isChecked());
  assert.ok(!(await choices.nth(1).isChecked()));
  assert.ok(!(await choices.nth(2).isChecked()));
  await choices.nth(2).check();
  await page.click('#batch-next');
  await page.locator('#batch-items').getByText('M5 25%').first().waitFor();
  await page.click('#batch-dialog .dismiss');
  assert.equal(batchRequests.length,6);
  jobs['Capsule-'+first[1]].text = '等待重试 · 第 1 次 · 未发现戒指';
  jobs['Capsule-'+first[1]].retry_at = Date.now()/1000 + 60;
  await page.reload();
  await page.getByText('传输 已上传 0/2 条').waitFor();
  await page.click('#batch');
  await page.locator('#batch-items').getByText(/秒后重试/).waitFor();
  assert.ok(await page.isEnabled('#batch-stop'));
  await page.click('#batch-dialog .dismiss');
  for (const [n,board] of first.slice(0,2).entries()) {
    const sent = batchRequests.find(x=>x.board===board && x.action==='batch');
    assert.deepEqual(sent,{board,action:'batch',listing_id:'list-'+board,sport:'射箭',
      day:'2026-12-15',session:[n===0?'S00112233':'S44556677.partial']});
    const job = jobs['Capsule-'+board];
    job.busy = false;
    if (n===0) job.details[job.session].receipt = {sport:'射箭',day:sent.day,cleared:true,ring_cleanup_error:'旧固件',remote:'motion_collection/射箭/2026-12-15/test.zip'};
    else job.error = '戒指读取超时';
  }
  await page.getByText('批量传输 · 查看结果').waitFor();
  await page.click('#batch');
  assert.equal(await page.textContent('#batch-count'),'完成 1 台 · 异常 1 台 · 清理待确认 1 台');
  await page.locator('#batch-items').getByText(/戒指 Flash · 旧固件/).waitFor();
  await page.locator('#batch-items').getByText('戒指读取超时').waitFor();
  await page.click('#batch-next');
  batching = false;
  await page.click('#settings');
  await page.fill('#new-board','AABBCCDDEEFF');
  await page.click('#add-board button:last-child');
  await page.locator('#devices-list button').first().click();
  await page.locator('#devices-list input').last().fill('1');
  await page.click('#sports-tab');
  await page.fill('#new-sport','攀岩');
  await page.click('#add-sport button');
  await page.click('#apply');
  await rows.first().getByText('AABBCCDDEEFF').waitFor();
  assert.equal(await rows.count(),13);
  await page.setViewportSize({width:390,height:844});
  assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth));
  await page.click('#batch');
  assert.equal(await page.locator('#batch-sport option').last().innerText(),'攀岩');
  assert.ok(await page.locator('#batch-dialog').evaluate(d=>d.scrollWidth<=d.clientWidth));
  await page.click('#batch-dialog .dismiss');
  await rows.first().getByText('修改').click();
  await page.waitForSelector('#editor fieldset:enabled');
  assert.ok(await page.locator('#device-dialog').evaluate(d=>d.scrollWidth<=d.clientWidth));
  await page.click('#close');
  // A second browser can see verified pairings without discovering any BLE devices.
  const other = await browser.newPage({viewport:{width:390,height:844}});
  other.setDefaultTimeout(6500);
  other.on('pageerror', err => errors.push(String(err)));
  const board = first[0];
  const data = {...seed, sync:{sequence:1}, pairings:{
    [board]:{revision:1,polar_id:'AABBCCDD',ring_id:'1111'}}};
  const history = [{board,config:data.pairings[board],at:'2026-01-01T00:00:00Z'}];
  await other.route('**/api/**', route => {
    const path = new URL(route.request().url()).pathname;
    if (path === '/api/jobs') return route.fulfill({json:{ok:true,jobs:{}}});
    if (path === '/api/bindings') return route.fulfill({json:{ok:true,history}});
    assert.ok(['/api/roster','/api/settings'].includes(path));
    return route.fulfill({json:{ok:true,...data}});
  });
  await other.goto(url);
  await other.getByText('云盘已同步').waitFor();
  await other.locator('tbody tr').first().getByText('1111').waitFor();
  data.pairings[board] = {revision:2, polar_id:'1234ABCD',ring_id:'2222'};
  history.push({board,config:data.pairings[board],at:'2026-01-02T00:00:00Z'});
  await other.locator('tbody tr').first().getByText('2222').waitFor();
  await other.click('#settings');
  await other.click('#bindings-tab');
  await other.locator('#binding-items article').first().getByText(/2222/).waitFor();
  assert.equal(await other.locator('#binding-items article').count(),2);
  await other.click('#sports-tab');
  await other.fill('#new-sport','排球');
  data.revision = 'next';
  data.sports = ['射箭','跑步'];
  await other.getByText('共享配置已更新', {exact:false}).waitFor({state:'attached'});
  assert.equal(await other.inputValue('#new-sport'),'排球');
  await other.click('#preferences header .dismiss');
  await other.click('#batch');
  assert.equal(await other.locator('#batch-sport option').last().textContent(),'跑步');
  await other.click('#batch-dialog .dismiss');
  data.sync.pending = 1;
  data.pairings[board] = {revision:3,polar_id:'',ring_id:'2222'};
  await other.locator('tbody tr').first().getByText('未绑定').waitFor();
  assert.ok(await other.isHidden('#sync-ok'));
  assert.equal(await other.locator('tbody tr').first().locator('td').nth(6).textContent(),'2222');
  assert.deepEqual(errors,[]);
  console.log('PASS roster, manual scan, independent edit, capture lock, single and batch transfers, layout');
} finally {await browser.close()}
