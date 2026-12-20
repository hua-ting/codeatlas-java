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
    async function analyze(path) {
      await page.locator('#path').fill('../samples/' + path);
      await page.locator('#submit').click();
      await page.waitForFunction(name => document.querySelector('#status').textContent.includes('已完成 ' + name), path, { timeout: 60000 });
      await page.waitForFunction(() => !document.querySelector('#submit').disabled);
    }
    await analyze('shop');
    assert.equal(await page.locator('.mapper-access').count(), 1);
    const shop = page.locator('.mapper-access');
    assert.match(await shop.innerText(), /声明关联[\s\S]*demo.StockMapper.decrease[\s\S]*UPDATE/);
    assert.match(await shop.locator('.mapper-sql').innerText(), /quantity >= #\{quantity\}/);
    await shop.locator('summary').click();
    await shop.locator('.evidence-link').filter({ hasText: 'StockMapper.xml:3' }).click();
    await page.waitForFunction(() => document.querySelector('#files').value.endsWith('StockMapper.xml'));
    assert.equal(await page.locator('#source .highlight').count(), 4);
    assert.match(await page.locator('#source').innerText(), /quantity &gt;=/);
    await page.locator('#reason-filter').selectOption('NO_IMPLEMENTATION_CANDIDATE');
    assert.equal(await page.locator('.mapper-access').count(), 0);
    await page.locator('#reason-filter').selectOption('');
    assert.equal(await page.locator('.mapper-access').count(), 1);
    await analyze('mybatis-demo');
    assert.equal(await page.locator('.mapper-access').count(), 9);
    assert.equal(await page.locator('.mapper-sql').count(), 4);
    assert.equal(await page.locator('.mapper-access').filter({ hasText: '暂无法解释' }).count(), 5);
    const dynamic = page.locator('.mapper-access').filter({ hasText: 'demo.CatalogMapper.search' });
    await dynamic.locator('summary').click();
    assert.match(await dynamic.locator('.mapper-xml').innerText(), /<if test="name != null">/);
    assert.equal(await dynamic.locator('.mapper-xml if').count(), 0);
    const duplicate = page.locator('.mapper-access').filter({ hasText: 'demo.CatalogMapper.database' });
    await duplicate.locator('summary').click();
    assert.equal(await duplicate.locator('.evidence-link').filter({ hasText: 'CatalogMapper.xml:' }).count(), 2);
    await mkdir('backend/target/validation-0.5.0', { recursive: true });
    await page.screenshot({ path: 'backend/target/validation-0.5.0/mybatis-desktop.png', fullPage: true });
    await page.setViewportSize({ width: 390, height: 844 });
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true);
    await page.screenshot({ path: 'backend/target/validation-0.5.0/mybatis-mobile.png', fullPage: true });
    await analyze('resolution');
    assert.equal(await page.locator('.mapper-access').count(), 0);
    assert.deepEqual(errors, []);
    console.log('MyBatis UI passed: Shop trace, XML highlight, filters, CRUD, dynamic XML, duplicate evidence, mobile and reset.');
  } finally { await browser.close(); }
})().catch(error => { console.error(error); process.exitCode = 1; });
