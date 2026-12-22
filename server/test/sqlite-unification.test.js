'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { AppDatabase } = require('../db/sqlite');
const { migrateJsonToSqlite } = require('../db/migrate-json');
const { SmartService } = require('../src/smart');
const catalog = require('../src/catalog');
const { GrowthService } = require('../services/growth/service');

test('SQLite migration imports all legacy JSON files, SmartService never writes reviews.json, and per-profile PKs isolate verdicts & challenges', async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'familytv-sqlite-'));
  try {
    const legacyReviewsFile = path.join(dir, 'reviews.json');
    fs.writeFileSync(path.join(dir, 'config.json'), JSON.stringify({ playlistLimit: 500 }));
    fs.writeFileSync(path.join(dir, 'smart.json'), JSON.stringify({
      autoRecommend: false,
      lowWatermark: 88
    }));
    fs.writeFileSync(path.join(dir, 'playlist.json'), JSON.stringify([
      { id: '10000001', title: '火星探索 第1集', duration: 600, provider: 'bilibili', authorId: 'up1' },
      { id: '10000002', title: '火星探索 第2集', duration: 600, provider: 'bilibili', authorId: 'up1' }
    ]));
    fs.writeFileSync(legacyReviewsFile, JSON.stringify({
      '10000099': {
        id: '10000099',
        status: 'retry',
        source: 'recommend',
        createdAt: 1000,
        updatedAt: 2000,
        item: { id: '10000099', title: '待审科学视频', duration: 400 },
        verdict: { decision: 'review', reason: '待复核' }
      }
    }));
    fs.writeFileSync(path.join(dir, 'verdict-cache.json'), JSON.stringify({
      version: 1,
      entries: {
        'rule-key-1': {
          expires: Date.now() + 3600000,
          verdict: { id: '10000001', profileId: 'kid-a', decision: 'allow', confidence: 0.95 }
        }
      }
    }));
    fs.writeFileSync(path.join(dir, 'history.json'), JSON.stringify({
      version: 1,
      devices: {
        'tv-00000001': {
          '10000001': { id: '10000001', title: '火星探索 第1集', duration: 600000, watchedMs: 500000, lastAt: Date.now() }
        }
      }
    }));
    fs.writeFileSync(path.join(dir, 'query-history.json'), JSON.stringify([
      { query: '火星探测器', at: Date.now(), source: 'llm' }
    ]));

    const db = new AppDatabase(path.join(dir, 'family-tv.db'));
    const mig = await migrateJsonToSqlite(db, dir, catalog.describe);
    assert.equal(mig.migrated, true);
    assert.ok(mig.imported.includes('reviews'));
    assert.ok(mig.imported.includes('verdict_cache'));
    assert.ok(mig.imported.includes('history'));
    assert.ok(mig.imported.includes('smart'));

    // Delete legacy reviews.json to prove SmartService NEVER recreates or writes reviews.json!
    fs.unlinkSync(legacyReviewsFile);

    const smart = new SmartService({
      db,
      dataDir: dir,
      cacheDir: path.join(dir, 'cache'),
      describeItem: catalog.describe
    });
    await smart.load();
    try {
      assert.equal(smart.config.lowWatermark, 88);
      assert.ok(smart.reviews['10000099']);
      assert.equal(smart.historyEntries('tv-00000001')['10000001'].duration, 600);

      // Add a new review -> must persist to SQLite review_queue, NOT reviews.json
      smart.addReview(
        { id: '10000100', title: '新入队候选视频', duration: 500 },
        { decision: 'review', reason: '测试入队', profileId: 'kid-a' },
        'tv-00000001',
        'search'
      );
      await smart.saveReviews();
      assert.equal(fs.existsSync(legacyReviewsFile), false);
      assert.equal(db.stats().tables.review_queue, 2);

      // Pre-playlist subtitle caching works even when item is NOT in media_items!
      db.updateMediaText('99999999', '火箭推进原理详解', '牛顿第三定律告诉我们作用力与反作用力', 'subtitle_checked');
      const mediaText = db.getMediaText('99999999');
      assert.equal(mediaText.description, '火箭推进原理详解');
      assert.equal(mediaText.subtitle_excerpt, '牛顿第三定律告诉我们作用力与反作用力');

      // Per-profile isolation for review_verdicts (item_id, profile_id)
      db.saveVerdict('10000001', { decision: 'allow', ageMin: 8, ageMax: 12, tier: 'bridge', scores: { appeal: 5 } }, 'kid-9yo');
      db.saveVerdict('10000001', { decision: 'reject', ageMin: 8, ageMax: 12, reason: '对幼儿偏难' }, 'kid-4yo');
      assert.equal(db.getVerdict('10000001', 'kid-9yo').decision, 'allow');
      assert.equal(db.getVerdict('10000001', 'kid-9yo').appeal, 5);
      assert.equal(db.getVerdict('10000001', 'kid-9yo').tier, 'bridge');
      assert.equal(db.getVerdict('10000001', 'kid-4yo').decision, 'reject');

      // Per-profile isolation for challenges (item_id, profile_id)
      const growth = new GrowthService({ db, smart: null, catalog });
      const item = { id: '10000001', title: '火星探索 第1集' };
      await growth.getOrCreateChallenge(item, 'kid-9yo');
      await growth.getOrCreateChallenge(item, 'kid-4yo');
      const ans9 = growth.answerChallenge({ profileId: 'kid-9yo', item, selectedIndex: 0 });
      assert.equal(ans9.challenge.correct, true);
      assert.equal(db.getChallenge('10000001', 'kid-4yo').answeredAt, 0);

      // syncPlaylistItems deletes removed items (no orphan leak in media_items)
      assert.equal(db.stats().tables.media_items, 2);
      db.syncPlaylistItems([{ id: '10000001', title: '火星探索 第1集', duration: 600 }], catalog.describe);
      assert.equal(db.stats().tables.media_items, 1);
    } finally {
      await smart.close();
      db.close();
    }
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('enrichItemText passes cookies/proxy/env and caches pre-playlist subtitles in subtitles_cache', async () => {
  const http = require('node:http');
  const { once } = require('node:events');
  const { enrichItemText } = require('../services/content/subtitles');

  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'familytv-sub-'));
  const vttServer = http.createServer((req, res) => {
    res.writeHead(200, { 'Content-Type': 'text/vtt; charset=utf-8' });
    res.end('WEBVTT\n\n00:00:01.000 --> 00:00:04.000\n红石比较器可以检测容器信号强度\n');
  });
  vttServer.listen(0, '127.0.0.1');
  await once(vttServer, 'listening');
  const vttUrl = `http://127.0.0.1:${vttServer.address().port}/sub.vtt`;

  // Cross-platform JS mock yt-dlp invoked directly via execFile(process.execPath, [mockJs, ...args])
  const mockJs = path.join(dir, 'mock-ytdlp.js');
  fs.writeFileSync(mockJs, `
    const args = process.argv.slice(2);
    if (!args.includes('--cookies') || !args.includes('--proxy') || process.env.TEST_YTDLP_ENV !== 'ok') {
      process.exit(2);
    }
    console.log(JSON.stringify({
      description: '我的世界红石电路与逻辑门教学',
      subtitles: { 'zh-CN': [{ ext: 'vtt', url: ${JSON.stringify(vttUrl)} }] }
    }));
  `, 'utf8');

  const prevAllow = process.env.ALLOW_PRIVATE_MEDIA_URLS;
  process.env.ALLOW_PRIVATE_MEDIA_URLS = '1';
  const db = new AppDatabase(path.join(dir, 'family-tv.db'));
  try {
    const candidate = {
      id: 'link-9876543210abcdef',
      mediaKind: 'remote',
      provider: 'bilibili',
      url: 'https://www.bilibili.com/video/BV1xx411c7mD',
      title: '红石电路逻辑门'
    };
    const enriched = await enrichItemText(candidate, {
      db,
      ytDlpPath: mockJs,
      cookieArgs: ['--cookies', path.join(dir, 'bili.txt')],
      proxy: 'http://127.0.0.1:7890',
      env: { ...process.env, TEST_YTDLP_ENV: 'ok' }
    });
    assert.equal(enriched.basis, 'subtitle_checked');
    assert.match(enriched.subtitleExcerpt, /红石比较器/);

    // Verify stored in subtitles_cache even though media_items is empty!
    assert.equal(db.stats().tables.media_items, 0);
    assert.equal(db.stats().tables.subtitles_cache, 1);
    assert.match(db.getMediaText(candidate.id).subtitle_excerpt, /红石比较器/);
  } finally {
    db.close();
    vttServer.close();
    if (prevAllow === undefined) delete process.env.ALLOW_PRIVATE_MEDIA_URLS;
    else process.env.ALLOW_PRIVATE_MEDIA_URLS = prevAllow;
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('preview-server safely clones WAL family-tv.db when legacy JSONs and media/safe do not exist', async () => {
  const { spawn } = require('node:child_process');
  const { once } = require('node:events');
  const crypto = require('node:crypto');

  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'familytv-preview-'));
  const srcDir = path.join(tmp, 'src-data');
  const previewDir = path.join(tmp, 'preview-data');
  const backupDir = path.join(tmp, 'preview-backup');
  fs.mkdirSync(srcDir, { recursive: true });

  // Create only family-tv.db (no .json files, no media/safe)
  const srcDb = new AppDatabase(path.join(srcDir, 'family-tv.db'));
  srcDb.setJson('config', { autoSearch: [{ keyword: 'space' }], mediaAutoSync: true, subscriptions: [{ uid: '1' }] });
  srcDb.setSmartState('config', { autoRecommend: true });
  srcDb.syncPlaylistItems([{
    id: 'local-1234567890abcdef',
    mediaKind: 'local',
    source: 'local',
    title: '预览测试节目',
    duration: 300
  }], catalog.describe);

  const port = crypto.randomInt(29950, 34000);
  const child = spawn(process.execPath, [path.resolve(__dirname, '..', '..', 'tools', 'preview-server.js')], {
    env: {
      ...process.env,
      NO_DOTENV: '1',
      ADMIN_TOKEN: '',
      PUBLIC_MODE: '0',
      PORT: String(port),
      CHROME_PORT: String(port + 1000),
      PREVIEW_SOURCE_DIR: srcDir,
      PREVIEW_SAFE_MEDIA_DIR: path.join(tmp, 'nonexistent-safe'),
      PREVIEW_DATA_DIR: previewDir,
      PREVIEW_BACKUP_DIR: backupDir
    },
    stdio: ['ignore', 'pipe', 'pipe']
  });

  try {
    const deadline = Date.now() + 15000;
    let healthy = false;
    while (Date.now() < deadline) {
      if (child.exitCode !== null) throw new Error(`preview-server exited early (${child.exitCode})`);
      try {
        const res = await fetch(`http://127.0.0.1:${port}/api/health`);
        if (res.ok) {
          healthy = true;
          break;
        }
      } catch {}
      await new Promise(r => setTimeout(r, 120));
    }
    assert.equal(healthy, true);
    const cfg = await (await fetch(`http://127.0.0.1:${port}/api/config`)).json();
    assert.deepEqual(cfg.autoSearch, []);
    assert.equal(cfg.mediaAutoSync, false);
  } finally {
    srcDb.close();
    if (child.exitCode === null) {
      const exited = once(child, 'exit');
      child.kill('SIGTERM');
      await Promise.race([exited, new Promise(r => setTimeout(r, 2500))]);
      if (child.exitCode === null) child.kill('SIGKILL');
    }
    fs.rmSync(tmp, { recursive: true, force: true });
  }
});
