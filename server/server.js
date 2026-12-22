'use strict';

const http = require('node:http');
const fs = require('node:fs');
const fsp = require('node:fs/promises');
const os = require('node:os');
const path = require('node:path');
const crypto = require('node:crypto');
const { spawn, execFile } = require('node:child_process');
const { promisify } = require('node:util');
const { Readable } = require('node:stream');
const { pipeline } = require('node:stream/promises');

const execFileAsync = promisify(execFile);

function loadEnvFile() {
  if (process.env.NO_DOTENV === '1') return;
  try {
    const text = fs.readFileSync(path.join(__dirname, '.env'), 'utf8');
    for (const line of text.split(/\r?\n/)) {
      if (!line || line.trim().startsWith('#')) continue;
      const index = line.indexOf('=');
      if (index <= 0) continue;
      const key = line.slice(0, index).trim();
      const value = line.slice(index + 1).trim();
      if (key && process.env[key] === undefined) process.env[key] = value;
    }
  } catch {}
}

loadEnvFile();

const {
  SmartService,
  SmartError,
  publicVerdict,
  parseBirthDate,
  ageOn,
  gradeOn,
  ageBandFor
} = require('./src/smart');
const { SourceService, SourceError } = require('./src/sources');
const {
  defaultSchedule,
  normalizeSchedule,
  scheduleInfo,
  scheduleState
} = require('./src/schedule');

const { AppDatabase, normalizeDurationSec } = require('./db/sqlite');
const { migrateJsonToSqlite } = require('./db/migrate-json');
const { createAuth } = require('./services/auth');
const { enrichItemText } = require('./services/content/subtitles');
const seeds = require('./services/content/seeds');
const { GrowthService } = require('./services/growth/service');
const {
  MEDIA_ID_RE,
  ITEM_ID_RE,
  SsrfError,
  assertSafeUrl,
  safeFetch,
  safePathWithin
} = require('./src/security/safe-fetch');
const { Semaphore, RateLimiter, clientIp } = require('./src/security/rate-limit');
const { parseCorsAllowlist, corsHeadersFor } = require('./src/security/session');
const {
  servePublicFile: serveStaticPublicFile,
  serveMediaFile,
  resolveRequestBasePath,
  prefixPath
} = require('./src/http/static');

const auth = createAuth({
  adminToken: process.env.ADMIN_TOKEN,
  publicMode: process.env.PUBLIC_MODE === '1'
});
const ADMIN_TOKEN = auth.adminToken;
const PUBLIC_MODE = auth.publicMode;
const ADMIN_TOKEN_HASH = auth.tokenHash;
const {
  adminTokenMatches,
  isAdminAuthorized,
  hasTvDevice,
  deviceDigest,
  routeProtection
} = auth;

const { allowance } = require('./src/viewing');
const catalog = require('./src/catalog');
const {Subscriptions} = require('./src/subscriptions');
let subscriptions;
const {createDiscovery, remoteItem} = require('./src/discovery');
const searchProviders = [...new Set((process.env.TV_SOURCES || 'bilibili,youtube')
  .split(',').map(s=>s.trim().toLowerCase()).filter(s=>['bilibili','douyin','youtube'].includes(s)))];
const searchLibrary = createDiscovery((provider, keyword)=>provider==='douyin'
  ? searchDouyin(keyword) : sources.search(provider,keyword), searchProviders);
const activeVideos = new Map();
const previews = new Map();
const pairingRequests = new Map();
const timeRequests = new Map();
const ffmpegSemaphore = new Semaphore(2);
const ytdlpSemaphore = new Semaphore(3);
const loginLimiter = new RateLimiter({ windowMs: 60000, max: 10 });
const crashLimiter = new RateLimiter({ windowMs: 60000, max: 10 });
const pairingLimiter = new RateLimiter({ windowMs: 60000, max: 15 });
const CORS_ALLOWLIST = parseCorsAllowlist(process.env.CORS_ORIGINS);
const TRUST_PROXY = PUBLIC_MODE || process.env.TRUST_PROXY === '1';
const serverTimers = [];
let db = null;
let growth = null;

function assess(item, profile) {
  const policy = config.catalog;
  const reason = catalog.admission(item, profile, policy);
  if (['家庭片库','年龄不符','已屏蔽','家长禁用主题','测试节目'].includes(reason)) return reason;
  const hard = smart.l1Verdict(item,profile);
  if (hard) return hard.reason;
  const key = smart.verdictKey(item,profile);
  if (policy.approvals[JSON.stringify([profile.id,item.id])]?.key === key) return '家长批准';
  if (item.verdict?.ruleKey && item.verdict.ruleKey !== key) return '规则已变更';
  return reason;
}

function canPlay(item, device) {
  return item && catalog.playable(assess(item,smart.profileFor(device)));
}

function profileKey(device) {
  return smart?.config.deviceProfiles[device] || smart?.config.profile.id || 'family';
}

function viewing(device) {
  return allowance(config, watch, profileKey, profileKey(device), dayKey(Date.now()));
}

function isDirectParentRequest(request) {
  return ADMIN_TOKEN_HASH ? isAdminAuthorized(request) : !deviceIdFrom(request);
}

function assertPlaybackAllowed(request, id) {
  if (!ITEM_ID_RE.test(String(id))) {
    throw new ApiError(400, 'invalid_id', '视频 ID 无效');
  }
  if (isDirectParentRequest(request)) return;
  if (!canPlay(playlist.find(item => item.id === id), deviceIdFrom(request))) {
    throw new ApiError(403, 'not_selected', '此节目未开放');
  }
  const state = scheduleState(config.schedule);
  if (state.allowed) return;
  throw new ApiError(
    403,
    state.reason,
    state.reason === 'bedtime' ? '已经到睡觉时间，明天再看吧' : '现在不是观看时间'
  );
}

const ROOT = __dirname;
const DATA_DIR = process.env.DATA_DIR
  ? path.resolve(process.env.DATA_DIR)
  : path.join(ROOT, 'data');
const CACHE_DIR = process.env.CACHE_DIR
  ? path.resolve(process.env.CACHE_DIR)
  : path.join(ROOT, 'cache');
const PROFILE_DIR = process.env.CHROME_PROFILE_DIR
  ? path.resolve(process.env.CHROME_PROFILE_DIR)
  : path.join(ROOT, 'chrome-profile');
const PUBLIC_DIR = path.join(ROOT, 'public');
const CONFIG_FILE = path.join(DATA_DIR, 'config.json');
const PLAYLIST_FILE = path.join(DATA_DIR, 'playlist.json');
const PROGRESS_FILE = path.join(DATA_DIR, 'progress.json');
const DEVICES_FILE = path.join(DATA_DIR, 'devices.json');
const WATCH_FILE = path.join(DATA_DIR, 'watch.json');
const DB_FILE = path.join(DATA_DIR, 'family-tv.db');
const SUBTITLE_DIR = path.join(DATA_DIR, 'subtitles');
const CRASH_DIR = path.join(DATA_DIR, 'crash-reports');
const MEDIA_DIR = process.env.MEDIA_DIR
  ? path.resolve(process.env.MEDIA_DIR)
  : path.join(ROOT, 'media');
const MEDIA_DOWNLOAD_DIR = path.join(MEDIA_DIR, '.downloads');

const PORT = Number(process.env.PORT || 8787);
const CHROME_PORT = Number(process.env.CHROME_PORT || 9223);
const CHROME_PATH = process.env.CHROME_PATH
  || 'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe';
const DEFAULT_KEYWORD = '三年级英语动画';
const PLAYLIST_LIMIT = 1000;
// Devices only get this fixed parent extension; the admin page picks the length.
const DETAIL_TTL_MS = 10 * 60 * 1000;
const MAX_MEDIA_BYTES = Number(process.env.MEDIA_MAX_BYTES)
  || 20 * 1024 * 1024 * 1024;
const MAX_CRASH_REPORTS = 100;
const TV_STATE_TTL_MS = 75000;
const MEDIA_SCAN_INTERVAL_MS = 15000;
const MEDIA_EXTENSIONS = new Set([
  'mp4', 'm4v', 'mov', 'mkv', 'webm', 'avi', 'ts', 'm2ts',
  'mpg', 'mpeg', 'wmv', 'flv', '3gp'
]);
const MEDIA_MIME = {
  mp4: 'video/mp4',
  m4v: 'video/x-m4v',
  mov: 'video/quicktime',
  mkv: 'video/x-matroska',
  webm: 'video/webm',
  avi: 'video/x-msvideo',
  ts: 'video/mp2t',
  m2ts: 'video/mp2t',
  mpg: 'video/mpeg',
  mpeg: 'video/mpeg',
  wmv: 'video/x-ms-wmv',
  flv: 'video/x-flv',
  '3gp': 'video/3gpp'
};
let FFPROBE_PATH = process.env.FFPROBE_PATH || 'ffprobe';
let cachedProxy = null;
let cachedProxyAt = 0;
let proxyRefreshing = null;

async function refreshSystemProxy() {
  if (process.platform !== 'win32') {
    cachedProxy = '';
    cachedProxyAt = Date.now();
    return '';
  }
  if (proxyRefreshing) return proxyRefreshing;
  proxyRefreshing = (async () => {
    let next = '';
    try {
      const { stdout } = await execFileAsync('reg', [
        'query',
        'HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Internet Settings'
      ], { encoding: 'utf8', windowsHide: true, timeout: 4000 });
      const enabled = /ProxyEnable\s+REG_DWORD\s+0x1/i.test(stdout);
      const server = /ProxyServer\s+REG_SZ\s+(\S+)/i.exec(stdout)?.[1] || '';
      if (enabled && server) {
        const entry = server.split(';').find(part => /^https=/i.test(part))
          || server.split(';').find(part => /^http=/i.test(part))
          || server;
        next = entry.replace(/^https?=/i, '');
        if (!/^[a-z]+:\/\//i.test(next)) next = `http://${next}`;
      }
    } catch {}
    cachedProxy = next;
    cachedProxyAt = Date.now();
    return next;
  })().finally(() => { proxyRefreshing = null; });
  return proxyRefreshing;
}

function systemProxy() {
  const envProxy = (process.env.MEDIA_PROXY || process.env.HTTPS_PROXY
    || process.env.https_proxy || process.env.HTTP_PROXY || process.env.http_proxy || '').trim();
  if (envProxy) return envProxy;
  if (process.platform !== 'win32') return '';
  if (cachedProxy === null || Date.now() - cachedProxyAt >= 60000) {
    refreshSystemProxy().catch(() => {});
  }
  return cachedProxy || '';
}

const tvStates = new Map();
const mediaDurationCache = new Map();
const mediaFilesIndex = new Map();
const mediaLinkState = new Map();
let mediaSyncRunning = false;
let lastMediaScanAt = 0;
let mediaScanError = '';
let ffprobeAvailable = null;

function defaultFilters() {
  return { excludeKeywords: [], minDuration: 0, maxDuration: 0, skipViewed: false };
}

function normalizeFilters(raw) {
  const source = raw && typeof raw === 'object' ? raw : {};
  const keywords = Array.isArray(source.excludeKeywords)
    ? source.excludeKeywords.map(word => cleanText(word)).filter(Boolean)
    : [];
  const minDuration = Math.max(0, Math.min(1440, Number(source.minDuration) || 0));
  let maxDuration = Math.max(0, Math.min(1440, Number(source.maxDuration) || 0));
  if (maxDuration > 0 && maxDuration < minDuration) maxDuration = minDuration;
  return {
    excludeKeywords: [...new Set(keywords)],
    minDuration,
    maxDuration,
    skipViewed: Boolean(source.skipViewed)
  };
}

class ApiError extends Error {
  constructor(status, code, message) {
    super(message);
    this.status = status;
    this.code = code;
  }
}

function defaultPlayback() {
  return { autoPlayNext: true, postWatchQuiz: true };
}

function normalizePlayback(raw, fallback = defaultPlayback()) {
  const source = raw && typeof raw === 'object' ? raw : {};
  return {
    autoPlayNext: source.autoPlayNext === undefined ? Boolean(fallback.autoPlayNext) : Boolean(source.autoPlayNext),
    postWatchQuiz: source.postWatchQuiz === undefined ? Boolean(fallback.postWatchQuiz) : Boolean(source.postWatchQuiz)
  };
}

let config = {
  autoSearch: [],
  playlistLimit: PLAYLIST_LIMIT,
  filters: defaultFilters(),
  dailyGoalMinutes: 0,
  dailyGoalPause: false,
  playback: defaultPlayback(),
  schedule: defaultSchedule(),
  mediaLinks: [],
  mediaAutoSync: true,
  defaultKeywords: [DEFAULT_KEYWORD]
};
let playlist = [];
let progress = {};
let devices = {};
let watch = {};
let smart = null;
let sources = null;
let watchDirty = false;
let devicesDirty = false;
let chromeProcess = null;
let chromeVersion = null;
let page = null;
let pageConnecting = null;
let pageChain = Promise.resolve();
let autoRunning = false;
const detailCache = new Map();
const pendingDetails = new Map();
const eventClients = new Set();
const PROGRESS_PER_DEVICE = 300;

function delay(ms) {
  return new Promise(resolve => setTimeout(resolve, ms));
}

function cleanText(value, max = 240) {
  return String(value == null ? '' : value).replace(/\s+/g, ' ').trim().slice(0, max);
}

function isMediaItem(item) {
  return Boolean(item && (item.mediaKind === 'local' || item.mediaKind === 'link'));
}

function mediaIdFor(prefix, value) {
  return `${prefix}-${crypto.createHash('sha1')
    .update(String(value)).digest('hex').slice(0, 16)}`;
}

function normalizeDefaultKeywords(raw) {
  if (raw === undefined || raw === null) return [DEFAULT_KEYWORD];
  if (!Array.isArray(raw)) return [];
  return [...new Set(raw.map(word => cleanText(word)).filter(Boolean))].slice(0, 12);
}

function extFromUrl(address) {
  try {
    const ext = path.extname(new URL(address).pathname).slice(1).toLowerCase();
    return MEDIA_EXTENSIONS.has(ext) ? ext : '';
  } catch {
    return '';
  }
}

function linkFileName(address) {
  try {
    return path.basename(new URL(address).pathname);
  } catch {
    return '';
  }
}

function normalizeMediaLinks(raw) {
  const source = Array.isArray(raw) ? raw : [];
  const result = [];
  const seen = new Set();
  for (const entry of source) {
    if (!entry || typeof entry !== 'object') continue;
    const url = cleanText(entry.url).slice(0, 2000);
    if (!/^https?:\/\//i.test(url)) continue;
    const id = mediaIdFor('link', url);
    if (seen.has(id)) continue;
    seen.add(id);
    const provider = ['archive', 'youtube', 'bilibili'].includes(entry.source)
      ? entry.source : '';
    const ext = provider === 'youtube' || provider === 'bilibili'
      ? 'mp4'
      : MEDIA_EXTENSIONS.has(String(entry.ext || '').toLowerCase())
        ? String(entry.ext).toLowerCase() : (extFromUrl(url) || 'mp4');
    result.push({
      id,
      url,
      title: cleanText(entry.title).slice(0, 240)
        || linkFileName(url) || url,
      enabled: entry.enabled !== false,
      addedAt: Number(entry.addedAt) || Date.now(),
      ext,
      source: provider,
      pageUrl: cleanText(entry.pageUrl).slice(0, 2000),
      cover: cleanText(entry.cover).slice(0, 2000),
      author: cleanText(entry.author).slice(0, 200),
      authorId: cleanText(entry.authorId).slice(0, 120),
      description: cleanText(entry.description).slice(0, 1000),
      duration: Math.max(0, Math.round(Number(entry.duration) || 0))
    });
  }
  return result;
}

function mediaLinkPath(link) {
  if (link.mediaKind === 'remote') return safePathWithin(CACHE_DIR, `${link.id}.mp4`);
  const ext = MEDIA_EXTENSIONS.has(String(link.ext || '').toLowerCase())
    ? String(link.ext).toLowerCase() : 'mp4';
  return safePathWithin(MEDIA_DOWNLOAD_DIR, `${link.id}.${ext}`);
}

function playbackLink(id) {
  const saved = config.mediaLinks.find(link=>link.id===id);
  if (saved) return saved;
  const remote = playlist.find(item=>item.id===id && item.mediaKind==='remote');
  if (remote) return {...remote, source:remote.provider, enabled:true, ext:'mp4'};
}


function firstUrl(address) {
  if (!address || !Array.isArray(address.url_list)) return '';
  return address.url_list.find(url => typeof url === 'string' && url.startsWith('https://')) || '';
}

function heightDistance(rate) {
  const height = rate && rate.play_addr && rate.play_addr.height;
  return Math.abs((Number(height) || 0) - 720);
}

function extractUrls(video) {
  const urls = [];
  const add = address => {
    if (!address || !Array.isArray(address.url_list)) return;
    for (const url of address.url_list) {
      if (typeof url === 'string' && url.startsWith('https://')) urls.push(url);
    }
  };
  add(video.play_addr_h264);
  const rates = Array.isArray(video.bit_rate) ? video.bit_rate : [];
  rates.filter(rate => rate && !rate.is_h265 && !rate.is_bytevc1)
    .sort((first, second) => heightDistance(first) - heightDistance(second))
    .forEach(rate => add(rate.play_addr));
  add(video.play_addr);
  return [...new Set(urls)];
}

function mapItem(info, keyword) {
  if (!info) return null;
  const id = String(info.aweme_id || '');
  if (!/^\d{8,25}$/.test(id)) return null;
  const video = info.video || {};
  const durationMs = Number(video.duration) || 0;
  if (durationMs < 1000) return null;
  const urls = extractUrls(video);
  if (!urls.length) return null;
  const authorInfo = info.author_info || info.author || {};
  const tags = Array.isArray(info.text_extra)
    ? info.text_extra
      .map(tag => cleanText(tag && tag.hashtag_name))
      .filter(Boolean)
      .slice(0, 8)
    : [];
  return {
    id,
    title: cleanText(info.desc) || '未命名视频',
    cover: firstUrl(video.cover) || firstUrl(video.origin_cover) || '',
    duration: Math.round(durationMs / 1000),
    keyword,
    author: cleanText(authorInfo.nickname),
    authorId: cleanText(authorInfo.sec_uid || authorInfo.uid),
    tags,
    addedAt: Date.now(),
    urls
  };
}

function dedupeById(items) {
  const seen = new Set();
  return items.filter(item => {
    if (!item || seen.has(item.id)) return false;
    seen.add(item.id);
    return true;
  });
}

function matchesFilters(item) {
  const filters = config.filters || defaultFilters();
  const title = String((item && item.title) || '').toLowerCase();
  if (filters.excludeKeywords.some(word => title.includes(word.toLowerCase()))) return false;
  const minutes = (Number(item && item.duration) || 0) / 60;
  if (filters.minDuration > 0 && minutes < filters.minDuration) return false;
  if (filters.maxDuration > 0 && minutes > filters.maxDuration) return false;
  return true;
}

function isViewed(id, durationSec) {
  const totalMs = Math.max(0, Number(durationSec) || 0) * 1000;
  for (const entries of Object.values(progress)) {
    const entry = entries && entries[id];
    const positionMs = entry ? Number(entry.position) || 0 : 0;
    if (positionMs > 30000 || (totalMs > 0 && positionMs > totalMs * 0.5)) return true;
  }
  return false;
}

function isPlayedFor(item, deviceId) {
  if (!deviceId || !item || !item.playedAt || typeof item.playedAt !== 'object') {
    return false;
  }
  const playedAt = Number(item.playedAt[deviceId]) || 0;
  if (!playedAt) return false;
  const replayDays = smart ? smart.config.replayAfterDays : 90;
  return Date.now() - playedAt < replayDays * 86400000;
}

function isSkippedRecentlyFor(item, deviceId) {
  return smart ? smart.isSkippedRecently(item, deviceId) : false;
}

function publicItem(item, deviceId, basePrefix = '') {
  const entries = deviceId ? progress[deviceId] : null;
  const entry = entries && entries[item.id];
  const localCover = item.mediaKind === 'local' ? prefixPath(basePrefix, `/api/cover/${item.id}`) : '';
  return {
    id: item.id,
    title: item.title,
    cover: item.cover || localCover,
    duration: Number(item.duration) || 0,
    keyword: item.keyword || '',
    author: item.author || '',
    authorId: item.authorId || '',
    collectionId: item.collectionId || '',
    collectionTitle: item.collectionTitle || '',
    tags: Array.isArray(item.tags) ? item.tags.slice(0, 8) : [],
    addedAt: Number(item.addedAt) || 0,
    position: resumePosition(item.id, deviceId),
    updatedAt: entry ? Number(entry.updatedAt) || 0 : 0,
    playUrl: prefixPath(basePrefix, `/api/video/${item.id}`),
    verdict: publicVerdict(item.verdict),
    source: item.source || '',
    provider: item.provider || (/^\d+$/.test(item.id) ? 'douyin' : item.source || ''),
    pageUrl: item.pageUrl || '',
    mediaKind: item.mediaKind || '',
    mimeType: item.mimeType || '',
    size: Number(item.size) || 0,
    played: isPlayedFor(item, deviceId),
    completedAt: Number(item.playedAt?.[deviceId]) || 0,
    skipped: isSkippedRecentlyFor(item, deviceId),
    playedBy: Array.isArray(item.playedBy) ? item.playedBy.slice() : []
  };
}


function touchDevice(deviceId, body, request) {
  if (!deviceId) return;
  const now = Date.now();
  const existing = devices[deviceId] || {};
  const name = cleanText(body.deviceName).slice(0, 40)
    || existing.name || `电视 ${deviceId.slice(-4)}`;
  const model = cleanText(body.deviceModel).slice(0, 60)
    || existing.model || '';
  const appVersion = cleanText(body.appVersion).slice(0, 20)
    || existing.appVersion || '';
  const changed = !existing.id || existing.name !== name
    || existing.model !== model || existing.appVersion !== appVersion;
  devices[deviceId] = {
    id: deviceId,
    name,
    model,
    appVersion,
    firstSeen: Number(existing.firstSeen) || now,
    lastSeen: now,
    lastIp: request && request.socket
      ? cleanText(request.socket.remoteAddress).slice(0, 64) : existing.lastIp || ''
  };
  if (changed || now - (Number(existing.lastSeen) || 0) > 60000) {
    devicesDirty = true;
  }
}

function publicDevices() {
  const now = Date.now();
  return Object.values(devices)
    .map(device => {
      const state = tvStates.get(device.id);
      const online = Boolean(state && now - state.updatedAt <= TV_STATE_TTL_MS);
      return {
        id: device.id,
        name: device.name,
        model: device.model || '',
        appVersion: device.appVersion || '',
        firstSeen: Number(device.firstSeen) || 0,
        lastSeen: Number(device.lastSeen) || 0,
        lastIp: device.lastIp || '',
        online,
        state: state ? {
          id: state.id,
          title: state.title,
          playing: state.playing,
          position: state.position,
          duration: state.duration,
          sleepRemaining: state.sleepRemaining
        } : null
      };
    })
    .sort((first, second) => {
      if (first.online !== second.online) return first.online ? -1 : 1;
      return (second.lastSeen || 0) - (first.lastSeen || 0);
    });
}

function dayKey(timestamp = Date.now()) {
  const date = new Date(timestamp);
  const year = date.getFullYear();
  const month = String(date.getMonth() + 1).padStart(2, '0');
  const day = String(date.getDate()).padStart(2, '0');
  return `${year}-${month}-${day}`;
}

function recordWatch(deviceId, id, positionMs, durationMs, watchMs, title, fallbackDurationSec = 0) {
  if (!deviceId || !ITEM_ID_RE.test(String(id))) return;
  const now = Date.now();
  const key = dayKey(now);
  const entry = watch[deviceId] || (watch[deviceId] = {
    days: {}, items: {}, totalMs: 0
  });
  entry.days = entry.days && typeof entry.days === 'object' ? entry.days : {};
  entry.items = entry.items && typeof entry.items === 'object' ? entry.items : {};
  entry.totalMs = Math.max(0, Number(entry.totalMs) || 0);
  const day = entry.days[key] || (entry.days[key] = { ms: 0, items: {} });
  const item = entry.items[id] || (entry.items[id] = {
    title: cleanText(title, 200),
    duration: 0,
    ms: 0,
    lastAt: 0,
    completedAt: 0
  });
  if (title) item.title = cleanText(title, 200);
  const resolvedDurationMs = durationMs > 0
    ? Number(durationMs)
    : Math.max(0, Number(fallbackDurationSec) || 0) * 1000;
  const durationSec = resolvedDurationMs > 0 ? Math.round(resolvedDurationMs / 1000) : 0;
  if (durationSec > 0) item.duration = durationSec;
  const delta = Math.max(0, Math.min(60000, Math.round(Number(watchMs) || 0)));
  if (delta > 0) {
    day.ms = (Number(day.ms) || 0) + delta;
    day.items[id] = (Number(day.items[id]) || 0) + delta;
    entry.totalMs += delta;
    item.ms = (Number(item.ms) || 0) + delta;
    item.lastAt = now;
    watchDirty = true;
  }
  const completed = Boolean(resolvedDurationMs > 0 && positionMs >= resolvedDurationMs * 0.9);
  if (completed && !item.completedAt) {
    item.completedAt = now;
    watchDirty = true;
  }
  if (db && (delta > 0 || completed)) {
    try {
      db.recordWatchSession({
        deviceId,
        profileId: profileKey(deviceId),
        itemId: id,
        date: key,
        watchedMs: delta,
        positionMs,
        completed
      });
    } catch {}
  }
  const days = Object.keys(entry.days);
  if (days.length > 90) {
    days.sort();
    for (const old of days.slice(0, days.length - 90)) delete entry.days[old];
  }
  const items = Object.entries(entry.items)
    .sort((first, second) => (second[1].lastAt || 0) - (first[1].lastAt || 0));
  if (items.length > 300) {
    for (const [oldId] of items.slice(300)) delete entry.items[oldId];
  }
}

function watchSummary(deviceId) {
  const entry = watch[deviceId];
  if (!entry) return { todayMs: 0, totalMs: 0, days: [], items: [] };
  const days = [];
  const items = [];
  for (let offset = 6; offset >= 0; offset--) {
    const key = dayKey(Date.now() - offset * 86400000);
    const day = entry.days[key];
    days.push({ date: key, ms: day ? Number(day.ms) || 0 : 0 });
  }
  const list = Object.entries(entry.items || {})
    .map(([id, value]) => ({
      id,
      title: value.title || '',
      duration: Number(value.duration) || 0,
      ms: Number(value.ms) || 0,
      lastAt: Number(value.lastAt) || 0,
      completedAt: Number(value.completedAt) || 0
    }))
    .sort((first, second) => second.lastAt - first.lastAt)
    .slice(0, 20);
  return {
    todayMs: Number((entry.days[dayKey()] || {}).ms) || 0,
    totalMs: Number(entry.totalMs) || 0,
    days,
    items: list
  };
}

function weeklyReport(child, clear) {
  const days = Array.from({length:7}, (_,i)=>({
    date:dayKey(Date.now() - (6-i)*86400000), ms:0, stops:0
  }));
  const titles = new Map(), topics = new Map();
  const library = new Map(playlist.map(item=>[item.id,item]));
  for (const [device, entry] of Object.entries(watch)) {
    if (profileKey(device) !== child) continue;
    if (clear) {
      const date = dayKey();
      const ms = entry.days?.[date]?.ms || 0;
      watch[device] = {days:{[date]:{ms,items:{}}},items:{},totalMs:ms};
      continue;
    }
    for (const d of days) {
      const day = entry.days?.[d.date];
      if (!day) continue;
      d.ms += Number(day.ms) || 0;
      d.stops += Number(day.stops) || 0;
      for (const [id,ms] of Object.entries(day.items || {})) {
        const item = library.get(id) || {title:entry.items?.[id]?.title || '已移除节目'};
        const {series,topic} = catalog.describe(item);
        const name = series || item.title;
        titles.set(name,(titles.get(name)||0)+ms);
        topics.set(topic,(topics.get(topic)||0)+ms);
      }
    }
  }
  const sorted = map => [...map].sort((a,b)=>b[1]-a[1]);
  const signals = Object.values(config.catalog.signals[child] || {})
    .filter(signal=>dayKey(signal.at)>=days[0].date).sort((a,b)=>b.at-a.at);
  return {days, titles:sorted(titles), topics:sorted(topics), signals};
}

function deviceIdFrom(request) {
  const id = String(request.headers['x-device-id'] || '');
  return /^[A-Za-z0-9_-]{8,64}$/.test(id) ? id : '';
}

function resumePosition(id, deviceId) {
  if (!deviceId) return 0;
  const entries = progress[deviceId];
  const entry = entries && entries[id];
  const position = entry ? Number(entry.position) : 0;
  return Number.isFinite(position) && position > 0 ? Math.round(position) : 0;
}

function broadcastEvent(name, value) {
  const payload = `event: ${name}\ndata: ${JSON.stringify(value)}\n\n`;
  for (const response of eventClients) {
    if (response.tvDevice && value.deviceId && value.deviceId !== response.tvDevice) continue;
    try {
      response.write(payload);
    } catch {
      eventClients.delete(response);
    }
  }
}

function playlistChanged() {
  broadcastEvent('playlist', { count: playlist.length });
}

function rememberTvState(deviceId, body, request) {
  if (!deviceId) {
    throw new ApiError(400, 'device_required', '缺少设备标识');
  }
  touchDevice(deviceId, body, request);
  const id = String(body.id || '');
  const state = {
    deviceId,
    id: ITEM_ID_RE.test(id) ? id : '',
    title: cleanText(body.title).slice(0, 200),
    position: Math.max(0, Math.round(Number(body.position) || 0)),
    duration: Math.max(0, Math.round(Number(body.duration) || 0)),
    playing: Boolean(body.playing),
    sleepRemaining: Math.max(0, Math.round(Number(body.sleepRemaining) || 0)),
    updatedAt: Date.now()
  };
  tvStates.set(deviceId, state);
  for (const [key, entry] of tvStates) {
    if (Date.now() - entry.updatedAt > 5 * 60 * 1000) {
      tvStates.delete(key);
    }
  }
  return state;
}

function latestTvState() {
  let latest = null;
  for (const state of tvStates.values()) {
    if (Date.now() - state.updatedAt > TV_STATE_TTL_MS) continue;
    if (!latest || state.updatedAt > latest.updatedAt) latest = state;
  }
  return latest;
}

function userAgent() {
  return chromeVersion && chromeVersion['User-Agent']
    || 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 '
      + '(KHTML, like Gecko) Chrome/156.0.0.0 Safari/537.36';
}

async function readJson(file, fallback) {
  try {
    return JSON.parse(await fsp.readFile(file, 'utf8'));
  } catch {
    return fallback;
  }
}

const writes = new Map();
async function saveJson(file, value) {
  const text = JSON.stringify(value, null, 2);
  const pending = Promise.resolve(writes.get(file)).catch(()=>{}).then(async ()=>{
    await fsp.mkdir(path.dirname(file), { recursive: true });
    const temporary = `${file}.${crypto.randomUUID()}.tmp`;
    await fsp.writeFile(temporary, text, 'utf8');
    await fsp.rename(temporary, file);
  });
  writes.set(file,pending);
  try { await pending; } finally {
    if (writes.get(file) === pending) writes.delete(file);
  }
}

async function loadConfig() {
  const saved = db ? db.getJson('config', {}) : await readJson(CONFIG_FILE, {});
  config = {
    autoSearch: Array.isArray(saved.autoSearch) ? saved.autoSearch : [],
    playlistLimit: Math.max(10, Math.min(1000, Number(saved.playlistLimit) || PLAYLIST_LIMIT)),
    filters: normalizeFilters(saved.filters),
    dailyGoalMinutes: 0,
    dailyGoalPause: false,
    playback: normalizePlayback(saved.playback),
    extraTime: saved.extraTime || {},
    pairing: { required: false, keys: {}, ...saved.pairing },
    catalog: { decisions: {}, approvals: {}, series: [], signals: {}, levels: {}, ...saved.catalog },
    subscriptions: Array.isArray(saved.subscriptions) ? saved.subscriptions : [],
    schedule: normalizeSchedule(saved.schedule),
    mediaLinks: normalizeMediaLinks(saved.mediaLinks),
    mediaAutoSync: saved.mediaAutoSync === undefined
      ? true : Boolean(saved.mediaAutoSync),
    defaultKeywords: normalizeDefaultKeywords(saved.defaultKeywords)
  };
  if (PUBLIC_MODE) config.pairing.required = true;
  if (!Array.isArray(saved.autoSearch)) {
    config.autoSearch = [DEFAULT_KEYWORD,'儿童太空探索','自然观察纪录片 儿童',
      '小学科学实验','儿童历史故事','儿童创意手工','儿童经典动画故事'].map(keyword=>({
      keyword, intervalMinutes:360, maxItems:10, lastRun:0
    }));
  }
  config.autoSearch = config.autoSearch.filter(entry => entry && cleanText(entry.keyword))
    .map(entry => ({
      keyword: cleanText(entry.keyword),
      intervalMinutes: Math.max(1, Math.min(10080, Number(entry.intervalMinutes) || 60)),
      maxItems: Math.max(1, Math.min(100, Number(entry.maxItems) || 10)),
      lastRun: Number(entry.lastRun) || 0
    }));
  await saveConfig();
}

async function saveConfig() {
  if (db) {
    db.setJson('config', config);
    return;
  }
  await saveJson(CONFIG_FILE, config);
}

async function loadPlaylist() {
  const saved = db ? db.getJson('playlist', []) : await readJson(PLAYLIST_FILE, []);
  playlist = Array.isArray(saved)
    ? saved.filter(item => item && ITEM_ID_RE.test(String(item.id))) : [];
}

async function savePlaylist() {
  if (db) {
    db.syncPlaylistItems(playlist, catalog.describe);
    return;
  }
  await saveJson(PLAYLIST_FILE, playlist);
}

async function loadProgress() {
  const saved = db ? db.getJson('progress', {}) : await readJson(PROGRESS_FILE, {});
  progress = saved && typeof saved === 'object' && !Array.isArray(saved) ? saved : {};
}

async function saveProgress() {
  if (db) {
    db.setJson('progress', progress);
    return;
  }
  await saveJson(PROGRESS_FILE, progress);
}

async function loadDevices() {
  const saved = db ? db.getJson('devices', {}) : await readJson(DEVICES_FILE, {});
  devices = saved && typeof saved === 'object' && !Array.isArray(saved) ? saved : {};
}

async function saveDevices() {
  devicesDirty = false;
  if (db) {
    db.setJson('devices', devices);
    return;
  }
  await saveJson(DEVICES_FILE, devices);
}

async function loadWatch() {
  const saved = db ? db.getJson('watch', {}) : await readJson(WATCH_FILE, {});
  watch = saved && typeof saved === 'object' && !Array.isArray(saved) ? saved : {};
  let healed = false;
  for (const entry of Object.values(watch)) {
    if (entry && entry.items && typeof entry.items === 'object') {
      for (const info of Object.values(entry.items)) {
        if (info && Number(info.duration) > 86400) {
          info.duration = normalizeDurationSec(info.duration);
          healed = true;
        }
      }
    }
  }
  if (healed) await saveWatch();
}

async function saveWatch() {
  watchDirty = false;
  if (db) {
    db.setJson('watch', watch);
    return;
  }
  await saveJson(WATCH_FILE, watch);
}

function recordProgress(deviceId, id, position) {
  if (!deviceId || !ITEM_ID_RE.test(String(id))) {
    throw new ApiError(400, 'invalid_progress', '进度参数无效');
  }
  if (!Number.isFinite(position) || position < 0 || position > 7 * 24 * 3600 * 1000) {
    throw new ApiError(400, 'invalid_progress', '播放位置无效');
  }
  const entries = progress[deviceId] || (progress[deviceId] = {});
  entries[id] = { position: Math.round(position), updatedAt: Date.now() };
  const ids = Object.keys(entries);
  if (ids.length > PROGRESS_PER_DEVICE) {
    ids.sort((first, second) =>
      (entries[second].updatedAt || 0) - (entries[first].updatedAt || 0));
    for (const key of ids.slice(PROGRESS_PER_DEVICE)) delete entries[key];
  }
}

async function pruneCrashReports() {
  let names;
  try {
    names = await fsp.readdir(CRASH_DIR);
  } catch {
    return;
  }
  names = names.filter(name => name.endsWith('.json')).sort();
  const extra = Math.max(0, names.length - MAX_CRASH_REPORTS);
  for (const name of names.slice(0, extra)) {
    await fsp.unlink(path.join(CRASH_DIR, name)).catch(() => {});
  }
}

function trimPlaylist() {
  const limit = Math.max(10, Math.min(1000, Number(config.playlistLimit) || PLAYLIST_LIMIT));
  if (playlist.length <= limit) return;
  const media = playlist.filter(isMediaItem);
  const normal = playlist.filter(item => !isMediaItem(item));
  const keepNormal = Math.max(0, limit - media.length);
  const keptNormal = keepNormal > 0
    ? normal.slice(Math.max(0, normal.length - keepNormal)) : [];
  const keepIds = new Set(
    [...media, ...keptNormal].map(item => item.id));
  for (let index = playlist.length - 1; index >= 0; index -= 1) {
    if (!keepIds.has(playlist[index].id)) playlist.splice(index, 1);
  }
}

function addItems(items) {
  let added = 0;
  for (const item of items) {
    if (!item || !ITEM_ID_RE.test(String(item.id))) continue;
    if (playlist.some(existing => existing.id === item.id)) continue;
    playlist.push({ ...item, addedAt: Date.now() });
    added++;
  }
  trimPlaylist();
  return added;
}

function localMediaItem(entry) {
  return {
    id: entry.id,
    title: entry.title || entry.name,
    cover: '',
    duration: Math.round(entry.duration || 0),
    keyword: '媒体库',
    author: '',
    authorId: '',
    tags: [],
    addedAt: Number(entry.addedAt) || Date.now(),
    source: 'local',
    mediaKind: 'local',
    path: entry.rel,
    fileName: entry.name,
    ext: entry.ext,
    size: entry.size,
    mimeType: MEDIA_MIME[entry.ext] || 'video/mp4'
  };
}

function linkMediaItem(link, size, duration) {
  return {
    id: link.id,
    description: link.description || '',
    title: link.title,
    cover: link.cover || '',
    duration: Math.round(duration || link.duration || 0),
    keyword: link.source === 'archive' ? 'Archive'
      : link.source === 'youtube' ? 'YouTube'
        : link.source === 'bilibili' ? 'B站'
          : '媒体链接',
    author: link.author || '',
    authorId: link.authorId || '',
    tags: [],
    addedAt: Number(link.addedAt) || Date.now(),
    source: link.source || 'link',
    mediaKind: 'link',
    url: link.url,
    pageUrl: link.pageUrl || link.url,
    ext: link.ext || 'mp4',
    size: Number(size) || 0,
    mimeType: MEDIA_MIME[link.ext] || 'video/mp4'
  };
}

async function probeWithFfprobe(file) {
  if (ffprobeAvailable === false) return 0;
  try {
    const { stdout } = await execFileAsync(FFPROBE_PATH, [
      '-v', 'error',
      '-show_entries', 'format=duration',
      '-of', 'default=nw=1:nk=1',
      file
    ], { timeout: 8000, windowsHide: true });
    ffprobeAvailable = true;
    const value = Number(String(stdout).trim());
    return Number.isFinite(value) && value > 0 ? Math.round(value) : 0;
  } catch {
    ffprobeAvailable = false;
    return 0;
  }
}

async function probeMp4Duration(file) {
  let handle;
  try {
    handle = await fsp.open(file, 'r');
    const size = (await handle.stat()).size;
    const length = Math.min(size, 4 * 1024 * 1024);
    if (length < 24) return 0;
    const buffer = Buffer.alloc(length);
    await handle.read(buffer, 0, length, 0);
    const index = buffer.indexOf('mvhd');
    if (index < 0) return 0;
    const version = buffer[index + 4];
    if (version === 1) {
      if (index + 36 > buffer.length) return 0;
      const timescale = buffer.readUInt32BE(index + 24);
      const duration = Number(buffer.readBigUInt64BE(index + 28));
      return timescale > 0 ? duration / timescale : 0;
    }
    if (index + 24 > buffer.length) return 0;
    const timescale = buffer.readUInt32BE(index + 16);
    const duration = buffer.readUInt32BE(index + 20);
    return timescale > 0 ? duration / timescale : 0;
  } catch {
    return 0;
  } finally {
    if (handle) await handle.close().catch(() => {});
  }
}

async function probeMediaDuration(file, ext, stat) {
  const key = `${file}|${Math.round(stat.mtimeMs)}|${stat.size}`;
  if (mediaDurationCache.has(key)) return mediaDurationCache.get(key);
  let duration = 0;
  if (ffprobeAvailable !== false) duration = await probeWithFfprobe(file);
  if (!duration && ['mp4', 'm4v', 'mov'].includes(ext)) {
    duration = await probeMp4Duration(file);
  }
  const rounded = Math.max(0, Math.round(duration || 0));
  mediaDurationCache.set(key, rounded);
  if (mediaDurationCache.size > 2000) {
    const first = mediaDurationCache.keys().next().value;
    mediaDurationCache.delete(first);
  }
  return rounded;
}

async function scanMediaDirectory() {
  const files = [];
  async function walk(dir, depth) {
    if (depth > 8 || files.length >= 2000) return;
    let entries;
    try {
      entries = await fsp.readdir(dir, { withFileTypes: true });
    } catch {
      return;
    }
    for (const entry of entries) {
      if (entry.name.startsWith('.')) continue;
      const full = path.join(dir, entry.name);
      if (entry.isDirectory()) {
        if (path.resolve(full) === path.resolve(MEDIA_DOWNLOAD_DIR)) continue;
        await walk(full, depth + 1);
      } else if (entry.isFile()) {
        const ext = path.extname(entry.name).slice(1).toLowerCase();
        if (!MEDIA_EXTENSIONS.has(ext)) continue;
        const stat = await fsp.stat(full).catch(() => null);
        if (!stat || !stat.isFile() || !stat.size) continue;
        const rel = path.relative(MEDIA_DIR, full).split(path.sep).join('/');
        files.push({
          id: mediaIdFor('local', rel),
          full,
          rel,
          ext,
          name: path.basename(rel),
          title: path.basename(rel, path.extname(rel)) || path.basename(rel),
          size: stat.size,
          mtimeMs: Math.round(stat.mtimeMs),
          addedAt: Math.round(stat.mtimeMs) || Date.now()
        });
        if (files.length >= 2000) break;
      }
    }
  }
  await walk(MEDIA_DIR, 0);
  files.sort((first, second) => first.rel.localeCompare(second.rel, 'zh-CN'));
  for (const entry of files) {
    entry.duration = await probeMediaDuration(entry.full, entry.ext, entry);
  }
  return files;
}

async function syncMedia(options = {}) {
  if (mediaSyncRunning) return { ok: true, skipped: true };
  mediaSyncRunning = true;
  try {
    const force = Boolean(options.force);
    if (!force && !config.mediaAutoSync) {
      return { ok: true, skipped: true, disabled: true };
    }
    const files = await scanMediaDirectory();
    mediaScanError = '';
    lastMediaScanAt = Date.now();
    mediaFilesIndex.clear();
    for (const entry of files) mediaFilesIndex.set(entry.id, entry);
    const byId = new Map(files.map(entry => [entry.id, entry]));
    let added = 0;
    let removed = 0;
    let updated = 0;

    for (let index = playlist.length - 1; index >= 0; index -= 1) {
      const item = playlist[index];
      if (item && item.mediaKind === 'local' && !byId.has(item.id)) {
        playlist.splice(index, 1);
        removed += 1;
      }
    }

    for (const entry of files) {
      const existing = playlist.find(item => item.id === entry.id);
      const item = localMediaItem(entry);
      if (!existing) {
        playlist.push(item);
        added += 1;
        continue;
      }
      let changed = false;
      for (const key of ['title', 'path', 'fileName', 'ext', 'size', 'mimeType']) {
        if (existing[key] !== item[key]) {
          existing[key] = item[key];
          changed = true;
        }
      }
      if (entry.duration > 0 && Number(existing.duration) !== entry.duration) {
        existing.duration = entry.duration;
        changed = true;
      }
      if (changed) updated += 1;
    }

    const enabledLinks = config.mediaLinks.filter(link => link.enabled);
    const linkIds = new Set(enabledLinks.map(link => link.id));
    for (let index = playlist.length - 1; index >= 0; index -= 1) {
      const item = playlist[index];
      if (item && item.mediaKind === 'link' && !linkIds.has(item.id)) {
        playlist.splice(index, 1);
        removed += 1;
      }
    }
    for (const link of enabledLinks) {
      const file = mediaLinkPath(link);
      const stat = await fsp.stat(file).catch(() => null);
      const size = stat && stat.size > 0 ? stat.size : 0;
      const existing = playlist.find(item => item.id === link.id);
      if (!existing) {
        playlist.push(linkMediaItem(link, size));
        added += 1;
      } else {
        let changed = false;
        if (existing.title !== link.title) {
          delete existing.verdict;
          existing.title = link.title;
          changed = true;
        }
        if (existing.url !== link.url) {
          existing.url = link.url;
          changed = true;
        }
        if (existing.ext !== link.ext) {
          existing.ext = link.ext;
          changed = true;
        }
        if (size && Number(existing.size) !== size) {
          existing.size = size;
          changed = true;
        }
        if (changed) updated += 1;
      }
    }

    if (added || removed || updated) {
      trimPlaylist();
      await savePlaylist();
      playlistChanged();
    }
    return {
      ok: true,
      added,
      removed,
      updated,
      files: files.length,
      links: enabledLinks.length,
      folder: MEDIA_DIR
    };
  } catch (error) {
    mediaScanError = error.message;
    throw error;
  } finally {
    mediaSyncRunning = false;
  }
}

function startMediaSyncLoop() {
  const run = () => syncMedia().catch(error => {
    console.warn(`Media sync failed: ${error.message}`);
  });
  serverTimers.push(setTimeout(run, 1500).unref());
  serverTimers.push(setInterval(run, MEDIA_SCAN_INTERVAL_MS).unref());
}

async function ensureMediaFile(id) {
  if (!MEDIA_ID_RE.test(String(id))) {
    throw new ApiError(400, 'invalid_id', '无效的媒体 ID');
  }
  if (id.startsWith('local-')) {
    const item = playlist.find(entry =>
      entry.id === id && entry.mediaKind === 'local');
    if (!item) {
      throw new ApiError(404, 'item_not_found', '本地视频不在媒体库中');
    }
    const file = path.resolve(MEDIA_DIR, item.path || '');
    if (file !== MEDIA_DIR && !file.startsWith(MEDIA_DIR + path.sep)) {
      throw new ApiError(403, 'forbidden', '媒体路径无效');
    }
    const stat = await fsp.stat(file).catch(() => null);
    if (!stat || !stat.isFile() || !stat.size) {
      throw new ApiError(404, 'file_missing', '本地视频文件不存在');
    }
    return file;
  }
  throw new ApiError(404, 'not_local', '不是本地视频');
}

function mediaStatus() {
  const files = [...mediaFilesIndex.values()].map(entry => {
    const item = playlist.find(candidate => candidate.id === entry.id);
    return {
      id: entry.id,
      name: entry.name,
      title: item ? item.title : entry.title,
      path: entry.rel,
      ext: entry.ext,
      size: Number(item && item.size) || entry.size,
      duration: item ? Number(item.duration) || 0 : entry.duration || 0,
      mimeType: MEDIA_MIME[entry.ext] || '',
      inQueue: Boolean(item)
    };
  }).sort((first, second) => first.path.localeCompare(second.path, 'zh-CN'));
  const links = config.mediaLinks.map(link => {
    const state = mediaLinkState.get(link.id) || {};
    const file = mediaLinkPath(link);
    let size = 0;
    try {
      size = fs.statSync(file).size;
    } catch {}
    const item = playlist.find(candidate => candidate.id === link.id);
    return {
      ...link,
      status: state.status || (size > 0 ? 'ready' : 'pending'),
      size: Number(state.size) || size,
      total: Number(state.total) || 0,
      error: state.error || '',
      inQueue: Boolean(item)
    };
  });
  return {
    ok: true,
    folder: MEDIA_DIR,
    autoSync: Boolean(config.mediaAutoSync),
    lastScanAt: lastMediaScanAt,
    scanError: mediaScanError,
    files,
    links
  };
}

async function smartReview(items, deviceId, source) {
  if (!smart || !smart.config.enabled) {
    return { items, allowed: items, result: null };
  }
  const result = await smart.classify(items, { source, deviceId });
  const byId = new Map(items.map(item => [item.id, item]));
  const annotated = items.map(item => {
    const verdict = result.verdicts.get(item.id);
    return verdict ? { ...item, verdict } : item;
  });
  const allowed = result.allowed
    .map(verdict => {
      const item = byId.get(verdict.id);
      return item ? { ...item, verdict } : null;
    })
    .filter(Boolean);
  return { items: annotated, allowed, result };
}

function withPageLock(action) {
  const run = pageChain.then(action, action);
  pageChain = run.catch(() => {});
  return run;
}

class CDP {
  constructor(url) {
    this.url = url;
    this.ws = null;
    this.nextId = 1;
    this.pending = new Map();
    this.listeners = new Map();
    this.closed = false;
  }

  isOpen() {
    return !this.closed && this.ws && this.ws.readyState === 1;
  }

  connect() {
    return new Promise((resolve, reject) => {
      const socket = new WebSocket(this.url);
      this.ws = socket;
      const timer = setTimeout(() => {
        try { socket.close(); } catch {}
        reject(new Error('CDP connection timeout'));
      }, 10000);
      socket.onopen = () => {
        clearTimeout(timer);
        resolve();
      };
      socket.onerror = () => {
        clearTimeout(timer);
        reject(new Error('CDP WebSocket error'));
      };
      socket.onclose = () => {
        this.closed = true;
        clearTimeout(timer);
        for (const pending of this.pending.values()) {
          clearTimeout(pending.timer);
          pending.reject(new Error('CDP connection closed'));
        }
        this.pending.clear();
        const handlers = this.listeners.get('close');
        if (handlers) for (const handler of handlers) handler();
      };
      socket.onmessage = event => this.onMessage(event.data);
    });
  }

  onMessage(data) {
    let message;
    try {
      message = JSON.parse(data);
    } catch {
      return;
    }
    if (message.id) {
      const pending = this.pending.get(message.id);
      if (!pending) return;
      this.pending.delete(message.id);
      clearTimeout(pending.timer);
      if (message.error) {
        pending.reject(new Error(`${message.error.message} (${message.error.code})`));
      } else {
        pending.resolve(message.result);
      }
      return;
    }
    const handlers = this.listeners.get(message.method);
    if (handlers) {
      for (const handler of handlers) {
        try {
          handler(message.params);
        } catch (error) {
          console.warn('CDP event handler failed:', error.message);
        }
      }
    }
  }

  send(method, params = {}) {
    if (!this.isOpen()) return Promise.reject(new Error('CDP is not open'));
    const id = this.nextId++;
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        this.pending.delete(id);
        reject(new Error(`${method} timed out`));
      }, 30000);
      this.pending.set(id, { resolve, reject, timer });
      this.ws.send(JSON.stringify({ id, method, params }));
    });
  }

  on(event, handler) {
    let handlers = this.listeners.get(event);
    if (!handlers) {
      handlers = new Set();
      this.listeners.set(event, handlers);
    }
    handlers.add(handler);
    return () => handlers.delete(handler);
  }

  close() {
    try {
      this.ws.close();
    } catch {}
  }
}

async function httpJson(url, options) {
  const response = await fetch(url, options);
  if (!response.ok) throw new Error(`${url} returned HTTP ${response.status}`);
  return response.json();
}

async function chromeAlive() {
  try {
    chromeVersion = await httpJson(`http://127.0.0.1:${CHROME_PORT}/json/version`);
    return true;
  } catch {
    return false;
  }
}

let chromeStarting = null;

async function ensureChrome() {
  if (await chromeAlive()) return;
  if (chromeStarting) return chromeStarting;
  chromeStarting = (async () => {
    if (await chromeAlive()) return;
    if (!fs.existsSync(CHROME_PATH)) {
      throw new ApiError(500, 'chrome_missing', `找不到 Chrome: ${CHROME_PATH}`);
    }
    await fsp.mkdir(PROFILE_DIR, { recursive: true });
    chromeProcess = spawn(CHROME_PATH, [
      `--remote-debugging-port=${CHROME_PORT}`,
      `--user-data-dir=${PROFILE_DIR}`,
      '--no-first-run',
      '--no-default-browser-check',
      '--disable-extensions',
      '--disable-sync',
      '--disable-background-networking',
      '--window-size=1280,900',
      '--lang=zh-CN',
      'about:blank'
    ], { stdio: 'ignore' });
    chromeProcess.on('exit', () => {
      chromeProcess = null;
      page = null;
      detailPage = null;
    });
    const deadline = Date.now() + 20000;
    while (Date.now() < deadline) {
      if (await chromeAlive()) return;
      await delay(300);
    }
    throw new ApiError(500, 'chrome_start_failed', 'Chrome 启动超时');
  })().finally(() => { chromeStarting = null; });
  return chromeStarting;
}

async function getPage() {
  await ensureChrome();
  if (page && page.isOpen()) return page;
  if (pageConnecting) return pageConnecting;
  pageConnecting = openAutomationPage();
  try {
    page = await pageConnecting;
    return page;
  } finally {
    pageConnecting = null;
  }
}

async function openAutomationPage() {
    const target = await httpJson(`http://127.0.0.1:${CHROME_PORT}/json/new?about:blank`, {
      method: 'PUT'
    });
    const connection = new CDP(target.webSocketDebuggerUrl);
    await connection.connect();
    connection.on('close', () => {
      if (page === connection) page = null;
    });
    await connection.send('Network.enable', {
      maxTotalBufferSize: 100 * 1024 * 1024,
      maxResourceBufferSize: 50 * 1024 * 1024
    });
    await connection.send('Page.enable');
    await connection.send('Runtime.enable');
    await connection.send('Network.setBlockedURLs', {
      urls:['*://*.douyinvod.com/*', '*://*.douyin.com/aweme/v1/play/*']
    });
    return connection;
}

let detailPage;
let detailChain = Promise.resolve();
function withDetailPage(action) {
  const task = detailChain.then(async () => {
    if (!detailPage?.isOpen()) {
      await ensureChrome();
      detailPage = await openAutomationPage();
    }
    return action(detailPage);
  });
  detailChain = task.catch(()=>{});
  return task;
}

function waitForResponse(cdp, pattern, timeoutMs) {
  return new Promise((resolve, reject) => {
    let requestId = null;
    let settled = false;
    const offResponse = cdp.on('Network.responseReceived', params => {
      if (settled || requestId || !params.response.url.includes(pattern)
          || params.response.status !== 200) {
        return;
      }
      requestId = params.requestId;
    });
    const offFinished = cdp.on('Network.loadingFinished', params => {
      if (settled || params.requestId !== requestId) return;
      settled = true;
      cleanup();
      resolve({ requestId });
    });
    const offFailed = cdp.on('Network.loadingFailed', params => {
      if (settled || params.requestId !== requestId) return;
      settled = true;
      cleanup();
      reject(new Error(`Request failed: ${params.errorText}`));
    });
    const timer = setTimeout(() => {
      if (settled) return;
      settled = true;
      cleanup();
      reject(new Error('等待抖音响应超时'));
    }, timeoutMs);
    const cleanup = () => {
      clearTimeout(timer);
      offResponse();
      offFinished();
      offFailed();
    };
  });
}

async function getResponseBody(cdp, requestId) {
  let lastError;
  for (let attempt = 0; attempt < 10; attempt++) {
    try {
      return await cdp.send('Network.getResponseBody', { requestId });
    } catch (error) {
      lastError = error;
      await delay(200);
    }
  }
  throw lastError;
}

function responseBodyText(body) {
  return body.base64Encoded
    ? Buffer.from(body.body, 'base64').toString('utf8')
    : body.body;
}

async function getDouyinCookies() {
  const cdp = await getPage();
  const result = await cdp.send('Network.getCookies', { urls: ['https://www.douyin.com'] });
  return result.cookies || [];
}

async function getSourceBrowserCookies(provider) {
  const cdp = await getPage();
  const domain = provider === 'youtube'
    ? 'https://www.youtube.com' : 'https://www.bilibili.com';
  const result = await cdp.send('Network.getCookies', { urls: [domain] });
  return result.cookies || [];
}

async function openSourceLogin(provider) {
  if (provider !== 'youtube' && provider !== 'bilibili') {
    throw new ApiError(400, 'invalid_provider', '该平台不支持浏览器登录');
  }
  if (!sources) {
    throw new ApiError(503, 'sources_unavailable', '片源模块未启动');
  }
  const loginUrl = sources.loginUrl(provider);
  await withPageLock(async () => {
    const cdp = await getPage();
    await cdp.send('Page.navigate', { url: loginUrl });
  });
  return { ok: true, provider, url: loginUrl };
}

async function isLoggedIn() {
  const cookies = await getDouyinCookies();
  return cookies.some(cookie => cookie.name === 'sessionid' || cookie.name === 'sessionid_ss');
}

async function extractDomItems(cdp, keyword) {
  const expression = `Array.from(document.querySelectorAll('a[href]'))
    .map(a => ({href: a.href, text: (a.innerText || '').trim()}))
    .filter(item => /\\/video\\/\\d{8,25}/.test(item.href)).slice(0, 30)`;
  const result = await cdp.send('Runtime.evaluate', { expression, returnByValue: true });
  const values = result.result && Array.isArray(result.result.value) ? result.result.value : [];
  const items = [];
  for (const value of values) {
    const match = /\/video\/(\d{8,25})/.exec(value.href || '');
    if (!match) continue;
    items.push({
      id: match[1],
      title: cleanText(value.text) || '未命名视频',
      cover: '',
      duration: 0,
      keyword,
      addedAt: Date.now(),
      urls: []
    });
  }
  return dedupeById(items);
}

async function searchDouyin(keyword) {
  const clean = cleanText(keyword);
  if (!clean) throw new ApiError(400, 'keyword_required', '请输入搜索关键词');
  return withPageLock(async () => {
    const cdp = await getPage();
    let lastError = null;
    for (let attempt = 0; attempt < 2; attempt++) {
      try {
        return await searchDouyinOnce(cdp, clean);
      } catch (error) {
        lastError = error;
        // Login and parameter errors will not recover on retry.
        if (error instanceof ApiError && error.status < 500) throw error;
        if (attempt === 0) {
          console.warn(`Search retry for "${clean}": ${error.message}`);
          await delay(600);
        }
      }
    }
    throw lastError;
  });
}

async function searchDouyinOnce(cdp, clean) {
  await cdp.send('Page.navigate', { url: 'about:blank' });
  await delay(200);
  const address = `https://www.douyin.com/search/${encodeURIComponent(clean)}?type=video`;
  const [response] = await Promise.all([
    waitForResponse(cdp, '/aweme/v1/web/search/item/', 25000),
    cdp.send('Page.navigate', { url: address })
  ]);
  const body = await getResponseBody(cdp, response.requestId);
  let json;
  try {
    json = JSON.parse(responseBodyText(body));
  } catch {
    throw new ApiError(502, 'bad_search_response', '抖音搜索响应不是有效 JSON');
  }
  if (json.status_code === 2483 || /登录/.test(json.status_msg || '')) {
    throw new ApiError(401, 'login_required', '抖音登录已失效，请重新登录');
  }
  if (json.status_code !== 0) {
    throw new ApiError(502, 'douyin_error',
      json.status_msg || `抖音搜索返回错误 ${json.status_code}`);
  }
  const items = [];
  const data = Array.isArray(json.data) ? json.data : [];
  for (const entry of data) {
    const info = entry && entry.aweme_info ? entry.aweme_info : entry;
    const item = mapItem(info, clean);
    if (item) items.push(item);
  }
  if (!items.length) items.push(...await extractDomItems(cdp, clean));
  return dedupeById(items).filter(matchesFilters);
}

async function resolveDetail(id) {
  if (!/^\d{8,25}$/.test(String(id))) {
    throw new ApiError(400, 'invalid_id', '无效的视频 ID');
  }
  const cached = detailCache.get(id);
  if (cached && cached.expires > Date.now()) return cached.value;
  const pending = pendingDetails.get(id);
  if (pending) return pending;
  const task = withDetailPage(async cdp => {
    const current = await cdp.send('Runtime.evaluate', {
      expression: 'location.href',
      returnByValue: true
    });
    if (!String(current.result.value || '').startsWith('https://www.douyin.com/')) {
      await cdp.send('Page.navigate', { url: 'https://www.douyin.com/' });
      await delay(1200);
    }
    try {
      const expression = `fetch('/aweme/v1/web/aweme/detail/?aweme_id=${id}'
        + '&device_platform=webapp&aid=6383&channel=channel_pc_web',
        {credentials: 'include', signal: AbortSignal.timeout(6000)}).then(response => response.text())`;
      const result = await cdp.send('Runtime.evaluate', {
        expression,
        awaitPromise: true,
        returnByValue: true
      });
      const info = JSON.parse(result.result.value).aweme_detail;
      const urls = extractUrls(info?.video || {});
      if (String(info?.aweme_id) === id && urls.length) return {info, urls};
    } catch {
      // Some sessions only return metadata during navigation.
    }
    const [response] = await Promise.all([
      waitForResponse(cdp, '/aweme/v1/web/aweme/detail/', 35000),
      cdp.send('Page.navigate', { url: `https://www.douyin.com/video/${id}` })
    ]);
    const body = await getResponseBody(cdp, response.requestId);
    const json = JSON.parse(responseBodyText(body));
    if (json.status_code !== 0 || String(json.aweme_detail?.aweme_id) !== id) {
      throw new ApiError(502, 'detail_error', json.status_msg || '视频详情返回错误');
    }
    return { info: json.aweme_detail, urls: extractUrls(json.aweme_detail.video || {}) };
  });
  pendingDetails.set(id, task);
  try {
    const value = await task;
    detailCache.set(id, { value, expires: Date.now() + DETAIL_TTL_MS });
    return value;
  } finally {
    pendingDetails.delete(id);
  }
}

async function savedDouyinUrl(id) {
  const detail = detailCache.get(id);
  const saved = playlist.find(item=>item.id===id)?.urls;
  const urls = detail?.expires > Date.now() ? detail.value.urls : saved;
  const cdn = /^https:\/\/[\w.-]+\.douyinvod\.com\//i;
  const play = /^https:\/\/www\.douyin\.com\/aweme\/v1\/play\//i;
  const addresses = [urls?.find(url=>cdn.test(url)),
    ...(saved || []).filter(url=>play.test(url)).slice(0,2)].filter(Boolean);
  if (!addresses.length) return '';
  const controller = new AbortController();
  try {
    return await Promise.any(addresses.map(async address => {
      const response = await safeFetch(
        address,
        {
          headers: { Range: 'bytes=0-1', Referer: 'https://www.douyin.com/' },
          signal: AbortSignal.any([controller.signal, AbortSignal.timeout(10000)])
        },
        { allowPrivate: process.env.ALLOW_PRIVATE_MEDIA_URLS === '1' }
      );
      await response.body?.cancel();
      if (response.ok && cdn.test(response.url) &&
          /^video\//i.test(response.headers.get('content-type'))) return response.url;
      throw new Error('Expired video URL');
    }));
  } catch {
    if (detailCache.get(id) === detail) detailCache.delete(id);
    return '';
  } finally {
    controller.abort();
  }
}

async function directDouyinUrl(id) {
  return await savedDouyinUrl(id) || (await resolveDetail(id)).urls[0];
}

async function fetchWithRedirects(address, headers, count = 0, signal, method = 'GET') {
  return safeFetch(
    address,
    { method, headers, signal },
    {
      allowPrivate: process.env.ALLOW_PRIVATE_MEDIA_URLS === '1',
      maxRedirects: 5,
      onRedirect: (nextUrl, nextHeaders) => {
        if (!isDouyinOrigin(nextUrl)) delete nextHeaders.Cookie;
        return nextHeaders;
      }
    }
  );
}

function isDouyinOrigin(url) {
  return url.protocol === 'https:' && /(^|\.)douyin\.com$/i.test(url.hostname);
}

// Fragmented MP4 can be muxed into a non-seekable pipe without intermediate files.
async function muxTracks(tracks, response, signal, referer) {
  const allowPrivate = process.env.ALLOW_PRIVATE_MEDIA_URLS === '1';
  for (const track of tracks) {
    await assertSafeUrl(track.url, { allowPrivate });
  }
  return ffmpegSemaphore.run(async () => {
    const args = ['-nostdin', '-loglevel', 'error', '-xerror',
      '-probesize', '512k', '-analyzeduration', '1000000'];
    const proxy = systemProxy();
    for (const track of tracks) {
      if (proxy) args.push('-http_proxy', proxy);
      args.push('-rw_timeout', '20000000', '-user_agent', track.http_headers?.['User-Agent'] || userAgent());
      if (referer) args.push('-referer', referer);
      args.push('-i', track.url);
    }
    if (tracks.length > 1) args.push('-map', '0:v:0', '-map', '1:a:0');
    else args.push('-map', '0');
    args.push('-c', 'copy', '-flush_packets', '1',
      '-movflags', 'frag_keyframe+empty_moov+default_base_moof', '-f', 'mp4', 'pipe:1');
    const child = spawn(sources.tools.ffmpeg || 'ffmpeg', args, {
      windowsHide: true, stdio: ['ignore', 'pipe', 'ignore'], signal
    });
    const done = new Promise((resolve, reject) => {
      child.once('error', reject);
      child.once('close', code => code === 0 ? resolve() :
        reject(new ApiError(502, 'mux_failed', '音视频合并失败')));
    });
    response.setHeader('Content-Type', 'video/mp4');
    response.setHeader('Accept-Ranges', 'none');
    try {
      await Promise.all([done, pipeline(child.stdout, response, { end: false, signal })]);
      response.end();
    } finally {
      if (child.exitCode === null) child.kill();
    }
  });
}

async function relayVideo(id, request, response, candidate) {
  const controller = new AbortController();
  const signal = controller.signal;
  response.once('close', () => controller.abort());
  response.setHeader('Cache-Control', 'private, no-store');
  const link = playbackLink(id) || (candidate?.mediaKind === 'remote' &&
    { ...candidate, source: candidate.provider, enabled: true });
  const headers = { 'User-Agent': userAgent(), 'Accept-Encoding': 'identity' };
  if (request.headers.range) headers.Range = request.headers.range;
  let address;
  if (/^\d{8,25}$/.test(id)) {
    address = await directDouyinUrl(id);
    headers.Referer = 'https://www.douyin.com/';
    if (isDouyinOrigin(new URL(address))) {
      headers.Cookie = (await getDouyinCookies()).map(c => `${c.name}=${c.value}`).join('; ');
    }
  } else if (!link?.enabled) {
    throw new ApiError(404, 'item_not_found', '链接已停用');
  } else if (['bilibili', 'youtube'].includes(link.source)) {
    if (link.source === 'bilibili') {
      headers.Referer = 'https://www.bilibili.com/';
      address = await sources.biliPlayback(link.url).catch(() => '');
    }
    if (!address) {
      if (request.method === 'HEAD') {
        response.writeHead(200, { 'Content-Type': 'video/mp4', 'Accept-Ranges': 'none' });
        response.end();
        return;
      }
      const tracks = await sources.playbackTracks(link, signal);
      if (tracks.length === 2 || link.source === 'youtube') {
        return muxTracks(tracks, response, signal, headers.Referer);
      }
      address = tracks[0].url;
      headers['User-Agent'] = tracks[0].http_headers?.['User-Agent'] || userAgent();
    }
  } else address = link.url;
  let upstream = await fetchWithRedirects(
    address,
    headers,
    0,
    signal,
    request.method === 'HEAD' ? 'HEAD' : 'GET'
  );
  if (request.method === 'HEAD' && upstream.status === 405) {
    await upstream.body?.cancel().catch(() => {});
    upstream = await fetchWithRedirects(
      address,
      { ...headers, Range: headers.Range || 'bytes=0-0' },
      0,
      signal,
      'GET'
    );
  }
  const type = upstream.headers.get('content-type') || '';
  if (![200, 206].includes(upstream.status) || !/^(video\/|(?:application|binary)\/octet-stream)/i.test(type)) {
    await upstream.body?.cancel().catch(() => {});
    throw new ApiError(upstream.status === 416 ? 416 : 502, 'stream_failed', '视频源不可用');
  }
  response.statusCode = upstream.status;
  response.setHeader('Content-Type', type.startsWith('video/') ? type : 'application/octet-stream');
  for (const name of ['content-length', 'content-range', 'accept-ranges']) {
    if (upstream.headers.has(name)) response.setHeader(name, upstream.headers.get(name));
  }
  if (request.method === 'HEAD') {
    await upstream.body?.cancel().catch(() => {});
    response.end();
    return;
  }
  await pipeline(Readable.fromWeb(upstream.body), response, { signal });
}

function serveFile(request, response, file) {
  return serveMediaFile(request, response, file, MEDIA_MIME);
}

async function status() {
  let chrome = false;
  let loggedIn = false;
  try {
    chrome = await chromeAlive();
    if (chrome) loggedIn = await isLoggedIn();
  } catch {}
  const cache = smart ? smart.cacheStatus() : { bytes: 0, entries: 0 };
  const tv = latestTvState();
  return {
    ok: true,
    chrome,
    loggedIn,
    playlistCount: playlist.length,
    mediaCount: playlist.filter(isMediaItem).length,
    cacheBytes: cache.bytes,
    cache,
    smart: smart ? smart.status() : null,
    autoSearch: config.autoSearch,
    playlistLimit: config.playlistLimit,
    schedule: scheduleInfo(config.schedule),
    chromePort: CHROME_PORT,
    serverUrl: `http://${lanAddress()}:${PORT}`,
    tvOnline: Boolean(tv),
    devices: publicDevices(),
    tv: tv ? {
      id: tv.id,
      title: tv.title,
      playing: tv.playing,
      position: tv.position,
      duration: tv.duration,
      sleepRemaining: tv.sleepRemaining
    } : null,
    version: '0.19.0'
  };
}

async function readBody(request) {
  const chunks = [];
  let size = 0;
  for await (const chunk of request) {
    size += chunk.length;
    if (size > 1024 * 1024) throw new ApiError(413, 'body_too_large', '请求体过大');
    chunks.push(chunk);
  }
  if (!chunks.length) return {};
  try {
    return JSON.parse(Buffer.concat(chunks).toString('utf8'));
  } catch {
    throw new ApiError(400, 'bad_json', '请求体不是有效 JSON');
  }
}

function sendJson(response, status, value, extraHeaders = {}) {
  const body = JSON.stringify(value);
  const cors = corsHeadersFor(response._req, CORS_ALLOWLIST);
  response.writeHead(status, {
    'Content-Type': 'application/json; charset=utf-8',
    'Content-Length': Buffer.byteLength(body),
    'Cache-Control': 'no-store',
    ...cors,
    ...extraHeaders
  });
  response.end(body);
}

function sendError(response, error) {
  if (error instanceof ApiError) {
    sendJson(response, error.status, { error: error.code, message: error.message });
    return;
  }
  if (error instanceof SsrfError) {
    sendJson(response, error.status, { error: error.code, message: error.message });
    return;
  }
  if (error instanceof SmartError) {
    sendJson(response, error.status, { error: error.code, message: error.message });
    return;
  }
  if (error instanceof SourceError) {
    sendJson(response, error.status, { error: error.code, message: error.message });
    return;
  }
  console.error(error);
  sendJson(response, 500, { error: 'server_error', message: error.message });
}

function servePublicFile(response, name, method = 'GET') {
  return serveStaticPublicFile(response, PUBLIC_DIR, name, method);
}

function serveAdmin(response, method = 'GET') {
  return servePublicFile(response, 'index.html', method);
}

async function openLoginPage() {
  return withPageLock(async () => {
    const cdp = await getPage();
    await cdp.send('Page.navigate', { url: 'https://www.douyin.com/' });
    await delay(1800);
    const expression = `(function(){
      for (const node of document.querySelectorAll('button,[role=button],div,span')) {
        if (node.children.length === 0 && node.getBoundingClientRect().width > 0
            && /^(登录|立即登录)$/.test(node.textContent.trim())) {
          node.click();
          return true;
        }
      }
      return false;
    })()`;
    await cdp.send('Runtime.evaluate', { expression, returnByValue: true }).catch(() => {});
    return { ok: true };
  });
}

async function runAutoSearch(entry, force = false) {
  if (!smart?.config.enabled) return;
  const now = Date.now();
  const interval = Math.max(1, Number(entry.intervalMinutes) || 60) * 60000;
  if (!force && Number(entry.lastRun) && now - Number(entry.lastRun) < interval) return;
  entry.lastRun = now;
  await saveConfig();
  try {
    const known = new Set(playlist.map(item=>item.id));
    const items = (await searchLibrary(entry.keyword)).filter(item=>!known.has(item.id)
      && !smart.reviews[item.id] && config.catalog.decisions[item.id] !== 'block')
      .sort((a,b)=>Number(b.duration>=300 && b.duration<=1200)-Number(a.duration>=300 && a.duration<=1200))
      .slice(0,smart.config.maxBatch * 2);
    if (!smart.config.enabled) return;
    const reviewed = await smartReview(items, '', 'auto');
    const candidates = smart
      ? smart.dedupeItems(reviewed.allowed, '').items
      : reviewed.allowed;
    let added = 0;
    for (const item of candidates) {
      if (added >= Math.max(1, Number(entry.maxItems) || 10)) break;
      if (playlist.some(existing => existing.id === item.id)) continue;
      if (config.filters.skipViewed && isViewed(item.id, item.duration)) continue;
      playlist.push({ ...item, keyword: entry.keyword, addedAt: Date.now() });
      added++;
    }
    trimPlaylist();
    await savePlaylist();
    if (added) playlistChanged();
    console.log(`Auto search "${entry.keyword}" added ${added} items`);
    if (reviewed.result && reviewed.result.degraded) {
      console.warn(`Auto search "${entry.keyword}" ran with LLM fallback`);
    }
  } catch (error) {
    console.warn(`Auto search "${entry.keyword}" failed: ${error.message}`);
  }
}

async function screenMediaLinks() {
  if (!smart.config.enabled) return;
  const links = new Map(config.mediaLinks.filter(link=>link.enabled).map(link=>[link.id,link]));
  const candidates = playlist.filter(item=>item.mediaKind==='link' && !item.verdict && links.has(item.id))
    .slice(0,smart.config.maxBatch)
    .map(item=>({...item,description:links.get(item.id).description}));
  if (!candidates.length) return;
  const result = await smart.classify(candidates,{source:'link'});
  for (const candidate of candidates) {
    const item = playlist.find(entry=>entry.id===candidate.id);
    if (item && !item.verdict && item.title===candidate.title) {
      item.verdict = result.verdicts.get(item.id);
    }
  }
  await savePlaylist();
  playlistChanged();
}

async function checkAuto(force = false) {
  if (autoRunning) return;
  autoRunning = true;
  try {
    await screenMediaLinks();
    for (const entry of config.autoSearch) {
      await runAutoSearch(entry, force);
    }
  } finally {
    autoRunning = false;
  }
}

function lanAddress() {
  if (process.env.PUBLIC_HOST) return process.env.PUBLIC_HOST;
  const candidates = [];
  for (const entries of Object.values(os.networkInterfaces())) {
    for (const entry of entries || []) {
      if (entry.family === 'IPv4' && !entry.internal && !entry.address.startsWith('169.254.')) {
        candidates.push(entry.address);
      }
    }
  }
  if (!candidates.length) return '127.0.0.1';
  const score = address => address.startsWith('192.168.') ? 3
    : address.startsWith('10.') ? 2
      : address.startsWith('172.') ? 1 : 0;
  candidates.sort((first, second) => score(second) - score(first));
  return candidates[0];
}


const server = http.createServer(async (request, response) => {
  response._req = request;
  try {
    const url = new URL(request.url, `http://${request.headers.host || 'localhost'}`);
    if (PUBLIC_MODE && request.headers['x-forwarded-proto'] !== 'https') {
      return sendJson(response, 403, { error: 'https_required' });
    }
    const resolvedBase = resolveRequestBasePath(request, url);
    if (resolvedBase.redirect && (request.method === 'GET' || request.method === 'HEAD')) {
      response.writeHead(302, { Location: resolvedBase.redirect, 'Cache-Control': 'no-store' });
      response.end();
      return;
    }
    const basePrefix = resolvedBase.basePrefix;
    const pathname = resolvedBase.pathname;

    if (request.method === 'OPTIONS') {
      const cors = corsHeadersFor(request, CORS_ALLOWLIST);
      if (PUBLIC_MODE && !Object.keys(cors).length) {
        return sendJson(response, 403, { error: 'same_origin_only' });
      }
      response.writeHead(204, cors);
      response.end();
      return;
    }
    const route = `${request.method} ${pathname}`;
    const protection = routeProtection(request.method, pathname);
    const device = deviceIdFrom(request);
    const parentAuth = !PUBLIC_MODE && !ADMIN_TOKEN_HASH ? true : isAdminAuthorized(request);
    const digest = deviceDigest(request);
    const paired = Boolean(digest && config.pairing.keys[device] === digest);
    const ip = clientIp(request, { trustProxy: TRUST_PROXY });

    if (PUBLIC_MODE && route === 'GET /api/health') return sendJson(response, 200, { ok: true });
    const previewKey = url.searchParams.get('preview');
    const previewGrant = previewKey && previews.get(previewKey);
    const previewAllowed = Boolean(
      previewGrant
      && previewGrant.until > Date.now()
      && (request.method === 'GET' || request.method === 'HEAD')
      && pathname === `/api/video/${previewGrant.id}`
    );
    const isAuthEndpoint = ['/api/auth/status', '/api/auth/login', '/api/auth/logout'].includes(pathname);
    if (PUBLIC_MODE && pathname.startsWith('/api/') && !isAuthEndpoint
        && !parentAuth && !paired && !previewAllowed
        && !(route === 'GET /api/playlist' && device && digest)) {
      return sendJson(response, 403, { error: 'pairing_required' });
    }
    if (PUBLIC_MODE && paired && !parentAuth &&
        (route === 'GET /api/tv-state' || route === 'POST /api/smart/recommend')) {
      return sendJson(response, 403, { error: 'admin_required' });
    }
    if (route === 'GET /api/playlist' && device && digest && !paired && !parentAuth) {
      for (const [k, v] of pairingRequests) {
        if (Date.now() - v.at >= 180000) pairingRequests.delete(k);
      }
      if (pairingRequests.has(device) || pairingLimiter.allow(ip)) {
        pairingRequests.set(device, { digest, at: Date.now(), ip });
        while (pairingRequests.size > 50) {
          pairingRequests.delete(pairingRequests.keys().next().value);
        }
      }
    }
    if (config.pairing.required && !parentAuth && !paired && !previewAllowed &&
        (protection === 'tv'
          || ['/api/playlist', '/api/progress', '/api/tv-state', '/api/events', '/api/playback/event', '/api/status', '/api/crash-report'].includes(pathname)
          || pathname.startsWith('/api/prepare/')
          || pathname.startsWith('/api/subtitle/')
          || pathname.startsWith('/api/cover/'))) {
      if (route === 'GET /api/playlist') {
        return sendJson(response, 200, { items: [], blocked: true, blockReason: 'pairing', playback: config.playback });
      }
      return sendJson(response, 403, { error: 'pairing_required', message: '请在家长端配对' });
    }
    if (protection === 'admin' && !isAdminAuthorized(request)) {
      sendJson(response, 401, {
        error: 'unauthorized',
        message: '需要管理员登录'
      });
      return;
    }
    if (protection === 'tv' && !isAdminAuthorized(request) && !hasTvDevice(request)) {
      sendJson(response, 401, {
        error: 'device_unauthorized',
        message: '需要设备标识或管理员登录'
      });
      return;
    }
    if ((request.method === 'GET' || request.method === 'HEAD') && pathname === '/auth.js') {
      await servePublicFile(response, 'auth.js', request.method);
      return;
    }
    if ((request.method === 'GET' || request.method === 'HEAD') && pathname.startsWith('/updates/')) {
      const match = /^\/updates\/(family-tv(?:-phone)?)\/(version\.json|family-tv(?:-phone)?-\d+\.apk)$/.exec(pathname);
      if (!match) {
        sendJson(response, 404, { error: 'not_found' });
        return;
      }
      const updatesRoot = path.resolve(__dirname, 'updates');
      const filePath = path.resolve(updatesRoot, match[1], match[2]);
      if (!filePath.startsWith(updatesRoot + path.sep)) {
        sendJson(response, 404, { error: 'not_found' });
        return;
      }
      try {
        const stat = await fsp.stat(filePath);
        if (!stat.isFile()) {
          sendJson(response, 404, { error: 'not_found' });
          return;
        }
        const isJson = match[2] === 'version.json';
        response.writeHead(200, {
          'Content-Type': isJson ? 'application/json; charset=utf-8' : 'application/vnd.android.package-archive',
          'Content-Length': String(stat.size),
          'Cache-Control': isJson ? 'no-cache, no-store, must-revalidate' : 'public, max-age=31536000, immutable'
        });
        if (request.method === 'HEAD') {
          response.end();
          return;
        }
        const stream = fs.createReadStream(filePath);
        response.once('close', () => stream.destroy());
        await pipeline(stream, response).catch(() => {});
      } catch (error) {
        if (!response.headersSent) {
          sendJson(response, error?.code === 'ENOENT' ? 404 : 500, { error: 'update_unavailable' });
        }
      }
      return;
    }
    if (route === 'GET /api/auth/status') {
      sendJson(response, 200, {
        ok: true,
        required: Boolean(ADMIN_TOKEN_HASH),
        authenticated: isAdminAuthorized(request)
      });
      return;
    }
    if (route === 'POST /api/auth/login') {
      if (!loginLimiter.allow(ip)) {
        throw new ApiError(429, 'rate_limited', '登录尝试过于频繁，请稍后再试');
      }
      const body = await readBody(request);
      if (!ADMIN_TOKEN_HASH) {
        return sendJson(response, 200, { ok: true, required: false, authenticated: true });
      }
      if (!adminTokenMatches(body.token)) {
        throw new ApiError(401, 'invalid_token', '管理口令不正确');
      }
      const secure = PUBLIC_MODE || request.headers['x-forwarded-proto'] === 'https';
      const cookie = auth.issueSessionCookie({ secure });
      return sendJson(response, 200, { ok: true, required: true, authenticated: true }, { 'Set-Cookie': cookie });
    }
    if (route === 'POST /api/auth/logout') {
      const secure = PUBLIC_MODE || request.headers['x-forwarded-proto'] === 'https';
      const cookie = auth.revokeSessionCookie({ secure });
      return sendJson(response, 200, {
        ok: true,
        required: Boolean(ADMIN_TOKEN_HASH),
        authenticated: !ADMIN_TOKEN_HASH
      }, { 'Set-Cookie': cookie });
    }
    if ((request.method === 'GET' || request.method === 'HEAD') && pathname === '/') {
      return servePublicFile(response, 'family.html', request.method);
    }
    if ((request.method === 'GET' || request.method === 'HEAD') && ['/family.js', '/family.css', '/icons.js'].includes(pathname)) {
      return servePublicFile(response, pathname.slice(1), request.method);
    }
    if ((request.method === 'GET' || request.method === 'HEAD') && pathname === '/advanced') {
      await serveAdmin(response, request.method);
      return;
    }
    if ((request.method === 'GET' || request.method === 'HEAD') && (pathname === '/remote' || pathname === '/remote.html')) {
      await servePublicFile(response, 'remote.html', request.method);
      return;
    }
    if (route === 'GET /api/db/health') {
      return sendJson(response, 200, { ok: true, ...(db ? db.stats() : { disabled: true }) });
    }
    if (route === 'GET /api/seeds') {
      return sendJson(response, 200, { ok: true, ...seeds });
    }
    if (route === 'GET /api/series') {
      const visible = playlist
        .filter(item => canPlay(item, device))
        .map(item => publicItem(item, device, basePrefix));
      return sendJson(response, 200, { ok: true, series: catalog.buildSeriesList(visible) });
    }
    if (route === 'GET /api/growth/passport') {
      const child = profileKey(device);
      return sendJson(response, 200, { ok: true, passport: growth.getPassport(child) });
    }
    if (route === 'GET /api/growth/digest') {
      const requested = url.searchParams.get('deviceId') || '';
      const targetDevice = /^[A-Za-z0-9_-]{8,64}$/.test(requested) ? requested : device;
      const child = profileKey(targetDevice);
      const todayDate = dayKey(Date.now());
      const byId = new Map();
      for (const [dev, history] of Object.entries(watch)) {
        if (profileKey(dev) !== child || !history || typeof history !== 'object') continue;
        const dayItems = history.days?.[todayDate]?.items;
        if (dayItems && typeof dayItems === 'object') {
          for (const [itemId, msVal] of Object.entries(dayItems)) {
            const ms = Number(msVal) || 0;
            if (ms <= 0) continue;
            const prev = byId.get(itemId);
            const meta = history.items?.[itemId];
            if (prev) {
              prev.ms += ms;
              if (!prev.title && meta?.title) prev.title = meta.title;
            } else {
              byId.set(itemId, { id: itemId, title: meta?.title || '', ms });
            }
          }
        }
        if (history.items && typeof history.items === 'object') {
          for (const [itemId, meta] of Object.entries(history.items)) {
            if (!meta || byId.has(itemId)) continue;
            if (dayKey(meta.lastAt || meta.completedAt || 0) === todayDate) {
              byId.set(itemId, { id: itemId, title: meta.title || '', ms: Number(meta.ms) || 0 });
            }
          }
        }
      }
      const watchedToday = [...byId.values()]
        .sort((a, b) => b.ms - a.ms)
        .map(rec => {
          const match = playlist.find(p => p.id === rec.id);
          const title = rec.title || match?.title || '';
          const topic = catalog.describe(match || { id: rec.id, title }).topic;
          return {
            id: rec.id,
            title,
            topic,
            ms: rec.ms
          };
        });
      const digest = await growth.getOrCreateDailyDigest({
        date: todayDate,
        profileId: child,
        watchedItems: watchedToday
      });
      return sendJson(response, 200, { ok: true, digest });
    }
    if (route === 'POST /api/growth/reward') {
      const body = await readBody(request);
      const targetDevice = String(body.deviceId || url.searchParams.get('deviceId') || '');
      const child = profileKey(targetDevice);
      const label = cleanText(body.label || '好习惯奖励', 40) || '好习惯奖励';
      const passport = growth.recordRewardTicket({ profileId: child, label, points: 2 });
      playlistChanged();
      return sendJson(response, 200, {
        ok: true,
        starsAwarded: 2,
        label,
        passport
      });
    }
    if (request.method === 'GET' && pathname.startsWith('/api/challenges/')) {
      const id = decodeURIComponent(pathname.slice('/api/challenges/'.length));
      if (!ITEM_ID_RE.test(id)) throw new ApiError(400, 'invalid_id', '视频 ID 无效');
      const item = playlist.find(entry => entry.id === id);
      if (!item) throw new ApiError(404, 'item_not_found', '视频不在片库中');
      const child = profileKey(device);
      const challenge = await growth.getOrCreateChallenge(item, child);
      return sendJson(response, 200, { ok: true, challenge });
    }
    if (request.method === 'POST' && pathname.startsWith('/api/challenges/') && pathname.endsWith('/answer')) {
      const id = decodeURIComponent(pathname.slice('/api/challenges/'.length, -'/answer'.length));
      if (!ITEM_ID_RE.test(id)) throw new ApiError(400, 'invalid_id', '视频 ID 无效');
      const item = playlist.find(entry => entry.id === id);
      if (!item) throw new ApiError(404, 'item_not_found', '视频不在片库中');
      const body = await readBody(request);
      const child = profileKey(device);
      const answerResult = growth.answerChallenge({
        profileId: child,
        item,
        selectedIndex: Number(body.selectedIndex)
      });
      if (!answerResult) throw new ApiError(404, 'challenge_not_found', '尚未生成探索挑战');
      return sendJson(response, 200, { ok: true, ...answerResult });
    }
    if (route === 'GET /api/health') {
      const smartStatus = smart ? smart.status() : null;
      const cache = smart ? smart.cacheStatus() : { bytes: 0, entries: 0 };
      sendJson(response, 200, {
        ok: true,
        uptime: Math.round(process.uptime()),
        playlistCount: playlist.length,
        smart: Boolean(smart),
        mode: smartStatus ? smartStatus.mode : '',
        autoRecommend: Boolean(smartStatus && smartStatus.autoRecommend),
        pendingReviews: smartStatus ? smartStatus.pendingReviews : 0,
        cacheEntries: cache.entries,
        cacheBytes: cache.bytes,
        version: '0.19.0'
      });
      return;
    }
    if (route === 'GET /api/status') {
      if (PUBLIC_MODE && !parentAuth) {
        return sendJson(response,200,{ok:true,playlistCount:playlist.filter(item=>canPlay(item,device)).length});
      }
      const info=await status();
      if (!parentAuth) {
        delete info.devices;
        delete info.autoSearch;
        delete info.smart;
        delete info.tv;
      }
      sendJson(response, 200, info);
      return;
    }
    if (route === 'GET /api/events') {
      const cors = corsHeadersFor(request, CORS_ALLOWLIST);
      response.writeHead(200, {
        'Content-Type': 'text/event-stream; charset=utf-8',
        'Cache-Control': 'no-cache, no-transform',
        'Connection': 'keep-alive',
        'X-Accel-Buffering': 'no',
        ...cors
      });
      response.write('retry: 3000\n\n');
      response.write('event: hello\ndata: {"ok":true}\n\n');
      eventClients.add(response);
      if (device) response.tvDevice = device;
      request.on('close', () => eventClients.delete(response));
      return;
    }
    if (route === 'POST /api/impressions') {
      const { itemIds, batchId } = await readBody(request);
      if (!device || !Array.isArray(itemIds)) {
        throw new ApiError(400, 'bad_impressions', '缺少曝光记录参数');
      }
      const result = smart ? smart.recordImpressions(device, itemIds, batchId) : { ok: true, recorded: 0 };
      return sendJson(response, 200, result);
    }
    if (route === 'GET /api/smart/evolution') {
      if (!smart) throw new ApiError(503, 'smart_unavailable', '智能推荐服务未初始化');
      const target = url.searchParams.get('deviceId') || '';
      return sendJson(response, 200, smart.evolutionStatus(target));
    }
    if (route === 'POST /api/smart/evolve') {
      if (!smart) throw new ApiError(503, 'smart_unavailable', '智能推荐服务未初始化');
      const body = await readBody(request);
      if (body && body.config && typeof body.config === 'object') {
        Object.assign(smart.evolution.config, {
          ...(typeof body.config.enabled === 'boolean' ? { enabled: body.config.enabled } : {}),
          ...(Array.isArray(body.config.scheduleHours) ? { scheduleHours: body.config.scheduleHours } : {}),
          ...(Number.isFinite(Number(body.config.maxSeriesExpandPerBatch))
            ? { maxSeriesExpandPerBatch: Math.max(1, Math.min(10, Number(body.config.maxSeriesExpandPerBatch))) } : {}),
          ...(Number.isFinite(Number(body.config.maxQueriesPerBatch))
            ? { maxQueriesPerBatch: Math.max(1, Math.min(8, Number(body.config.maxQueriesPerBatch))) } : {}),
          ...(Number.isFinite(Number(body.config.maxNewItemsPerBatch))
            ? { maxNewItemsPerBatch: Math.max(4, Math.min(60, Number(body.config.maxNewItemsPerBatch))) } : {})
        });
        smart.evolutionDirty = true;
        await smart.flush();
      }
      if (body && body.configOnly) {
        return sendJson(response, 200, smart.evolutionStatus(body.deviceId || ''));
      }
      const result = await smart.evolveBatch(String(body?.deviceId || ''), {
        batchId: String(body?.batchId || ''),
        skipDiscovery: Boolean(body?.skipDiscovery)
      });
      return sendJson(response, 200, result);
    }
    if (route === 'POST /api/feedback') {
      const { id, value } = await readBody(request);
      const item = playlist.find(entry => entry.id === id);
      if (!device || !canPlay(item, device) || !['like', 'hard', 'skip', 'clear'].includes(value)) {
        throw new ApiError(400, 'bad_feedback', '请选择有效的节目');
      }
      const child = profileKey(device);
      const signals = config.catalog.signals[child] ||= {};
      const now = Date.now();
      if (value === 'clear') {
        delete signals[id];
        if (smart) {
          smart.recordHistory(device, item, { likedAt: 0, skippedAt: 0, dislikedAt: 0, lastAt: now });
        }
      } else {
        signals[id] = { value, at: now, title: item.title, topic: catalog.describe(item).topic };
        if (smart) {
          const patch = { lastAt: now };
          if (value === 'like') patch.likedAt = now;
          else if (value === 'skip') patch.skippedAt = now;
          else if (value === 'hard') patch.dislikedAt = now;
          smart.recordHistory(device, item, patch);
        }
      }
      await saveConfig();
      playlistChanged();
      return sendJson(response, 200, { ok: true });
    }
    if (route === 'POST /api/pairing') {
      const { id, code, required, remove } = await readBody(request);
      const policy = config.pairing;
      if (id) {
        const pending = pairingRequests.get(id);
        if (remove) {
          delete policy.keys[id];
          pairingRequests.delete(id);
          for (const stream of eventClients) if (stream.tvDevice === id) stream.end();
        } else {
          if (!pairingLimiter.allow(ip)) {
            throw new ApiError(429, 'rate_limited', '配对尝试过于频繁，请稍后再试');
          }
          if (!pending || Date.now() - pending.at > 180000 || pending.digest.slice(0, 6) !== code) {
            throw new ApiError(400, 'expired', '请核对电视上的配对码');
          }
          policy.keys[id] = pending.digest;
          pairingRequests.delete(id);
        }
      }
      if (typeof required === 'boolean') policy.required = PUBLIC_MODE || required;
      await saveConfig();
      playlistChanged();
      return sendJson(response, 200, { ok: true });
    }
    if (route === 'POST /api/viewing/request') {
      if (!device) throw new ApiError(400, 'device_required', '缺少设备标识');
      const reason = scheduleInfo(config.schedule).blocked ? 'schedule' : '';
      if (reason) timeRequests.set(device, { reason, at: Date.now() });
      return sendJson(response, 200, { ok: true });
    }
    if (route === 'GET /api/weekly' || route === 'DELETE /api/weekly') {
      const clear = request.method === 'DELETE';
      const report = weeklyReport(profileKey(url.searchParams.get('deviceId') || ''), clear);
      if (clear) await saveWatch();
      return sendJson(response, 200, report);
    }
    if (route === 'POST /api/preview') {
      const { id } = await readBody(request);
      if (!playlist.some(item => item.id === id) && !smart.reviews[id]?.item) throw new ApiError(404, 'missing', '节目已移除');
      for (const [key, p] of previews) if (p.until < Date.now()) previews.delete(key);
      const key = crypto.randomUUID();
      previews.set(key, { id, until: Date.now() + 900000 });
      return sendJson(response, 200, { url: prefixPath(basePrefix, `/api/video/${encodeURIComponent(id)}?preview=${key}`) });
    }
    if (route === 'POST /api/subscriptions') {
      if (!parentAuth) throw new ApiError(403,'admin_required','请先配置管理员登录');
      const {action,uid,name,deviceId} = await readBody(request);
      if (typeof uid!=='string' || !/^[1-9]\d{0,18}$/.test(uid)) throw new ApiError(400,'uid','UID 无效');
      const records = config.subscriptions;
      let record = records.find(r=>r.uid===uid);
      if (action==='lookup') return sendJson(response,200,await sources.biliAuthor(uid));
      if (action==='add') {
        const info = await sources.biliAuthor(uid);
        if (info.name!==name || records.some(r=>r.uid===uid)) throw new ApiError(409,'changed','作者已变化或已订阅');
        record = {...info,deviceId,page:1};
        records.push(record);
      } else if (!record) throw new ApiError(404,'missing','订阅已取消');
      else if (action==='remove') records.splice(records.indexOf(record),1);
      else if (action==='pause' || action==='resume') record.paused=action==='pause';
      else if (action!=='sync') throw new ApiError(400,'invalid','无效操作');
      await saveConfig();
      if (action!=='remove') await subscriptions.sync(record);
      return sendJson(response,200,{ok:true});
    }
    if (route === 'GET /api/catalog') {
      const targetDevice = url.searchParams.get('deviceId') || '';
      const profile = smart.profileFor(targetDevice);
      const policy = config.catalog;
      const candidates = new Map(playlist.map(item=>[item.id,item]));
      for (const review of Object.values(smart.reviews)) {
        if (!review.item || candidates.has(review.id) || review.source==='link' ||
            !ITEM_ID_RE.test(review.id) || !['retry','unavailable'].includes(review.status) ||
            smart.profileFor(review.deviceId).id !== profile.id) continue;
        candidates.set(review.id,{...review.item,verdict:review.verdict});
      }
      const items = [...candidates.values()].map(item => {
        const admission = assess(item, profile);
        const pending = ['资料不足', '规则已变更'].includes(admission);
        return {
          ...publicItem(item, targetDevice, basePrefix),
          admission,
          pending,
          playable: catalog.playable(admission),
          reviewKey: pending ? smart.verdictKey(item, profile) : '',
          choice: policy.decisions[item.id] || (admission === '家长批准' ? 'approve' : ''),
          trusted: policy.series.includes(catalog.describe(item).seriesKey)
        };
      });
      const budget = viewing(targetDevice);
      const behavior = smart.analyzeBehavior(targetDevice, profile, catalog.describe);
      return sendJson(response, 200, {
        profile,
        budget,
        playback: config.playback,
        levels: policy.levels,
        topics: catalog.topics,
        subscriptions: config.subscriptions,
        insights: {
          configuredStage: behavior.configuredStage,
          effectiveStage: behavior.effectiveStage,
          completedCount: behavior.completedCount,
          lovedItems: behavior.lovedItems.slice(0, 5),
          bouncedItems: behavior.bouncedItems.slice(0, 5),
          topicScores: behavior.topicScores
        },
        timeRequest: Date.now() - timeRequests.get(targetDevice)?.at < 600000 ? timeRequests.get(targetDevice).reason : '',
        pairing: {
          required: config.pairing.required,
          locked: PUBLIC_MODE,
          ids: Object.keys(config.pairing.keys),
          devices: Object.keys(config.pairing.keys).map(id => ({
            id,
            name: devices[id]?.name || devices[id]?.model || '',
            lastSeen: devices[id]?.lastSeen || 0
          })),
          pending: [...pairingRequests].filter(([, v]) => Date.now() - v.at < 180000)
            .map(([id, v]) => ({ id, ip: v.ip, code: v.digest.slice(0, 6) }))
        },
        defaultProfile: profile.id === smart.config.profile.id,
        items: catalog.rank(items, profile, policy, 0, behavior)
      });
    }
    if (route === 'POST /api/catalog') {
      const {id, action, levels, deviceId, reviewKey} = await readBody(request);
      const policy = config.catalog;
      if (levels && typeof levels === 'object') {
        policy.levels = Object.fromEntries(Object.entries(levels).filter(([,v])=>[-1,0,1].includes(v)));
      }
      if (id) {
        const existing = playlist.find(entry => entry.id === id);
        const review = smart.reviews[id];
        const item = existing || (review?.item && review.source!=='link' && ITEM_ID_RE.test(id)
          && {...review.item,verdict:review.verdict});
        if (!item) throw new ApiError(404,'missing','找不到节目');
        const {seriesKey} = catalog.describe(item);
        const profile = smart.profileFor(deviceId);
        const slot = JSON.stringify([profile.id,id]);
        if (action === 'block') policy.decisions[id] = action;
        else if (action === 'reset') {
          if (policy.decisions[id]) delete policy.decisions[id];
          else delete policy.approvals[slot];
        } else if (action === 'approve') {
          if (!parentAuth) throw new ApiError(403,'admin_required','请先配置管理员登录');
          if (reviewKey !== smart.verdictKey(item,profile) ||
              !['资料不足','规则已变更'].includes(assess(item,profile)) ||
              (!existing && !['retry','unavailable'].includes(review.status))) {
            throw new ApiError(409,'changed','规则或节目已变化，请刷新');
          }
          if (!existing) await smart.insertItems([item],deviceId);
          if (review && review.status==='retry') {
            review.status='approved';
            review.decidedBy='admin';
            review.decidedAt=Date.now();
            await smart.saveReviews();
          }
          policy.approvals[slot]={key:reviewKey,at:Date.now(),reason:item.verdict?.reason || '家长复核'};
        }
        else if (action === 'trust' && seriesKey) policy.series = [...new Set([...policy.series, seriesKey])];
        else if (action === 'untrust' && seriesKey) policy.series = policy.series.filter(k=>k!==seriesKey);
        else throw new ApiError(400,'bad_choice','无效选择');
      }
      await saveConfig();
      playlistChanged();
      return sendJson(response, 200, {ok:true});
    }
    if (route === 'GET /api/playlist') {
      const requested = url.searchParams.get('deviceId') || '';
      const deviceId = parentAuth && /^[A-Za-z0-9_-]{8,64}$/.test(requested)
        ? requested : deviceIdFrom(request);
      const schedule = scheduleInfo(config.schedule);
      // The admin page keeps showing the queue; only devices are blocked.
      const budget = viewing(deviceId);
      const parent = isDirectParentRequest(request) && !requested;
      const blocked = schedule.blocked && !parent;
      let items = blocked ? [] : playlist
        .filter(item => parent || canPlay(item, deviceId))
        .map(item => publicItem(item, deviceId, basePrefix));
      let batchId = '';
      if (!parent) {
        const deviceProfile = smart.profileFor(deviceId);
        const behavior = smart.analyzeBehavior(deviceId, deviceProfile, catalog.describe);
        let snapshot = smart.getHomeSnapshot(deviceId);
        items = catalog.rank(items, deviceProfile, config.catalog, 0, behavior, snapshot);
        if (!snapshot && items.length) {
          snapshot = smart.refreshHomeSnapshot(deviceId, items);
        }
        batchId = snapshot?.batchId || '';
        for (const item of items) {
          delete item.playedBy;
          delete item.pageUrl;
        }
      }
      const payload = JSON.stringify({
        items,
        batchId,
        emptyLibrary: !playlist.length,
        defaultKeywords: config.defaultKeywords,
        ...budget,
        playback: config.playback,
        blocked,
        blockReason: schedule.blocked ? schedule.reason : '',
        schedule
      });
      const cors = corsHeadersFor(request, CORS_ALLOWLIST);
      const etag = '"' + crypto.createHash('sha1').update(payload).digest('hex').slice(0, 16) + '"';
      if (request.headers['if-none-match'] === etag) {
        response.writeHead(304, { ETag: etag, 'Cache-Control': 'no-cache', ...cors });
        response.end();
        return;
      }
      const bytes = Buffer.from(payload, 'utf8');
      response.writeHead(200, {
        'Content-Type': 'application/json; charset=utf-8',
        'Content-Length': bytes.length,
        ETag: etag,
        'Cache-Control': 'no-cache',
        ...cors
      });
      response.end(bytes);
      return;
    }
    if (route === 'POST /api/tv-state') {
      const body = await readBody(request);
      const state = rememberTvState(deviceIdFrom(request), body, request);
      broadcastEvent('tv-state', {
        online: true,
        state: {
          id: state.id,
          title: state.title,
          position: state.position,
          duration: state.duration,
          playing: state.playing,
          sleepRemaining: state.sleepRemaining,
          updatedAt: state.updatedAt
        }
      });
      sendJson(response, 200, { ok: true, state });
      return;
    }
    if (route === 'GET /api/tv-state') {
      const requested = url.searchParams.get('deviceId') || '';
      const targetId = parentAuth && /^[A-Za-z0-9_-]{8,64}$/.test(requested)
        ? requested
        : (!parentAuth && device ? device : '');
      const rawState = targetId ? tvStates.get(targetId) || null : (parentAuth ? latestTvState() : null);
      const online = Boolean(rawState && Date.now() - rawState.updatedAt <= TV_STATE_TTL_MS);
      const safeState = rawState
        ? (parentAuth ? rawState : {
          id: rawState.id,
          title: rawState.title,
          position: rawState.position,
          duration: rawState.duration,
          playing: rawState.playing,
          sleepRemaining: rawState.sleepRemaining,
          updatedAt: rawState.updatedAt
        })
        : null;
      sendJson(response, 200, {
        online,
        state: safeState,
        ...(parentAuth ? { devices: publicDevices() } : {})
      });
      return;
    }
    if (route === 'GET /api/devices') {
      sendJson(response, 200, { devices: publicDevices() });
      return;
    }
    if (route === 'POST /api/devices') {
      const body = await readBody(request);
      const id = String(body.id || '');
      if (!/^[A-Za-z0-9_-]{8,64}$/.test(id)) {
        throw new ApiError(400, 'invalid_device', '设备标识无效');
      }
      const device = devices[id];
      if (!device) {
        throw new ApiError(404, 'device_not_found', '设备不存在，请先让电视上线');
      }
      const name = cleanText(body.name).slice(0, 40);
      if (!name) {
        throw new ApiError(400, 'name_required', '请输入设备名称');
      }
      device.name = name;
      devicesDirty = true;
      await saveDevices();
      sendJson(response, 200, { ok: true, devices: publicDevices() });
      return;
    }
    if (route.startsWith('DELETE /api/devices/')) {
      const id = decodeURIComponent(pathname.slice('/api/devices/'.length));
      if (!/^[A-Za-z0-9_-]{8,64}$/.test(id)) {
        throw new ApiError(400, 'invalid_device', '设备标识无效');
      }
      delete devices[id];
      delete watch[id];
      tvStates.delete(id);
      devicesDirty = true;
      watchDirty = true;
      await Promise.all([saveDevices(), saveWatch()]);
      sendJson(response, 200, { ok: true, devices: publicDevices() });
      return;
    }
    if (route === 'GET /api/report') {
      const requested = url.searchParams.get('deviceId') || '';
      const deviceId = parentAuth && /^[A-Za-z0-9_-]{8,64}$/.test(requested)
        ? requested : deviceIdFrom(request);
      const summary = watchSummary(deviceId);
      sendJson(response, 200, {
        ok: true,
        deviceId,
        goalMinutes: config.dailyGoalMinutes,
        goalPause: config.dailyGoalPause,
        todayMs: summary.todayMs,
        totalMs: summary.totalMs,
        days: summary.days,
        items: summary.items
      });
      return;
    }
    if (route === 'POST /api/command') {
      const body = await readBody(request);
      const action = String(body.action || '');
      const allowed = ['play', 'pause', 'toggle', 'next', 'previous',
        'seek', 'seekTo', 'volumeUp', 'volumeDown', 'playItem',
        'setSleepTimer'];
      if (!allowed.includes(action)) {
        throw new ApiError(400, 'invalid_command', '不支持的遥控指令');
      }
      let id = String(body.id || '');
      if (action === 'playItem' && !ITEM_ID_RE.test(id)) {
        throw new ApiError(400, 'invalid_id', '视频 ID 无效');
      }
      if (action !== 'playItem') id = '';
      const target = String(body.deviceId || '');
      if (target && !/^[A-Za-z0-9_-]{8,64}$/.test(target)) {
        throw new ApiError(400, 'invalid_device', '设备标识无效');
      }
      const command = {
        action,
        id,
        value: Math.round(Number(body.value) || 0),
        deviceId: target,
        at: Date.now()
      };
      broadcastEvent('command', command);
      sendJson(response, 200, { ok: true, command });
      return;
    }
    if (route === 'DELETE /api/playlist') {
      playlist = [];
      await savePlaylist();
      playlistChanged();
      sendJson(response, 200, { ok: true, items: [] });
      return;
    }
    if (route === 'GET /api/search') {
      const keyword = cleanText(url.searchParams.get('q') || '', 120);
      if (!keyword) throw new ApiError(400, 'keyword_required', '请输入搜索关键词');
      let results = await searchLibrary(keyword);
      if (!results.length && searchProviders.includes('douyin')) {
        results = await searchDouyin(keyword);
      }
      results = dedupeById(results).filter(matchesFilters);
      const deviceId = deviceIdFrom(request);
      const reviewed = await smartReview(results, deviceId, 'search');
      sendJson(response, 200, {
        results: reviewed.items.map(item => publicItem(item, deviceId, basePrefix)),
        summary: {
          allowed: reviewed.allowed.length,
          rejected: reviewed.result ? reviewed.result.rejected.length : 0,
          pending: reviewed.result ? reviewed.result.pending.length : 0,
          degraded: reviewed.result ? reviewed.result.degraded : false
        }
      });
      return;
    }
    if (route === 'POST /api/search') {
      const body = await readBody(request);
      const keyword = cleanText(body.keyword || '', 120);
      if (!keyword) throw new ApiError(400, 'keyword_required', '请输入搜索关键词');
      const requested = /^[A-Za-z0-9_-]{8,64}$/.test(String(body.deviceId || ''))
        ? String(body.deviceId) : '';
      const deviceId = requested || deviceIdFrom(request);
      let results = await searchLibrary(keyword);
      if (!results.length && searchProviders.includes('douyin')) {
        results = await searchDouyin(keyword);
      }
      results = dedupeById(results).filter(matchesFilters);
      const reviewed = await smartReview(results, deviceId, 'search');
      let added = 0;
      let duplicates = 0;
      if (body.add !== false) {
        const source = reviewed.allowed;
        const deduped = smart
          ? smart.dedupeItems(source, deviceId)
          : { items: source, duplicates: [] };
        added = addItems(deduped.items);
        duplicates = deduped.duplicates.length;
      }
      if (added) {
        await savePlaylist();
        playlistChanged();
      }
      sendJson(response, 200, {
        results: reviewed.items.map(item => publicItem(item, deviceId, basePrefix)),
        added,
        duplicates,
        summary: {
          allowed: reviewed.allowed.length,
          rejected: reviewed.result ? reviewed.result.rejected.length : 0,
          pending: reviewed.result ? reviewed.result.pending.length : 0,
          degraded: reviewed.result ? reviewed.result.degraded : false
        },
        items: playlist.map(item => publicItem(item, deviceId, basePrefix))
      });
      return;
    }
    if (route === 'POST /api/playlist/dedupe') {
      if (!smart) throw new ApiError(503, 'smart_unavailable', '智能模块未启动');
      const keepIds = [];
      for (const state of tvStates.values()) {
        if (state.id && Date.now() - state.updatedAt <= TV_STATE_TTL_MS) {
          keepIds.push(state.id);
        }
      }
      const result = smart.dedupePlaylist({ keepIds });
      if (result.duplicates.length) {
        playlist = result.items;
        await savePlaylist();
        playlistChanged();
      }
      const deviceId = deviceIdFrom(request);
      sendJson(response, 200, {
        ok: true,
        removed: result.duplicates.length,
        duplicates: result.duplicates,
        items: playlist.map(item => publicItem(item, deviceId, basePrefix))
      });
      return;
    }
    if (route === 'POST /api/playlist/add') {
      const body = await readBody(request);
      let id = String(body.id || '');
      if (!id && body.url) {
        const match = /\/video\/(\d{8,25})/.exec(String(body.url));
        if (match) id = match[1];
      }
      if (!/^\d{8,25}$/.test(id)) {
        throw new ApiError(400, 'invalid_id', '请输入有效的抖音视频链接或 ID');
      }
      const detail = await resolveDetail(id);
      let item = mapItem(detail.info, body.keyword || '手动添加');
      if (!item) throw new ApiError(404, 'no_play_url', '这个视频没有可用的播放地址');
      const requested = /^[A-Za-z0-9_-]{8,64}$/.test(String(body.deviceId || ''))
        ? String(body.deviceId) : '';
      const deviceId = requested || deviceIdFrom(request);
      if (smart && smart.config.enabled) {
        const reviewed = await smartReview([item], deviceId, 'manual');
        const annotated = reviewed.items[0];
        if (annotated && annotated.verdict) item.verdict = annotated.verdict;
        if (!reviewed.allowed.length) {
          const reason = item.verdict && item.verdict.reason
            ? item.verdict.reason : '内容未通过智能审核';
          throw new ApiError(422, 'content_not_allowed', reason);
        }
      }
      addItems([item]);
      await savePlaylist();
      playlistChanged();
      sendJson(response, 200, {
        ok: true,
        item: publicItem(item, deviceId, basePrefix),
        items: playlist.map(entry => publicItem(entry, deviceId, basePrefix))
      });
      return;
    }
    if (route === 'POST /api/subtitle') {
      const body = await readBody(request);
      const id = String(body.id || '');
      if (!ITEM_ID_RE.test(id)) {
        throw new ApiError(400, 'invalid_id', '视频 ID 无效');
      }
      const text = String(body.text || '');
      if (Buffer.byteLength(text, 'utf8') > 1024 * 1024) {
        throw new ApiError(413, 'subtitle_too_large', '字幕文件过大');
      }
      await fsp.mkdir(SUBTITLE_DIR, { recursive: true });
      const file = safePathWithin(SUBTITLE_DIR, `${id}.srt`);
      if (text.trim()) {
        await fsp.writeFile(file, text, 'utf8');
      } else {
        await fsp.unlink(file).catch(() => {});
      }
      sendJson(response, 200, { ok: true, id, hasSubtitle: Boolean(text.trim()) });
      return;
    }
    if (route.startsWith('DELETE /api/playlist/')) {
      const id = decodeURIComponent(pathname.slice('/api/playlist/'.length));
      playlist = playlist.filter(item => item.id !== id);
      await savePlaylist();
      playlistChanged();
      const deviceId = deviceIdFrom(request);
      sendJson(response, 200, {
        ok: true,
        items: playlist.map(item => publicItem(item, deviceId, basePrefix))
      });
      return;
    }
    if (route === 'POST /api/playlist/clear') {
      playlist = [];
      await savePlaylist();
      playlistChanged();
      sendJson(response, 200, { ok: true, items: [] });
      return;
    }
    if (route === 'POST /api/progress') {
      const body = await readBody(request);
      const deviceId = deviceIdFrom(request);
      if (!deviceId) {
        throw new ApiError(400, 'device_required', '缺少设备标识');
      }
      const id = String(body.id || '');
      const position = Number(body.position) || 0;
      const duration = Math.max(0, Number(body.duration) || 0);
      const watchMs = Math.max(0, Math.min(60000, Number(body.watchMs) || 0));
      const eventId = String(body.eventId || '');
      if (/^[a-f0-9-]{36}$/.test(eventId)) {
        const entry = watch[deviceId] ||= {days:{},items:{},totalMs:0};
        const recent = entry.recent ||= [];
        if (recent.includes(eventId)) return sendJson(response,200,{ok:true});
        recent.push(eventId);
        if (recent.length>80) recent.shift();
        watchDirty = true;
      }
      recordProgress(deviceId, id, position);
      const mediaItem = playlist.find(entry =>
        entry.id === id && isMediaItem(entry));
      if (mediaItem && duration > 0
          && (!Number(mediaItem.duration) || Number(mediaItem.duration) <= 0)) {
        mediaItem.duration = Math.round(duration / 1000);
        await savePlaylist();
        playlistChanged();
      }
      if (watchMs > 0 || duration > 0) {
        const item = playlist.find(entry => entry.id === id);
        recordWatch(deviceId, id, position, duration, watchMs,
          item ? item.title : '', item ? item.duration : 0);
        const day = watch[deviceId]?.days?.[dayKey()];
        if (day && body.limitStop === true) {
          day.stops = (day.stops || 0) + 1;
          watchDirty = true;
        }
      }
      await saveProgress();
      if (watchDirty) await saveWatch();
      if (smart) {
        const item = playlist.find(entry => entry.id === id);
        if (item) {
          try {
            const posSec = position / 1000;
            const durSec = duration > 0 ? duration / 1000 : (Number(item.duration) || 0);
            smart.onProgress(deviceId, item, posSec, durSec, watchMs);
          } catch (error) {
            smart.audit('progress.recommend_failed', { error: error.message });
          }
        }
      }
      sendJson(response, 200, { ok: true });
      return;
    }
    if (route === 'POST /api/playback/event') {
      const body = await readBody(request);
      const requested = /^[A-Za-z0-9_-]{8,64}$/.test(String(body.deviceId || ''))
        ? String(body.deviceId) : '';
      const deviceId = parentAuth && requested ? requested : device;
      if (PUBLIC_MODE && !parentAuth && requested && requested !== device) {
        throw new ApiError(403, 'device_mismatch', '设备标识不匹配');
      }
      if (!deviceId) {
        throw new ApiError(400, 'device_required', '缺少设备标识');
      }
      const id = String(body.id || '');
      if (!ITEM_ID_RE.test(id)) {
        throw new ApiError(400, 'invalid_id', '视频 ID 无效');
      }
      const item = playlist.find(entry => entry.id === id);
      if (!item) {
        throw new ApiError(404, 'item_not_found', '视频不在队列中');
      }
      const eventName = String(body.event || '');
      const eventType = eventName.toLowerCase();
      const isCompletion = ['complete', 'completed', 'ended', 'finish'].includes(eventType);

      let playbackResult = { ok: true, played: false, nextId: '', recommending: false };
      if (isMediaItem(item)) {
        if (isCompletion) {
          const now = Date.now();
          if (!Array.isArray(item.playedBy)) item.playedBy = [];
          if (!item.playedBy.includes(deviceId)) item.playedBy.push(deviceId);
          if (!item.playedAt || typeof item.playedAt !== 'object') item.playedAt = {};
          item.playedAt[deviceId] = now;
          if (smart) {
            smart.recordHistory(deviceId, item, {
              completedAt: now,
              playCount: 1,
              watchedMs: Math.max(1, Number(item.duration) || 0) * 1000
            });
          }
          await savePlaylist();
          playlistChanged();
          playbackResult.played = true;
        }
      } else if (smart) {
        playbackResult = smart.onPlaybackEvent(deviceId, item, eventName, body);
      }

      let growthResult = { starsAwarded: 0, seriesCompleted: false };
      if (growth && isCompletion) {
        const visible = playlist
          .filter(entry => canPlay(entry, deviceId))
          .map(entry => publicItem(entry, deviceId, basePrefix));
        growthResult = growth.onVideoCompleted({
          profileId: profileKey(deviceId),
          item,
          allVisibleItems: visible
        });
      }

      sendJson(response, 200, { ok: true, ...playbackResult, ...growthResult });
      return;
    }
    if (route === 'GET /api/smart/age') {
      const birthDate = cleanText(url.searchParams.get('birthDate') || '', 10);
      const valid = Boolean(parseBirthDate(birthDate));
      const age = valid ? ageOn(birthDate) : null;
      const band = valid ? ageBandFor(age) : null;
      sendJson(response, 200, {
        ok: true,
        valid,
        birthDate: valid ? birthDate : '',
        age,
        ageMin: valid ? Math.max(0, age - 1) : null,
        ageMax: valid ? Math.min(18, age + 1) : null,
        ageBand: band ? band.id : '',
        ageBandLabel: band ? band.label : '',
        grade: valid ? gradeOn(birthDate) : ''
      });
      return;
    }
    if (route === 'GET /api/smart/config') {
      if (!smart) throw new ApiError(503, 'smart_unavailable', '智能模块未启动');
      sendJson(response, 200, { ok: true, config: smart.publicConfig() });
      return;
    }
    if (route === 'PUT /api/smart/config' || route === 'POST /api/smart/config') {
      if (!smart) throw new ApiError(503, 'smart_unavailable', '智能模块未启动');
      const body = await readBody(request);
      const config = await smart.updateConfig(body.config || body);
      playlistChanged();
      sendJson(response, 200, { ok: true, config });
      return;
    }
    if (route === 'GET /api/smart/status') {
      if (!smart) throw new ApiError(503, 'smart_unavailable', '智能模块未启动');
      if (PUBLIC_MODE && !parentAuth) {
        const {enabled,autoRecommend,degraded,recommendationsToday}=smart.status();
        return sendJson(response,200,{ok:true,enabled,autoRecommend,degraded,recommendationsToday});
      }
      sendJson(response, 200, {
        ok: true,
        ...smart.status(),
        cache: smart.cacheStatus()
      });
      return;
    }
    if (route === 'POST /api/smart/llm/test') {
      if (!smart) throw new ApiError(503, 'smart_unavailable', '智能模块未启动');
      const body = await readBody(request);
      const result = await smart.testLlm(body.level === 'strong' ? 'strong' : 'fast');
      sendJson(response, 200, { ok: true, result });
      return;
    }
    if (route === 'POST /api/smart/classify') {
      if (!smart) throw new ApiError(503, 'smart_unavailable', '智能模块未启动');
      const body = await readBody(request);
      const items = Array.isArray(body.items) ? body.items : [];
      if (!items.length) {
        throw new ApiError(400, 'items_required', '缺少待审核内容');
      }
      if (items.some(item => !item || !ITEM_ID_RE.test(String(item.id || '')))) {
        throw new ApiError(400, 'invalid_id', '视频 ID 无效');
      }
      const requested = /^[A-Za-z0-9_-]{8,64}$/.test(String(body.deviceId || ''))
        ? String(body.deviceId) : '';
      const deviceId = requested || deviceIdFrom(request);
      const result = await smart.classify(items, {
        source: 'manual',
        deviceId
      });
      const byId = new Map(items.map(item => [String(item.id), item]));
      const annotated = [];
      for (const [id, verdict] of result.verdicts) {
        annotated.push({
          ...(byId.get(id) || { id }),
          verdict: publicVerdict(verdict)
        });
      }
      sendJson(response, 200, {
        ok: true,
        items: annotated,
        result: {
          allowed: result.allowed.length,
          rejected: result.rejected.length,
          pending: result.pending.length,
          degraded: result.degraded
        }
      });
      return;
    }
    if (route === 'POST /api/smart/recommend') {
      if (!smart) throw new ApiError(503, 'smart_unavailable', '智能模块未启动');
      const body = await readBody(request);
      const requested = /^[A-Za-z0-9_-]{8,64}$/.test(String(body.deviceId || ''))
        ? String(body.deviceId) : '';
      const deviceId = requested || deviceIdFrom(request);
      const result = await smart.triggerRecommend(deviceId, {
        force: body.force !== false,
        reason: cleanText(body.reason, 40) || 'manual'
      });
      sendJson(response, 200, { ok: true, result });
      return;
    }
    if (route === 'GET /api/smart/history') {
      if (!smart) throw new ApiError(503, 'smart_unavailable', '智能模块未启动');
      const requested = /^[A-Za-z0-9_-]{8,64}$/.test(
        url.searchParams.get('deviceId') || '')
        ? url.searchParams.get('deviceId') : '';
      const deviceId = requested || deviceIdFrom(request);
      const limit = Number(url.searchParams.get('limit')) || 100;
      sendJson(response, 200, {
        ok: true,
        deviceId,
        items: smart.history(deviceId, limit)
      });
      return;
    }
    if (route === 'POST /api/smart/feedback') {
      if (!smart) throw new ApiError(503, 'smart_unavailable', '智能模块未启动');
      const body = await readBody(request);
      const requested = /^[A-Za-z0-9_-]{8,64}$/.test(String(body.deviceId || ''))
        ? String(body.deviceId) : '';
      const deviceId = requested || deviceIdFrom(request);
      if (!deviceId) {
        throw new ApiError(400, 'device_required', '缺少设备标识');
      }
      const id = String(body.id || '');
      if (!ITEM_ID_RE.test(id)) {
        throw new ApiError(400, 'invalid_id', '视频 ID 无效');
      }
      const result = smart.feedback(
        deviceId, id, String(body.action || ''), body.item);
      const child = profileKey(deviceId);
      const signals = config.catalog.signals[child] ||= {};
      const match = playlist.find(entry => entry.id === id) || body.item || result.history;
      const sigVal = result.action === 'like' ? 'like'
        : (result.action === 'dislike' || result.action === 'skip') ? 'skip' : '';
      if (sigVal && match) {
        signals[id] = {
          value: sigVal,
          at: Date.now(),
          title: cleanText(match.title, 240),
          topic: catalog.describe(match).topic
        };
        await saveConfig();
        playlistChanged();
      }
      sendJson(response, 200, { ok: true, ...result });
      return;
    }
    if (route === 'GET /api/cache/status') {
      sendJson(response, 200, {
        ok: true,
        cache: smart ? smart.cacheStatus() : null
      });
      return;
    }
    if (route === 'POST /api/cache/cleanup') {
      if (!smart) throw new ApiError(503, 'smart_unavailable', '智能模块未启动');
      const result = await smart.cleanupCache(true);
      sendJson(response, 200, { ok: true, ...result });
      return;
    }
    if (route === 'GET /api/sources/status') {
      if (!sources) throw new ApiError(503, 'sources_unavailable', '片源模块未启动');
      sendJson(response, 200, await sources.status());
      return;
    }
    if (route === 'GET /api/sources/search') {
      if (!sources) throw new ApiError(503, 'sources_unavailable', '片源模块未启动');
      const provider = String(url.searchParams.get('provider') || '');
      const query = String(url.searchParams.get('q') || '');
      const results = await sources.search(provider, query);
      sendJson(response, 200, { ok: true, provider, query, results });
      return;
    }
    if (route === 'POST /api/sources/add') {
      if (!sources) throw new ApiError(503, 'sources_unavailable', '片源模块未启动');
      const body = await readBody(request);
      const provider = String(body.provider || '');
      const resolved = await sources.resolve(provider, body);
      await assertSafeUrl(resolved.url, {
        allowPrivate: process.env.ALLOW_PRIVATE_MEDIA_URLS === '1',
        allowEnotfound: true
      });
      const id = mediaIdFor('link', resolved.url);
      if (config.mediaLinks.some(link => link.id === id)) {
        throw new ApiError(409, 'duplicate_link', '这个视频已经在媒体库里了');
      }
      const link = normalizeMediaLinks([{ ...resolved, enabled: true }])[0];
      if (!link) {
        throw new ApiError(400, 'invalid_url', '无法解析该视频地址');
      }
      config.mediaLinks.push(link);
      await saveConfig();
      if (!playlist.some(item => item.id === link.id)) {
        playlist.push(linkMediaItem(link, 0, link.duration));
        trimPlaylist();
        await savePlaylist();
        playlistChanged();
      }
      const deviceId = deviceIdFrom(request);
      sendJson(response, 200, {
        ok: true,
        link,
        media: mediaStatus(),
        items: playlist.map(item => publicItem(item, deviceId, basePrefix))
      });
      return;
    }
    if (route === 'POST /api/sources/cookie') {
      if (!sources) throw new ApiError(503, 'sources_unavailable', '片源模块未启动');
      const body = await readBody(request);
      await sources.saveCookie(String(body.provider || ''), body.cookie);
      sendJson(response, 200, { ok: true, status: await sources.status() });
      return;
    }
    if (route === 'GET /api/sources/youtube/channel') {
      if (!sources) throw new ApiError(503, 'sources_unavailable', '片源模块未启动');
      const handle = String(url.searchParams.get('handle') || '');
      const data = await sources.youtubeChannel(handle);
      sendJson(response, 200, { ok: true, ...data });
      return;
    }
    if (route === 'POST /api/sources/login') {
      const body = await readBody(request);
      const result = await openSourceLogin(String(body.provider || ''));
      sendJson(response, 200, result);
      return;
    }
    if (route === 'POST /api/sources/login/done') {
      if (!sources) throw new ApiError(503, 'sources_unavailable', '片源模块未启动');
      const body = await readBody(request);
      const provider = String(body.provider || '');
      if (provider !== 'youtube' && provider !== 'bilibili') {
        throw new ApiError(400, 'invalid_provider', '未知片源');
      }
      const cookies = await withPageLock(async () => (
        getSourceBrowserCookies(provider)
      ));
      const result = await sources.saveBrowserCookies(provider, cookies);
      sendJson(response, 200, { ...result, status: await sources.status() });
      return;
    }
    if (route === 'GET /api/sources/health') {
      if (!sources) throw new ApiError(503, 'sources_unavailable', '片源模块未启动');
      sendJson(response, 200, await sources.health());
      return;
    }
    if (route === 'POST /api/sources/pt/prepare') {
      if (!sources) throw new ApiError(503, 'sources_unavailable', '片源模块未启动');
      sendJson(response, 200, await sources.preparePt());
      return;
    }
    if (route === 'GET /api/media') {
      sendJson(response, 200, mediaStatus());
      return;
    }
    if (route === 'POST /api/media/scan') {
      const result = await syncMedia({ force: true });
      sendJson(response, 200, { ...result, media: mediaStatus() });
      return;
    }
    if (route === 'POST /api/media/links') {
      const body = await readBody(request);
      const linkUrl = cleanText(body.url, 2000);
      if (!/^https?:\/\//i.test(linkUrl)) {
        throw new ApiError(400, 'invalid_url', '请输入有效的视频链接');
      }
      await assertSafeUrl(linkUrl, {
        allowPrivate: process.env.ALLOW_PRIVATE_MEDIA_URLS === '1',
        allowEnotfound: true
      });
      const id = mediaIdFor('link', linkUrl);
      if (config.mediaLinks.some(link => link.id === id)) {
        throw new ApiError(409, 'duplicate_link', '这个视频链接已经存在');
      }
      const link = normalizeMediaLinks([{
        url: linkUrl,
        title: body.title,
        duration: body.duration,
        description: body.description,
        enabled: body.enabled !== false
      }])[0];
      if (!link) {
        throw new ApiError(400, 'invalid_url', '请输入有效的视频链接');
      }
      config.mediaLinks.push(link);
      await saveConfig();
      if (!playlist.some(item => item.id === link.id)) {
        playlist.push(linkMediaItem(link, 0));
        trimPlaylist();
        await savePlaylist();
        playlistChanged();
      }
      const deviceId = deviceIdFrom(request);
      sendJson(response, 200, {
        ok: true,
        link,
        media: mediaStatus(),
        items: playlist.map(item => publicItem(item, deviceId, basePrefix))
      });
      return;
    }
    if (route.startsWith('POST /api/media/links/')) {
      const id = decodeURIComponent(
        pathname.slice('/api/media/links/'.length));
      const link = config.mediaLinks.find(entry => entry.id === id);
      if (!link) {
        throw new ApiError(404, 'link_not_found', '媒体链接不存在');
      }
      const body = await readBody(request);
      if (body.title !== undefined) {
        const title = cleanText(body.title).slice(0, 200);
        if (title) link.title = title;
      }
      if (body.enabled !== undefined) {
        link.enabled = Boolean(body.enabled);
      }
      await saveConfig();
      if (link.enabled) {
        let item = playlist.find(entry => entry.id === id);
        if (!item) {
          playlist.push(linkMediaItem(link, 0));
        } else {
          if (item.title !== link.title) delete item.verdict;
          item.title = link.title;
          item.url = link.url;
          item.ext = link.ext;
          item.mimeType = MEDIA_MIME[link.ext] || 'video/mp4';
        }
      } else {
        playlist = playlist.filter(item => item.id !== id);
      }
      trimPlaylist();
      await savePlaylist();
      playlistChanged();
      const deviceId = deviceIdFrom(request);
      sendJson(response, 200, {
        ok: true,
        link,
        media: mediaStatus(),
        items: playlist.map(item => publicItem(item, deviceId, basePrefix))
      });
      return;
    }
    if (route.startsWith('DELETE /api/media/links/')) {
      const id = decodeURIComponent(
        pathname.slice('/api/media/links/'.length));
      const index = config.mediaLinks.findIndex(entry => entry.id === id);
      if (index < 0) {
        throw new ApiError(404, 'link_not_found', '媒体链接不存在');
      }
      const [link] = config.mediaLinks.splice(index, 1);
      const file = mediaLinkPath(link);
      await Promise.all([
        fsp.unlink(file).catch(() => {}),
        fsp.unlink(`${file}.part`).catch(() => {})
      ]);
      mediaLinkState.delete(id);
      playlist = playlist.filter(item => item.id !== id);
      await Promise.all([saveConfig(), savePlaylist()]);
      playlistChanged();
      const deviceId = deviceIdFrom(request);
      sendJson(response, 200, {
        ok: true,
        media: mediaStatus(),
        items: playlist.map(item => publicItem(item, deviceId, basePrefix))
      });
      return;
    }
    if (route === 'POST /api/crash-report') {
      if (!crashLimiter.allow(ip)) {
        throw new ApiError(429, 'rate_limited', '崩溃报告提交过于频繁');
      }
      const body = await readBody(request);
      const report = String(body.report || '').slice(0, 20000);
      if (!report.trim()) {
        throw new ApiError(400, 'invalid_report', '崩溃报告为空');
      }
      const deviceId = deviceIdFrom(request) || 'unknown';
      await fsp.mkdir(CRASH_DIR, { recursive: true });
      const entry = {
        at: Date.now(),
        deviceId,
        androidVersion: cleanText(body.androidVersion).slice(0, 80),
        report
      };
      const name = `${Date.now()}-${Math.random().toString(36).slice(2, 8)}.json`;
      await fsp.writeFile(path.join(CRASH_DIR, name),
        JSON.stringify(entry, null, 2), 'utf8');
      await pruneCrashReports();
      sendJson(response, 200, { ok: true });
      return;
    }
    if (route === 'GET /api/crash-reports') {
      const reports = [];
      let names = [];
      try {
        names = (await fsp.readdir(CRASH_DIR))
          .filter(name => name.endsWith('.json')).sort().reverse();
      } catch {}
      for (const name of names.slice(0, 20)) {
        try {
          reports.push(JSON.parse(
            await fsp.readFile(path.join(CRASH_DIR, name), 'utf8')));
        } catch {}
      }
      sendJson(response, 200, { reports });
      return;
    }
    if (route === 'GET /api/config') {
      sendJson(response, 200, config);
      return;
    }
    if (route === 'POST /api/config') {
      const body = await readBody(request);
      if (Array.isArray(body.autoSearch)) {
        config.autoSearch = body.autoSearch.filter(entry => entry && cleanText(entry.keyword))
          .map(entry => ({
            keyword: cleanText(entry.keyword),
            intervalMinutes: Math.max(1, Math.min(10080, Number(entry.intervalMinutes) || 60)),
            maxItems: Math.max(1, Math.min(100, Number(entry.maxItems) || 10)),
            lastRun: Number(entry.lastRun) || 0
          }));
      }
      if (body.playlistLimit !== undefined) {
        config.playlistLimit = Math.max(10, Math.min(1000, Number(body.playlistLimit) || PLAYLIST_LIMIT));
      }
      if (body.filters !== undefined) {
        config.filters = normalizeFilters(body.filters);
      }
      if (body.playback && typeof body.playback === 'object') {
        config.playback = normalizePlayback(body.playback, config.playback);
      }
      config.dailyGoalMinutes = 0;
      config.dailyGoalPause = false;
      if (body.schedule !== undefined) {
        const unlockedUntil = Number(body.schedule.unlockedUntil);
        config.schedule = normalizeSchedule({
          ...body.schedule,
          unlockedUntil: Number.isFinite(unlockedUntil)
            ? unlockedUntil : Number(config.schedule.unlockedUntil) || 0
        });
      }
      if (body.defaultKeywords !== undefined) {
        const raw = Array.isArray(body.defaultKeywords)
          ? body.defaultKeywords
          : String(body.defaultKeywords || '').split(/[,，\n]/);
        config.defaultKeywords = normalizeDefaultKeywords(raw);
      }
      if (body.mediaAutoSync !== undefined) {
        config.mediaAutoSync = Boolean(body.mediaAutoSync);
      }
      trimPlaylist();
      await Promise.all([saveConfig(), savePlaylist()]);
      playlistChanged();
      sendJson(response, 200, { ok: true, config });
      return;
    }
    if (route === 'POST /api/viewing/extend') {
      const body = await readBody(request);
      if (timeRequests.get(body.deviceId)?.reason==='daily') timeRequests.delete(body.deviceId);
      const child = profileKey(body.deviceId || '');
      const date = dayKey(Date.now());
      const prev = config.extraTime[child];
      const minutes = Math.min(60, (prev?.date === date ? prev.minutes : 0) + 10);
      config.extraTime[child] = { date, minutes };
      await saveConfig();
      playlistChanged();
      return sendJson(response, 200, viewing(body.deviceId || ''));
    }
    if (route === 'POST /api/schedule/unlock') {
      const body = await readBody(request);
      const minutes = Math.max(5, Math.min(180, Number(body.minutes) || 30));
      for (const [id,req] of timeRequests) if (req.reason==='schedule') timeRequests.delete(id);
      config.schedule.unlockedUntil = Date.now() + minutes * 60000;
      await saveConfig();
      playlistChanged();
      sendJson(response, 200, {
        ok: true,
        minutes,
        schedule: scheduleInfo(config.schedule)
      });
      return;
    }
    if (route === 'POST /api/auto/run') {
      const body = await readBody(request);
      const index = Number(body.index);
      if (Number.isInteger(index) && config.autoSearch[index]) {
        await runAutoSearch(config.autoSearch[index], true);
      } else {
        await checkAuto(true);
      }
      const deviceId = deviceIdFrom(request);
      sendJson(response, 200, {
        ok: true,
        items: playlist.map(item => publicItem(item, deviceId, basePrefix))
      });
      return;
    }
    if (route === 'POST /api/login') {
      sendJson(response, 200, await openLoginPage());
      return;
    }
    if (route.startsWith('GET /api/cover/')) {
      const id = decodeURIComponent(pathname.slice('/api/cover/'.length));
      if (!ITEM_ID_RE.test(id)) throw new ApiError(400, 'invalid_id', '视频 ID 无效');
      const item = playlist.find(entry => entry.id === id);
      if (!item) throw new ApiError(404, 'missing', '没有封面');
      if (PUBLIC_MODE && !parentAuth && !canPlay(item, device)) throw new ApiError(403, 'not_selected', '此节目未开放');
      const frame = safePathWithin(CACHE_DIR, `${id}.jpg`);
      if (!fs.existsSync(frame)) {
        if (item.mediaKind === 'local') {
          const source = await ensureMediaFile(id);
          const jpeg = await ffmpegSemaphore.run(async () => {
            const extractFrame = seekSec => new Promise((resolve, reject) =>
              execFile(sources?.tools?.ffmpeg || 'ffmpeg', [
                '-loglevel', 'error', '-ss', String(seekSec),
                '-i', source, '-frames:v', '1', '-vf', 'scale=720:-2', '-f', 'image2pipe',
                '-vcodec', 'mjpeg', '-'
              ], { encoding: 'buffer', timeout: 12000, windowsHide: true },
              (err, buf) => err || !buf.length ? reject(err || new Error('empty frame')) : resolve(buf)));
            try {
              return await extractFrame(item.duration > 60 ? 42 : 1);
            } catch {
              return await extractFrame(0);
            }
          });
          await fsp.writeFile(frame, jpeg);
        } else if (item.cover && /^https?:\/\//i.test(item.cover)) {
          const headers = { 'User-Agent': 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/126.0 Safari/537.36' };
          if (/hdslb\.com|bilibili\.com/i.test(item.cover)) headers.Referer = 'https://www.bilibili.com/';
          else if (/douyinpic\.com|douyin\.com/i.test(item.cover)) headers.Referer = 'https://www.douyin.com/';
          const controller = new AbortController();
          const timer = setTimeout(() => controller.abort(), 10000);
          try {
            const upstream = await safeFetch(
              item.cover,
              { headers, signal: controller.signal },
              { allowPrivate: process.env.ALLOW_PRIVATE_MEDIA_URLS === '1' }
            );
            if (!upstream.ok) {
              await upstream.body?.cancel().catch(() => {});
              throw new ApiError(502, 'cover_fetch_failed', '无法获取封面');
            }
            const contentType = upstream.headers.get('content-type') || '';
            if (!/^image\//i.test(contentType)) {
              await upstream.body?.cancel().catch(() => {});
              throw new ApiError(502, 'cover_invalid_type', '封面类型无效');
            }
            const buf = Buffer.from(await upstream.arrayBuffer());
            if (!buf.length || buf.length > 4 * 1024 * 1024) throw new ApiError(502, 'cover_invalid', '封面无效');
            await fsp.writeFile(frame, buf);
          } finally {
            clearTimeout(timer);
          }
        } else {
          throw new ApiError(404, 'missing', '没有封面');
        }
      }
      response.writeHead(200, { 'Content-Type': 'image/jpeg', 'Cache-Control': 'private,max-age=86400' });
      const stream = fs.createReadStream(frame);
      response.once('close', () => stream.destroy());
      await pipeline(stream, response).catch(() => {});
      return;
    }
    if (route.startsWith('GET /api/prepare/')) {
      const id = decodeURIComponent(pathname.slice('/api/prepare/'.length));
      assertPlaybackAllowed(request, id);
      if (url.searchParams.get('direct') === '1' && (paired || parentAuth || !PUBLIC_MODE)) {
        const link = playbackLink(id);
        let address = '';
        if (link?.enabled && link.source === 'bilibili' && url.searchParams.get('cache') === '1') {
          address = await sources.biliPlayback(link.url).catch(() => '');
        } else if (link?.enabled && !['youtube', 'bilibili'].includes(link.source) && link.ext === 'mp4') {
          address = link.url;
        } else if (/^\d{8,25}$/.test(id)) {
          address = await directDouyinUrl(id);
        }
        if (address && URL.canParse(address)) {
          const media = new URL(address);
          if (media.protocol === 'https:' && !media.username && !media.password) {
            return sendJson(response, 200, { ok: true, id, directUrl: media.href });
          }
        }
      }
      return sendJson(response, 200, { ok: true, id });
    }
    if (route.startsWith('GET /api/subtitle/')) {
      const id = decodeURIComponent(pathname.slice('/api/subtitle/'.length));
      if (!ITEM_ID_RE.test(id)) {
        throw new ApiError(400, 'invalid_id', '视频 ID 无效');
      }
      let text = '';
      try {
        text = await fsp.readFile(safePathWithin(SUBTITLE_DIR, `${id}.srt`), 'utf8');
      } catch {}
      sendJson(response, 200, { id, hasSubtitle: Boolean(text.trim()), text });
      return;
    }
    if ((request.method === 'GET' || request.method === 'HEAD') && pathname.startsWith('/api/video/')) {
      const id = decodeURIComponent(pathname.slice('/api/video/'.length));
      if (!ITEM_ID_RE.test(id)) throw new ApiError(400, 'invalid_id', '视频 ID 无效');
      const preview = previews.get(url.searchParams.get('preview'));
      if (preview?.id !== id || preview.until < Date.now()) {
        if (config.pairing.required && !paired && !parentAuth) throw new ApiError(403, 'pairing_required', '请配对');
        assertPlaybackAllowed(request, id);
      }
      activeVideos.set(id, (activeVideos.get(id) || 0) + 1);
      response.once('close', () => {
        const count = (activeVideos.get(id) || 1) - 1;
        if (count > 0) activeVideos.set(id, count);
        else activeVideos.delete(id);
      });
      if (id.startsWith('local-')) await serveFile(request, response, await ensureMediaFile(id));
      else await relayVideo(id, request, response, previewAllowed ? smart.reviews[id]?.item : null);
      return;
    }
    sendJson(response, 404, { error: 'not_found', message: '接口不存在' });
  } catch (error) {
    if (!response.headersSent && !response.destroyed) sendError(response, error);
    else response.destroy();
  }
});

async function main() {
  await Promise.all([
    fsp.mkdir(DATA_DIR, { recursive: true }),
    fsp.mkdir(CACHE_DIR, { recursive: true }),
    fsp.mkdir(MEDIA_DIR, { recursive: true }),
    fsp.mkdir(MEDIA_DOWNLOAD_DIR, { recursive: true })
  ]);
  refreshSystemProxy().catch(() => {});
  db = new AppDatabase(DB_FILE);
  const migration = await migrateJsonToSqlite(db, DATA_DIR, catalog.describe);
  if (migration.migrated && migration.imported.length) {
    console.log(`SQLite migrated legacy JSON: ${migration.imported.join(', ')}`);
  }
  await loadConfig();
  await loadPlaylist();
  if (db) db.syncPlaylistItems(playlist, catalog.describe);
  const trust = new Map();
  for (const item of playlist) {
    const { series, seriesKey } = catalog.describe(item);
    if (!seriesKey) continue;
    const legacy = JSON.stringify([item.authorId, series]);
    if (!trust.has(legacy)) trust.set(legacy, new Set());
    trust.get(legacy).add(seriesKey);
  }
  const oldSeries = config.catalog.series;
  config.catalog.series = oldSeries.flatMap(key => {
    const matches = trust.get(key);
    if (matches) return matches.size === 1 ? [...matches] : [];
    try {
      const parts = JSON.parse(key);
      return Array.isArray(parts) && parts.length === 4 && ['name', 'id'].includes(parts[2]) ? [key] : [];
    } catch { return []; }
  });
  if (JSON.stringify(oldSeries) !== JSON.stringify(config.catalog.series)) await saveConfig();
  await loadProgress();
  await loadDevices();
  await loadWatch();
  sources = new SourceService({
    dataDir: DATA_DIR,
    mediaDir: MEDIA_DIR,
    maxBytes: MAX_MEDIA_BYTES,
    ytdlpSemaphore
  });
  try {
    await sources.load();
    const sourceStatus = await sources.status();
    if (sourceStatus.tools.ffprobe) {
      FFPROBE_PATH = sourceStatus.tools.ffprobe;
      ffprobeAvailable = null;
    }
  } catch (error) {
    console.warn(`Sources init failed: ${error.message}`);
  }
  smart = new SmartService({
    db,
    canAutoApprove: (item, verdict, profile) =>
      catalog.playable(catalog.admission({ ...item, verdict }, profile, config.catalog)),
    dataDir: DATA_DIR,
    cacheDir: CACHE_DIR,
    search: searchLibrary,
    expandSeries: async (item, options = {}) => {
      if (!sources) return [];
      const entries = await sources.expandSeries(item, options);
      return (Array.isArray(entries) ? entries : [])
        .map(entry => remoteItem(entry, item?.keyword || ''))
        .filter(Boolean);
    },
    buildRankedHome: (deviceId, snapshot = null) => {
      const deviceProfile = smart.profileFor(deviceId);
      const behavior = smart.analyzeBehavior(deviceId, deviceProfile, catalog.describe);
      const visible = playlist
        .filter(item => canPlay(item, deviceId))
        .map(item => publicItem(item, deviceId, ''));
      return catalog.rank(visible, deviceProfile, config.catalog, 0, behavior, snapshot);
    },
    describeItem: catalog.describe,
    refillQueries: catalog.refillQueries,
    blocked: id => config.catalog.decisions[id] === 'block',
    availableForHome: (item, device) => item.duration >= 120 && item.duration <= 5400
      && !['skip', 'hard'].includes(config.catalog.signals?.[profileKey(device)]?.[item.id]?.value)
      && canPlay(item, device),
    cacheBusy: id => activeVideos.has(id),
    getPlaylist: () => playlist,
    savePlaylist,
    playlistChanged,
    trimPlaylist,
    getWatch: () => watch,
    saveWatch,
    getDevices: publicDevices,
    getFilters: () => config.filters,
    getProgress: () => progress,
    onVerdict: (itemId, verdict) => { if (db) db.saveVerdict(itemId, verdict, verdict?.profileId); },
    enrichText: item => {
      const provider = item?.provider || item?.source || '';
      return enrichItemText(item, {
        db,
        ytDlpPath: sources?.ytdlpPath || 'yt-dlp',
        cookieArgs: sources ? sources.cookieArgs(provider) : [],
        env: sources ? sources.childEnv() : process.env,
        proxy: systemProxy(),
        semaphore: ytdlpSemaphore
      });
    }
  });
  await smart.load();
  growth = new GrowthService({ db, smart, catalog });
  let migrated = false;
  for (const item of playlist) {
    if (item.verdict?.decision !== 'allow' || item.verdict.ruleKey) continue;
    const profile = smart.profileFor('');
    item.verdict.ruleKey = smart.verdictKey(item, profile);
    item.verdict.profileId = profile.id;
    migrated = true;
  }
  if (migrated) await savePlaylist();
  subscriptions = new Subscriptions(config.subscriptions, sources, async (items, deviceId) => {
    for (const item of items) {
      const existing = playlist.find(i => i.id === item.id);
      if (existing && !existing.authorId) {
        existing.authorId = item.authorId;
        await savePlaylist();
        playlistChanged();
      } else if (!existing && !smart.reviews[item.id] && config.catalog.decisions[item.id] !== 'block') {
        const verdict = smart.reviewVerdict(item, smart.profileFor(deviceId), 'UP 主新投稿，等待审核');
        smart.addReview(item, verdict, deviceId, 'subscription', true);
      }
    }
    smart.pruneReviews();
    await smart.saveReviews();
  }, saveConfig);
  serverTimers.push(setInterval(() => {
    for (const record of config.subscriptions) {
      if (!record.paused && !(record.next > Date.now())) subscriptions.sync(record).catch(console.warn);
    }
  }, 60000).unref());
  await new Promise((resolve, reject) => {
    server.once('error', reject);
    server.listen(PORT, PUBLIC_MODE ? '127.0.0.1' : '0.0.0.0', () => {
      server.removeListener('error', reject);
      const boundPort = server.address()?.port || PORT;
      console.log(`Family TV server listening on http://${lanAddress()}:${boundPort}`);
      console.log(`Admin page: http://${lanAddress()}:${boundPort}/`);
      console.log(`Chrome profile: ${PROFILE_DIR}`);
      console.log(`Media folder: ${MEDIA_DIR}`);
      resolve();
    });
  });
  serverTimers.push(setTimeout(() => checkAuto().catch(error => console.warn(error.message)), 4000).unref());
  startMediaSyncLoop();
  serverTimers.push(setInterval(() => checkAuto().catch(error => console.warn(error.message)), 60000).unref());
  serverTimers.push(setInterval(() => {
    if (devicesDirty) saveDevices().catch(() => {});
    if (watchDirty) saveWatch().catch(() => {});
  }, 15000).unref());
  serverTimers.push(setInterval(() => {
    for (const response of eventClients) {
      try {
        response.write(': ping\n\n');
      } catch {
        eventClients.delete(response);
      }
    }
  }, 20000).unref());
}

process.on('unhandledRejection', error => {
  console.error('Unhandled rejection:', error);
});

let shuttingDown = false;
async function closeServer() {
  if (shuttingDown) return;
  shuttingDown = true;
  for (const timer of serverTimers.splice(0)) {
    clearInterval(timer);
    clearTimeout(timer);
  }
  for (const client of eventClients) {
    try { client.end(); } catch {}
  }
  eventClients.clear();
  if (page) {
    try { page.close(); } catch {}
    page = null;
  }
  if (detailPage) {
    try { detailPage.close(); } catch {}
    detailPage = null;
  }
  if (chromeProcess) {
    try { chromeProcess.kill(); } catch {}
    chromeProcess = null;
  }
  try {
    if (devicesDirty) await saveDevices();
    if (watchDirty) await saveWatch();
    if (smart) await smart.close();
  } catch {}
  await new Promise(resolve => {
    if (!server.listening) return resolve();
    const safety = setTimeout(resolve, 1500);
    safety.unref?.();
    server.close(() => {
      clearTimeout(safety);
      resolve();
    });
  });
  if (db) {
    db.close();
    db = null;
  }
}

function shutdown() {
  closeServer().finally(() => process.exit(0));
  setTimeout(() => process.exit(0), 2500).unref();
}

process.on('SIGINT', shutdown);
process.on('SIGTERM', shutdown);

const ready = process.env.FAMILYTV_NO_AUTOSTART === '1'
  ? Promise.resolve()
  : main().catch(error => {
    console.error('Fatal:', error);
    process.exit(1);
  });

module.exports = {
  server,
  main,
  ready,
  closeServer,
  shutdown
};
