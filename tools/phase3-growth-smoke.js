'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { AppDatabase } = require('../server/db/sqlite');
const catalog = require('../server/src/catalog');
const { GrowthService } = require('../server/services/growth/service');

async function main() {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'family-tv-phase3-'));
  try {
    const db = new AppDatabase(path.join(dir, 'family-tv.db'));
    const growth = new GrowthService({ db, smart: null, catalog });

    const ep1 = { id: 'local-1111111111111111', provider: 'bilibili', authorId: 'up1', title: '火星探索 第1集 红色星球', played: true };
    const ep2 = { id: 'local-2222222222222222', provider: 'bilibili', authorId: 'up1', title: '火星探索 第2集 火星车登陆', played: true };

    // 1. Challenge generation (graceful fallback when LLM offline) & answer awarding stars
    const ch = await growth.getOrCreateChallenge(ep1);
    assert.ok(ch && ch.question && ch.options.length >= 2);
    const ans = growth.answerChallenge({ profileId: 'kid1', item: ep1, selectedIndex: ch.answerIndex });
    assert.equal(ans.correct, true);
    assert.equal(ans.starsAwarded, 2);

    // 2. Completing final episode of a series awards completion star + series badge (+5)
    const comp = growth.onVideoCompleted({ profileId: 'kid1', item: ep2, allVisibleItems: [ep1, ep2] });
    assert.equal(comp.seriesCompleted, true);
    assert.equal(comp.starsAwarded, 6);

    // 3. Positive habit reward adds +2 Explorer Stars to ledger & passport
    const passport = growth.recordRewardTicket({ profileId: 'kid1', label: '户外运动', points: 2 });
    assert.equal(passport.totalStars, 10);
    assert.equal(passport.completedSeries.length, 1);

    // 4. Daily dinner-table digest
    const digest = await growth.getOrCreateDailyDigest({
      date: '2026-12-19',
      profileId: 'kid1',
      watchedItems: [{ id: ep1.id, title: ep1.title, topic: '太空探索', ms: 600000 }]
    });
    assert.ok(digest.dinnerTopics.length >= 1);
    assert.ok(digest.dinnerTopics[0].prompt.includes('火星探索'));

    db.close();
    console.log('phase3-growth-smoke: ok');
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
}

main().catch(err => {
  console.error(err);
  process.exit(1);
});
