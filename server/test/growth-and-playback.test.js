'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const crypto = require('node:crypto');
const { parseJsonLoose } = require('../services/growth/service');
const { allowance } = require('../src/viewing');
const catalog = require('../src/catalog');
const { defaultProfile } = require('../src/smart');
const { startTestServer } = require('./helpers');

test('parseJsonLoose strips <think> blocks and markdown code fences', () => {
  const raw = '<think>\nLet me design a fun quiz with {"fake":1}\n</think>\n```json\n{"type":"quiz","question":"火箭靠什么飞上天？","options":["反作用力","风吹","磁力"],"answerIndex":0}\n```';
  const parsed = parseJsonLoose(raw);
  assert.ok(parsed);
  assert.equal(parsed.question, '火箭靠什么飞上天？');
  assert.equal(parsed.options.length, 3);
});

test('allowance and catalog.rank have zero daily watch quota penalty', () => {
  const watch = {
    'tv-1': { days: { '2026-12-21': { ms: 5400000 } } } // 90 mins watched
  };
  const budget = allowance({}, watch, () => 'kid-1', 'kid-1', '2026-12-21');
  assert.deepEqual(budget, {
    todayWatchMs: 5400000,
    dailyGoalMinutes: 0,
    dailyGoalPause: false,
    exhausted: false
  });

  // 45-minute documentary (2700s) must still be featured when remaining <= 0 (no daily limit)
  const items = [
    { id: '10000001', title: '太阳系探秘纪录片', duration: 2700, updatedAt: 1000 }
  ];
  const ranked = catalog.rank(items, defaultProfile(), {}, 0);
  assert.equal(ranked[0].featured, true);
});

test('digest populates dinner topics from today watch, reward awards +2 stars, and series completion awards +5 badge', async () => {
  const localEp1 = {
    id: 'local-1111111111111111',
    mediaKind: 'local',
    source: 'local',
    path: 'ep1.mp4',
    title: '火星漫游指南 第1集 启程',
    duration: 420
  };
  const localEp2 = {
    id: 'local-2222222222222222',
    mediaKind: 'local',
    source: 'local',
    path: 'ep2.mp4',
    title: '火星漫游指南 第2集 着陆',
    duration: 450
  };

  const srv = await startTestServer({
    initialPlaylist: [localEp1, localEp2],
    mediaFiles: {
      'ep1.mp4': Buffer.from('fake-mp4-content-1'),
      'ep2.mp4': Buffer.from('fake-mp4-content-2')
    }
  });

  try {
    const admin = { 'Content-Type': 'application/json', 'X-Admin-Token': srv.adminToken };
    const tv = { 'Content-Type': 'application/json', 'X-Device-Id': 'tv-kid-001' };

    // 1. Before any watch today, digest returns empty-watch prompt without locking cache
    const emptyDigestRes = await fetch(`${srv.baseUrl}/api/growth/digest?deviceId=tv-kid-001`, { headers: admin });
    const emptyDigest = (await emptyDigestRes.json()).digest;
    assert.ok(emptyDigest.summaryText.includes('还没有观看记录'));

    // 2. Child watches ep1 today (with UUID eventId in recent[])
    await fetch(`${srv.baseUrl}/api/progress`, {
      method: 'POST',
      headers: tv,
      body: JSON.stringify({
        id: localEp1.id,
        position: 410000,
        duration: 420000,
        watchMs: 60000,
        eventId: crypto.randomUUID()
      })
    });

    // Digest must now reflect today's watched item (not fail on UUID strings in recent[])
    const digestRes = await fetch(`${srv.baseUrl}/api/growth/digest?deviceId=tv-kid-001`, { headers: admin });
    assert.equal(digestRes.status, 200);
    const { digest } = await digestRes.json();
    assert.ok(digest.dinnerTopics.length >= 1);
    assert.ok(digest.dinnerTopics[0].prompt.includes('火星漫游指南'));

    // 3. Complete ep1 -> +1 star, series not yet complete
    const ev1 = await (await fetch(`${srv.baseUrl}/api/playback/event`, {
      method: 'POST',
      headers: tv,
      body: JSON.stringify({ id: localEp1.id, event: 'completed' })
    })).json();
    assert.equal(ev1.played, true);
    assert.equal(ev1.seriesCompleted, false);
    assert.equal(ev1.starsAwarded, 1);

    // 4. Complete ep2 -> marked played FIRST, so series completes immediately (+1 + 5 = +6 stars!)
    const ev2 = await (await fetch(`${srv.baseUrl}/api/playback/event`, {
      method: 'POST',
      headers: tv,
      body: JSON.stringify({ id: localEp2.id, event: 'completed' })
    })).json();
    assert.equal(ev2.played, true);
    assert.equal(ev2.seriesCompleted, true);
    assert.equal(ev2.starsAwarded, 6);

    // 5. Positive Habit Explorer Stars (+2 stars, no fake extraTime)
    const reward = await (await fetch(`${srv.baseUrl}/api/growth/reward`, {
      method: 'POST',
      headers: admin,
      body: JSON.stringify({ deviceId: 'tv-kid-001', label: '自主阅读' })
    })).json();
    assert.equal(reward.ok, true);
    assert.equal(reward.starsAwarded, 2);
    assert.equal(reward.totalBonusMinutes, undefined);
    assert.equal(reward.passport.totalStars, 9); // 1 + 6 + 2 = 9
    assert.equal(reward.passport.completedSeries.length, 1);

    // 6. Feedback syncs across /api/smart/feedback and /api/feedback for local-* IDs
    const fbRes = await fetch(`${srv.baseUrl}/api/smart/feedback`, {
      method: 'POST',
      headers: admin,
      body: JSON.stringify({ deviceId: 'tv-kid-001', id: localEp1.id, action: 'like' })
    });
    assert.equal(fbRes.status, 200);
    const pl = await (await fetch(`${srv.baseUrl}/api/playlist`, { headers: tv })).json();
    assert.equal(pl.items.find(i => i.id === localEp1.id).feedback, 'like');
  } finally {
    await srv.stop();
  }
});

test('config.playback switches persist via partial POST /api/config and /advanced smart save never clobbers guidanceStage or autoGrade', async () => {
  const srv = await startTestServer();
  try {
    const admin = { 'Content-Type': 'application/json', 'X-Admin-Token': srv.adminToken };
    const tv = { 'X-Device-Id': 'tv-playback-01' };

    // Default playback switches are both true
    const pl0 = await (await fetch(`${srv.baseUrl}/api/playlist`, { headers: tv })).json();
    assert.deepEqual(pl0.playback, { autoPlayNext: true, postWatchQuiz: true });

    const cat0 = await (await fetch(`${srv.baseUrl}/api/catalog`, { headers: admin })).json();
    assert.deepEqual(cat0.playback, { autoPlayNext: true, postWatchQuiz: true });

    // Partial patch autoPlayNext: false preserves postWatchQuiz: true
    await fetch(`${srv.baseUrl}/api/config`, {
      method: 'POST',
      headers: admin,
      body: JSON.stringify({ playback: { autoPlayNext: false } })
    });
    const pl1 = await (await fetch(`${srv.baseUrl}/api/playlist`, { headers: tv })).json();
    assert.deepEqual(pl1.playback, { autoPlayNext: false, postWatchQuiz: true });

    // Partial patch postWatchQuiz: false preserves autoPlayNext: false
    await fetch(`${srv.baseUrl}/api/config`, {
      method: 'POST',
      headers: admin,
      body: JSON.stringify({ playback: { postWatchQuiz: false } })
    });
    const cfg2 = await (await fetch(`${srv.baseUrl}/api/config`, { headers: admin })).json();
    assert.deepEqual(cfg2.playback, { autoPlayNext: false, postWatchQuiz: false });

    // Parent on `/` sets guidanceStage='icebreak', birthDate='2017-04-03', autoAge=true, autoGrade=false, grade='四年级'
    await fetch(`${srv.baseUrl}/api/smart/config`, {
      method: 'POST',
      headers: admin,
      body: JSON.stringify({
        profile: {
          birthDate: '2017-04-03',
          autoAge: true,
          autoGrade: false,
          grade: '四年级',
          guidanceStage: 'icebreak',
          interests: ['恐龙与动物', '科学小实验']
        }
      })
    });

    // Simulate `/advanced` reading smart config and PUTting back (preserving autoGrade & guidanceStage)
    const currentSmart = (await (await fetch(`${srv.baseUrl}/api/smart/config`, { headers: admin })).json()).config;
    assert.equal(currentSmart.profile.guidanceStage, 'icebreak');
    assert.equal(currentSmart.profile.autoGrade, false);
    assert.equal(currentSmart.profile.grade, '四年级');

    const advancedPayload = {
      config: {
        enabled: true,
        lowWatermark: 150,
        profile: {
          id: currentSmart.profile.id,
          name: currentSmart.profile.name,
          birthDate: currentSmart.profile.birthDate,
          autoAge: currentSmart.profile.autoAge,
          autoGrade: currentSmart.profile.autoGrade,
          guidanceStage: currentSmart.profile.guidanceStage,
          grade: currentSmart.profile.grade,
          ageMin: currentSmart.profile.ageMin,
          ageMax: currentSmart.profile.ageMax,
          interests: currentSmart.profile.interests,
          avoidTopics: currentSmart.profile.avoidTopics
        }
      }
    };
    const putRes = await (await fetch(`${srv.baseUrl}/api/smart/config`, {
      method: 'PUT',
      headers: admin,
      body: JSON.stringify(advancedPayload)
    })).json();
    assert.equal(putRes.config.profile.guidanceStage, 'icebreak');
    assert.equal(putRes.config.profile.autoGrade, false);
    assert.equal(putRes.config.profile.grade, '四年级');

    // Verify GET /api/catalog also sees preserved profile fields
    const catAfter = await (await fetch(`${srv.baseUrl}/api/catalog`, { headers: admin })).json();
    assert.equal(catAfter.profile.guidanceStage, 'icebreak');
    assert.equal(catAfter.profile.autoGrade, false);
    assert.equal(catAfter.profile.grade, '四年级');
  } finally {
    await srv.stop();
  }
});
