'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { AppDatabase } = require('../server/db/sqlite');
const { migrateJsonToSqlite } = require('../server/db/migrate-json');
const catalog = require('../server/src/catalog');

async function main() {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'family-tv-phase1-'));
  try {
    fs.writeFileSync(path.join(dir, 'config.json'), JSON.stringify({
      dailyGoalMinutes: 35,
      dailyGoalPause: true
    }));
    fs.writeFileSync(path.join(dir, 'playlist.json'), JSON.stringify([
      {
        id: 'local-1234567890abcdef',
        mediaKind: 'local',
        title: '太空探索 第1集 火星为什么是红色的',
        author: '科普频道',
        duration: 720,
        updatedAt: Date.now()
      }
    ]));

    const db = new AppDatabase(path.join(dir, 'family-tv.db'));
    const res1 = await migrateJsonToSqlite(db, dir, catalog.describe);
    assert.equal(res1.migrated, true);
    assert.deepEqual(res1.imported.sort(), ['config', 'playlist']);

    // Second call must be idempotent
    const res2 = await migrateJsonToSqlite(db, dir, catalog.describe);
    assert.equal(res2.migrated, false);

    // Original JSON files remain untouched as backups
    assert.equal(fs.existsSync(path.join(dir, 'config.json')), true);
    assert.equal(fs.existsSync(path.join(dir, 'playlist.json')), true);

    // Verify SQLite readback & indexed media_items
    const cfg = db.getJson('config', {});
    assert.equal(cfg.dailyGoalMinutes, 35);
    const stats = db.stats();
    assert.equal(stats.tables.media_items, 1);

    // Verify growth ledger & passport
    const awarded1 = db.awardLedgerOnce({
      profileId: 'p1', kind: 'challenge', topic: '太空探索',
      itemId: 'local-1234567890abcdef', points: 2, label: '答对火星小挑战'
    });
    const awarded2 = db.awardLedgerOnce({
      profileId: 'p1', kind: 'challenge', topic: '太空探索',
      itemId: 'local-1234567890abcdef', points: 2, label: '重复答对不应重复加星'
    });
    assert.equal(awarded1, true);
    assert.equal(awarded2, false);
    const passport = db.getPassport('p1');
    assert.equal(passport.totalStars, 2);
    assert.equal(passport.topics[0].topic, '太空探索');

    // Verify challenge persistence
    db.saveChallenge('local-1234567890abcdef', {
      type: 'quiz',
      question: '火星表面为什么呈现红色？',
      options: ['表面富含氧化铁（铁锈）', '太阳光反射', '红色岩浆'],
      answerIndex: 0,
      explanation: '火星土壤里有很多氧化铁，就像生锈的铁一样呈现红褐色。',
      actionTip: '找一块生锈的铁钉观察它的颜色吧！'
    });
    const ch = db.recordChallengeAnswer('local-1234567890abcdef', true);
    assert.equal(ch.correct, true);
    assert.equal(ch.options.length, 3);

    db.close();
    console.log('phase1-sqlite-smoke: ok');
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
}

main().catch(err => {
  console.error(err);
  process.exit(1);
});
