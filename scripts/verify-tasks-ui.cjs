// Run against the isolated local server on 18087; never the user's 8087 service.
const { chromium } = require('playwright');
const assert = require('node:assert/strict');
const fs = require('node:fs/promises');
const base = process.env.CODEATLAS_URL || 'http://127.0.0.1:18087';
assert.equal(new URL(base).hostname, '127.0.0.1');
assert.equal(new URL(base).port, '18087');
async function api(route, body) {
  const response = await fetch(base + '/api/v1/repositories' + route, body ? {
    method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body)
  } : {});
  const value = await response.json();
  assert.ok([200, 202].includes(response.status), JSON.stringify(value)); return value;
}
async function completed(id) {
  for (let i = 0; i < 300; i++) {
    const task = await api('/tasks/' + id);
    if (['SUCCEEDED', 'FAILED'].includes(task.status)) return task;
    await new Promise(resolve => setTimeout(resolve, 100));
  }
  throw new Error('Task timed out: ' + id);
}
(async () => {
  const browser = await chromium.launch({ channel: 'msedge', headless: true });
  try {
    const page = await browser.newPage({ viewport: { width: 1440, height: 1100 } });
    const errors = []; page.on('pageerror', error => errors.push(error.message));
    const shop = await completed((await api('/tasks', { sourcePath: '../samples/shop' })).id);
    assert.equal(shop.status, 'SUCCEEDED');
    // Hold the displayed stage (only in browser responses), while real server work completes.
    const submitted = await api('/tasks', { sourcePath: '../samples/resolution' });
    const done = await completed(submitted.id); assert.equal(done.status, 'SUCCEEDED');
    let showRunning = true;
    await page.route('**/tasks/' + submitted.id, route => route.fulfill({ status: 200, contentType: 'application/json',
      body: JSON.stringify(showRunning ? { ...done, status: 'RUNNING', stage: 'PARSING', snapshotId: null } : done) }));
    await page.goto(base + '/?task=' + submitted.id);
    await page.waitForFunction(() => document.querySelector('#task-summary').textContent.includes('解析代码'));
    assert.equal(await page.locator('#submit').isEnabled(), true);
    await page.reload();
    await page.waitForFunction(() => document.querySelector('#task-summary').textContent.includes('解析代码'));
    showRunning = false;
    await page.waitForFunction(id => document.querySelector('#snapshot').title === id, done.snapshotId);
    assert.equal(new URL(page.url()).searchParams.get('snapshot'), done.snapshotId);
    assert.equal(new URL(page.url()).searchParams.has('task'), false);
    await page.unroute('**/tasks/' + submitted.id);
    // An old poll must not replace a snapshot the user selected in the meantime.
    let release, started;
    const gate = new Promise(resolve => { release = resolve; });
    const pending = new Promise(resolve => { started = resolve; });
    await page.route('**/tasks/' + submitted.id, async route => { started(); await gate;
      await route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(done) }); });
    await page.goto(base + '/?task=' + submitted.id); await pending;
    await page.waitForFunction(id => !!document.querySelector('[data-snapshot="' + id + '"] .history-open'), shop.snapshotId);
    await page.locator('[data-snapshot="' + shop.snapshotId + '"] .history-open').click();
    await page.waitForFunction(id => document.querySelector('#snapshot').title === id, shop.snapshotId);
    release(); await page.waitForTimeout(1100);
    assert.equal(await page.locator('#snapshot').getAttribute('title'), shop.snapshotId);
    assert.match(await page.locator('#status').innerText(), /已完成 shop/);
    await page.unroute('**/tasks/' + submitted.id);
    // A real invalid source fails asynchronously, and retry gets a linked, distinct ID.
    const bad = await completed((await api('/tasks', { sourcePath: '..' })).id);
    assert.equal(bad.status, 'FAILED'); assert.equal(bad.errorCode, 'INVALID_INPUT');
    await page.goto(base + '/?task=' + bad.id);
    await page.waitForFunction(() => document.querySelector('#status').classList.contains('error'));
    await page.locator('[data-task="' + bad.id + '"] button').click();
    await page.waitForFunction(id => { const value = new URL(location.href).searchParams.get('task'); return value && value !== id; }, bad.id);
    const retryId = new URL(page.url()).searchParams.get('task');
    const retry = await completed(retryId);
    assert.equal(retry.retryOf, bad.id); assert.equal(retry.status, 'FAILED');
    await page.reload();
    await page.waitForFunction(() => document.querySelector('#status').classList.contains('error'));
    // Poll errors are visible and recover through the explicit refresh action.
    let failRead = true;
    await page.route('**/tasks/' + bad.id, route => route.fulfill({ status: failRead ? 503 : 200, contentType: 'application/json',
      body: JSON.stringify(failRead ? { message: 'temporary test failure' } : bad) }));
    await page.goto(base + '/?task=' + bad.id);
    await page.waitForFunction(() => document.querySelector('#task-summary').textContent.includes('任务读取失败'));
    failRead = false; await page.locator('#task-refresh').click();
    await page.waitForFunction(() => document.querySelector('#status').classList.contains('error'));
    await page.unroute('**/tasks/' + bad.id);
    await page.goto(base);
    await page.waitForFunction(() => document.querySelectorAll('.task-item').length > 0);
    await fs.mkdir('backend/target/validation-0.8.0', { recursive: true });
    await page.screenshot({ path: 'backend/target/validation-0.8.0/tasks-desktop.png', fullPage: true });
    await page.setViewportSize({ width: 390, height: 844 });
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true);
    await page.screenshot({ path: 'backend/target/validation-0.8.0/tasks-mobile.png', fullPage: true });
    assert.deepEqual(errors, []);
    const report = { applicationVersion: '0.8.0', generatedUtc: new Date().toISOString(),
      checks: ['real async success', 'running stage display', 'reload task bookmark', 'auto open snapshot',
        'late poll after snapshot navigation', 'real failure', 'retry provenance', 'failed reload',
        'poll error recovery', 'task list', '390px layout'], pageErrors: errors };
    await fs.writeFile('docs/tasks-validation-0.8.0.json', JSON.stringify(report, null, 2) + '\n');
    console.log(JSON.stringify(report));
  } finally { await browser.close(); }
})().catch(error => { console.error(error); process.exitCode = 1; });
