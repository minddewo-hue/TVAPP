'use strict';

const { isSchoolishContent } = require('../services/review/rules-l1');

const themes = [
  ['太空探索', /太空|宇宙|天文|太阳系|航天|火星|火箭/],
  ['自然世界', /自然|动物|地球|海洋|星球|恐龙|森林|生物/],
  ['逻辑与造物', /编程|scratch|python|红石|电路|逻辑|数学|推理|谜题|乐高|机械|造桥|沙盒|物理引擎/],
  ['科学实验室', /实验|科普|科学|物理|化学|原理|发明|机器人|航空|微观|魔术/],
  ['历史与地理', /历史|地理|朝代|古代|成语|战役|文明|国家|地图|探索|人文/],
  ['英语大冒险', /英语|英文|拼读|双语|english|phonics/i],
  ['运动与动手', /绘画|手工|折纸|音乐|艺术|篮球|足球|跳绳|体育|运动|木工|纸飞机/],
  ['健康好故事', /动画|故事|绘本|童话|寓言|名著|侦探|冒险/]
];

const searches = {
  太空探索: ['太阳系探秘纪录片', '火星探测航天科普动画', '宇宙黑洞火箭趣味科普'],
  自然世界: ['恐龙奇观趣味动画', '动物世界搞笑奇趣瞬间', '海洋地球自然纪录片'],
  逻辑与造物: ['乐高机械创意机关搭建', '我的世界红石电路原理科普', 'Scratch编程做小游戏'],
  科学实验室: ['趣味物理科学小实验', '神奇魔术背后的科学原理', '生活里的化学实验科普'],
  历史与地理: ['中国历史趣味动画故事', '世界地理探险奇观', '古代发明与战役动画'],
  英语大冒险: ['趣味英语冒险动画故事', '双语科普动画短片', '原版英语绘本侦探故事'],
  运动与动手: ['纸飞机空气动力学折纸', '创意手工科学小制作', '青少年篮球足球精彩技巧'],
  健康好故事: ['高分儿童侦探推理动画', '优质国产冒险动画故事', '经典名著改编儿童动画']
};

const HOOK_HINT = /(动画故事|侦探|冒险|搞笑|奇趣|魔术|乐高|折纸|纸飞机|创意搭建|多米诺|精彩集锦|定格动画|恐龙日记)/i;
const DEPTH_HINT = /(纪录片|全集|完整版|原理深度|系统课程|教程|编程入门)/i;

function inferTier(item, info) {
  const explicit = item?.verdict?.tier;
  if (['hook', 'bridge', 'depth'].includes(explicit)) return explicit;
  const title = String(item?.title || '');
  const topic = info?.topic || '';
  if (topic === '健康好故事' || topic === '运动与动手' || HOOK_HINT.test(title)) return 'hook';
  if (DEPTH_HINT.test(title) || Number(item?.duration) > 1500) return 'depth';
  return 'bridge';
}

function isSchoolish(item) {
  return Boolean(item?.verdict?.schoolish) || isSchoolishContent(item);
}

function cleanTitle(raw) {
  return String(raw || '')
    .split('#')[0]
    .replace(/【[^】]*(?:完整版|高清|收藏|合集|4K|1080P)[^】]*】/gi, '')
    .replace(/^\s*\d{1,3}\s*[.、_-]\s*/, '')
    .replace(/\s+/g, ' ')
    .trim() || String(raw || '').trim();
}

function refillQueries(items, profile, behavior = null) {
  const counts = new Map(themes.map(([name]) => [name, 0]));
  for (const item of items) {
    const { topic } = describe(item);
    if (counts.has(topic)) counts.set(topic, counts.get(topic) + 1);
  }
  const topicScores = behavior?.topicScores || {};
  const stage = behavior?.effectiveStage || 'explore';
  return [...counts]
    .sort((a, b) => {
      // Combine inventory need with real child affinity (avoid refilling strongly bounced topics first)
      const scoreA = a[1] - (topicScores[a[0]] || 0) * 3 - (stage === 'icebreak' && a[0] === '健康好故事' ? 6 : 0);
      const scoreB = b[1] - (topicScores[b[0]] || 0) * 3 - (stage === 'icebreak' && b[0] === '健康好故事' ? 6 : 0);
      return scoreA - scoreB;
    })
    .map(([name]) =>
      searches[name]
        .filter(query => !(profile.avoidTopics || []).some(word => query.includes(word)))
    );
}

function parseSeriesFromTitle(name) {
  const patterns = [
    /^(.{2,45}?)[\s，:：_-]*第\s*(\d{1,3})\s*[集期话课讲回章部篇]/i,
    /^(.{2,45}?)[\s，:：_-]*S\d{1,2}\s*E(\d{1,3})\b/i,
    /^(.{2,45}?)[\s，:：_-]*EP\.?\s*(\d{1,3})\b/i,
    /^(.{2,45}?)[\s，:：_-]*Part\s*(\d{1,3})\b/i,
    /^(.{2,45}?)[\s，:：_\-[【(（]+P(\d{1,3})(?:$|[\s_\-\]】)）])/i,
    /^(.{2,45}?)[\s，:：_-]*#(\d{1,3})(?!\d)/i,
    /^(.{2,45}?)[\s，:：_-]*[\(（【]\s*(\d{1,3})\s*[\)）】]/i,
    /^(.{2,45}?)[，_-]\s*(\d{1,3})(?!\d)/i
  ];
  for (const re of patterns) {
    const match = name.match(re);
    if (match) {
      return { series: match[1].trim(), episode: Number(match[2]) || 0 };
    }
  }
  const partMatch = name.match(/^(.{2,45}?)[\s，:：_\-(（【]+(上|中|下)(?:集|篇|部)?[\)）】\s]*$/);
  if (partMatch) {
    const map = { 上: 1, 中: 2, 下: 3 };
    return { series: partMatch[1].trim(), episode: map[partMatch[2]] || 0 };
  }
  return { series: '', episode: 0 };
}

function describe(item) {
  const name = cleanTitle(item.title);
  const parsed = parseSeriesFromTitle(name);
  const explicitEp = Math.max(0, Math.round(Number(item.episode) || Number(item.page) || 0));
  const series = parsed.series || (item.collectionId ? cleanTitle(item.collectionTitle || '') : '');
  const provider = item.provider || (/^\d+$/.test(item.id) ? 'douyin' : item.source);
  const authorKey = item.authorId || (item.mediaKind === 'local' ? 'local' : '');
  const channelKey = provider && authorKey ? JSON.stringify([provider, String(authorKey)]) : '';
  const seriesKey = channelKey && (item.collectionId || series)
    ? JSON.stringify([provider, String(authorKey), item.collectionId ? 'id' : 'name', String(item.collectionId || series)]) : '';
  const topic = themes.find(([, re]) => re.test(name + ' ' + (item.keyword || '')))?.[0] || '更多发现';
  return {
    topic,
    cleanTitle: name,
    channelKey,
    series: series || (item.collectionId ? item.collectionTitle || '合集' : ''),
    seriesKey,
    episode: explicitEp || parsed.episode || 0
  };
}

function admission(item, profile, policy) {
  const v = item.verdict || {};
  if (item.title === 'safe_pool_demo') return '测试节目';
  const age = profile.age ?? profile.ageMin;
  const label = item.title.match(/(\d{1,2})\s*岁(?:起|以上|\+)/);
  const range = item.title.match(/(\d{1,2})\s*[-—~～到至]\s*(\d{1,2})\s*岁/);
  const min = Math.max(Number(v.ageMin) || 0, Number(range?.[1] || label?.[1]) || 0);
  if (age < min || age > Math.min(v.ageMax ?? 18, Number(range?.[2] || 18))) return '年龄不符';
  if (policy.decisions?.[item.id] === 'block' || v.decision === 'reject') return '已屏蔽';
  if (profile.avoidTopics.some(word => item.title.includes(word))) return '家长禁用主题';
  if (item.mediaKind === 'local' || item.source === 'safe') return '家庭片库';
  if (v.decision === 'allow' && !v.degraded) {
    const key = describe(item).seriesKey;
    if (key && policy.series?.includes(key)) return '信任系列';
    if (v.ageMin != null && v.ageMax != null) return '智能通过';
  }
  return '资料不足';
}

function playable(reason) {
  return ['家庭片库', '信任系列', '智能通过', '家长批准'].includes(reason);
}

function rank(items, profile, policy, remaining, behavior = null, snapshot = null) {
  const signals = policy.signals?.[profile.id] || {};
  const likes = new Set(), difficult = new Set();
  const describedMap = new Map();
  const seriesGroups = new Map();
  for (const item of items) {
    const info = describe(item);
    describedMap.set(item.id, info);
    const value = signals[item.id]?.value;
    if (value === 'like') likes.add(info.topic);
    if (value === 'hard') difficult.add(info.topic);
    if (info.seriesKey) {
      let group = seriesGroups.get(info.seriesKey);
      if (!group) {
        group = { total: 0, watched: 0, episodes: [] };
        seriesGroups.set(info.seriesKey, group);
      }
      group.total += 1;
      if (item.played) group.watched += 1;
      group.episodes.push({ item, info });
    }
  }
  const seriesNextUnwatched = new Map();
  for (const [key, group] of seriesGroups) {
    group.episodes.sort((a, b) =>
      (a.info.episode || 9999) - (b.info.episode || 9999)
      || (a.item.addedAt || 0) - (b.item.addedAt || 0)
    );
    const nextUnwatched = group.episodes.find(({ item }) =>
      !item.played && !item.skipped
      && !['skip', 'hard'].includes(signals[item.id]?.value || '')
    );
    if (nextUnwatched) seriesNextUnwatched.set(key, nextUnwatched.item.id);
  }

  const stage = behavior?.effectiveStage
    || (['icebreak', 'explore', 'growth'].includes(profile?.guidanceStage) ? profile.guidanceStage : 'explore');
  const topicScores = behavior?.topicScores || {};
  const microTopicScores = behavior?.microTopicScores || {};
  const seriesBingeScores = behavior?.seriesBingeScores || {};
  const authorScores = behavior?.authorScores || {};
  const itemBehavior = behavior?.itemBehavior || {};
  const impressionStats = behavior?.impressionStats || {};

  // Track series the child has engaged with so the next unwatched episode gets boosted
  const lovedSeries = new Map();
  for (const item of items) {
    const info = describedMap.get(item.id) || describe(item);
    if (!info.seriesKey) continue;
    const beh = itemBehavior[item.id];
    const liked = signals[item.id]?.value === 'like' || beh?.signal === 'loved' || item.played;
    if (liked) {
      const prev = lovedSeries.get(info.seriesKey) || 0;
      lovedSeries.set(info.seriesKey, Math.max(prev, info.episode || 0));
    }
  }

  const tierBonusMap = {
    icebreak: { hook: 7, bridge: 4, depth: -3 },
    explore: { hook: 4, bridge: 6, depth: 2 },
    growth: { hook: 1, bridge: 5, depth: 6 }
  }[stage] || { hook: 4, bridge: 6, depth: 2 };

  const schoolishPenalty = stage === 'icebreak' ? -26 : stage === 'explore' ? -15 : -5;

  const entries = items.map(item => {
    const info = describedMap.get(item.id) || describe(item);
    const seriesMeta = info.seriesKey ? seriesGroups.get(info.seriesKey) : null;
    const seriesTotal = seriesMeta ? seriesMeta.total : 0;
    const seriesWatched = seriesMeta ? seriesMeta.watched : 0;
    const isSeriesHead = Boolean(info.seriesKey && seriesNextUnwatched.get(info.seriesKey) === item.id);
    const tier = inferTier(item, info);
    const schoolish = isSchoolish(item);
    const feedback = signals[item.id]?.value || '';
    const beh = itemBehavior[item.id];
    const bounced = beh?.signal === 'bounced';
    const interest = (profile.interests || []).some(text => item.title.includes(text)
      || info.topic.includes(text.slice(0, 2)));
    const hasRemainingLimit = Number.isFinite(remaining) && remaining > 0;
    const fits = hasRemainingLimit
      ? (item.duration > 0 && item.duration * 1000 - (item.position || 0) + 60000 <= remaining)
      : true;

    // Pure-interest duration comfort: no daily quota cap, reward full episodes & series (6-45 min)
    let durationBonus = 0;
    const extra = !item.duration || item.duration < 120 || item.duration > 5400;
    if (extra) {
      durationBonus = -20;
    } else if (item.duration >= 360 && item.duration <= 2700) {
      durationBonus = 7;
    } else if (item.duration >= 120 && item.duration < 360) {
      durationBonus = 3;
    }

    const target = (profile.age ?? profile.ageMin) + (policy.levels?.[info.topic] || 0)
      - Number(difficult.has(info.topic));
    const difficulty = Math.max(0, (item.verdict?.ageMin ?? 0) - target + 1);
    const appealBonus = Number(item.verdict?.scores?.appeal) >= 4
      ? (stage === 'icebreak' ? 5 : 4) : 0;
    const topicAffinity = Math.max(-10, Math.min(12, (topicScores[info.topic] || 0) * 2));
    const microTags = Array.isArray(item.verdict?.microTopics) ? item.verdict.microTopics : [];
    const microRaw = microTags.reduce((sum, tag) => sum + (Number(microTopicScores[tag]) || 0), 0);
    const microAffinity = Math.max(-12, Math.min(16, microRaw * 2.5));
    const authorAffinity = Math.max(-8, Math.min(10, (authorScores[item.author] || 0) * 1.8));
    const bingeWeight = info.seriesKey ? (Number(seriesBingeScores[info.seriesKey]) || 0) : 0;
    const isSeriesNext = Boolean(
      info.seriesKey && !item.played && (lovedSeries.has(info.seriesKey) || bingeWeight > 0)
      && (info.episode === 0 || info.episode > (lovedSeries.get(info.seriesKey) || 0))
    );
    const seriesBonus = isSeriesNext
      ? Math.min(24, 14 + Math.round(bingeWeight * 2))
      : (seriesTotal >= 2 && isSeriesHead ? 7 : 0);
    const imp = impressionStats[item.id];
    const unclickedBatches = imp && !imp.clickedAt ? (Number(imp.unclickedBatches) || 0) : 0;
    const impressionPenalty = unclickedBatches >= 3 ? -20 : unclickedBatches === 2 ? -8 : 0;
    const tierBonus = tierBonusMap[tier] || 0;

    const score = (item.position > 0 ? 100 : 0)
      + (feedback === 'like' ? 12 : feedback ? -30 : 0)
      + (bounced ? -24 : 0)
      + (likes.has(info.topic) ? 3 : 0)
      + (interest ? 4 : 0)
      + (hasRemainingLimit && fits ? 5 : 0)
      + durationBonus
      + appealBonus
      + tierBonus
      + topicAffinity
      + microAffinity
      + authorAffinity
      + seriesBonus
      + impressionPenalty
      + (schoolish ? schoolishPenalty : 0)
      - difficulty * 4;

    const hasHistory = Object.keys(topicScores).length > 0 || Object.keys(microTopicScores).length > 0;
    const isBlindBox = hasHistory
      && topicScores[info.topic] === undefined
      && microAffinity <= 0
      && !schoolish && !bounced && unclickedBatches < 3
      && Number(item.verdict?.scores?.appeal || 4) >= 3;
    const reason = item.position ? '继续观看'
      : feedback === 'like' ? '我的收藏'
      : isSeriesNext ? '追更下一集'
      : (microAffinity >= 4 || topicAffinity >= 3 || authorAffinity >= 3) ? '猜你爱看'
      : (seriesTotal >= 2 && isSeriesHead) ? `精选系列 · 共${seriesTotal}集`
      : isBlindBox ? '新奇盲盒'
      : interest || likes.has(info.topic) ? '符合兴趣'
      : '探索新主题';

    return {
      item: {
        ...item,
        ...info,
        seriesTotal,
        seriesWatched,
        tier,
        schoolish,
        feedback,
        reason,
        staleUnclicked: unclickedBatches >= 3,
        featured: !extra && !item.skipped && !bounced && !['skip', 'hard'].includes(feedback)
          && !(stage === 'icebreak' && schoolish)
          && (!hasRemainingLimit || fits)
          && (feedback === 'like' || !info.seriesKey || isSeriesHead || seriesTotal <= 1)
      },
      score
    };
  }).sort((a, b) => b.score - a.score || (b.item.updatedAt || b.item.addedAt || 0) - (a.item.updatedAt || a.item.addedAt || 0));

  const byId = new Map(entries.map(entry => [entry.item.id, entry.item]));
  const picks = new Set();
  const pickedSeries = new Set();

  // If a stable half-day batch snapshot is provided, preserve its locked order during the session.
  // Advance any played series card in-place to its next unwatched episode.
  if (snapshot && Array.isArray(snapshot.itemIds) && snapshot.itemIds.length) {
    for (const snapId of snapshot.itemIds) {
      if (picks.size >= 16) break;
      const candidate = byId.get(snapId);
      if (!candidate) continue;
      if (candidate.skipped || ['skip', 'hard'].includes(candidate.feedback)) continue;
      if (candidate.played) {
        if (candidate.seriesKey) {
          const nextId = seriesNextUnwatched.get(candidate.seriesKey);
          const nextItem = nextId ? byId.get(nextId) : null;
          if (nextItem && nextItem.featured && !nextItem.position && !picks.has(nextItem)
              && !pickedSeries.has(candidate.seriesKey)) {
            picks.add(nextItem);
            pickedSeries.add(candidate.seriesKey);
          }
        }
        continue;
      }
      if (!candidate.featured || candidate.position) continue;
      if (candidate.seriesKey && pickedSeries.has(candidate.seriesKey)) continue;
      picks.add(candidate);
      if (candidate.seriesKey) pickedSeries.add(candidate.seriesKey);
    }
  }

  // Fill remaining slots (or full 16 picks when generating a fresh batch):
  // ~85% pure interest & series-first + ~15% (2 slots) curiosity blind-box
  const hasHistory = Object.keys(topicScores).length > 0 || Object.keys(microTopicScores).length > 0;
  const blindBoxTargets = hasHistory ? 2 : 0;
  let blindBoxPicked = [...picks].filter(item => item.reason === '新奇盲盒').length;

  while (picks.size < 16) {
    const topics = new Set();
    const providers = new Set();
    const eligible = item => item.featured && !item.position && !item.played
      && !item.staleUnclicked
      && !picks.has(item) && !topics.has(item.topic)
      && !(item.seriesKey && pickedSeries.has(item.seriesKey));
    for (const { item } of entries) {
      if (!eligible(item)) continue;
      if (picks.size >= 16 - Math.max(0, blindBoxTargets - blindBoxPicked)
          && item.reason !== '新奇盲盒' && blindBoxPicked < blindBoxTargets) {
        const hasBox = entries.some(({ item: box }) => box.featured && !box.position && !box.played
          && !picks.has(box) && box.reason === '新奇盲盒'
          && !(box.seriesKey && pickedSeries.has(box.seriesKey)));
        if (hasBox) continue;
      }
      const alternate = providers.has(item.provider) && item.feedback !== 'like'
        && item.seriesTotal < 2
        && entries.find(({ item: other }) => other.topic === item.topic && other.provider
          && !providers.has(other.provider) && eligible(other));
      const pick = alternate ? alternate.item : item;
      topics.add(pick.topic);
      providers.add(pick.provider);
      if (pick.seriesKey) pickedSeries.add(pick.seriesKey);
      if (pick.reason === '新奇盲盒') blindBoxPicked += 1;
      picks.add(pick);
      if (picks.size === 16) break;
    }
    if (picks.size < 16 && blindBoxPicked < blindBoxTargets) {
      const box = entries.find(({ item }) => item.featured && !item.position && !item.played
        && !picks.has(item) && item.reason === '新奇盲盒'
        && !(item.seriesKey && pickedSeries.has(item.seriesKey)));
      if (box) {
        picks.add(box.item);
        if (box.item.seriesKey) pickedSeries.add(box.item.seriesKey);
        blindBoxPicked += 1;
      }
    }
    if (!topics.size) break;
  }

  // Fallback if fewer than 16 non-stale featured items exist
  if (picks.size < 16) {
    for (const { item } of entries) {
      if (picks.size >= 16) break;
      if (!item.featured || item.position || item.played || picks.has(item)) continue;
      if (item.seriesKey && pickedSeries.has(item.seriesKey)) continue;
      picks.add(item);
      if (item.seriesKey) pickedSeries.add(item.seriesKey);
    }
  }

  return [...picks, ...entries.map(entry => entry.item).filter(item => !picks.has(item))];
}

function buildSeriesList(items) {
  const map = new Map();
  for (const item of items) {
    const info = item.seriesKey ? item : { ...item, ...describe(item) };
    if (!info.seriesKey) continue;
    let group = map.get(info.seriesKey);
    if (!group) {
      group = {
        seriesKey: info.seriesKey,
        title: info.series || info.cleanTitle || info.title,
        topic: info.topic || '更多发现',
        author: info.author || '',
        cover: info.cover || '',
        episodes: []
      };
      map.set(info.seriesKey, group);
    }
    if (!group.cover && info.cover) group.cover = info.cover;
    group.episodes.push(info);
  }
  const result = [];
  for (const group of map.values()) {
    group.episodes.sort((a, b) => (a.episode || 9999) - (b.episode || 9999) || (a.addedAt || 0) - (b.addedAt || 0));
    const watchedCount = group.episodes.filter(e => e.played).length;
    const nextEpisode = group.episodes.find(e => !e.played) || group.episodes[0];
    result.push({
      seriesKey: group.seriesKey,
      title: group.title,
      topic: group.topic,
      author: group.author,
      cover: group.cover,
      totalEpisodes: group.episodes.length,
      watchedEpisodes: watchedCount,
      completed: group.episodes.length >= 2 && watchedCount === group.episodes.length,
      nextEpisodeId: nextEpisode?.id || '',
      episodes: group.episodes
    });
  }
  return result.sort((a, b) => b.totalEpisodes - a.totalEpisodes);
}

module.exports = {
  describe,
  cleanTitle,
  inferTier,
  isSchoolish,
  admission,
  playable,
  rank,
  refillQueries,
  buildSeriesList,
  topics: themes.map(([name]) => name)
};
