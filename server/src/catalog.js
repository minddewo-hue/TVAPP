'use strict';

const themes = [
  ['太空探索', /太空|宇宙|天文|太阳系|航天|火星|火箭/],
  ['自然世界', /自然|动物|地球|海洋|星球|恐龙|森林|生物/],
  ['逻辑与造物', /编程|scratch|python|红石|电路|逻辑|数学|推理|谜题|乐高|机械|造桥|沙盒|物理引擎/],
  ['科学实验室', /实验|科普|科学|物理|化学|原理|发明|机器人|航空|微观/],
  ['历史与地理', /历史|地理|朝代|古代|成语|战役|文明|国家|地图|探索|人文/],
  ['英语大冒险', /英语|英文|拼读|双语|english|phonics/i],
  ['运动与动手', /绘画|手工|折纸|音乐|艺术|篮球|足球|跳绳|体育|运动|木工|纸飞机/],
  ['健康好故事', /动画|故事|绘本|童话|寓言|名著|侦探/]
];

const searches = {
  太空探索: ['太阳系探秘纪录片', '火星探测航天科普', '宇宙天文科普动画'],
  自然世界: ['海洋地球自然纪录片', '动物世界自然科普', '恐龙森林纪录片'],
  逻辑与造物: ['Scratch编程做小游戏', '我的世界红石电路原理科普', '趣味数学逻辑推理动画'],
  科学实验室: ['趣味物理科学实验讲解', '机械齿轮工程原理科普', '生活里的化学实验科普'],
  历史与地理: ['中国地理探险动画', '中国历史故事动画', '成语典故动画'],
  英语大冒险: ['英语绘本侦探故事', '双语科普动画', '英文分级阅读故事'],
  运动与动手: ['纸飞机空气动力学折纸', '少儿篮球基础动作教学', '手工创意科学小制作'],
  健康好故事: ['经典侦探推理动画', '名著改编儿童动画', '高分国产动画故事']
};

function cleanTitle(raw) {
  return String(raw || '')
    .split('#')[0]
    .replace(/【[^】]*(?:完整版|高清|收藏|合集|4K|1080P)[^】]*】/gi, '')
    .replace(/^\s*\d{1,3}\s*[.、_-]\s*/, '')
    .replace(/\s+/g, ' ')
    .trim() || String(raw || '').trim();
}

function refillQueries(items, profile) {
  const counts = new Map(themes.map(([name]) => [name, 0]));
  for (const item of items) {
    const { topic } = describe(item);
    if (counts.has(topic)) counts.set(topic, counts.get(topic) + 1);
  }
  const grade = profile.grade || '小学';
  return [...counts].sort((a, b) => a[1] - b[1]).map(([name]) =>
    searches[name].map(term => (term.includes('Scratch') || term.includes('我的世界') ? term : grade + term))
      .filter(query => !profile.avoidTopics.some(word => query.includes(word)))
  );
}

function describe(item) {
  const name = cleanTitle(item.title);
  const match = name.match(/^(.{2,45}?)[\s，:：_-]*(?:第\s*(\d{1,3})\s*[集期话课讲]|[，_-]\s*(\d{1,3})(?!\d)|EP\.?\s*(\d{1,3}))/i);
  const series = match?.[1].trim() || '';
  const provider = item.provider || (/^\d+$/.test(item.id) ? 'douyin' : item.source);
  const channelKey = provider && item.authorId ? JSON.stringify([provider, String(item.authorId)]) : '';
  const seriesKey = channelKey && (item.collectionId || series)
    ? JSON.stringify([provider, String(item.authorId), item.collectionId ? 'id' : 'name', String(item.collectionId || series)]) : '';
  const topic = themes.find(([, re]) => re.test(name + ' ' + (item.keyword || '')))?.[0] || '更多发现';
  return {
    topic,
    cleanTitle: name,
    channelKey,
    series: series || (item.collectionId ? item.collectionTitle || '合集' : ''),
    seriesKey,
    episode: Number(match?.[2] || match?.[3] || match?.[4]) || 0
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

function rank(items, profile, policy, remaining) {
  const signals = policy.signals?.[profile.id] || {};
  const likes = new Set(), difficult = new Set();
  for (const item of items) {
    const value = signals[item.id]?.value;
    if (value === 'like') likes.add(describe(item).topic);
    if (value === 'hard') difficult.add(describe(item).topic);
  }
  const entries = items.map(item => {
    const info = describe(item);
    const feedback = signals[item.id]?.value || '';
    const interest = profile.interests.some(text => item.title.includes(text)
      || info.topic.includes(text.slice(0, 2)));
    const fits = item.duration > 0 && item.duration * 1000 - (item.position || 0) + 60000 <= remaining;
    // Golden duration for 9-year-old focus building: 6~22 minutes
    const complete = item.duration >= 360 && item.duration <= 1320;
    const extra = !item.duration || item.duration < 120 || item.duration > 5400;
    const target = (profile.age ?? profile.ageMin) + (policy.levels?.[info.topic] || 0)
      - Number(difficult.has(info.topic));
    const difficulty = Math.max(0, (item.verdict?.ageMin ?? 0) - target + 1);
    const growthBonus = Number(item.verdict?.scores?.growthValue) >= 4 ? 3 : 0;
    const score = (item.position > 0 ? 100 : 0) + (feedback === 'like' ? 12 : feedback ? -30 : 0)
      + (likes.has(info.topic) ? 3 : 0) + (interest ? 4 : 0) + (fits ? 5 : 0)
      + (complete ? 7 : extra ? -20 : 0) + growthBonus - difficulty * 4;
    const reason = item.position ? '继续观看' : feedback === 'like' ? '我的收藏'
      : interest || likes.has(info.topic) ? '符合兴趣' : fits ? '时间合适' : '探索新主题';
    return {
      item: {
        ...item,
        ...info,
        feedback,
        reason,
        featured: !extra && !item.skipped && !['skip', 'hard'].includes(feedback) && (remaining <= 0 || fits)
      },
      score
    };
  }).sort((a, b) => b.score - a.score || b.item.updatedAt - a.item.updatedAt);

  // Nutrition-balanced picks: cover distinct topics & providers per wave, cap pure entertainment
  const picks = new Set(), series = new Set();
  let entertainmentCount = 0;
  while (picks.size < 16) {
    const topics = new Set();
    const providers = new Set();
    const eligible = item => item.featured && !item.position && !item.played
      && !picks.has(item) && !topics.has(item.topic) && !(item.seriesKey && series.has(item.seriesKey))
      && (item.topic !== '健康好故事' || entertainmentCount < 2);
    for (const { item } of entries) {
      if (!eligible(item)) continue;
      const alternate = providers.has(item.provider) && item.feedback !== 'like'
        && entries.find(({ item: other }) => other.topic === item.topic && other.provider
          && !providers.has(other.provider) && eligible(other));
      const pick = alternate ? alternate.item : item;
      topics.add(pick.topic);
      providers.add(pick.provider);
      if (pick.seriesKey) series.add(pick.seriesKey);
      if (pick.topic === '健康好故事') entertainmentCount += 1;
      picks.add(pick);
      if (picks.size === 16) break;
    }
    if (!topics.size) break;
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
  admission,
  playable,
  rank,
  refillQueries,
  buildSeriesList,
  topics: themes.map(([name]) => name)
};
