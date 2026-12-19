'use strict';

// Hard-block patterns for bad habits, toxic gaming clips, and brain-rot content
const TOXIC_GAME_PATTERN = /(抽卡|氪金|充钱|破防|怒喷|骂人|脏话|国粹|恐怖模组|恐怖游戏|诡异|怪谈|后室|backrooms|整蛊|恶搞|沙雕|鬼畜|直播切片|直播回放|开箱盲盒|皮肤抽奖|外挂|作弊|虐菜|喷子|带节奏|互喷|无脑爽)/i;

// Pure entertainment gaming indicators (require strong educational bridge signal)
const GAME_CONTENT_PATTERN = /(游戏解说|游戏实况|生存挑战|实况解说|主播|吃鸡|和平精英|王者荣耀|蛋仔派对|迷你世界|原神|绝区零|第五人格|香肠派对|我的世界|minecraft|\bmc\b|roblox|植物大战僵尸|逃跑吧少年|火柴人战争)/i;

// Positive "game-thinking bridge" indicators (creativity, logic, engineering, science, coding)
const GAME_BRIDGE_POSITIVE = /(红石|电路|逻辑门|编程|scratch|python|代码|算法|物理|力学|工程|造桥|航天|火箭|坎巴拉|古建筑|建筑复原|故宫|长城|历史复原|数学|几何|科普|原理|实验|思维|机关原理|机械)/i;

/**
 * Evaluate L1 habit & gaming-bridge rules on an item.
 * Returns null if clean, or { decision, reason, audience, confidence } if blocked/flagged.
 */
function checkHabitAndGameRules(item) {
  const text = `${item.title || ''} ${item.description || ''} ${(Array.isArray(item.tags) ? item.tags.join(' ') : '')}`;
  const title = String(item.title || '');

  if (TOXIC_GAME_PATTERN.test(title) || TOXIC_GAME_PATTERN.test(text)) {
    return {
      decision: 'reject',
      audience: 'general',
      confidence: 0.96,
      reason: '命中不良习惯或低质刺激内容红线（抽卡/恐怖/整蛊/鬼畜/直播切片）'
    };
  }

  if (GAME_CONTENT_PATTERN.test(title) && !GAME_BRIDGE_POSITIVE.test(text)) {
    return {
      decision: 'reject',
      audience: 'general',
      confidence: 0.92,
      reason: '纯娱乐游戏解说/实况（无编程、逻辑、物理或科普转化价值）'
    };
  }

  return null;
}

function isGameBridgeCandidate(item) {
  const text = `${item.title || ''} ${item.description || ''} ${item.keyword || ''}`;
  return GAME_CONTENT_PATTERN.test(text) && GAME_BRIDGE_POSITIVE.test(text);
}

module.exports = {
  TOXIC_GAME_PATTERN,
  GAME_CONTENT_PATTERN,
  GAME_BRIDGE_POSITIVE,
  checkHabitAndGameRules,
  isGameBridgeCandidate
};
