// Run from the repository root against an isolated server on port 18087.
// CODEATLAS_COMPARE_TEST_DATA points to its backend/target/validation-090-* directory.
const { chromium } = require('playwright');
const assert = require('node:assert/strict');
const fs = require('node:fs/promises');
const path = require('node:path');
const { createHash } = require('node:crypto');
const base = process.env.CODEATLAS_URL || 'http://127.0.0.1:18087';
const data = path.resolve(process.env.CODEATLAS_COMPARE_TEST_DATA || 'missing');
assert.equal(new URL(base).hostname, '127.0.0.1');
assert.equal(new URL(base).port, '18087');
assert.equal(path.dirname(data), path.resolve('backend/target'));
assert.ok(/^validation-090-/.test(path.basename(data)));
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
  const fixture = await fs.mkdtemp(path.resolve('samples/target/compare-090-'));
  const relative = '../' + path.relative(process.cwd(), fixture).split(path.sep).join('/');
  const apiSource = [
    'package demo;',
    'import org.springframework.web.bind.annotation.GetMapping;',
    'import org.springframework.web.bind.annotation.RestController;',
    '@RestController',
    'public class Api {',
    '  private final WorkService work;',
    '  public Api(WorkService work) { this.work = work; }',
    '  @GetMapping("/go")',
    '  public String handle() { return work.go(); }',
    '}',
  ].join('\n');
  const serviceInterface = 'package demo;\npublic interface WorkService {\n  String go();\n}';
  const workBefore = [
    'package demo;',
    'import org.springframework.stereotype.Service;',
    '@Service',
    'public class DefaultWorkService implements WorkService {',
    '  public String go() { return "a"; }',
    '}',
  ].join('\n');
  const workAfter = [
    'package demo;',
    'import org.springframework.stereotype.Service;',
    '@Service',
    'public class DefaultWorkService implements WorkService {',
    '  public String go() { return "b"; }',
    '  public String fresh() { return "f"; }',
    '}',
  ].join('\n');
  const demoDir = path.join(fixture, 'src/main/java/demo');
  await fs.mkdir(demoDir, { recursive: true });
  await fs.writeFile(path.join(demoDir, 'Api.java'), apiSource);
  await fs.writeFile(path.join(demoDir, 'WorkService.java'), serviceInterface);
  await fs.writeFile(path.join(demoDir, 'DefaultWorkService.java'), workBefore);
  const older = await api('/analyze', { sourcePath: relative });
  await fs.writeFile(path.join(demoDir, 'DefaultWorkService.java'), workAfter);
  const newer = await api('/analyze', { sourcePath: relative });
  assert.notEqual(older.snapshotId, newer.snapshotId);
  const compared = await api('/compare?base=' + older.snapshotId + '&target=' + newer.snapshotId + '&depth=4');
  assert.equal(compared.files.modified, 1);
  assert.equal(compared.symbols.methodsChanged, 1);
  assert.equal(compared.symbols.methodsAdded, 1);
  const goChange = compared.symbolChanges.find(c => c.key === 'demo.DefaultWorkService.go()');
  assert.ok(goChange && goChange.targetImpact.available, JSON.stringify(compared.symbolChanges));
  assert.equal(goChange.targetImpact.entryPaths.length, 1);
  assert.match(goChange.targetImpact.entryPaths[0].entry.id, /Api\.handle/);

  const browser = await chromium.launch({ channel: 'msedge', headless: true });
  try {
    const page = await browser.newPage({ viewport: { width: 1440, height: 1100 } });
    const errors = []; page.on('pageerror', e => errors.push(e.message));
    let analysisRequests = 0;
    page.on('request', request => { if (request.method() === 'POST' && /\/(analyze|tasks)$/.test(new URL(request.url()).pathname)) analysisRequests++; });
    await page.goto(base);
    await page.waitForFunction(() => !document.querySelector('#compare-run').disabled
      && document.querySelector('#compare-base').options.length >= 2);
    await page.locator('#compare-base').selectOption(older.snapshotId);
    await page.locator('#compare-target').selectOption(newer.snapshotId);
    await page.waitForFunction(() => document.querySelector('#compare-summary').textContent.includes('→')
      && document.querySelector('#compare-results').textContent.includes('demo.DefaultWorkService.go()'));
    let results = await page.locator('#compare-results').innerText();
    assert.match(results, /文件：新增 0 · 删除 0 · 已修改 1/);
    assert.match(results, /方法：新增 1 · 删除 0 · 已变更 1/);
    assert.match(results, /Api\.handle\(\)/);
    assert.equal(new URL(page.url()).searchParams.get('compareBase'), older.snapshotId);
    assert.equal(new URL(page.url()).searchParams.get('compareTarget'), newer.snapshotId);
    await page.getByRole('button', { name: '看基准源码' }).first().click();
    await page.waitForFunction(() => document.querySelector('#compare-source').textContent.includes('return "a"'));
    await page.getByRole('button', { name: '看目标源码' }).first().click();
    await page.waitForFunction(() => document.querySelector('#compare-source').textContent.includes('return "b"'));
    await page.reload();
    await page.waitForFunction(() => document.querySelector('#compare-summary').textContent.includes('→')
      && document.querySelector('#compare-results').textContent.includes('demo.DefaultWorkService.go()'));
    results = await page.locator('#compare-results').innerText();
    assert.match(results, /已变更 1/);
    // Same snapshot through the selectors yields an empty comparison.
    await page.locator('#compare-target').selectOption(older.snapshotId);
    await page.waitForFunction(() => document.querySelector('#compare-summary').textContent.includes('同一快照'));
    assert.match(await page.locator('#compare-results').innerText(), /没有检测到文件或符号变化/);
    // A delayed earlier compare response must not overwrite the newer selection.
    let release, started;
    const held = new Promise(r => { release = r; }), pending = new Promise(r => { started = r; });
    let heldOnce = false;
    await page.route('**/compare?**', async route => {
      if (!heldOnce) { heldOnce = true; const response = await route.fetch(); started(); await held; await route.fulfill({ response }); return; }
      await route.continue();
    });
    await page.locator('#compare-base').selectOption(newer.snapshotId);
    await page.locator('#compare-target').selectOption(older.snapshotId);
    await pending;
    await page.locator('#compare-base').selectOption(older.snapshotId);
    await page.locator('#compare-target').selectOption(newer.snapshotId);
    await page.waitForFunction(newerId => document.querySelector('#compare-summary').textContent.includes('→')
      && document.querySelector('#compare-results').textContent.includes('demo.DefaultWorkService.go()'), newer.snapshotId);
    release(); await page.waitForTimeout(400);
    const summary = await page.locator('#compare-summary').innerText();
    assert.ok(summary.includes(older.snapshotId.slice(0, 12)), summary);
    assert.ok(summary.indexOf(older.snapshotId.slice(0, 12)) < summary.indexOf(newer.snapshotId.slice(0, 12)), summary);
    await page.unroute('**/compare?**');
    assert.equal(analysisRequests, 0, 'Comparing snapshots must never submit analysis');
    await fs.mkdir('backend/target/validation-090', { recursive: true });
    await page.screenshot({ path: 'backend/target/validation-090/compare-desktop.png', fullPage: true });
    await page.setViewportSize({ width: 390, height: 844 });
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true);
    await page.screenshot({ path: 'backend/target/validation-090/compare-mobile.png', fullPage: true });
    assert.deepEqual(errors, []);
    for (const [name, hash] of before) assert.equal(digest(await fs.readFile(path.join(data, name))), hash, name);
    const report = { applicationVersion: '0.9.0', analyzerVersion: '0.6.0', generatedUtc: new Date().toISOString(),
      existingSnapshotsUnchanged: before.size, checks: ['file modified evidence', 'method changed/added',
        'static entry impact candidate', 'base/target source evidence', 'reload restores compare params',
        'same snapshot empty', 'late compare response', 'no reanalysis on compare', '390px layout'], pageErrors: errors };
    await fs.writeFile('docs/compare-validation-0.9.0.json', JSON.stringify(report, null, 2) + '\n');
    console.log(JSON.stringify(report));
  } finally {
    await browser.close();
    await fs.rm(fixture, { recursive: true, force: true });
  }
})().catch(error => { console.error(error); process.exitCode = 1; });
