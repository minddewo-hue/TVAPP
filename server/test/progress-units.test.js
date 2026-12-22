'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { SmartService } = require('../src/smart');
const catalog = require('../src/catalog');
const { startTestServer } = require('./helpers');

test('SmartService self-heals legacy ms durations (> 86400) and keeps completion in [0, 1]', async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'familytv-unit-'));
  try {
    // Seed legacy history.json where duration was mistakenly saved in ms (600000 instead of 600s)
    fs.writeFileSync(path.join(dir, 'history.json'), JSON.stringify({
      version: 1,
      devices: {
        'device-living-01': {
          '1234567890': {
            id: '1234567890',
            title: '火星探测航天科普动画 第1集',
            duration: 600000, // corrupted ms value!
            watchedMs: 540000, // 9 minutes watched
            lastAt: Date.now()
          }
        }
      }
    }));

    const watchMock = {
      'device-living-01': {
        items: {
          '1234567891': {
            title: '乐高机械创意机关搭建',
            duration: 480000, // corrupted ms value in watch store!
            ms: 420000,
            lastAt: Date.now()
          }
        }
      }
    };

    const smart = new SmartService({
      dataDir: dir,
      cacheDir: path.join(dir, 'cache'),
      getWatch: () => watchMock,
      describeItem: catalog.describe
    });
    await smart.load();
    try {
      const entries = smart.historyEntries('device-living-01');
      assert.equal(entries['1234567890'].duration, 600);
      assert.equal(entries['1234567891'].duration, 480);

      const behavior = smart.analyzeBehavior('device-living-01', null, catalog.describe);
      const b1 = behavior.itemBehavior['1234567890'];
      const b2 = behavior.itemBehavior['1234567891'];
      assert.ok(b1 && b1.completion >= 0.89 && b1.completion <= 1);
      assert.equal(b1.signal, 'loved');
      assert.ok(b2 && b2.completion >= 0.87 && b2.completion <= 1);
      assert.equal(b2.signal, 'loved');

      // Test onProgress with both seconds and ms inputs
      const item = { id: '1234567892', title: '趣味物理科学小实验', duration: 300 };
      const halfSec = smart.onProgress('device-living-01', item, 150, 300, 150000);
      assert.equal(halfSec.percent, 50);
      assert.equal(halfSec.completed, false);

      const halfMs = smart.onProgress('device-living-01', item, 180000, 300000, 180000);
      assert.equal(halfMs.percent, 60);
      assert.equal(halfMs.completed, false);

      const doneSec = smart.onProgress('device-living-01', item, 299.5, 300, 300000);
      assert.equal(doneSec.completed, true);
      assert.equal(doneSec.percent, 100);

      const savedEntry = smart.historyEntries('device-living-01')['1234567892'];
      assert.equal(savedEntry.duration, 300);
      assert.equal(savedEntry.watchedMs, 300000); // 300s * 1000, NOT 300000 * 1000!
    } finally {
      await smart.close();
    }
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('POST /api/progress stores duration in seconds and computes accurate completion & report', async () => {
  const srv = await startTestServer({
    initialPlaylist: [
      {
        id: '100000001',
        title: '太阳系探秘纪录片 第1集',
        duration: 600,
        author: '天文台',
        authorId: 'astro1',
        provider: 'bilibili',
        verdict: { decision: 'allow', ageMin: 7, ageMax: 12, confidence: 0.95 }
      }
    ]
  });

  try {
    const tvHeaders = {
      'Content-Type': 'application/json',
      'X-Device-Id': 'tv-progress-01'
    };
    const adminHeaders = { 'X-Admin-Token': srv.adminToken };

    // Client sends position, duration, watchMs in milliseconds
    const res1 = await fetch(`${srv.baseUrl}/api/progress`, {
      method: 'POST',
      headers: tvHeaders,
      body: JSON.stringify({
        id: '100000001',
        position: 550000, // 550s in ms (>= 90% of 600s)
        duration: 600000, // 600s in ms
        watchMs: 60000
      })
    });
    assert.equal(res1.status, 200);

    // Report must reflect duration in seconds (600, not 600000) and completedAt > 0
    const repRes = await fetch(`${srv.baseUrl}/api/report?deviceId=tv-progress-01`, {
      headers: adminHeaders
    });
    assert.equal(repRes.status, 200);
    const report = await repRes.json();
    assert.equal(report.todayMs, 60000);
    assert.equal(report.items.length, 1);
    assert.equal(report.items[0].duration, 600);
    assert.ok(report.items[0].completedAt > 0);

    // Smart history must also have duration = 600s (not 600000)
    const histRes = await fetch(`${srv.baseUrl}/api/smart/history?deviceId=tv-progress-01`, {
      headers: adminHeaders
    });
    const hist = await histRes.json();
    const itemHist = hist.items.find(i => i.id === '100000001');
    assert.ok(itemHist);
    assert.equal(itemHist.duration, 600);
  } finally {
    await srv.stop();
  }
});
