const { chromium } = require('playwright');
const assert = require('node:assert/strict');
const { mkdir } = require('node:fs/promises');
(async () => {
  const browser = await chromium.launch({ channel: 'msedge', headless: true });
  try {
    const page = await browser.newPage({ viewport: { width: 1440, height: 1100 } });
    const errors = [];
    page.on('pageerror', error => errors.push(error.message));
    await page.goto(process.env.CODEATLAS_URL || 'http://127.0.0.1:18087');
    assert.equal(await page.locator('#symbol-query').isDisabled(), true);
    async function analyze(name) {
      await page.locator('#path').fill('../samples/' + name);
      await page.locator('#submit').click();
      await page.waitForFunction(n => document.querySelector('#status').textContent.includes('已完成 ' + n) && !document.querySelector('#submit').disabled, name, { timeout: 60000 });
    }
    async function search(query) {
      await page.locator('#symbol-query').fill(query);
      await page.locator('#search-submit').click();
      await page.waitForFunction(() => /共 \d+ 项|没有匹配符号/.test(document.querySelector('#search-summary').textContent));
    }
    await analyze('shop');
    await search('STOCKMAPPER.DECREASE');
    assert.equal(await page.locator('.symbol-result').count(), 1);
    await page.locator('.symbol-link').click();
    await page.waitForFunction(() => document.querySelector('#files').value.endsWith('StockMapper.java'));
    await page.locator('.result-callers').click();
    await page.waitForFunction(() => document.querySelector('#navigation-summary').textContent.includes('1 个静态入口候选'));
    assert.equal(await page.locator('#trace .edge').count(), 2);
    assert.equal(await page.locator('.mapper-access').count(), 1);
    await page.locator('.impact-path summary').click();
    assert.match(await page.locator('.impact-path').innerText(), /OrderController.create[\s\S]*2 步证据路径[\s\S]*推断/);
    await page.locator('.impact-path .evidence-link').first().click();
    await page.waitForFunction(() => document.querySelector('#files').value.endsWith('OrderController.java'));
    assert.ok(await page.locator('#source .highlight').count() > 0);
    await mkdir('backend/target/validation-0.6.0', { recursive: true });
    await page.screenshot({ path: 'backend/target/validation-0.6.0/navigation-desktop.png', fullPage: true });
    await page.setViewportSize({ width: 390, height: 844 });
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true);
    await page.screenshot({ path: 'backend/target/validation-0.6.0/navigation-mobile.png', fullPage: true });
    await page.locator('#trace-depth').selectOption('1');
    await page.locator('#show-callers').click();
    await page.waitForFunction(() => document.querySelector('#navigation-summary').textContent.includes('达到深度限制'));
    assert.equal(await page.locator('.impact-path').count(), 0);
    assert.equal(await page.locator('#trace .edge').count(), 1);
    await page.locator('#show-callees').click();
    await page.waitForFunction(() => document.querySelector('#navigation-summary').textContent.includes('向下追踪'));
    assert.equal(await page.locator('#trace .edge').count(), 0);
    await search('NoSuchSymbol');
    assert.equal(await page.locator('.symbol-result').count(), 0);
    await search('Stock');
    await page.locator('#symbol-kind').selectOption('TYPE');
    await page.waitForFunction(() => document.querySelectorAll('.symbol-result').length === 1 && !document.querySelector('.result-callers'));
    await page.locator('.symbol-link').click();
    assert.equal(await page.locator('#show-callers').isDisabled(), true);
    await page.locator('#reset').click();
    assert.equal(await page.locator('.impact-path').count(), 0);
    await page.setViewportSize({ width: 1440, height: 1100 });
    await analyze('mybatis-jpetstore');
    assert.equal(await page.locator('#symbol-query').inputValue(), '');
    assert.equal(await page.locator('.symbol-result').count(), 0);
    await search('org.mybatis.jpetstore');
    assert.equal(await page.locator('.symbol-result').count(), 20);
    const first = await page.locator('.symbol-link').first().innerText();
    await page.locator('#search-next').click();
    await page.waitForFunction(() => document.querySelector('#search-summary').textContent.includes('显示 21–'));
    assert.notEqual(await page.locator('.symbol-link').first().innerText(), first);
    await page.locator('#search-prev').click();
    await page.waitForFunction(() => document.querySelector('#search-summary').textContent.includes('显示 1–20'));
    assert.equal(await page.locator('.symbol-link').first().innerText(), first);
    // Hold an old search response while a newer query completes, then release it.
    let releaseSearch, searchStarted;
    const heldSearch = new Promise(resolve => { releaseSearch = resolve; });
    const startedSearch = new Promise(resolve => { searchStarted = resolve; });
    await page.route('**/symbols?**', async route => {
      if (new URL(route.request().url()).searchParams.get('query') === 'Catalog') {
        const response = await route.fetch(); searchStarted(); await heldSearch; await route.fulfill({ response });
      } else await route.continue();
    });
    await page.locator('#symbol-query').fill('Catalog');
    await page.locator('#search-submit').click();
    await startedSearch;
    await search('NoSuchSymbol');
    releaseSearch();
    await page.waitForTimeout(300);
    assert.equal(await page.locator('.symbol-result').count(), 0);
    await page.unroute('**/symbols?**');
    // Hold reverse navigation, reset the view, then ensure stale results cannot restore it.
    await analyze('shop');
    await search('StockMapper.decrease');
    let releaseCallers, callersStarted;
    const heldCallers = new Promise(resolve => { releaseCallers = resolve; });
    const startedCallers = new Promise(resolve => { callersStarted = resolve; });
    await page.route('**/callers?**', async route => { const response = await route.fetch(); callersStarted(); await heldCallers; await route.fulfill({ response }); });
    await page.locator('.result-callers').click(); await startedCallers;
    await page.locator('#reset').click(); releaseCallers();
    await page.waitForTimeout(300);
    assert.equal(await page.locator('.impact-path').count(), 0);
    assert.equal(await page.locator('#show-callers').isDisabled(), true);
    assert.equal(await page.locator('#trace .edge').count(), 4);
    assert.deepEqual(errors, []);
    console.log('Navigation UI passed: search, types, pagination, reverse paths, source, SQL, depth, direction, reset, races and 390px layout.');
  } finally { await browser.close(); }
})().catch(error => { console.error(error); process.exitCode = 1; });
