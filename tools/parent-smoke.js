'use strict';
const assert = require('node:assert/strict');
const { chromium } = require('../build/node_modules/playwright-core');

module.exports = async (base, token) => {
  const browser = await chromium.launch({ channel: 'chrome', headless: true });
  try {
    const page = await browser.newPage();
    page.setDefaultTimeout(8000);
    const errors = [];
    page.on('pageerror', e => { errors.push(e.message); console.error(e.message); });
    const click = op => page.locator(`[data-op="${op}"]`).first().click();
    const fits = async () => assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));

    await page.goto(base);
    // Test wrong password inline error first (no blind reload!)
    await page.fill('#authTokenInput', 'wrong-token');
    await page.click('.auth-card button[type=submit]');
    await page.getByText('管理口令不正确').waitFor();

    // Now login with valid token (sets HttpOnly session cookie)
    await page.fill('#authTokenInput', token);
    await page.click('.auth-card button[type=submit]');
    await page.waitForSelector('article img');
    await page.waitForFunction(() => document.querySelector('article img')?.naturalWidth > 0);
    await page.getByText(/自动护眼休息/).waitFor();
    await page.screenshot({ path: 'build/parent.png' });
    await fits();

    await page.setViewportSize({ width: 375, height: 812 });
    await page.screenshot({ path: 'build/mobile.png' });
    await fits();

    await click('pending');
    await page.waitForSelector('[data-op=approve]');
    await fits();
    await page.screenshot({ path: 'build/review-mobile.png' });
    await click('approve');
    await page.getByText('待复核 0').waitFor();
    await click('filter0');
    await page.locator('[data-id="12345678910"] [data-op=reset]').click();
    await page.getByText('待复核 1').waitFor();
    await click('filter3');
    await page.waitForSelector('#uid');
    await fits();

    await click('tab0');
    await click('reward:户外运动');
    await page.getByText(/已奖励「户外运动」\+2 颗探索星/).waitFor();

    await click('all');
    await page.waitForSelector('[data-op=filter0].active');
    await click('block');
    await page.getByText('受限 1').waitFor();
    await click('filter1');
    await click('preview');
    await page.waitForSelector('dialog[open]');
    await page.waitForFunction(() => document.querySelector('video').readyState > 0);
    await click('close');
    await click('reset');
    await page.getByText('受限 0').waitFor();

    await click('tab2');
    assert.equal(await page.locator('[name=minutes]').count(), 0);
    assert.equal(await page.locator('[name=stop]').count(), 0);
    await page.uncheck('[name=postWatchQuiz]');
    await page.fill('[name=birthDate]', '2017-04-03');
    await fits();
    await page.click('form button');
    await page.getByText('规则已保存').waitFor();

    await page.reload();
    await click('tab2');
    await page.waitForSelector('form');
    assert.equal(await page.inputValue('[name=birthDate]'), '2017-04-03');
    assert.equal(await page.isChecked('[name=autoPlayNext]'), true);
    assert.equal(await page.isChecked('[name=postWatchQuiz]'), false);

    await click('tab3');
    await page.waitForSelector('.chart');
    await fits();
    page.once('dialog', d => d.accept());
    await click('clear');
    await page.getByText('观看明细已清除').waitFor();
    assert.ok(await page.evaluate(async () => (await (await fetch('/api/catalog')).json()).budget.todayWatchMs >= 60000));
    assert.deepEqual(errors, []);
    console.log('parent-smoke: ok');
  } finally {
    await browser.close();
  }
};
