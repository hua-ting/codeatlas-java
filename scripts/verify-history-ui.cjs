// Run from the repository root against an isolated server on port 18087.
// CODEATLAS_HISTORY_TEST_DATA points to its backend/target/validation-070-* directory.
const { chromium } = require('playwright');
const assert = require('node:assert/strict');
const fs = require('node:fs/promises');
const path = require('node:path');
const { createHash } = require('node:crypto');
const base = process.env.CODEATLAS_URL || 'http://127.0.0.1:18087';
const data = path.resolve(process.env.CODEATLAS_HISTORY_TEST_DATA || 'missing');
assert.equal(new URL(base).hostname, '127.0.0.1');
assert.equal(new URL(base).port, '18087');
assert.equal(path.dirname(data), path.resolve('backend/target'));
assert.ok(/^validation-0[78]0-/.test(path.basename(data)));
const digest = bytes => createHash('sha256').update(bytes).digest('hex');
async function api(route, body) {
  const response = await fetch(base + '/api/v1/repositories' + route, body ? { method: 'POST',
    headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) } : {});
  const value = await response.json(); assert.equal(response.status, 200, JSON.stringify(value)); return value;
}
(async () => {
  const before = new Map();
  for (const name of await fs.readdir(data)) if (/^[a-f0-9]{64}[.]json$/.test(name)) before.set(name, digest(await fs.readFile(path.join(data, name))));
  await fs.mkdir('samples/target', { recursive: true });
  const fixture = await fs.mkdtemp(path.resolve('samples/target/history-070-'));
  const source = path.join(fixture, 'Example.java');
  const relative = '../' + path.relative(process.cwd(), fixture).split(path.sep).join('/');
  const firstText = 'class Example { void beforeChange() {} }';
  await fs.writeFile(source, firstText);
  const old = await api('/analyze', { sourcePath: relative });
  await fs.writeFile(source, 'class Example { void afterChange() {} }');
  const newer = await api('/analyze', { sourcePath: relative });
  assert.notEqual(old.snapshotId, newer.snapshotId);
  const firstHistory = await api('/snapshots?limit=100');
  const firstItem = firstHistory.snapshots.find(s => s.snapshotId === old.snapshotId);
  assert.ok(firstItem.createdAt && firstItem.sourcePath);
  await api('/analyze', { sourcePath: relative });
  assert.deepEqual((await api('/snapshots?limit=100')).snapshots.find(s => s.snapshotId === old.snapshotId), firstItem);
  await fs.unlink(source);
  assert.equal((await api('/' + old.snapshotId + '/source?filePath=Example.java&startLine=1&endLine=1')).content, firstText);
  const shop = await api('/analyze', { sourcePath: '../samples/shop' });
  const resolution = await api('/analyze', { sourcePath: '../samples/resolution' });
  for (let i = 0; (await api('/snapshots?limit=1')).total < 12; i++) {
    await fs.writeFile(source, 'class Example { void page' + i + '() {} }');
    await api('/analyze', { sourcePath: relative });
  }
  const corruptId = 'f'.repeat(64), corruptPath = path.join(data, corruptId + '.json');
  await fs.writeFile(corruptPath, '{broken', { flag: 'wx' });
  const browser = await chromium.launch({ channel: 'msedge', headless: true });
  try {
    const page = await browser.newPage({ viewport: { width: 1440, height: 1100 } });
    const errors = []; page.on('pageerror', e => errors.push(e.message));
    let analysisRequests = 0;
    page.on('request', request => { if (request.method() === 'POST' && /\/(analyze|tasks)$/.test(new URL(request.url()).pathname)) analysisRequests++; });
    async function loaded(id) {
      await page.waitForFunction(id => document.querySelector('#snapshot').title === id
        && document.querySelector('#source .code-line') && !document.querySelector('#symbol-query').disabled, id);
    }
    async function clickHistory(id) {
      await page.locator('#history-refresh').click();
      await page.waitForFunction(() => document.querySelector('#history-summary').textContent.startsWith('共 '));
      while (!await page.locator('[data-snapshot="' + id + '"]').count()) {
        assert.equal(await page.locator('#history-next').isEnabled(), true);
        const previous = await page.locator('#history-summary').innerText();
        await page.locator('#history-next').click();
        await page.waitForFunction(previous => { const value = document.querySelector('#history-summary').textContent; return value.startsWith('共 ') && value !== previous; }, previous);
      }
      await page.locator('[data-snapshot="' + id + '"] .history-open').click();
    }
    await page.goto(base);
    await page.waitForFunction(() => document.querySelectorAll('.history-item').length === 10);
    assert.match(await page.locator('#history-diagnostics').innerText(), /SNAPSHOT_UNREADABLE/);
    const firstPage = await page.locator('.history-open').first().innerText();
    await page.locator('#history-next').click();
    await page.waitForFunction(() => document.querySelector('#history-summary').textContent.includes('显示 11–'));
    await page.locator('#history-prev').click();
    await page.waitForFunction(() => document.querySelector('#history-summary').textContent.includes('显示 1–10'));
    assert.equal(await page.locator('.history-open').first().innerText(), firstPage);
    await clickHistory(old.snapshotId); await loaded(old.snapshotId);
    assert.match(await page.locator('#source').innerText(), /beforeChange/);
    assert.equal(new URL(page.url()).searchParams.get('snapshot'), old.snapshotId);
    await page.reload(); await loaded(old.snapshotId);
    await clickHistory(newer.snapshotId); await loaded(newer.snapshotId);
    assert.match(await page.locator('#source').innerText(), /afterChange/);
    await page.goBack(); await loaded(old.snapshotId);
    assert.match(await page.locator('#source').innerText(), /beforeChange/);
    await page.goForward(); await loaded(newer.snapshotId);
    await clickHistory(shop.snapshotId); await loaded(shop.snapshotId);
    const legacy = firstHistory.snapshots.find(s => !s.createdAt);
    if (legacy) {
      await clickHistory(legacy.snapshotId); await loaded(legacy.snapshotId);
      assert.match(await page.locator('[data-snapshot="' + legacy.snapshotId + '"]').innerText(), /分析时间：未知/);
      await clickHistory(shop.snapshotId); await loaded(shop.snapshotId);
    }
    await page.locator('#symbol-query').fill('StockMapper.decrease');
    await page.locator('#search-submit').click();
    await page.waitForFunction(() => document.querySelectorAll('.symbol-result').length === 1);
    await page.locator('.result-callers').click();
    await page.waitForFunction(() => document.querySelectorAll('.impact-path').length === 1);
    assert.equal(await page.locator('.mapper-access').count(), 1);
    assert.equal(analysisRequests, 0, 'Opening history must never submit analysis');
    let release, started;
    const held = new Promise(r => { release = r; }), pending = new Promise(r => { started = r; });
    await page.route('**/' + old.snapshotId + '/graph', async route => {
      const response = await route.fetch(); started(); await held; await route.fulfill({ response });
    });
    await clickHistory(old.snapshotId); await pending;
    await clickHistory(newer.snapshotId); await loaded(newer.snapshotId);
    release(); await page.waitForTimeout(300);
    assert.equal(await page.locator('#snapshot').getAttribute('title'), newer.snapshotId);
    assert.match(await page.locator('#source').innerText(), /afterChange/);
    await page.unroute('**/' + old.snapshotId + '/graph');
    let releaseSource, startedSource;
    const heldSource = new Promise(r => { releaseSource = r; }), pendingSource = new Promise(r => { startedSource = r; });
    await page.route('**/' + old.snapshotId + '/source?**', async route => {
      startedSource(); await heldSource; await route.fulfill({ status: 500, contentType: 'application/json', body: JSON.stringify({ message: 'delayed source failure' }) });
    });
    await clickHistory(old.snapshotId); await pendingSource;
    await clickHistory(shop.snapshotId); await loaded(shop.snapshotId);
    releaseSource(); await page.waitForTimeout(300);
    assert.equal(await page.locator('#snapshot').getAttribute('title'), shop.snapshotId);
    assert.equal(await page.locator('#status').getAttribute('class'), '');
    await page.unroute('**/' + old.snapshotId + '/source?**');
    let releaseAnalysis, startedAnalysis;
    const heldAnalysis = new Promise(r => { releaseAnalysis = r; }), pendingAnalysis = new Promise(r => { startedAnalysis = r; });
    await page.route('**/tasks', async route => { const response = await route.fetch(); startedAnalysis(); await heldAnalysis; await route.fulfill({ response }); });
    await page.locator('#path').fill('../samples/resolution');
    await page.locator('#submit').click(); await pendingAnalysis;
    await clickHistory(shop.snapshotId); await loaded(shop.snapshotId);
    releaseAnalysis(); await page.waitForFunction(() => !document.querySelector('#submit').disabled);
    assert.equal(await page.locator('#snapshot').getAttribute('title'), shop.snapshotId);
    await page.unroute('**/tasks');
    for (const id of ['e'.repeat(64), 'invalid', corruptId]) {
      await page.goto(base + '/?snapshot=' + id);
      await page.waitForFunction(() => document.querySelector('#status').classList.contains('error'));
      assert.equal(await page.locator('#symbol-query').isDisabled(), true);
      assert.equal(await page.locator('#trace .edge').count(), 0);
      await clickHistory(shop.snapshotId); await loaded(shop.snapshotId);
    }
    await page.goto(base);
    await clickHistory(resolution.snapshotId); await loaded(resolution.snapshotId);
    await page.goBack();
    await page.waitForFunction(() => document.querySelector('#snapshot').textContent === '—');
    assert.equal(await page.locator('#source .code-line').count(), 0);
    await page.goForward(); await loaded(resolution.snapshotId);
    await page.route('**/snapshots?**', route => route.fulfill({ status: 200, contentType: 'application/json',
      body: JSON.stringify({ total: 0, offset: 0, limit: 10, nextOffset: null, snapshots: [], diagnostics: [] }) }));
    await page.locator('#history-refresh').click();
    await page.waitForFunction(() => document.querySelector('#history-summary').textContent.includes('暂无可用快照'));
    assert.equal(await page.locator('#history-next').isDisabled(), true);
    assert.equal(await page.locator('#snapshot').getAttribute('title'), resolution.snapshotId);
    await page.unroute('**/snapshots?**');
    await page.route('**/snapshots?**', route => route.fulfill({ status: 500, contentType: 'application/json', body: JSON.stringify({ message: 'test failure' }) }));
    await page.locator('#history-refresh').click();
    await page.waitForFunction(() => document.querySelector('#history-summary').textContent.includes('读取历史失败'));
    await page.unroute('**/snapshots?**');
    await page.locator('#history-refresh').click();
    await page.waitForFunction(() => document.querySelector('#history-summary').textContent.startsWith('共 '));
    await fs.mkdir('backend/target/validation-0.7.0', { recursive: true });
    await page.screenshot({ path: 'backend/target/validation-0.7.0/history-desktop.png', fullPage: true });
    await page.setViewportSize({ width: 390, height: 844 });
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true);
    await page.screenshot({ path: 'backend/target/validation-0.7.0/history-mobile.png', fullPage: true });
    assert.deepEqual(errors, []);
    for (const [name, hash] of before) assert.equal(digest(await fs.readFile(path.join(data, name))), hash, name);
    const report = { applicationVersion: '0.8.0', analyzerVersion: '0.6.0', generatedUtc: new Date().toISOString(),
      existingSnapshotsUnchanged: before.size, checks: ['pagination', 'known metadata', 'deleted source', 'no reanalysis on open',
        'reload', 'back/forward', 'search/callers/XML', 'late graph', 'late source failure', 'analysis navigation race',
        'missing/invalid/corrupt bookmarks', 'empty URL', 'legacy unknown time', 'empty/error history recovery', '390px layout'], pageErrors: errors };
    await fs.writeFile('docs/history-validation-0.8.0.json', JSON.stringify(report, null, 2) + '\n');
    console.log(JSON.stringify(report));
  } finally { await browser.close(); await fs.unlink(corruptPath); }
})().catch(error => { console.error(error); process.exitCode = 1; });
