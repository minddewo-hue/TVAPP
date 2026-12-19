'use strict';

const assert = require('node:assert/strict');
const os = require('node:os');
const path = require('node:path');
const fs = require('node:fs');
const { SmartService, defaultProfile } = require('../server/src/smart');
const catalog = require('../server/src/catalog');

async function main() {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'family-tv-phase2-'));
  try {
    const smart = new SmartService({ dataDir: dir, cacheDir: dir });
    await smart.load();
    const profile = defaultProfile();

    // 1. L1 blocks toxic & pure entertainment gaming clips
    const toxic = smart.l1Verdict({ id: '1', title: '蛋仔派对恐怖模组整蛊爆笑', duration: 600 }, profile);
    assert.equal(toxic?.decision, 'reject');

    const pureGame = smart.l1Verdict({ id: '2', title: '我的世界生存挑战第100天实况解说', duration: 900 }, profile);
    assert.equal(pureGame?.decision, 'reject');

    const gacha = smart.l1Verdict({ id: '3', title: '原神十连抽卡破防瞬间直播切片', duration: 300 }, profile);
    assert.equal(gacha?.decision, 'reject');

    // 2. L1 allows positive game-bridge educational content to proceed to L2/L3
    const bridge = smart.l1Verdict({ id: '4', title: '我的世界红石电路与逻辑门原理科普 第1集', duration: 720 }, profile);
    assert.equal(bridge, null);

    // 3. L2/L3 4D health scoring enforcement
    const badLang = smart.normalizeVerdict({
      decision: 'allow', audience: 'kids', ageMin: 8, ageMax: 10,
      scores: { languageHealth: 2, behaviorSafety: 5, pacingQuality: 4, growthValue: 4 },
      confidence: 0.95, reason: '有趣但带网络烂梗'
    }, { id: '5', title: '趣味科学实验' }, profile, 'fast');
    assert.equal(badLang.decision, 'reject');

    const weakGameBridge = smart.normalizeVerdict({
      decision: 'allow', audience: 'kids', ageMin: 8, ageMax: 10,
      scores: { languageHealth: 5, behaviorSafety: 5, pacingQuality: 4, growthValue: 3 },
      confidence: 0.95, reason: '提到了红石但主要在玩'
    }, { id: '6', title: '我的世界红石机关' }, profile, 'fast');
    assert.equal(weakGameBridge.decision, 'reject');

    const strongGameBridge = smart.normalizeVerdict({
      decision: 'allow', audience: 'kids', ageMin: 8, ageMax: 10,
      scores: { languageHealth: 5, behaviorSafety: 5, pacingQuality: 5, growthValue: 5 },
      confidence: 0.95, reason: '清晰讲解红石二进制加法器逻辑'
    }, { id: '7', title: '我的世界红石电路原理科普' }, profile, 'fast');
    assert.equal(strongGameBridge.decision, 'allow');

    // 4. Entertainment cap in nutrition-balanced rank
    const pool = [
      ...Array.from({ length: 10 }, (_, i) => ({
        id: 'ent-' + i, title: '经典动画故事 ' + i, duration: 600, provider: 'bilibili', updatedAt: 1000 + i
      })),
      ...Array.from({ length: 6 }, (_, i) => ({
        id: 'sci-' + i, title: '物理科学实验 ' + i, duration: 600, provider: 'bilibili', updatedAt: 1000 + i
      })),
      ...Array.from({ length: 6 }, (_, i) => ({
        id: 'code-' + i, title: 'Scratch编程逻辑 ' + i, duration: 600, provider: 'youtube', updatedAt: 1000 + i
      }))
    ];
    const ranked = catalog.rank(pool, profile, {}, 1800000);
    const top12Ent = ranked.slice(0, 12).filter(i => i.topic === '健康好故事').length;
    assert.ok(top12Ent <= 2, `Expected <=2 entertainment items in top picks, got ${top12Ent}`);

    // 5. Series aggregation
    const seriesList = catalog.buildSeriesList([
      { id: 's2', provider: 'bilibili', authorId: 'up1', title: '火星探秘 第2集', played: false },
      { id: 's1', provider: 'bilibili', authorId: 'up1', title: '火星探秘 第1集', played: true }
    ]);
    assert.equal(seriesList.length, 1);
    assert.equal(seriesList[0].episodes[0].episode, 1);
    assert.equal(seriesList[0].watchedEpisodes, 1);
    assert.equal(seriesList[0].nextEpisodeId, 's2');

    console.log('phase2-review-smoke: ok');
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
}

main().catch(err => {
  console.error(err);
  process.exit(1);
});
