'use strict';

const CHALLENGE_SYSTEM = [
  '你是面向儿童的趣味探索向导，只输出一个 JSON 对象，不要 Markdown，不要解释。',
  '根据视频标题、主题、简介和字幕节选，生成 1 道好玩的观后 10 秒“探索小挑战”（绝不是枯燥考试题）。',
  '要求：问题生动有趣，给出 3 个简短选项（每项不超过 16 字），标明正确答案索引 answerIndex (0/1/2)，给出 1 句有趣的揭秘 explanation（不超过 45 字），以及 1 句可以延伸到现实生活的动手/观察灵感 actionTip（不超过 35 字）。',
  '输出格式：{"type":"quiz","question":"...","options":["...","...","..."],"answerIndex":0,"explanation":"...","actionTip":"..."}'
].join('\n');

const DINNER_SYSTEM = [
  '你是家庭亲子沟通助手，只输出一个 JSON 对象，不要 Markdown。',
  '家长希望在晚饭时用轻松、平等、欣赏的态度听孩子分享今天看的内容（费曼学习法），增强他的自信和表达欲，帮他远离短视频。',
  '根据今天看过的节目列表，生成 1-2 条具体的“餐桌聊天话题”和 1 句简短的今日观察总结。',
  '输出格式：{"dinnerTopics":[{"title":"话题标题","prompt":"家长可以这样开口问..."}],"summary":"..."}'
].join('\n');

function parseJsonLoose(text) {
  let raw = String(text || '').trim();
  raw = raw.replace(/<think>[\s\S]*?<\/think>/gi, '').trim();
  raw = raw.replace(/^```(?:json)?\s*/i, '').replace(/```\s*$/i, '').trim();
  const start = raw.indexOf('{');
  const end = raw.lastIndexOf('}');
  if (start < 0 || end <= start) return null;
  try {
    return JSON.parse(raw.slice(start, end + 1));
  } catch {
    return null;
  }
}

function fallbackChallenge(item, topic, cleanTitleFn) {
  const raw = cleanTitleFn ? cleanTitleFn(item.title) : (item.cleanTitle || item.title || '今天探索的节目');
  const title = String(raw).slice(0, 26);
  return {
    type: 'quiz',
    question: `看完《${title}》，你觉得最有收获的是哪一点？`,
    options: ['学到了新原理或新知识', '激发了想动手试一试的想法', '发现了一个想继续追问的问题'],
    answerIndex: 0,
    explanation: `太棒了！带着好奇心去探索「${topic || '新世界'}」，就是成为小小科学家的方法。`,
    actionTip: '晚饭时把今天最有趣的一个发现讲给爸爸妈妈听吧！'
  };
}

function fallbackDigest(watchedItems) {
  if (!watchedItems.length) {
    return {
      dinnerTopics: [
        {
          title: '聊聊今天最想探索的主题',
          prompt: '今晚可以问问他：“明天放映室想看太空火箭、红石电路还是物理实验？”让他自己当小导演。'
        }
      ],
      summary: '今天还没有观看记录，可以和孩子一起挑一个感兴趣的系列开启探索。'
    };
  }
  const first = watchedItems[0];
  const title = first.title || '今天的节目';
  return {
    dinnerTopics: [
      {
        title: `听他讲讲《${title.slice(0, 20)}》`,
        prompt: `晚饭时可以好奇地问他：“你今天看的《${title.slice(0, 20)}》里，最酷或最让你意外的是什么呀？教教我呗！”`
      }
    ],
    summary: `今天一共探索了 ${watchedItems.length} 个节目，重点集中在 ${first.topic || '知识探索'}。`
  };
}

class GrowthService {
  constructor({ db, smart, catalog }) {
    this.db = db;
    this.smart = smart;
    this.catalog = catalog;
    this.inflight = new Map();
  }

  async getOrCreateChallenge(item, profileId = 'default') {
    if (!item || !item.id) return null;
    const pid = String(profileId || 'default');
    const cached = this.db.getChallenge(item.id, pid);
    if (cached && cached.profileId === pid) return cached;
    const key = `${pid}:${item.id}`;
    if (this.inflight.has(key)) return this.inflight.get(key);
    const task = this._generateChallenge(item, pid).finally(() => this.inflight.delete(key));
    this.inflight.set(key, task);
    return task;
  }

  async _generateChallenge(item, profileId = 'default') {
    const info = this.catalog.describe(item);
    const mediaText = this.db.getMediaText(item.id);
    let generated = null;
    if (this.smart && typeof this.smart.chat === 'function') {
      try {
        const res = await this.smart.chat('fast', [
          { role: 'system', content: CHALLENGE_SYSTEM },
          {
            role: 'user',
            content: JSON.stringify({
              title: info.cleanTitle || item.title,
              topic: info.topic,
              description: (mediaText.description || item.description || '').slice(0, 400),
              subtitleExcerpt: (mediaText.subtitle_excerpt || item.subtitleExcerpt || '').slice(0, 800)
            })
          }
        ], { maxTokens: 500, temperature: 0.4 });
        const parsed = parseJsonLoose(res.content);
        if (parsed && parsed.question && Array.isArray(parsed.options) && parsed.options.length >= 2) {
          const options = parsed.options.slice(0, 3).map(s => String(s).trim()).filter(Boolean);
          const idx = Math.max(0, Math.min(options.length - 1, Number(parsed.answerIndex) || 0));
          generated = {
            type: 'quiz',
            question: String(parsed.question).trim().slice(0, 120),
            options,
            answerIndex: idx,
            explanation: String(parsed.explanation || '').trim().slice(0, 140),
            actionTip: String(parsed.actionTip || '').trim().slice(0, 120)
          };
        }
      } catch {}
    }
    const finalChallenge = generated || fallbackChallenge(item, info.topic, this.catalog.cleanTitle);
    return this.db.saveChallenge(item.id, finalChallenge, profileId);
  }

  answerChallenge({ profileId, item, selectedIndex }) {
    const pid = String(profileId || 'default');
    const challenge = this.db.getChallenge(item.id, pid);
    if (!challenge) return null;
    const correct = Number(selectedIndex) === Number(challenge.answerIndex);
    const updated = this.db.recordChallengeAnswer(item.id, correct, pid);
    const info = this.catalog.describe(item);
    const points = correct ? 2 : 1;
    const awarded = this.db.awardLedgerOnce({
      profileId: pid,
      kind: 'challenge',
      topic: info.topic || '更多发现',
      itemId: item.id,
      seriesKey: info.seriesKey || '',
      points,
      label: correct ? `探索挑战答对：${(info.cleanTitle || item.title).slice(0, 22)}`
        : `参与探索挑战：${(info.cleanTitle || item.title).slice(0, 22)}`
    });
    return {
      challenge: updated,
      correct,
      starsAwarded: awarded ? points : 0,
      passport: this.db.getPassport(pid)
    };
  }

  onVideoCompleted({ profileId, item, allVisibleItems }) {
    if (!item || !item.id) return { starsAwarded: 0, seriesCompleted: false };
    const info = this.catalog.describe(item);
    const awarded = this.db.awardLedgerOnce({
      profileId,
      kind: 'watch_complete',
      topic: info.topic || '更多发现',
      itemId: item.id,
      seriesKey: info.seriesKey || '',
      points: 1,
      label: `完整看完：${(info.cleanTitle || item.title).slice(0, 24)}`
    });
    let seriesCompleted = false;
    if (info.seriesKey && Array.isArray(allVisibleItems)) {
      const seriesList = this.catalog.buildSeriesList(allVisibleItems);
      const group = seriesList.find(s => s.seriesKey === info.seriesKey);
      if (group && group.completed) {
        seriesCompleted = this.db.awardLedgerOnce({
          profileId,
          kind: 'series_complete',
          topic: info.topic || '更多发现',
          itemId: '',
          seriesKey: info.seriesKey,
          points: 5,
          label: `追完系列勋章：《${group.title.slice(0, 20)}》(${group.totalEpisodes}集)`
        });
      }
    }
    return { starsAwarded: (awarded ? 1 : 0) + (seriesCompleted ? 5 : 0), seriesCompleted };
  }

  getPassport(profileId) {
    return this.db.getPassport(profileId);
  }

  recordRewardTicket({ profileId, label, points = 2 }) {
    const stars = Math.max(1, Math.min(20, Math.round(Number(points) || 2)));
    this.db.addLedgerEntry({
      profileId,
      kind: 'reward_ticket',
      topic: '好习惯奖励',
      points: stars,
      label: `${label}（+${stars} 颗探索星）`
    });
    return this.db.getPassport(profileId);
  }

  async getOrCreateDailyDigest({ date, profileId, watchedItems }) {
    const list = Array.isArray(watchedItems) ? watchedItems : [];
    const cached = this.db.getDailyDigest(date, profileId);
    const cachedWasEmpty = cached && String(cached.summaryText || '').includes('今天还没有观看记录');
    if (cached && cached.dinnerTopics.length && !(list.length > 0 && cachedWasEmpty)
        && (!list.length || cached.createdAt > Date.now() - 30 * 60000)) {
      return cached;
    }
    if (!list.length) {
      const empty = fallbackDigest([]);
      return {
        date,
        profileId,
        dinnerTopics: empty.dinnerTopics,
        summaryText: empty.summary,
        createdAt: Date.now()
      };
    }
    let result = null;
    if (this.smart && typeof this.smart.chat === 'function') {
      try {
        const res = await this.smart.chat('fast', [
          { role: 'system', content: DINNER_SYSTEM },
          {
            role: 'user',
            content: JSON.stringify({
              date,
              watched: list.slice(0, 6).map(i => ({
                title: i.title,
                topic: i.topic,
                minutes: Math.max(1, Math.round((i.ms || 0) / 60000))
              }))
            })
          }
        ], { maxTokens: 600, temperature: 0.5 });
        const parsed = parseJsonLoose(res.content);
        if (parsed && Array.isArray(parsed.dinnerTopics) && parsed.dinnerTopics.length) {
          result = {
            dinnerTopics: parsed.dinnerTopics.slice(0, 2).map(t => ({
              title: String(t.title || '今晚聊一聊').slice(0, 40),
              prompt: String(t.prompt || '').slice(0, 160)
            })),
            summary: String(parsed.summary || '').slice(0, 140)
          };
        }
      } catch {}
    }
    const finalDigest = result || fallbackDigest(list);
    return this.db.saveDailyDigest(date, profileId, finalDigest.dinnerTopics, finalDigest.summary);
  }
}

module.exports = { GrowthService, parseJsonLoose };
