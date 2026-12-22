'use strict';

function normalizeTitle(value) {
  return String(value || '')
    .toLowerCase()
    .replace(/https?:\/\/\S+/g, ' ')
    .replace(/[#＃@<>[\]{}()（）【】《》"“”'‘’、，。！？!?；;：:…·\-_|/\\]+/g, ' ')
    .replace(/\s+/g, ' ')
    .trim();
}

function ngrams(value, size) {
  const text = normalizeTitle(value).replace(/\s+/g, '');
  const result = new Set();
  if (text.length < size) {
    if (text) result.add(text);
    return result;
  }
  for (let index = 0; index <= text.length - size; index += 1) {
    result.add(text.slice(index, index + size));
  }
  return result;
}

function jaccard(first, second) {
  if (!first.size || !second.size) return 0;
  let intersection = 0;
  for (const value of first) {
    if (second.has(value)) intersection += 1;
  }
  const union = first.size + second.size - intersection;
  return union ? intersection / union : 0;
}

function titleSimilarity(first, second) {
  const left = normalizeTitle(first);
  const right = normalizeTitle(second);
  if (!left || !right) return 0;
  if (left === right) return 1;
  return Math.max(
    jaccard(ngrams(left, 2), ngrams(right, 2)),
    jaccard(ngrams(left, 3), ngrams(right, 3))
  );
}

function maxTitleSimilarity(title, titles) {
  let best = 0;
  for (const other of titles) {
    const score = titleSimilarity(title, other);
    if (score > best) best = score;
  }
  return best;
}

const GENERIC_TITLE_TERMS = new Set([
  '英文儿歌', '英语儿歌', '启蒙儿歌', '儿童歌曲', '幼儿歌曲', '宝宝儿歌',
  '幼儿儿歌', '婴儿儿歌', '亲子儿歌', '儿歌大全', '儿歌100首', '儿歌动画',
  '儿歌版', '儿歌串烧', '磨耳朵儿歌', '英语启蒙儿歌', '英文儿歌启蒙',
  '幼儿英语儿歌', '儿童英文歌曲', '英文歌曲', '英语歌曲', '英文歌',
  '儿歌', '童谣', '歌谣', '歌曲', '歌',
  '动物英文儿歌', '动物英文歌', '动物英文歌曲', '动物主题', '动物主题歌曲',
  '动物歌曲', '动物儿歌', '动物名称', '认识动物', '英语单词', '单词',
  '农场动物', '动物农场', '怎么能', '少了', '呢', '吧', '的',
  '国外超火', '丛林', '手势舞', '来咯', '创作灵感', 'cartoon',
  '版本', '第二个版本', '第一版本', '上上个视频',
  '老师读', '叔叔', '各种动物', '大名鼎鼎', '无字也超精彩',
  '睡前', '超适合', '用来', '给孩子', '跟宝宝', '边学英语', '边认识',
  '精读英文绘本', '全网讲最细', '讲最细', '绘本跟读来啦',
  '每天一个', '从容易到难', '循序渐进', '让孩子每天进步一点点',
  '新教材', '三年级', '改版', '教材同步跟读', '同步跟读',
  '多听多读', '英语语感培养', '日积月累', '每日', '每日晨读',
  '词汇拓展', '歌词原创改编', '官方配套', '配套内容',
  '动物字母歌谣', '它来了它来了', '和宝宝一起唱起来', '带孩子一起来读',
  '今日绘本动画分享', '优化版',
  '字母歌', '英文字母歌', '英语字母歌', 'abc字母歌', '字母儿歌',
  '字母歌谣', '字母发音', '自然拼读', '自然拼读歌', '拼读', '拼读歌',
  '26个字母', '26个英文字母', '英语字母', '英文字母', '字母',
  '英语启蒙', '英文启蒙', '幼儿英语', '少儿英语', '儿童英语', '小学英语',
  '小学生英语', '三年级英语', '三年级英语上册', '三年级上册英语',
  '英语课堂', '课堂歌曲', '英文动画', '英语动画', '儿童动画',
  '早教', '启蒙早教', '亲子', '亲子早教', '亲子共读', '亲子阅读',
  '亲子英语', '亲子互动', '亲子时光', '亲子共看', '陪孩子', '宝宝爱看',
  '小朋友都爱看', '适合宝宝', '适合亲子', '绘本', '儿童绘本', '有声绘本',
  '绘本故事', '绘本阅读', '英语绘本', '英文绘本', '英语绘本阅读',
  '英语绘本故事', '英文绘本故事', '睡前绘本', '原版英文绘本', '双语绘本',
  '故事', '英语故事', '睡前故事', '儿童睡前故事', '童话故事',
  '动画', '动画片', '儿童动画片', '幼儿动画', '启蒙动画', '启蒙动画片',
  '早教动画', '益智动画', '治愈动画', '动画版',
  '英语学习', '英文学习', '英语教学', '英文教学', '英语口语', '英语听力',
  '英语阅读', '舞蹈', '儿童舞蹈', '幼儿舞蹈', '律动舞蹈', '律动', '舞蹈版',
  '磨耳朵', '英语磨耳朵', '每日磨耳朵', '每天磨耳朵', '每日英语',
  '每天一首', '每天五分钟', '每天一分钟', '每日更新', '每天更新',
  '收藏', '关注', '点赞', '评论', '评论区', '分享', '聊聊', '今日分享',
  '每日分享', '收藏起来', '一起来看', '快来', '快跟', '一起',
  '边看边学', '边听边学', '边唱边跳', '跟唱', '跟读', '朗读', '有声',
  '中英字幕', '字幕', '合集', '大全', '系列', '最新', '好听', '好看',
  '经典', '热门', '最火', '超火', '火爆', '可爱', '治愈', '有趣', '趣味',
  '快乐', '简单', '轻松', '免费', '完整', '完整版', '原版', '原创',
  '沉浸式', '高清', '正版', '官方', '中文版', '英文版', '双语', '中英',
  '同步', '知识点', '导入', '晨读', '每日一读', '教材', '课本', '人教版',
  '外研版', '新版英语', '上册', '下册', '单元',
  '儿童', '幼儿', '少儿', '小学生', '孩子', '家长', '老师', '同学',
  '幼儿园', '小学', '初中', '高中', '大学', '成人', '零基础', '入门',
  '进阶', '初级', '中级', '高级', '启蒙', '益智', '育儿', '英语', '英文',
  '中文', '学习', '教学', '教育', '宝贝', '娃娃', '小朋友',
  'english song', 'english songs', 'kids song', 'kids songs', 'children song',
  'children songs', 'nursery rhyme', 'nursery rhymes', 'baby song', 'baby songs',
  'for kids', 'for children', 'learn english', 'learning english',
  'english for kids', 'english for children', 'kids video', 'children video',
  'cartoon for kids', 'kids cartoon', 'children cartoon', 'english cartoon',
  'good night', 'happy birthday', 'old macdonald', 'the wheels on the bus'
]);

const GENERIC_TITLE_TERMS_SORTED = [...GENERIC_TITLE_TERMS]
  .sort((a, b) => b.length - a.length);

function stripGenericTerms(value) {
  let text = String(value || '').trim();
  let changed = true;
  while (changed && text) {
    changed = false;
    for (const term of GENERIC_TITLE_TERMS_SORTED) {
      if (text.length < term.length) continue;
      if (text.startsWith(term)) {
        text = text.slice(term.length).trim();
        changed = true;
      }
      if (text.length < term.length) continue;
      if (text.endsWith(term)) {
        text = text.slice(0, -term.length).trim();
        changed = true;
      }
    }
  }
  return text.trim();
}

function titleHead(value) {
  let text = String(value || '');
  text = text.replace(/^[#＃][^\s#＃]+\s+/, '');
  text = text.replace(/^[#＃]/, '');
  text = text.replace(/[#＃][^\s#＃]*/g, ' ');
  return text;
}

function titleSignature(value) {
  return normalizeTitle(titleHead(value)).replace(/\s+/g, ' ').trim();
}

const SONG_MEDIA_PATTERN = /(儿歌|童谣|歌谣|歌曲|英文歌|英语歌|跟唱|唱起来|律动|手势舞|音乐|歌词)/;
const BOOK_MEDIA_PATTERN = /(绘本|有声书|故事书|朗读|跟读|精读|阅读|睡前故事)/;

function mediaKind(value) {
  const text = String(value || '');
  const song = SONG_MEDIA_PATTERN.test(text);
  const book = BOOK_MEDIA_PATTERN.test(text);
  if (song && !book) return 'song';
  if (book && !song) return 'book';
  return '';
}

function conflictingMedia(first, second) {
  const left = mediaKind(first);
  const right = mediaKind(second);
  return Boolean(left && right && left !== right);
}

function extractEpisodeTag(value) {
  const text = String(value || '');
  if (!text) return '';
  const patterns = [
    /第\s*(\d{1,3})\s*[集期话课讲回章部篇]/,
    /\bS(\d{1,2})\s*E(\d{1,3})\b/i,
    /\bEP\.?\s*(\d{1,3})\b/i,
    /\bPart\s*(\d{1,3})\b/i,
    /(?:^|[\s_\-[【(（])P(\d{1,3})(?:$|[\s_\-\]】)）])/i,
    /(?:^|[\s_\-])#(\d{1,3})(?!\d)/,
    /[\(（【]\s*(\d{1,3})\s*[\)）】]/,
    /[，_\-]\s*(\d{1,3})\s*$/
  ];
  for (let i = 0; i < patterns.length; i += 1) {
    const m = text.match(patterns[i]);
    if (!m) continue;
    if (i === 1) return `s${Number(m[1])}e${Number(m[2])}`;
    return `e${Number(m[1])}`;
  }
  const partMatch = text.match(/[\(（【\s_\-](上|中|下)(?:集|篇|部)?[\)）】\s]*$/);
  if (partMatch) {
    const map = { 上: 1, 中: 2, 下: 3 };
    return `p${map[partMatch[1]]}`;
  }
  return '';
}

function isDifferentEpisode(first, second) {
  const left = extractEpisodeTag(first);
  const right = extractEpisodeTag(second);
  return Boolean(left && right && left !== right);
}

function similarToAny(title, titles) {
  for (const other of titles) {
    if (conflictingMedia(title, other)) continue;
    if (isDifferentEpisode(title, other)) continue;
    if (titleSimilarity(title, other) >= 0.85) return true;
  }
  return false;
}

function cjkAnchors(value) {
  const source = String(value || '');
  let head = titleHead(source);
  const leadingTag = source.match(/^[#＃]([^#＃\s]{2,})/);
  if (leadingTag && stripGenericTerms(leadingTag[1]).length >= 2) {
    head = `${leadingTag[1]} ${head}`;
  }
  const compact = head
    .replace(/([\u4e00-\u9fff])[，。！？；：、…·\-_|/\\+～]+\s*(?=[\u4e00-\u9fff])/g, '$1')
    .replace(/\s+/g, ' ');
  const runs = compact.match(/[\u4e00-\u9fff0-9]+/g) || [];
  const anchors = [];
  for (const run of runs) {
    if (/^第?\d+[集期]?$/.test(run)
      || /^\d+(?:到|至|-)\d+岁$/.test(run)
      || /^\d+岁$/.test(run)) continue;
    const core = stripGenericTerms(run);
    if (core.length >= 4 && /[\u4e00-\u9fff]/.test(core)) {
      anchors.push(core);
      break;
    }
  }
  return anchors;
}

function latinAnchors(value) {
  const signature = titleSignature(value);
  const phrases = signature.match(/[a-z][a-z']*(?: [a-z][a-z']*)+/g) || [];
  const anchors = [];
  for (let phrase of phrases) {
    let changed = true;
    while (changed) {
      changed = false;
      const next = phrase.replace(
        /^(?:the|a|an|on|in|at|for|with|to|of|and)\s+/, '');
      if (next !== phrase) {
        phrase = next;
        changed = true;
      }
    }
    if (phrase.split(' ').length < 2 || phrase.length < 8) continue;
    if (GENERIC_TITLE_TERMS.has(phrase)) continue;
    if (/english song|kids song|children song|baby song|nursery rhyme/
      .test(phrase)) continue;
    anchors.push(phrase);
  }
  return anchors;
}

function quotedAnchors(value) {
  const source = String(value || '');
  const anchors = [];
  const pattern = /[《【]([^》】]{2,80})[》】]/g;
  let match = pattern.exec(source);
  while (match) {
    const core = stripGenericTerms(normalizeTitle(match[1]));
    const words = core.split(' ').filter(Boolean);
    const latinOnly = /^[a-z0-9' ]+$/.test(core);
    if (core.length >= 4 && !GENERIC_TITLE_TERMS.has(core)
      && (!latinOnly || (words.length >= 2 && core.length >= 8))) {
      anchors.push(core);
    }
    match = pattern.exec(source);
  }
  return anchors;
}

function titleAnchors(value) {
  const anchors = new Set();
  for (const anchor of quotedAnchors(value)) anchors.add(anchor);
  for (const anchor of latinAnchors(value)) anchors.add(anchor);
  for (const anchor of cjkAnchors(value)) anchors.add(anchor);
  return [...anchors];
}

function isLatinAnchor(value) {
  return /^[a-z0-9' ]+$/.test(String(value || ''));
}

function anchorTokens(value) {
  return String(value || '').toLowerCase().split(/\s+/).filter(Boolean);
}

function anchorsMatch(first, second) {
  const left = String(first || '').trim();
  const right = String(second || '').trim();
  if (!left || !right) return false;
  if (isLatinAnchor(left) && isLatinAnchor(right)) {
    const a = anchorTokens(left);
    const b = anchorTokens(right);
    if (a.join(' ') === b.join(' ')) return true;
    const shorter = a.length <= b.length ? a : b;
    const longer = a.length <= b.length ? b : a;
    if (!shorter.length) return false;
    for (let index = 0; index + shorter.length <= longer.length; index += 1) {
      if (!shorter.every((token, offset) =>
        token === longer[index + offset])) {
        continue;
      }
      const leadingExtra = index;
      const trailing = longer.slice(index + shorter.length);
      return leadingExtra === 0
        && trailing.length <= 2
        && trailing.every(token => token.length <= 2);
    }
    return false;
  }
  const ca = left.replace(/\s+/g, '');
  const cb = right.replace(/\s+/g, '');
  return ca === cb || ca.includes(cb) || cb.includes(ca);
}

function isDuplicateTitle(first, second) {
  if (conflictingMedia(first, second)) return false;
  if (isDifferentEpisode(first, second)) return false;
  const left = titleAnchors(first);
  const right = titleAnchors(second);
  if (!left.length && !right.length) {
    const a = titleSignature(first);
    const b = titleSignature(second);
    return Boolean(a) && a === b;
  }
  for (const a of left) {
    for (const b of right) {
      if (anchorsMatch(a, b)) return true;
    }
  }
  return false;
}

function statedAgeRange(text) {
  const value = String(text || '');
  let min = null;
  let max = null;
  const range = /(\d{1,2})\s*(?:-|—|~|～|到|至)\s*(\d{1,2})\s*岁/g;
  let match = range.exec(value);
  while (match) {
    const low = Number(match[1]);
    const high = Number(match[2]);
    if (low <= 18 && high <= 18) {
      min = min === null ? Math.min(low, high) : Math.min(min, low, high);
      max = max === null ? Math.max(low, high) : Math.max(max, low, high);
    }
    match = range.exec(value);
  }
  const single = /(\d{1,2})\s*岁/g;
  match = single.exec(value);
  while (match) {
    const age = Number(match[1]);
    if (age <= 18) {
      min = min === null ? age : Math.min(min, age);
      max = max === null ? age : Math.max(max, age);
    }
    match = single.exec(value);
  }
  return max === null ? null : { min, max };
}

module.exports = {
  normalizeTitle,
  titleSimilarity,
  maxTitleSimilarity,
  similarToAny,
  titleAnchors,
  extractEpisodeTag,
  isDifferentEpisode,
  isDuplicateTitle,
  statedAgeRange
};
