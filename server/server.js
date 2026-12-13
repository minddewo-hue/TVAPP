'use strict';

const http = require('node:http');
const fs = require('node:fs');
const fsp = require('node:fs/promises');
const os = require('node:os');
const path = require('node:path');
const crypto = require('node:crypto');
const { spawn, execFile } = require('node:child_process');
const { promisify } = require('node:util');
const { Readable, Transform } = require('node:stream');
const { pipeline } = require('node:stream/promises');

const execFileAsync = promisify(execFile);

function loadEnvFile() {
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

const { SmartService, SmartError, publicVerdict } = require('./src/smart');

const ROOT = __dirname;
const DATA_DIR = process.env.DATA_DIR
  ? path.resolve(process.env.DATA_DIR)
  : path.join(ROOT, 'data');
const CACHE_DIR = process.env.CACHE_DIR
  ? path.resolve(process.env.CACHE_DIR)
  : path.join(ROOT, 'cache');
const PROFILE_DIR = path.join(ROOT, 'chrome-profile');
const PUBLIC_DIR = path.join(ROOT, 'public');
const CONFIG_FILE = path.join(DATA_DIR, 'config.json');
const PLAYLIST_FILE = path.join(DATA_DIR, 'playlist.json');
const PROGRESS_FILE = path.join(DATA_DIR, 'progress.json');
const DEVICES_FILE = path.join(DATA_DIR, 'devices.json');
const WATCH_FILE = path.join(DATA_DIR, 'watch.json');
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
const LEGACY_DEFAULT_KEYWORDS = ['1-3年级英语启蒙', '小学生英语启蒙动画'];
const PLAYLIST_LIMIT = 200;
const DETAIL_TTL_MS = 10 * 60 * 1000;
const MAX_VIDEO_BYTES = 1024 * 1024 * 1024;
const MAX_MEDIA_BYTES = Number(process.env.MEDIA_MAX_BYTES)
  || 20 * 1024 * 1024 * 1024;
const MAX_CRASH_REPORTS = 100;
const TV_STATE_TTL_MS = 20000;
const MEDIA_SCAN_INTERVAL_MS = 15000;
const MEDIA_DOWNLOAD_CONCURRENCY = 2;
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
const MEDIA_ID_RE = /^(?:local|link)-[a-f0-9]{16}$/;
const ITEM_ID_RE = /^(?:\d{8,25}|local-[a-f0-9]{16}|link-[a-f0-9]{16})$/;
const FFPROBE_PATH = process.env.FFPROBE_PATH || 'ffprobe';

const tvStates = new Map();
const mediaDurationCache = new Map();
const mediaFilesIndex = new Map();
const mediaLinkState = new Map();
const mediaDownloadTasks = new Map();
const mediaDownloadControllers = new Map();
const mediaDownloadQueue = [];
let mediaDownloadsActive = 0;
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

let config = {
  autoSearch: [],
  playlistLimit: PLAYLIST_LIMIT,
  filters: defaultFilters(),
  dailyGoalMinutes: 30,
  dailyGoalPause: false,
  mediaLinks: [],
  mediaAutoSync: true,
  defaultKeywords: [DEFAULT_KEYWORD]
};
let playlist = [];
let progress = {};
let devices = {};
let watch = {};
let smart = null;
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
const pendingCaches = new Map();
const eventClients = new Set();
const PROGRESS_PER_DEVICE = 300;

function delay(ms) {
  return new Promise(resolve => setTimeout(resolve, ms));
}

function cleanText(value) {
  return String(value || '').replace(/\s+/g, ' ').trim().slice(0, 240);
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
    const ext = MEDIA_EXTENSIONS.has(String(entry.ext || '').toLowerCase())
      ? String(entry.ext).toLowerCase() : (extFromUrl(url) || 'mp4');
    result.push({
      id,
      url,
      title: cleanText(entry.title).slice(0, 200)
        || linkFileName(url) || url,
      enabled: entry.enabled !== false,
      addedAt: Number(entry.addedAt) || Date.now(),
      ext
    });
  }
  return result;
}

function mediaLinkPath(link) {
  return path.join(MEDIA_DOWNLOAD_DIR, `${link.id}.${link.ext || 'mp4'}`);
}

function setMediaState(id, status, patch = {}) {
  const current = mediaLinkState.get(id) || {};
  mediaLinkState.set(id, {
    ...current,
    ...patch,
    status,
    updatedAt: Date.now()
  });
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

function isViewed(id, duration) {
  const total = Number(duration) || 0;
  for (const entries of Object.values(progress)) {
    const entry = entries && entries[id];
    const position = entry ? Number(entry.position) : 0;
    if (position > 30 || (total > 0 && position > total * 0.5)) return true;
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

function publicItem(item, deviceId) {
  const entries = deviceId ? progress[deviceId] : null;
  const entry = entries && entries[item.id];
  return {
    id: item.id,
    title: item.title,
    cover: item.cover || '',
    duration: Number(item.duration) || 0,
    keyword: item.keyword || '',
    author: item.author || '',
    authorId: item.authorId || '',
    tags: Array.isArray(item.tags) ? item.tags.slice(0, 8) : [],
    addedAt: Number(item.addedAt) || 0,
    position: resumePosition(item.id, deviceId),
    updatedAt: entry ? Number(entry.updatedAt) || 0 : 0,
    playUrl: `/api/video/${item.id}`,
    devices: Array.isArray(item.devices) ? item.devices.slice() : [],
    verdict: publicVerdict(item.verdict),
    source: item.source || '',
    mediaKind: item.mediaKind || '',
    mimeType: item.mimeType || '',
    size: Number(item.size) || 0,
    played: isPlayedFor(item, deviceId),
    skipped: isSkippedRecentlyFor(item, deviceId),
    playedBy: Array.isArray(item.playedBy) ? item.playedBy.slice() : []
  };
}

function visibleToDevice(item, deviceId) {
  if (!deviceId) return true;
  return !Array.isArray(item.devices) || item.devices.length === 0
    || item.devices.includes(deviceId);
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
          mode: state.mode,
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

function recordWatch(deviceId, id, position, duration, watchMs, title) {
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
    title: cleanText(title).slice(0, 200),
    duration: 0,
    ms: 0,
    lastAt: 0,
    completedAt: 0
  });
  if (title) item.title = cleanText(title).slice(0, 200);
  if (duration > 0) item.duration = Math.round(duration);
  const delta = Math.max(0, Math.min(60000, Math.round(Number(watchMs) || 0)));
  if (delta > 0) {
    day.ms = (Number(day.ms) || 0) + delta;
    day.items[id] = (Number(day.items[id]) || 0) + delta;
    entry.totalMs += delta;
    item.ms = (Number(item.ms) || 0) + delta;
    item.lastAt = now;
    watchDirty = true;
  }
  if (duration > 0 && position >= duration * 0.9 && !item.completedAt) {
    item.completedAt = now;
    watchDirty = true;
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
    mode: Math.max(0, Math.min(2, Number(body.mode) || 0)),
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

async function saveJson(file, value) {
  await fsp.mkdir(path.dirname(file), { recursive: true });
  const temporary = `${file}.${process.pid}.tmp`;
  await fsp.writeFile(temporary, JSON.stringify(value, null, 2), 'utf8');
  await fsp.rename(temporary, file);
}

async function loadConfig() {
  const saved = await readJson(CONFIG_FILE, {});
  config = {
    autoSearch: Array.isArray(saved.autoSearch) ? saved.autoSearch : [],
    playlistLimit: Math.max(10, Math.min(1000, Number(saved.playlistLimit) || PLAYLIST_LIMIT)),
    filters: normalizeFilters(saved.filters),
    dailyGoalMinutes: Math.max(0, Math.min(600, Number(saved.dailyGoalMinutes) || 0)),
    dailyGoalPause: Boolean(saved.dailyGoalPause),
    mediaLinks: normalizeMediaLinks(saved.mediaLinks),
    mediaAutoSync: saved.mediaAutoSync === undefined
      ? true : Boolean(saved.mediaAutoSync),
    defaultKeywords: normalizeDefaultKeywords(saved.defaultKeywords)
  };
  if (config.dailyGoalMinutes === 0 && saved.dailyGoalMinutes === undefined) {
    config.dailyGoalMinutes = 30;
  }
  if (!config.autoSearch.length) {
    config.autoSearch.push({
      keyword: DEFAULT_KEYWORD,
      intervalMinutes: 120,
      maxItems: 12,
      lastRun: 0
    });
  }
  config.autoSearch = config.autoSearch.filter(entry => entry && cleanText(entry.keyword))
    .map(entry => ({
      keyword: cleanText(entry.keyword),
      intervalMinutes: Math.max(1, Math.min(10080, Number(entry.intervalMinutes) || 60)),
      maxItems: Math.max(1, Math.min(100, Number(entry.maxItems) || 10)),
      lastRun: Number(entry.lastRun) || 0
    }));
  for (const entry of config.autoSearch) {
    if (LEGACY_DEFAULT_KEYWORDS.includes(entry.keyword)) {
      entry.keyword = DEFAULT_KEYWORD;
    }
  }
  await saveConfig();
}

async function saveConfig() {
  await saveJson(CONFIG_FILE, config);
}

async function loadPlaylist() {
  const saved = await readJson(PLAYLIST_FILE, []);
  playlist = Array.isArray(saved)
    ? saved.filter(item => item && ITEM_ID_RE.test(String(item.id))) : [];
}

async function savePlaylist() {
  await saveJson(PLAYLIST_FILE, playlist);
}

async function loadProgress() {
  const saved = await readJson(PROGRESS_FILE, {});
  progress = saved && typeof saved === 'object' && !Array.isArray(saved) ? saved : {};
}

async function saveProgress() {
  await saveJson(PROGRESS_FILE, progress);
}

async function loadDevices() {
  const saved = await readJson(DEVICES_FILE, {});
  devices = saved && typeof saved === 'object' && !Array.isArray(saved) ? saved : {};
}

async function saveDevices() {
  devicesDirty = false;
  await saveJson(DEVICES_FILE, devices);
}

async function loadWatch() {
  const saved = await readJson(WATCH_FILE, {});
  watch = saved && typeof saved === 'object' && !Array.isArray(saved) ? saved : {};
}

async function saveWatch() {
  watchDirty = false;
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
  if (playlist.length > limit) playlist.splice(0, playlist.length - limit);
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
    title: link.title,
    cover: '',
    duration: Math.round(duration || 0),
    keyword: '媒体链接',
    author: '',
    authorId: '',
    tags: [],
    addedAt: Number(link.addedAt) || Date.now(),
    source: 'link',
    mediaKind: 'link',
    url: link.url,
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
      if (!size) scheduleMediaDownload(link);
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
  setTimeout(run, 1500).unref();
  setInterval(run, MEDIA_SCAN_INTERVAL_MS).unref();
}

function pumpMediaDownloads() {
  while (mediaDownloadsActive < MEDIA_DOWNLOAD_CONCURRENCY
      && mediaDownloadQueue.length) {
    const job = mediaDownloadQueue.shift();
    const current = config.mediaLinks.find(link => link.id === job.link.id);
    if (!current || !current.enabled) {
      setMediaState(job.link.id, 'error', { error: '链接已停用或删除' });
      job.resolve({ ok: false, error: '链接已停用或删除' });
      continue;
    }
    mediaDownloadsActive += 1;
    downloadMediaLink(current, job.force)
      .catch(error => ({ ok: false, error: error.message }))
      .then(result => job.resolve(result))
      .finally(() => {
        mediaDownloadsActive -= 1;
        pumpMediaDownloads();
      });
  }
}

function scheduleMediaDownload(link, options = {}) {
  if (!link || !link.enabled) return Promise.resolve({ ok: false, error: 'disabled' });
  const existing = mediaDownloadTasks.get(link.id);
  if (existing) return existing;
  let resolveJob;
  const promise = new Promise(resolve => {
    resolveJob = resolve;
  }).finally(() => mediaDownloadTasks.delete(link.id));
  mediaDownloadTasks.set(link.id, promise);
  setMediaState(link.id, 'queued', { error: '' });
  mediaDownloadQueue.push({
    link,
    force: Boolean(options.force),
    resolve: resolveJob
  });
  pumpMediaDownloads();
  return promise;
}

function abortMediaDownload(id) {
  const controller = mediaDownloadControllers.get(id);
  if (controller) controller.abort(new Error('media_download_cancelled'));
  mediaDownloadControllers.delete(id);
}

async function downloadMediaLink(link, force = false) {
  const target = mediaLinkPath(link);
  if (!force) {
    const existing = await fsp.stat(target).catch(() => null);
    if (existing && existing.size > 0) {
      setMediaState(link.id, 'ready', {
        size: existing.size, total: existing.size, error: ''
      });
      return { ok: true, path: target, size: existing.size };
    }
  }
  await fsp.mkdir(MEDIA_DOWNLOAD_DIR, { recursive: true });
  const partial = `${target}.part`;
  await fsp.unlink(partial).catch(() => {});
  const controller = new AbortController();
  mediaDownloadControllers.set(link.id, controller);
  setMediaState(link.id, 'downloading', { size: 0, total: 0, error: '' });
  try {
    const response = await fetch(link.url, {
      redirect: 'follow',
      signal: controller.signal,
      headers: {
        'User-Agent': userAgent(),
        Accept: 'video/*,application/octet-stream,*/*',
        'Accept-Language': 'zh-CN,zh;q=0.9'
      }
    });
    if (!response.ok) throw new Error(`链接返回 HTTP ${response.status}`);
    const type = response.headers.get('content-type') || '';
    if (!/video\/|application\/octet-stream|binary\/octet-stream/i.test(type)) {
      throw new Error(`链接返回了非视频内容: ${type || '未知类型'}`);
    }
    const total = Number(response.headers.get('content-length')) || 0;
    if (total > MAX_MEDIA_BYTES) throw new Error('视频超过媒体大小限制');
    if (!response.body) throw new Error('链接没有返回数据');
    let done = 0;
    let lastUpdate = 0;
    const monitor = new Transform({
      transform(chunk, encoding, callback) {
        done += chunk.length;
        if (done > MAX_MEDIA_BYTES) {
          callback(new Error('视频超过媒体大小限制'));
          return;
        }
        if (Date.now() - lastUpdate > 1000) {
          lastUpdate = Date.now();
          setMediaState(link.id, 'downloading', { size: done, total });
        }
        callback(null, chunk);
      }
    });
    await pipeline(
      Readable.fromWeb(response.body),
      monitor,
      fs.createWriteStream(partial, { flags: 'w' })
    );
    const stat = await fsp.stat(partial);
    if (!stat.size) throw new Error('下载的媒体文件为空');
    await fsp.rename(partial, target);
    const duration = await probeMediaDuration(target, link.ext, stat);
    const item = playlist.find(entry => entry.id === link.id);
    if (item) {
      item.size = stat.size;
      item.mimeType = MEDIA_MIME[link.ext] || 'video/mp4';
      if (duration > 0) item.duration = duration;
      await savePlaylist();
      playlistChanged();
    }
    setMediaState(link.id, 'ready', {
      size: stat.size, total: stat.size, error: ''
    });
    console.log(`Media link downloaded: ${link.title} (${stat.size} bytes)`);
    return { ok: true, path: target, size: stat.size };
  } catch (error) {
    await fsp.unlink(partial).catch(() => {});
    setMediaState(link.id, 'error', { error: error.message });
    console.warn(`Media link failed: ${link.title}: ${error.message}`);
    throw error;
  } finally {
    if (mediaDownloadControllers.get(link.id) === controller) {
      mediaDownloadControllers.delete(link.id);
    }
  }
}

async function ensureMediaFile(id, signal) {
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
  const link = config.mediaLinks.find(entry => entry.id === id);
  if (!link || !link.enabled) {
    throw new ApiError(404, 'item_not_found', '媒体链接不存在或已停用');
  }
  const file = mediaLinkPath(link);
  const stat = await fsp.stat(file).catch(() => null);
  if (stat && stat.size > 0) return file;
  const result = await scheduleMediaDownload(link);
  if (signal && signal.aborted) {
    throw new ApiError(499, 'prepare_cancelled', '视频准备已取消');
  }
  if (!result || !result.ok) {
    throw new ApiError(502, 'media_download_failed',
      (result && result.error) || '媒体下载失败');
  }
  return file;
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

async function ensureChrome() {
  if (await chromeAlive()) return;
  if (!fs.existsSync(CHROME_PATH)) {
    throw new ApiError(500, 'chrome_missing', `找不到 Chrome: ${CHROME_PATH}`);
  }
  await fsp.mkdir(PROFILE_DIR, { recursive: true });
  chromeProcess = spawn(CHROME_PATH, [
    `--remote-debugging-port=${CHROME_PORT}`,
    '--remote-allow-origins=*',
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
  });
  const deadline = Date.now() + 20000;
  while (Date.now() < deadline) {
    if (await chromeAlive()) return;
    await delay(300);
  }
  throw new ApiError(500, 'chrome_start_failed', 'Chrome 启动超时');
}

async function getPage() {
  await ensureChrome();
  if (page && page.isOpen()) return page;
  if (pageConnecting) return pageConnecting;
  pageConnecting = (async () => {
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
    page = connection;
    return connection;
  })();
  try {
    return await pageConnecting;
  } finally {
    pageConnecting = null;
  }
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
  const responsePromise = waitForResponse(cdp, '/aweme/v1/web/search/item/', 25000);
  const address = `https://www.douyin.com/search/${encodeURIComponent(clean)}?type=video`;
  await cdp.send('Page.navigate', { url: address });
  const response = await responsePromise;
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
  const task = withPageLock(async () => {
    const cdp = await getPage();
    const current = await cdp.send('Runtime.evaluate', {
      expression: 'location.href',
      returnByValue: true
    });
    if (!String(current.result.value || '').startsWith('https://www.douyin.com/')) {
      await cdp.send('Page.navigate', { url: 'https://www.douyin.com/' });
      await delay(1200);
    }
    const responsePromise = waitForResponse(cdp, '/aweme/v1/web/aweme/detail/', 35000);
    await cdp.send('Page.navigate', { url: `https://www.douyin.com/video/${id}` });
    try {
      const response = await responsePromise;
      const body = await getResponseBody(cdp, response.requestId);
      const json = JSON.parse(responseBodyText(body));
      if (json.status_code !== 0 || !json.aweme_detail) {
        throw new ApiError(502, 'detail_error',
          json.status_msg || `视频详情返回错误 ${json.status_code}`);
      }
      return { info: json.aweme_detail, urls: extractUrls(json.aweme_detail.video || {}) };
    } catch (error) {
      const expression = `fetch('/aweme/v1/web/aweme/detail/?aweme_id=${id}'
        + '&device_platform=webapp&aid=6383&channel=channel_pc_web',
        {credentials: 'include'}).then(response => response.text())`;
      const result = await cdp.send('Runtime.evaluate', {
        expression,
        awaitPromise: true,
        returnByValue: true
      });
      if (!result.result || result.result.type !== 'string') throw error;
      const json = JSON.parse(result.result.value);
      if (json.status_code !== 0 || !json.aweme_detail) throw error;
      return { info: json.aweme_detail, urls: extractUrls(json.aweme_detail.video || {}) };
    }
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

async function fetchWithRedirects(address, headers, count = 0, signal) {
  if (count > 5) throw new Error('视频重定向过多');
  const response = await fetch(address, { headers, redirect: 'manual', signal });
  if ([301, 302, 303, 307, 308].includes(response.status)) {
    const location = response.headers.get('location');
    if (!location) throw new Error('视频重定向缺少地址');
    const next = new URL(location, address);
    const nextHeaders = { ...headers };
    if (!next.hostname.endsWith('douyin.com')) delete nextHeaders.Cookie;
    return fetchWithRedirects(next.toString(), nextHeaders, count + 1, signal);
  }
  return response;
}

async function downloadToFile(address, destination, cookie, signal) {
  let offset = 0;
  try {
    offset = (await fsp.stat(destination)).size;
  } catch {}
  const headers = {
    'User-Agent': userAgent(),
    Referer: 'https://www.douyin.com/',
    Accept: '*/*',
    'Accept-Language': 'zh-CN,zh;q=0.9'
  };
  if (cookie) headers.Cookie = cookie;
  if (offset > 0) headers.Range = `bytes=${offset}-`;
  const controller = new AbortController();
  const onExternalAbort = () => controller.abort(
    signal && signal.reason ? signal.reason : new Error('prepare_cancelled'));
  if (signal) {
    if (signal.aborted) onExternalAbort();
    else signal.addEventListener('abort', onExternalAbort, { once: true });
  }
  let idleTimer = null;
  const resetIdleTimer = () => {
    if (idleTimer) clearTimeout(idleTimer);
    idleTimer = setTimeout(() => {
      controller.abort(new Error('视频下载空闲超时'));
    }, 30000);
  };
  const totalTimer = setTimeout(() => {
    controller.abort(new Error('视频下载总超时'));
  }, 10 * 60 * 1000);
  resetIdleTimer();
  try {
    const response = await fetchWithRedirects(address, headers, 0, controller.signal);
    if (response.status === 416) {
      await fsp.unlink(destination).catch(() => {});
      if (offset > 0) return downloadToFile(address, destination, cookie, signal);
      throw new Error('视频服务器拒绝了续传');
    }
    if (response.status !== 200 && response.status !== 206) {
      throw new Error(`视频请求返回 HTTP ${response.status}`);
    }
    const type = response.headers.get('content-type') || '';
    if (!/video\/|application\/octet-stream/i.test(type)) {
      throw new Error(`视频地址返回了非视频内容: ${type}`);
    }
    const length = Number(response.headers.get('content-length')) || 0;
    if (length > MAX_VIDEO_BYTES) throw new Error('视频超过大小限制');
    if (!response.body) throw new Error('视频服务器没有返回数据');
    const append = response.status === 206 && offset > 0;
    const monitor = new Transform({
      transform(chunk, encoding, callback) {
        resetIdleTimer();
        callback(null, chunk);
      }
    });
    await pipeline(
      Readable.fromWeb(response.body),
      monitor,
      fs.createWriteStream(destination, { flags: append ? 'a' : 'w' })
    );
  } finally {
    if (idleTimer) clearTimeout(idleTimer);
    clearTimeout(totalTimer);
    if (signal) signal.removeEventListener('abort', onExternalAbort);
  }
}

async function ensureVideoCached(id, signal) {
  if (MEDIA_ID_RE.test(String(id))) {
    return ensureMediaFile(String(id), signal);
  }
  if (!/^\d{8,25}$/.test(String(id))) {
    throw new ApiError(400, 'invalid_id', '无效的视频 ID');
  }
  const target = path.join(CACHE_DIR, `${id}.mp4`);
  try {
    const stat = await fsp.stat(target);
    if (stat.size > 0) {
      if (smart) smart.touchCache(id);
      return target;
    }
  } catch {}
  let entry = pendingCaches.get(id);
  if (!entry) {
    const controller = new AbortController();
    const task = downloadVideoToCache(id, target, controller.signal)
      .finally(() => {
        if (pendingCaches.get(id) === entry) pendingCaches.delete(id);
      });
    entry = { task, controller, waiters: 0 };
    pendingCaches.set(id, entry);
  }
  entry.waiters += 1;
  let released = false;
  const release = () => {
    if (released) return;
    released = true;
    if (signal) signal.removeEventListener('abort', release);
    entry.waiters -= 1;
    if (entry.waiters > 0 || pendingCaches.get(id) !== entry) return;
    // Every caller went away. Stop a download that only exists to serve a
    // prepare request the TV has already abandoned.
    pendingCaches.delete(id);
    entry.controller.abort(new Error('prepare_cancelled'));
  };
  if (signal) {
    if (signal.aborted) {
      release();
      throw new ApiError(499, 'prepare_cancelled', '视频准备已取消');
    }
    signal.addEventListener('abort', release, { once: true });
  }
  try {
    return await entry.task;
  } finally {
    release();
  }
}

async function downloadVideoToCache(id, target, signal) {
  const detail = await resolveDetail(id);
  if (!detail.urls.length) {
    throw new ApiError(404, 'no_play_url', '这个视频没有可用的播放地址');
  }
  await fsp.mkdir(CACHE_DIR, { recursive: true });
  const cookies = (await getDouyinCookies())
    .map(cookie => `${cookie.name}=${cookie.value}`)
    .join('; ');
  const partial = `${target}.part`;
  let lastError;
  for (const address of detail.urls) {
    if (signal && signal.aborted) {
      throw new ApiError(499, 'prepare_cancelled', '视频准备已取消');
    }
    try {
      await fsp.unlink(partial).catch(() => {});
      await downloadToFile(address, partial, cookies, signal);
      await finishPartial(partial, target);
      const size = (await fsp.stat(target)).size;
      if (smart) smart.recordCacheDownload(id, size);
      console.log(`Cached video ${id} (${size} bytes)`);
      return target;
    } catch (error) {
      lastError = error;
      await fsp.unlink(partial).catch(() => {});
      if (signal && signal.aborted) break;
      console.warn(`Video candidate failed for ${id}: ${error.message}`);
    }
  }
  throw new ApiError(502, 'download_failed',
    lastError ? lastError.message : '视频下载失败');
}

async function finishPartial(partial, target) {
  for (let attempt = 0; attempt < 5; attempt++) {
    try {
      await fsp.rename(partial, target);
      return;
    } catch (error) {
      const existing = await fsp.stat(target).catch(() => null);
      if (existing && existing.size > 0) {
        // Another caller or a previous download already produced a valid file.
        await fsp.unlink(partial).catch(() => {});
        return;
      }
      if (attempt === 4) throw error;
      await delay(200 * (attempt + 1));
    }
  }
}

function serveFile(request, response, file) {
  const stat = fs.statSync(file);
  const range = request.headers.range;
  const ext = path.extname(file).slice(1).toLowerCase();
  response.setHeader('Content-Type', MEDIA_MIME[ext] || 'video/mp4');
  response.setHeader('Accept-Ranges', 'bytes');
  response.setHeader('Cache-Control', 'public, max-age=3600');
  if (range) {
    const match = /bytes=(\d*)-(\d*)/.exec(range);
    const start = match && match[1] ? Number(match[1]) : 0;
    let end = match && match[2] ? Number(match[2]) : stat.size - 1;
    if (!Number.isFinite(start) || !Number.isFinite(end)
        || start > end || start >= stat.size) {
      response.writeHead(416, { 'Content-Range': `bytes */${stat.size}` });
      response.end();
      return;
    }
    end = Math.min(end, stat.size - 1);
    response.writeHead(206, {
      'Content-Range': `bytes ${start}-${end}/${stat.size}`,
      'Content-Length': end - start + 1
    });
    fs.createReadStream(file, { start, end }).pipe(response);
    return;
  }
  response.writeHead(200, { 'Content-Length': stat.size });
  fs.createReadStream(file).pipe(response);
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
      mode: tv.mode,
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

function sendJson(response, status, value) {
  const body = JSON.stringify(value);
  response.writeHead(status, {
    'Content-Type': 'application/json; charset=utf-8',
    'Content-Length': Buffer.byteLength(body),
    'Cache-Control': 'no-store',
    'Access-Control-Allow-Origin': '*',
    'Access-Control-Allow-Headers': 'Content-Type, X-Device-Id',
    'Access-Control-Allow-Methods': 'GET, POST, PUT, DELETE, OPTIONS'
  });
  response.end(body);
}

function sendError(response, error) {
  if (error instanceof ApiError) {
    sendJson(response, error.status, { error: error.code, message: error.message });
    return;
  }
  if (error instanceof SmartError) {
    sendJson(response, error.status, { error: error.code, message: error.message });
    return;
  }
  console.error(error);
  sendJson(response, 500, { error: 'server_error', message: error.message });
}

function servePublicFile(response, name) {
  const file = path.join(PUBLIC_DIR, name);
  try {
    const body = fs.readFileSync(file);
    response.writeHead(200, {
      'Content-Type': 'text/html; charset=utf-8',
      'Content-Length': body.length,
      'Cache-Control': 'no-store'
    });
    response.end(body);
  } catch {
    response.writeHead(404, { 'Content-Type': 'text/plain; charset=utf-8' });
    response.end('Page is missing.');
  }
}

function serveAdmin(response) {
  servePublicFile(response, 'index.html');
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
  const now = Date.now();
  const interval = Math.max(1, Number(entry.intervalMinutes) || 60) * 60000;
  if (!force && Number(entry.lastRun) && now - Number(entry.lastRun) < interval) return;
  entry.lastRun = now;
  await saveConfig();
  try {
    const items = await searchDouyin(entry.keyword);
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

async function checkAuto(force = false) {
  if (autoRunning) return;
  autoRunning = true;
  try {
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

async function insertApprovedReviews(reviews, note) {
  let added = 0;
  const groups = new Map();
  for (const review of reviews || []) {
    const deviceId = review.deviceId || '';
    if (!groups.has(deviceId)) groups.set(deviceId, []);
    groups.get(deviceId).push({
      ...review.item,
      keyword: review.item.keyword || '人工审核',
      devices: deviceId ? [deviceId] : [],
      verdict: {
        ...(review.verdict || {}),
        decision: 'allow',
        source: 'admin',
        confidence: 1,
        reason: note || '家长审核通过',
        at: Date.now()
      }
    });
  }
  for (const [deviceId, items] of groups) {
    const inserted = await smart.insertItems(items, deviceId, '');
    added += inserted.added || 0;
  }
  return added;
}

const server = http.createServer(async (request, response) => {
  try {
    const url = new URL(request.url, `http://${request.headers.host || 'localhost'}`);
    if (request.method === 'OPTIONS') {
      response.writeHead(204, {
        'Access-Control-Allow-Origin': '*',
        'Access-Control-Allow-Headers': 'Content-Type, X-Device-Id',
        'Access-Control-Allow-Methods': 'GET, POST, PUT, DELETE, OPTIONS'
      });
      response.end();
      return;
    }
    const route = `${request.method} ${url.pathname}`;
    if (route === 'GET /') {
      serveAdmin(response);
      return;
    }
    if (route === 'GET /remote' || route === 'GET /remote.html') {
      servePublicFile(response, 'remote.html');
      return;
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
      sendJson(response, 200, await status());
      return;
    }
    if (route === 'GET /api/events') {
      response.writeHead(200, {
        'Content-Type': 'text/event-stream; charset=utf-8',
        'Cache-Control': 'no-cache, no-transform',
        'Connection': 'keep-alive',
        'X-Accel-Buffering': 'no',
        'Access-Control-Allow-Origin': '*'
      });
      response.write('retry: 3000\n\n');
      response.write('event: hello\ndata: {"ok":true}\n\n');
      eventClients.add(response);
      request.on('close', () => eventClients.delete(response));
      return;
    }
    if (route === 'GET /api/playlist') {
      const requested = url.searchParams.get('deviceId') || '';
      const deviceId = /^[A-Za-z0-9_-]{8,64}$/.test(requested)
        ? requested : deviceIdFrom(request);
      const items = playlist
        .filter(item => visibleToDevice(item, deviceId)
          && (isMediaItem(item) || !isPlayedFor(item, deviceId)))
        .map(item => publicItem(item, deviceId));
      sendJson(response, 200, {
        items,
        defaultKeywords: config.defaultKeywords,
        todayWatchMs: watchSummary(deviceId).todayMs,
        dailyGoalMinutes: config.dailyGoalMinutes,
        dailyGoalPause: config.dailyGoalPause
      });
      return;
    }
    if (route === 'POST /api/tv-state') {
      const body = await readBody(request);
      const state = rememberTvState(deviceIdFrom(request), body, request);
      sendJson(response, 200, { ok: true, state });
      return;
    }
    if (route === 'GET /api/tv-state') {
      const requested = url.searchParams.get('deviceId') || '';
      const targetId = /^[A-Za-z0-9_-]{8,64}$/.test(requested) ? requested : '';
      const state = targetId ? tvStates.get(targetId) || null : latestTvState();
      sendJson(response, 200, {
        online: Boolean(state && Date.now() - state.updatedAt <= TV_STATE_TTL_MS),
        state: state || null,
        devices: publicDevices()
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
      const id = decodeURIComponent(url.pathname.slice('/api/devices/'.length));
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
      const deviceId = /^[A-Za-z0-9_-]{8,64}$/.test(requested)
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
        'setMode', 'setSleepTimer'];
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
      const keyword = url.searchParams.get('q') || '';
      const results = await searchDouyin(keyword);
      const deviceId = deviceIdFrom(request);
      const reviewed = await smartReview(results, deviceId, 'search');
      sendJson(response, 200, {
        results: reviewed.items.map(item => publicItem(item, deviceId)),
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
      const requested = /^[A-Za-z0-9_-]{8,64}$/.test(String(body.deviceId || ''))
        ? String(body.deviceId) : '';
      const deviceId = requested || deviceIdFrom(request);
      const results = await searchDouyin(body.keyword);
      const reviewed = await smartReview(results, deviceId, 'search');
      let added = 0;
      let duplicates = 0;
      if (body.add !== false) {
        const source = body.force === true ? reviewed.items : reviewed.allowed;
        const deduped = smart
          ? smart.dedupeItems(source, deviceId)
          : { items: source, duplicates: [] };
        const tagged = deviceId && body.shared !== true
          ? deduped.items.map(item => ({ ...item, devices: [deviceId] }))
          : deduped.items;
        added = addItems(tagged);
        duplicates = deduped.duplicates.length;
      }
      if (added) {
        await savePlaylist();
        playlistChanged();
      }
      sendJson(response, 200, {
        results: reviewed.items.map(item => publicItem(item, deviceId)),
        added,
        duplicates,
        summary: {
          allowed: reviewed.allowed.length,
          rejected: reviewed.result ? reviewed.result.rejected.length : 0,
          pending: reviewed.result ? reviewed.result.pending.length : 0,
          degraded: reviewed.result ? reviewed.result.degraded : false
        },
        items: playlist.map(item => publicItem(item, deviceId))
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
        items: playlist.map(item => publicItem(item, deviceId))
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
      if (deviceId && body.deviceId) {
        item.devices = [deviceId];
      }
      if (smart && smart.config.enabled) {
        const reviewed = await smartReview([item], deviceId, 'manual');
        const annotated = reviewed.items[0];
        if (annotated && annotated.verdict) item.verdict = annotated.verdict;
        if (body.force !== true && !reviewed.allowed.length) {
          const reason = item.verdict && item.verdict.reason
            ? item.verdict.reason : '内容未通过智能审核';
          throw new ApiError(422, 'content_not_allowed', reason);
        }
        if (body.force === true && (!item.verdict || item.verdict.decision !== 'allow')) {
          item.verdict = {
            ...(item.verdict || {}),
            decision: 'allow',
            audience: 'general',
            confidence: 1,
            source: 'admin',
            reason: '管理员手动放行',
            at: Date.now()
          };
        }
      }
      addItems([item]);
      await savePlaylist();
      playlistChanged();
      sendJson(response, 200, {
        ok: true,
        item: publicItem(item, deviceId),
        items: playlist.map(entry => publicItem(entry, deviceId))
      });
      return;
    }
    if (route === 'POST /api/playlist/assign') {
      const body = await readBody(request);
      const id = String(body.id || '');
      if (!ITEM_ID_RE.test(id)) {
        throw new ApiError(400, 'invalid_id', '视频 ID 无效');
      }
      const item = playlist.find(entry => entry.id === id);
      if (!item) {
        throw new ApiError(404, 'item_not_found', '视频不在队列中');
      }
      const target = String(body.deviceId || '');
      if (target && !/^[A-Za-z0-9_-]{8,64}$/.test(target)) {
        throw new ApiError(400, 'invalid_device', '设备标识无效');
      }
      if (target) {
        item.devices = [target];
      } else {
        delete item.devices;
      }
      await savePlaylist();
      playlistChanged();
      const deviceId = deviceIdFrom(request);
      sendJson(response, 200, {
        ok: true,
        item: publicItem(item, deviceId)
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
      const file = path.join(SUBTITLE_DIR, `${id}.srt`);
      if (text.trim()) {
        await fsp.writeFile(file, text, 'utf8');
      } else {
        await fsp.unlink(file).catch(() => {});
      }
      sendJson(response, 200, { ok: true, id, hasSubtitle: Boolean(text.trim()) });
      return;
    }
    if (route.startsWith('DELETE /api/playlist/')) {
      const id = decodeURIComponent(url.pathname.slice('/api/playlist/'.length));
      playlist = playlist.filter(item => item.id !== id);
      await savePlaylist();
      playlistChanged();
      const deviceId = deviceIdFrom(request);
      sendJson(response, 200, {
        ok: true,
        items: playlist.map(item => publicItem(item, deviceId))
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
      recordProgress(deviceId, id, position);
      const mediaItem = playlist.find(entry =>
        entry.id === id && isMediaItem(entry));
      if (mediaItem && duration > 0
          && (!Number(mediaItem.duration) || Number(mediaItem.duration) <= 0)) {
        mediaItem.duration = Math.round(duration);
        await savePlaylist();
        playlistChanged();
      }
      if (watchMs > 0 || duration > 0) {
        const item = playlist.find(entry => entry.id === id);
        recordWatch(deviceId, id, position, duration, watchMs,
          item ? item.title : '');
      }
      await saveProgress();
      if (watchDirty) await saveWatch();
      if (smart) {
        const item = playlist.find(entry => entry.id === id);
        if (item && !isMediaItem(item)) {
          try {
            smart.onProgress(deviceId, item, position,
              duration || item.duration, watchMs);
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
      const deviceId = requested || deviceIdFrom(request);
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
      if (isMediaItem(item)) {
        sendJson(response, 200, {
          ok: true, played: false, nextId: '', recommending: false
        });
        return;
      }
      if (!smart) {
        sendJson(response, 200, {
          ok: true, played: false, nextId: '', recommending: false
        });
        return;
      }
      const result = smart.onPlaybackEvent(
        deviceId, item, String(body.event || ''), body);
      sendJson(response, 200, { ok: true, ...result });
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
      sendJson(response, 200, { ok: true, config });
      return;
    }
    if (route === 'GET /api/smart/status') {
      if (!smart) throw new ApiError(503, 'smart_unavailable', '智能模块未启动');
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
    if (route === 'GET /api/smart/review') {
      if (!smart) throw new ApiError(503, 'smart_unavailable', '智能模块未启动');
      const wanted = ['pending', 'approved', 'rejected'].includes(
        url.searchParams.get('status')) ? url.searchParams.get('status') : 'pending';
      const limit = Number(url.searchParams.get('limit')) || 100;
      sendJson(response, 200, {
        ok: true,
        reviews: smart.listReviews(wanted, limit)
      });
      return;
    }
    if (route === 'POST /api/smart/review/batch') {
      if (!smart) throw new ApiError(503, 'smart_unavailable', '智能模块未启动');
      const body = await readBody(request);
      const result = await smart.decideReviewsBatch(
        body.ids, String(body.decision || ''), body.note, 'admin');
      const added = await insertApprovedReviews(result.approved, body.note);
      sendJson(response, 200, {
        ok: true,
        approved: result.approved.length,
        rejected: result.rejected.length,
        failed: result.failed,
        added
      });
      return;
    }
    if (route === 'POST /api/smart/review/recheck') {
      if (!smart) throw new ApiError(503, 'smart_unavailable', '智能模块未启动');
      const body = await readBody(request);
      const result = await smart.recheckReviews(body.ids, 'admin');
      const added = await insertApprovedReviews(result.approved, '按当前规则重新审核通过');
      sendJson(response, 200, {
        ok: true,
        approved: result.approved.length,
        rejected: result.rejected.length,
        pending: result.pending.length,
        added
      });
      return;
    }
    if (route.startsWith('POST /api/smart/review/')) {
      if (!smart) throw new ApiError(503, 'smart_unavailable', '智能模块未启动');
      const id = decodeURIComponent(url.pathname.slice('/api/smart/review/'.length));
      if (!/^\d{8,25}$/.test(id)) {
        throw new ApiError(400, 'invalid_id', '视频 ID 无效');
      }
      const body = await readBody(request);
      const result = await smart.decideReview(
        id, String(body.decision || ''), body.note, 'admin');
      if (result.item) {
        const review = result.review;
        await smart.insertItems([{
          ...result.item,
          keyword: review.item.keyword || '人工审核',
          devices: review.deviceId ? [review.deviceId] : [],
          verdict: {
            ...(review.verdict || {}),
            decision: 'allow',
            source: 'admin',
            confidence: 1,
            reason: body.note || '家长审核通过',
            at: Date.now()
          }
        }], review.deviceId || '', '');
      }
      sendJson(response, 200, { ok: true, ...result });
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
      if (!/^\d{8,25}$/.test(id)) {
        throw new ApiError(400, 'invalid_id', '视频 ID 无效');
      }
      const result = smart.feedback(
        deviceId, id, String(body.action || ''), body.item);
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
      const url = cleanText(body.url).slice(0, 2000);
      if (!/^https?:\/\//i.test(url)) {
        throw new ApiError(400, 'invalid_url', '请输入有效的视频链接');
      }
      const id = mediaIdFor('link', url);
      if (config.mediaLinks.some(link => link.id === id)) {
        throw new ApiError(409, 'duplicate_link', '这个视频链接已经存在');
      }
      const link = normalizeMediaLinks([{
        url,
        title: body.title,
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
      scheduleMediaDownload(link);
      const deviceId = deviceIdFrom(request);
      sendJson(response, 200, {
        ok: true,
        link,
        media: mediaStatus(),
        items: playlist.map(item => publicItem(item, deviceId))
      });
      return;
    }
    if (route.startsWith('POST /api/media/links/')) {
      const id = decodeURIComponent(
        url.pathname.slice('/api/media/links/'.length));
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
          item.title = link.title;
          item.url = link.url;
          item.ext = link.ext;
          item.mimeType = MEDIA_MIME[link.ext] || 'video/mp4';
        }
        if (body.download === true) {
          abortMediaDownload(id);
          await fsp.unlink(mediaLinkPath(link)).catch(() => {});
          await fsp.unlink(`${mediaLinkPath(link)}.part`).catch(() => {});
          mediaLinkState.delete(id);
        }
        scheduleMediaDownload(link);
      } else {
        abortMediaDownload(id);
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
        items: playlist.map(item => publicItem(item, deviceId))
      });
      return;
    }
    if (route.startsWith('DELETE /api/media/links/')) {
      const id = decodeURIComponent(
        url.pathname.slice('/api/media/links/'.length));
      const index = config.mediaLinks.findIndex(entry => entry.id === id);
      if (index < 0) {
        throw new ApiError(404, 'link_not_found', '媒体链接不存在');
      }
      const [link] = config.mediaLinks.splice(index, 1);
      abortMediaDownload(id);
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
        items: playlist.map(item => publicItem(item, deviceId))
      });
      return;
    }
    if (route === 'POST /api/crash-report') {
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
      if (body.dailyGoalMinutes !== undefined) {
        config.dailyGoalMinutes = Math.max(0, Math.min(600,
          Number(body.dailyGoalMinutes) || 0));
      }
      if (body.dailyGoalPause !== undefined) {
        config.dailyGoalPause = Boolean(body.dailyGoalPause);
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
      sendJson(response, 200, { ok: true, config });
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
        items: playlist.map(item => publicItem(item, deviceId))
      });
      return;
    }
    if (route === 'POST /api/login') {
      sendJson(response, 200, await openLoginPage());
      return;
    }
    if (route.startsWith('GET /api/prepare/')) {
      const id = decodeURIComponent(url.pathname.slice('/api/prepare/'.length));
      const controller = new AbortController();
      const cancel = () => controller.abort(new Error('prepare_cancelled'));
      response.on('close', cancel);
      try {
        const file = await ensureVideoCached(id, controller.signal);
        const stat = await fsp.stat(file);
        sendJson(response, 200, { ok: true, id, size: stat.size });
      } finally {
        response.off('close', cancel);
      }
      return;
    }
    if (route.startsWith('GET /api/subtitle/')) {
      const id = decodeURIComponent(url.pathname.slice('/api/subtitle/'.length));
      if (!ITEM_ID_RE.test(id)) {
        throw new ApiError(400, 'invalid_id', '视频 ID 无效');
      }
      let text = '';
      try {
        text = await fsp.readFile(path.join(SUBTITLE_DIR, `${id}.srt`), 'utf8');
      } catch {}
      sendJson(response, 200, { id, hasSubtitle: Boolean(text.trim()), text });
      return;
    }
    if (route.startsWith('GET /api/video/')) {
      const id = decodeURIComponent(url.pathname.slice('/api/video/'.length));
      const file = await ensureVideoCached(id);
      serveFile(request, response, file);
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
  await loadConfig();
  await loadPlaylist();
  await loadProgress();
  await loadDevices();
  await loadWatch();
  smart = new SmartService({
    dataDir: DATA_DIR,
    cacheDir: CACHE_DIR,
    search: searchDouyin,
    getPlaylist: () => playlist,
    savePlaylist,
    playlistChanged,
    trimPlaylist,
    getWatch: () => watch,
    saveWatch,
    getDevices: publicDevices,
    getFilters: () => config.filters,
    getProgress: () => progress
  });
  await smart.load();
  server.listen(PORT, '0.0.0.0', () => {
    console.log(`Family TV server listening on http://${lanAddress()}:${PORT}`);
    console.log(`Admin page: http://${lanAddress()}:${PORT}/`);
    console.log(`Chrome profile: ${PROFILE_DIR}`);
    console.log(`Media folder: ${MEDIA_DIR}`);
  });
  setTimeout(() => checkAuto().catch(error => console.warn(error.message)), 4000);
  startMediaSyncLoop();
  setInterval(() => checkAuto().catch(error => console.warn(error.message)), 60000);
  setInterval(() => {
    if (devicesDirty) saveDevices().catch(() => {});
    if (watchDirty) saveWatch().catch(() => {});
  }, 15000).unref();
  setInterval(() => {
    for (const response of eventClients) {
      try {
        response.write(': ping\n\n');
      } catch {
        eventClients.delete(response);
      }
    }
  }, 20000).unref();
}

process.on('unhandledRejection', error => {
  console.error('Unhandled rejection:', error);
});

process.on('SIGINT', shutdown);
process.on('SIGTERM', shutdown);

let shuttingDown = false;
function shutdown() {
  if (shuttingDown) return;
  shuttingDown = true;
  if (page) page.close();
  if (chromeProcess) {
    try {
      chromeProcess.kill();
    } catch {}
  }
  server.close(() => process.exit(0));
  setTimeout(() => process.exit(0), 2000).unref();
}

main().catch(error => {
  console.error('Fatal:', error);
  process.exit(1);
});
