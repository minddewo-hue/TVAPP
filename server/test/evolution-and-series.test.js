'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');

const { isDuplicateTitle, similarToAny, extractEpisodeTag } = require('../src/title-dedupe');
const catalog = require('../src/catalog');
const { remoteItem } = require('../src/discovery');
const { SmartService } = require('../src/smart');
const { startTestServer } = require('./helpers');

test('title-dedupe preserves different episodes of the same series while catching true duplicates', () => {
  assert.equal(extractEpisodeTag('《如果历史是一群喵》第1集 夏商周篇'), 'e1');
  assert.equal(extractEpisodeTag('《如果历史是一群喵》第2集 春秋战国'), 'e2');
  assert.equal(extractEpisodeTag('乐高机械搭建 P3 齿轮箱'), 'e3');
  assert.equal(extractEpisodeTag('Dino World S1E04 Volcano'), 's1e4');
  assert.equal(extractEpisodeTag('趣味科学实验（上）'), 'p1');
  assert.equal(extractEpisodeTag('趣味科学实验（下）'), 'p3');

  // Different episodes of the same series must NOT be treated as duplicates
  assert.equal(
    isDuplicateTitle('《如果历史是一群喵》第1集 夏商周篇', '《如果历史是一群喵》第2集 春秋战国'),
    false
  );
  assert.equal(
    isDuplicateTitle('纸飞机空气动力学 P1 基础折法', '纸飞机空气动力学 P2 滑翔原理'),
    false
  );
  assert.equal(
    similarToAny('《神奇科学实验》第2集 火山爆发', ['《神奇科学实验》第1集 火山爆发']),
    false
  );

  // Exact same episode or non-episodic reupload MUST still be caught as duplicate
  assert.equal(
    isDuplicateTitle('《如果历史是一群喵》第1集 夏商周篇', '《如果历史是一群喵》第1集 高清完整版'),
    true
  );
  assert.equal(
    isDuplicateTitle('《超级飞侠大冒险》恐龙谷救援', '《超级飞侠大冒险》恐龙谷救援 高清版'),
    true
  );
});

test('discovery.remoteItem supports Bilibili multi-part (?p=N) with unique IDs and episodes', () => {
  const p1 = remoteItem({
    provider: 'bilibili',
    id: 'BV1xx411c7mD',
    page: 1,
    episode: 1,
    title: '恐龙百科全书 第1集 霸王龙',
    author: '自然科普',
    authorId: '10001',
    collectionId: 'multip-BV1xx411c7mD',
    collectionTitle: '恐龙百科全书',
    duration: 420
  }, '恐龙合集');
  const p2 = remoteItem({
    provider: 'bilibili',
    id: 'BV1xx411c7mD',
    page: 2,
    episode: 2,
    title: '恐龙百科全书 第2集 三角龙',
    author: '自然科普',
    authorId: '10001',
    collectionId: 'multip-BV1xx411c7mD',
    collectionTitle: '恐龙百科全书',
    duration: 450
  }, '恐龙合集');

  assert.ok(p1 && p2);
  assert.notEqual(p1.id, p2.id);
  assert.equal(p1.url, 'https://www.bilibili.com/video/BV1xx411c7mD');
  assert.equal(p2.url, 'https://www.bilibili.com/video/BV1xx411c7mD?p=2');
  assert.equal(p2.page, 2);
  assert.equal(p2.episode, 2);
});

test('catalog.rank folds series into 1 representative card, respects micro-topics, impression decay, and stable snapshots', () => {
  const profile = { id: 'p1', age: 9, ageMin: 8, ageMax: 10, interests: ['科学'], avoidTopics: [] };
  const policy = { decisions: {}, approvals: {}, series: [], signals: {}, levels: {} };
  const now = Date.now();

  const items = [
    {
      id: 'link-1111111111111111',
      provider: 'bilibili',
      author: '科学喵',
      authorId: 'u1',
      collectionId: 'season-100',
      collectionTitle: '纸飞机实验室',
      episode: 1,
      title: '纸飞机实验室 第1集 滑翔机',
      duration: 480,
      played: false,
      position: 0,
      addedAt: now - 3000,
      verdict: { decision: 'allow', ageMin: 7, ageMax: 12, microTopics: ['纸飞机', '空气动力学'], scores: { appeal: 5, growthValue: 4 } }
    },
    {
      id: 'link-2222222222222222',
      provider: 'bilibili',
      author: '科学喵',
      authorId: 'u1',
      collectionId: 'season-100',
      collectionTitle: '纸飞机实验室',
      episode: 2,
      title: '纸飞机实验室 第2集 机翼升力',
      duration: 500,
      played: false,
      position: 0,
      addedAt: now - 2000,
      verdict: { decision: 'allow', ageMin: 7, ageMax: 12, microTopics: ['纸飞机', '空气动力学'], scores: { appeal: 5, growthValue: 4 } }
    },
    {
      id: 'link-3333333333333333',
      provider: 'bilibili',
      author: '老片号',
      authorId: 'u2',
      title: '冷门单集短片',
      duration: 300,
      played: false,
      position: 0,
      addedAt: now - 1000,
      verdict: { decision: 'allow', ageMin: 7, ageMax: 12, microTopics: ['杂谈'], scores: { appeal: 3, growthValue: 3 } }
    }
  ];

  const behavior = {
    effectiveStage: 'explore',
    topicScores: { '科学实验室': 6 },
    microTopicScores: { '纸飞机': 9, '空气动力学': 6 },
    seriesBingeScores: {},
    authorScores: {},
    itemBehavior: {},
    impressionStats: {
      'link-3333333333333333': { unclickedBatches: 4, clickedAt: 0 }
    }
  };

  const ranked = catalog.rank(items, profile, policy, 0, behavior, null);
  // Series must fold into 1 featured card (Ep 1), Ep 2 is not duplicated as featured on home
  const featuredIds = ranked.filter(i => i.featured && !i.played).map(i => i.id);
  assert.equal(featuredIds[0], 'link-1111111111111111');
  assert.equal(ranked[0].seriesTotal, 2);
  assert.equal(featuredIds.includes('link-2222222222222222'), false);
  // Stale unclicked item is marked staleUnclicked
  const stale = ranked.find(i => i.id === 'link-3333333333333333');
  assert.equal(stale.staleUnclicked, true);

  // Snapshot locking: once Ep 1 is marked played, snapshot advances in-place to Ep 2!
  const snapshot = { batchId: '2026-12-21-am', itemIds: ['link-1111111111111111', 'link-3333333333333333'] };
  const afterPlay = items.map(i => i.id === 'link-1111111111111111' ? { ...i, played: true } : i);
  const rankedNext = catalog.rank(afterPlay, profile, policy, 0, behavior, snapshot);
  assert.equal(rankedNext[0].id, 'link-2222222222222222');
  assert.equal(rankedNext[0].reason, '追更下一集');
});

test('SmartService.diversify preserves full series (up to 8 eps) and evolveBatch bypasses lowWatermark + expands series', async () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'familytv-evolve-'));
  const playlist = [];
  // Pre-fill 320 dummy items to exceed lowWatermark (300)
  for (let i = 0; i < 320; i += 1) {
    playlist.push({
      id: `link-${String(i).padStart(16, '0')}`,
      title: `旧库存视频 ${i}`,
      duration: 300,
      provider: 'bilibili',
      verdict: { decision: 'allow', ageMin: 7, ageMax: 12, scores: { appeal: 3 } }
    });
  }
  const seedItem = {
    id: 'link-aaaaaaaaaaaaaaaa',
    provider: 'bilibili',
    url: 'https://www.bilibili.com/video/BV1aa411c7mD',
    title: '深海探秘系列 第1集 马里亚纳海沟',
    author: '海洋探索者',
    authorId: '9988',
    collectionId: 'season-9988',
    collectionTitle: '深海探秘系列',
    episode: 1,
    duration: 600,
    keyword: '深海探秘系列',
    verdict: {
      decision: 'allow',
      ageMin: 7,
      ageMax: 12,
      microTopics: ['深海', '潜艇'],
      scores: { appeal: 5, growthValue: 5 }
    }
  };
  playlist.push(seedItem);

  const smart = new SmartService({
    dataDir: path.join(tmpDir, 'data'),
    cacheDir: path.join(tmpDir, 'cache'),
    describeItem: catalog.describe,
    getPlaylist: () => playlist,
    savePlaylist: async () => {},
    playlistChanged: () => {},
    getDevices: () => [{ id: 'tv-device-001', lastSeen: Date.now() }],
    search: async () => [],
    expandSeries: async () => [2, 3, 4, 5].map(ep => ({
      id: `link-bbbbbbbbbbbbbbb${ep}`,
      provider: 'bilibili',
      url: `https://www.bilibili.com/video/BV1aa411c7mD?p=${ep}`,
      title: `深海探秘系列 第${ep}集 未知生物`,
      author: '海洋探索者',
      authorId: '9988',
      collectionId: 'season-9988',
      collectionTitle: '深海探秘系列',
      episode: ep,
      duration: 540
    })),
    buildRankedHome: (devId, snap) => {
      const prof = smart.profileFor(devId);
      const beh = smart.analyzeBehavior(devId, prof, catalog.describe);
      return catalog.rank(playlist, prof, { signals: {}, levels: {} }, 0, beh, snap);
    }
  });
  await smart.load();
  // Mock classify to auto-allow expanded series episodes without external LLM
  smart.classify = async items => {
    const verdicts = new Map();
    const allowed = items.map(it => {
      const v = {
        id: it.id,
        decision: 'allow',
        audience: 'kids',
        ageMin: 7,
        ageMax: 12,
        microTopics: ['深海', '潜艇'],
        scores: { appeal: 5, growthValue: 4 }
      };
      verdicts.set(it.id, v);
      return v;
    });
    return { verdicts, allowed, rejected: [], pending: [], degraded: false };
  };

  try {
    // Child watched Ep 1 of 深海探秘系列 -> triggers binge/continuation even though playlist > 300!
    smart.recordHistory('tv-device-001', seedItem, { completedAt: Date.now(), watchedMs: 600000, playCount: 1 });

    // Verify diversify allows 4 episodes of the same series from the same author!
    const seriesBatch = [2, 3, 4, 5].map(ep => ({
      id: `link-bbbbbbbbbbbbbbb${ep}`,
      provider: 'bilibili',
      title: `深海探秘系列 第${ep}集 未知生物`,
      author: '海洋探索者',
      authorId: '9988',
      collectionId: 'season-9988',
      episode: ep,
      duration: 540
    }));
    const kept = smart.diversify(seriesBatch, 'tv-device-001', 10);
    assert.equal(kept.length, 4);

    // Run evolveBatch -> must expand series episodes 2-5 and build stable snapshot!
    const res = await smart.evolveBatch('tv-device-001', { batchId: '2026-12-21-pm', skipDiscovery: true });
    assert.equal(res.ok, true);
    assert.equal(res.continuedEpisodes, 4);
    assert.equal(res.batchId, '2026-12-21-pm');
    assert.ok(res.snapshotCount > 0);
    assert.equal(smart.getHomeSnapshot('tv-device-001').batchId, '2026-12-21-pm');
  } finally {
    await smart.close();
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test('HTTP routes POST /api/impressions, GET /api/smart/evolution, and POST /api/smart/evolve work end-to-end', async () => {
  const srv = await startTestServer({
    initialPlaylist: [
      {
        id: 'link-1111111111111111',
        provider: 'bilibili',
        author: '探索频道',
        authorId: 'a1',
        collectionId: 'season-1',
        collectionTitle: '宇宙漫游',
        episode: 1,
        title: '宇宙漫游 第1集 太阳系',
        duration: 420,
        verdict: { decision: 'allow', ageMin: 7, ageMax: 12, microTopics: ['太阳系', '行星'], scores: { appeal: 5 } }
      }
    ]
  });

  try {
    const tvHeaders = { 'x-device-id': 'tv-device-evolution-1', 'content-type': 'application/json' };
    const adminHeaders = { 'x-admin-token': srv.adminToken, 'content-type': 'application/json' };

    // 1. GET /api/playlist returns batchId and series metadata
    const plRes = await fetch(`${srv.baseUrl}/api/playlist`, { headers: tvHeaders });
    assert.equal(plRes.status, 200);
    const plData = await plRes.json();
    assert.ok(plData.batchId);
    assert.equal(plData.items.length, 1);

    // 2. TV reports home impressions
    const impRes = await fetch(`${srv.baseUrl}/api/impressions`, {
      method: 'POST',
      headers: tvHeaders,
      body: JSON.stringify({ itemIds: ['link-1111111111111111'], batchId: plData.batchId })
    });
    assert.equal(impRes.status, 200);
    const impData = await impRes.json();
    assert.equal(impData.ok, true);
    assert.equal(impData.recorded, 1);

    // 3. Admin triggers manual batch evolution (skipDiscovery to avoid network in test)
    const evoRes = await fetch(`${srv.baseUrl}/api/smart/evolve`, {
      method: 'POST',
      headers: adminHeaders,
      body: JSON.stringify({ deviceId: 'tv-device-evolution-1', skipDiscovery: true })
    });
    assert.equal(evoRes.status, 200);
    const evoData = await evoRes.json();
    assert.equal(evoData.ok, true);
    assert.ok(evoData.batchId);

    // 4. Admin fetches evolution status
    const statusRes = await fetch(`${srv.baseUrl}/api/smart/evolution?deviceId=tv-device-evolution-1`, {
      headers: adminHeaders
    });
    assert.equal(statusRes.status, 200);
    const statusData = await statusRes.json();
    assert.equal(statusData.ok, true);
    assert.equal(statusData.lastBatchId, evoData.batchId);
  } finally {
    await srv.stop();
  }
});
