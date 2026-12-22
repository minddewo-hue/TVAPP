'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const {
  SmartService,
  normalizeConfig
} = require('../server/src/smart');

const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'familytv-'));
const service = new SmartService({ dataDir: tmp, cacheDir: tmp });
service.config = normalizeConfig({});
service.l1Verdict = () => null;
service.audit = () => {};
service.classifyWithLlm = async (level, items, profile) => {
  const map = new Map();
  for (const item of items) {
    const confidence = item.id === '10000001' ? 0.96 : 0.85;
    map.set(item.id, {
      id: item.id,
      decision: 'allow',
      modelDecision: 'allow',
      audience: 'kids',
      ageMin: profile.ageMin,
      ageMax: profile.ageMax,
      categories: ['animation'],
      score: 0.85,
      confidence,
      reason: '内容适龄',
      source: 'L2',
      at: Date.now(),
      safety: {
        violence: false, scary: false, commercial: false, inappropriate: false
      }
    });
  }
  return map;
};

(async () => {
  const profile = service.profileFor('device-test-1');
  const result = await service.classify([
    { id: '10000001', title: '高置信内容' },
    { id: '10000002', title: '普通置信内容' }
  ], { source: 'recommend', deviceId: 'device-test-1', profile });
  assert.equal(result.allowed.length, 2);
  assert.equal(result.pending.length, 0);
  assert.equal(result.verdicts.get('10000001').decision, 'allow');
  assert.equal(result.verdicts.get('10000001').autoApproved, true);
  assert.equal(result.verdicts.get('10000002').decision, 'allow');
  assert.equal(result.verdicts.get('10000002').autoApproved, true);
  const playlist = [];
  service.env.getPlaylist = () => playlist;
  service.saveReviews = async () => {};
  const classify = service.classifyWithLlm;
  service.classifyWithLlm = async () => { throw Error('offline'); };
  service.config.mode = 'relaxed';
  const outage = await service.classify([{ id: '12345678', title: '太空探索' }], { source: 'recommend' });
  assert.equal(outage.allowed.length, 0);
  assert.equal(Object.keys(service.reviews).length, 1);
  await service.retryReviews();
  assert.equal(service.reviews['12345678'].attempts || 0, 0);
  service.reviews['12345678'].nextAttempt = 0;
  service.classifyWithLlm = classify;
  await service.retryReviews();
  assert.equal(playlist[0].id, '12345678');
  service.reviews['10000001'] = { id: '10000001', status: 'rejected', decidedBy: 'admin', updatedAt: 1 };
  service.pruneReviews();
  const blocked = await service.classify([{ id: '10000001', title: '高置信内容' }]);
  assert.equal(blocked.rejected.length, 1);
  const link = { id: 'link-0123456789abcdef', title: '太空探索', mediaKind: 'link' };
  playlist.push(link);
  service.reviews[link.id] = { id: link.id, item: { ...link }, source: 'link', status: 'retry' };
  await service.retryReviews();
  assert.equal(link.verdict.decision, 'allow');
  assert.equal(playlist.length, 2);
  service.env.blocked = id => id === '10000003';
  service.reviews['10000003'] = { id: '10000003', status: 'retry', item: { id: '10000003', title: '太空探索' } };
  await service.retryReviews();
  assert.equal(service.reviews['10000003'].status, 'retry');
  for (let i = 0; i < 501; i++) {
    const id = String(20000000 + i);
    service.reviews[id] = { id, status: 'retry', createdAt: i };
  }
  service.pruneReviews();
  assert.equal(service.reviews['20000000'].status, 'retry');
  assert.equal(service.reviews['20000500'].status, 'unavailable');
  service.reviews = {};
  service.config.autoRecommend = true;
  service.env.getDevices = () => [{ id: 'older-device', lastSeen: 1 }, { id: 'new-device', lastSeen: 2 }];
  const runs = [];
  service.recommend = async id => { runs.push(id); return { ok: true, added: 1 }; };
  await Promise.all([service.lowWatermarkCheck(), service.lowWatermarkCheck()]);
  await service.lowWatermarkCheck();
  assert.deepEqual(runs, ['new-device']);
  await service.close();
  fs.rmSync(tmp, { recursive: true, force: true });
  console.log('auto-approve-smoke: ok');
})().catch(error => {
  console.error(error);
  process.exit(1);
});
