// Requires Playwright on NODE_PATH (or installed locally); runs only against the local workbench.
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
    await page.locator('#path').fill('../samples/dependency-demo');
    await page.locator('form summary').click();
    await page.locator('#dependency-paths').fill('../dependencies/demo/fixture-library.jar');
    await page.locator('#submit').click();
    await page.waitForFunction(() => document.querySelector('#status').textContent.includes('已完成'));
    await page.locator('#dependency-title').click();
    assert.match(await page.locator('#dependencies').innerText(), /fixture-library\.jar.*SHA-256 [a-f0-9]{64}/);
    assert.match(await page.locator('#trace').innerText(), /声明来源：fixture-library\.jar@/);
    await page.locator('#trace .edge-head button').first().click();
    await page.waitForFunction(() => document.querySelector('#source').textContent.includes('Library.hello()'));
    await page.locator('#dependency-paths').fill('../dependencies/missing.jar');
    await page.locator('#submit').click();
    await page.waitForFunction(() => document.querySelector('#status').classList.contains('error'));
    assert.match(await page.locator('#status').innerText(), /依赖文件不存在/);
    assert.equal(await page.locator('#submit').isEnabled(), true);
    await page.locator('#path').fill('../samples/shop');
    await page.locator('#dependency-paths').fill('');
    await page.locator('#submit').click();
    await page.waitForFunction(() => document.querySelector('#status').textContent.includes('已完成 shop'));
    assert.match(await page.locator('#dependencies').innerText(), /未提供本地 JAR/);
    assert.equal(await page.locator('#entries button').count(), 1);
    await mkdir('backend/target/validation-0.3.0', { recursive: true });
    await page.screenshot({ path: 'backend/target/validation-0.3.0/workbench-desktop.png', fullPage: true });
    await page.setViewportSize({ width: 390, height: 844 });
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true);
    await page.screenshot({ path: 'backend/target/validation-0.3.0/workbench-mobile.png', fullPage: true });
    assert.deepEqual(errors, []);
    console.log('UI passed: dependency analysis, provenance, source navigation, error recovery, empty classpath, mobile layout.');
  } finally { await browser.close(); }
})().catch(error => { console.error(error); process.exitCode = 1; });
