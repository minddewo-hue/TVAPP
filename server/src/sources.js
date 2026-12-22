'use strict';

const fs = require('node:fs');
const fsp = require('node:fs/promises');
const path = require('node:path');
const crypto = require('node:crypto');
const { execFile } = require('node:child_process');
const { promisify } = require('node:util');

const execFileAsync = promisify(execFile);

const UA = 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 '
  + '(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36';
const PROVIDERS = [
  {
    id: 'archive',
    name: 'Internet Archive',
    hint: '公版纪录片与教育片，直链较慢，服务端下载后播放'
  },
  {
    id: 'youtube',
    name: 'YouTube',
    hint: '官方频道与免费完整片，服务端下载后播放'
  },
  {
    id: 'bilibili',
    name: 'B站',
    hint: '纪录片分区优先，服务端下载后播放'
  },
  {
    id: 'pt',
    name: 'PT / 迅雷',
    hint: '下载到媒体文件夹后自动入库'
  }
];
const YOUTUBE_CHANNELS = [
  { handle: 'BBCEarth', name: 'BBC Earth' },
  { handle: 'PBS', name: 'PBS' },
  { handle: 'NatGeo', name: 'National Geographic' },
  { handle: 'NASA', name: 'NASA' },
  { handle: 'DWDocumentary', name: 'DW Documentary' },
  { handle: 'FreeDocumentary', name: 'Free Documentary' }
];
const YOUTUBE_AUTH_COOKIES = new Set([
  'SID', 'SAPISID', '__Secure-3PAPISID', 'LOGIN_INFO'
]);
const BILIBILI_AUTH_COOKIES = new Set(['SESSDATA', 'bili_jct']);
const BILIBILI_DOC_TID = '177';
const YOUTUBE_LOGIN_URL = 'https://www.youtube.com/signin?next=%2F';
const BILIBILI_LOGIN_URL = 'https://passport.bilibili.com/login';
const MIXIN_KEY_ENC_TAB = [
  46, 47, 18, 2, 53, 8, 23, 32, 15, 50, 10, 31, 58, 3, 45, 35,
  27, 43, 5, 49, 33, 9, 42, 19, 29, 28, 14, 39, 12, 38, 41, 13,
  37, 48, 7, 16, 24, 55, 40, 61, 26, 17, 0, 1, 60, 51, 30, 4,
  22, 25, 54, 21, 56, 59, 6, 63, 57, 62, 11, 36, 20, 34, 44, 52
];
const VIDEO_EXTS = new Set([
  'mp4', 'm4v', 'mov', 'mkv', 'webm', 'avi', 'ogv', 'mpg', 'mpeg'
]);
const EXT_PRIORITY = {
  mp4: 100,
  m4v: 95,
  mov: 90,
  webm: 80,
  mkv: 75,
  avi: 60,
  mpg: 55,
  mpeg: 55,
  ogv: 50
};
const SOURCE_COOKIE_FILE = 'source-cookies.json';

class SourceError extends Error {
  constructor(status, code, message) {
    super(message);
    this.status = status;
    this.code = code;
  }
}

function cleanText(value, max = 300) {
  return String(value == null ? '' : value)
    .replace(/\s+/g, ' ')
    .trim()
    .slice(0, max);
}

function decodeHtml(value) {
  return String(value == null ? '' : value)
    .replace(/&nbsp;/gi, ' ')
    .replace(/&amp;/gi, '&')
    .replace(/&lt;/gi, '<')
    .replace(/&gt;/gi, '>')
    .replace(/&quot;/gi, '"')
    .replace(/&#39;/gi, "'")
    .replace(/&#(\d+);/g, (match, code) => {
      const value = Number(code);
      return Number.isFinite(value) ? String.fromCharCode(value) : match;
    });
}

function stripHtml(value) {
  return cleanText(decodeHtml(value).replace(/<[^>]*>/g, ' '), 1000);
}

function extOf(name) {
  return path.extname(String(name || '')).slice(1).toLowerCase();
}

function isVideoFile(name) {
  return VIDEO_EXTS.has(extOf(name));
}

function archiveHasVideo(doc) {
  const formats = Array.isArray(doc.format)
    ? doc.format : (doc.format ? [doc.format] : []);
  return formats.some(format => (
    /mpeg4|h\.264|ogg video|matroska|webm|avi|windows media|quicktime|mpeg2|flash video|real media/i
      .test(String(format))
  ));
}

function parseDuration(value) {
  if (typeof value === 'number' && Number.isFinite(value)) {
    return Math.max(0, Math.round(value));
  }
  const text = String(value == null ? '' : value).trim();
  if (!text) return 0;
  if (/^\d+(?:\.\d+)?$/.test(text)) return Math.max(0, Math.round(Number(text)));
  const parts = text.split(':').map(part => Number(part.trim()));
  if (!parts.length || parts.some(part => !Number.isFinite(part))) return 0;
  if (parts.length === 2) return parts[0] * 60 + parts[1];
  if (parts.length === 3) return parts[0] * 3600 + parts[1] * 60 + parts[2];
  return 0;
}

function parseRuntime(value) {
  if (Array.isArray(value)) value = value[0];
  return parseDuration(value);
}

async function fetchJson(url, options = {}, timeoutMs = 20000) {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), timeoutMs);
  try {
    const response = await fetch(url, {
      redirect: 'follow',
      ...options,
      signal: controller.signal
    });
    if (!response.ok) {
      throw new SourceError(502, 'upstream_error',
        `上游返回 HTTP ${response.status}`);
    }
    return await response.json();
  } finally {
    clearTimeout(timer);
  }
}

async function findFile(dir, name, depth) {
  if (depth < 0) return '';
  let entries;
  try {
    entries = await fsp.readdir(dir, { withFileTypes: true });
  } catch {
    return '';
  }
  for (const entry of entries) {
    const full = path.join(dir, entry.name);
    if (entry.isFile() && entry.name.toLowerCase() === name.toLowerCase()) {
      return full;
    }
    if (entry.isDirectory()) {
      const found = await findFile(full, name, depth - 1);
      if (found) return found;
    }
  }
  return '';
}

async function findOnPath(name) {
  try {
    const { stdout } = await execFileAsync('where.exe', [name], {
      timeout: 10000,
      windowsHide: true
    });
    return stdout.split(/\r?\n/).map(line => line.trim()).find(Boolean) || '';
  } catch {
    return '';
  }
}

async function findFfmpeg(name = 'ffmpeg') {
  const override = process.env[`${name.toUpperCase()}_PATH`];
  if (override && fs.existsSync(override)) return override;
  const localAppData = process.env.LOCALAPPDATA || '';
  const candidates = [
    path.join(localAppData, 'Microsoft', 'WinGet', 'Links', `${name}.exe`),
    path.join('C:\\Program Files', 'ffmpeg', 'bin', `${name}.exe`),
    path.join('C:\\ffmpeg', 'bin', `${name}.exe`),
    path.join(process.env.ProgramData || 'C:\\ProgramData', 'chocolatey', 'bin', `${name}.exe`)
  ];
  for (const candidate of candidates) {
    if (fs.existsSync(candidate)) return candidate;
  }
  const packages = path.join(localAppData, 'Microsoft', 'WinGet', 'Packages');
  if (fs.existsSync(packages)) {
    let entries;
    try {
      entries = await fsp.readdir(packages);
    } catch {
      entries = [];
    }
    for (const entry of entries) {
      if (!/ffmpeg/i.test(entry)) continue;
      const found = await findFile(path.join(packages, entry), `${name}.exe`, 4);
      if (found) return found;
    }
  }
  return findOnPath(name);
}

async function commandVersion(command, args) {
  try {
    const { stdout } = await execFileAsync(command, args, {
      timeout: 15000,
      windowsHide: true,
      env: { ...process.env, PYTHONUTF8: '1', PYTHONIOENCODING: 'utf-8' }
    });
    return cleanText(stdout, 80);
  } catch {
    return '';
  }
}

function pickArchiveFile(files) {
  const candidates = files
    .filter(file => file && isVideoFile(file.name))
    .map(file => {
      const ext = extOf(file.name);
      const size = Number(file.size) || 0;
      let score = EXT_PRIORITY[ext] || 0;
      if (size && size < 20 * 1024 * 1024) score -= 30;
      if (size && size > 4 * 1024 ** 3) score -= 40;
      if (/\.512kb\./i.test(file.name)) score -= 35;
      if (/\.ogv$/i.test(file.name)) score -= 20;
      if (/h\.264|mpeg4/i.test(String(file.format || ''))) score += 10;
      return { file, ext, size, score };
    });
  if (!candidates.length) return null;
  candidates.sort((first, second) => {
    if (second.score !== first.score) return second.score - first.score;
    return second.size - first.size;
  });
  return candidates[0];
}

function encodeArchivePath(name) {
  return String(name)
    .split('/')
    .map(part => encodeURIComponent(part))
    .join('/');
}

function wbiFileName(url) {
  try {
    return new URL(url).pathname.split('/').pop().replace(/\.[^.]+$/, '');
  } catch {
    return '';
  }
}

function wbiMixinKey(rawKey) {
  return MIXIN_KEY_ENC_TAB
    .slice(0, 32)
    .map(index => rawKey[index] || '')
    .join('');
}

function wbiFilterValue(value) {
  return String(value == null ? '' : value).replace(/[!'()*]/g, '');
}

function archiveIdentifierFrom(value) {
  let text = cleanText(value, 2000);
  if (/^https?:\/\//i.test(text)) {
    try {
      const url = new URL(text);
      const match = url.pathname.match(/\/details\/([^/]+)/i)
        || url.pathname.match(/\/download\/([^/]+)/i);
      if (match) {
        try {
          text = decodeURIComponent(match[1]);
        } catch {
          text = match[1];
        }
      }
    } catch {
      // Keep the original value and let the identifier check report it.
    }
  }
  return text;
}

class SourceService {
  constructor(options = {}) {
    this.dataDir = options.dataDir || path.join(__dirname, '..', 'data');
    this.cookieDir = path.join(this.dataDir, 'yt-dlp-cookies');
    this.cookieFile = path.join(this.dataDir, SOURCE_COOKIE_FILE);
    this.mediaDir = options.mediaDir || path.join(__dirname, '..', 'media');
    this.ptDir = path.join(this.mediaDir, 'PT');
    this.maxBytes = Number(options.maxBytes) || 20 * 1024 ** 3;
    this.ytdlpPath = process.env.YTDLP_PATH || 'yt-dlp';
    this.ytdlpSemaphore = options.ytdlpSemaphore || null;
    this.tools = { ytdlp: '', ffmpeg: '', ffprobe: '' };
    this.toolsAt = 0;
    this.ffmpegDir = '';
    this.savedCookies = {};
    this.biliCookie = '';
    this.biliCookieAt = 0;
    this.biliWbi = '';
    this.biliWbiAt = 0;
  }

  providers() {
    return PROVIDERS.map(provider => ({ ...provider }));
  }

  async load() {
    try {
      const saved = JSON.parse(await fsp.readFile(this.cookieFile, 'utf8'));
      this.savedCookies = saved && typeof saved === 'object' ? saved : {};
    } catch {
      this.savedCookies = {};
    }
    await this.detectTools();
  }

  async detectTools(force = false) {
    if (!force && this.toolsAt && Date.now() - this.toolsAt < 60000) {
      return this.tools;
    }
    const ytdlp = await commandVersion(this.ytdlpPath, ['--version']);
    const ffmpeg = ytdlp ? await findFfmpeg('ffmpeg') : '';
    const ffprobe = ffmpeg
      ? (await findFile(path.dirname(ffmpeg), 'ffprobe.exe', 0) || await findOnPath('ffprobe'))
      : '';
    this.tools = { ytdlp, ffmpeg, ffprobe };
    this.toolsAt = Date.now();
    this.ffmpegDir = ffmpeg ? path.dirname(ffmpeg) : '';
    return this.tools;
  }

  async status() {
    await this.detectTools();
    const ptExists = fs.existsSync(this.ptDir);
    return {
      ok: true,
      providers: this.providers(),
      tools: { ...this.tools },
      cookies: {
        bilibili: Boolean(this.cookieFor('bilibili')),
        youtube: Boolean(this.cookieFor('youtube'))
      },
      channels: YOUTUBE_CHANNELS.map(channel => ({ ...channel })),
      pt: {
        folder: this.mediaDir,
        subfolder: this.ptDir,
        exists: ptExists
      },
      loginUrls: {
        youtube: YOUTUBE_LOGIN_URL,
        bilibili: BILIBILI_LOGIN_URL
      }
    };
  }

  cookieFor(provider) {
    const saved = cleanText(this.savedCookies[provider], 8000);
    if (saved) return saved;
    if (provider === 'bilibili') {
      return cleanText(process.env.BILIBILI_COOKIE, 8000);
    }
    if (provider === 'youtube') {
      return cleanText(process.env.YOUTUBE_COOKIE, 8000);
    }
    return '';
  }

  loginUrl(provider) {
    if (provider === 'youtube') return YOUTUBE_LOGIN_URL;
    if (provider === 'bilibili') return BILIBILI_LOGIN_URL;
    throw new SourceError(400, 'invalid_provider', '该平台不支持浏览器登录');
  }

  async preparePt() {
    await fsp.mkdir(this.ptDir, { recursive: true });
    return { ok: true, folder: this.mediaDir, subfolder: this.ptDir, exists: true };
  }

  cookiePath(provider) {
    return path.join(this.cookieDir, `${provider}.txt`);
  }

  cookieArgs(provider) {
    const cookie = this.cookieFor(provider);
    if (!cookie) return [];
    const file = this.cookiePath(provider);
    if (!fs.existsSync(file)) return [];
    return ['--cookies', file];
  }

  cookieAttempts(provider) {
    const cookie = this.cookieArgs(provider);
    if (!cookie.length) return [[]];
    // YouTube accounts in the SABR-only experiment often reject cookie clients,
    // while public videos work without cookies. Bilibili needs cookies for 1080p.
    return provider === 'youtube'
      ? [[], cookie]
      : [cookie, []];
  }

  async saveCookie(provider, value) {
    if (!['bilibili', 'youtube'].includes(provider)) {
      throw new SourceError(400, 'invalid_provider', '未知片源');
    }
    const cookie = cleanText(value, 8000);
    if (!cookie) {
      delete this.savedCookies[provider];
      await fsp.unlink(this.cookiePath(provider)).catch(() => {});
    } else {
      await this.writeCookieFile(provider, cookie);
      this.savedCookies[provider] = cookie;
    }
    await fsp.writeFile(this.cookieFile, JSON.stringify(this.savedCookies, null, 2), 'utf8');
    if (provider === 'bilibili') {
      this.biliCookie = '';
      this.biliCookieAt = 0;
    }
  }

  async writeCookieFile(provider, cookie) {
    const domain = provider === 'bilibili' ? '.bilibili.com' : '.youtube.com';
    const lines = ['# Netscape HTTP Cookie File'];
    const ignored = new Set([
      'path', 'domain', 'expires', 'max-age', 'secure', 'httponly',
      'samesite', 'partitioned', 'priority'
    ]);
    const header = cookie.replace(/^cookie:\s*/i, '');
    for (const part of header.split(';')) {
      const index = part.indexOf('=');
      if (index <= 0) continue;
      const name = part.slice(0, index).trim();
      const value = part.slice(index + 1).trim();
      if (!name || !value || ignored.has(name.toLowerCase())) continue;
      lines.push([domain, 'TRUE', '/', 'TRUE', '0', name, value].join('\t'));
    }
    if (lines.length === 1) {
      throw new SourceError(400, 'invalid_cookie', 'Cookie 格式无法识别');
    }
    await fsp.mkdir(this.cookieDir, { recursive: true });
    await fsp.writeFile(this.cookiePath(provider), `${lines.join('\n')}\n`, 'utf8');
  }

  async saveBrowserCookies(provider, cookies) {
    if (!['bilibili', 'youtube'].includes(provider)) {
      throw new SourceError(400, 'invalid_provider', '未知片源');
    }
    const required = provider === 'bilibili'
      ? BILIBILI_AUTH_COOKIES : YOUTUBE_AUTH_COOKIES;
    const list = (Array.isArray(cookies) ? cookies : [])
      .filter(cookie => cookie && cookie.name && cookie.value);
    const names = new Set(list.map(cookie => cookie.name));
    if (![...required].some(name => names.has(name))) {
      throw new SourceError(401, 'login_required',
        provider === 'bilibili'
          ? '浏览器里还没有检测到 B站登录状态，请先在 Chrome 窗口完成登录'
          : '浏览器里还没有检测到 YouTube 登录状态，请先在 Chrome 窗口完成登录');
    }
    await this.writeBrowserCookieFile(provider, list);
    const header = list
      .slice(0, 80)
      .map(cookie => `${cookie.name}=${cookie.value}`)
      .join('; ');
    this.savedCookies[provider] = header.slice(0, 8000);
    await fsp.writeFile(
      this.cookieFile, JSON.stringify(this.savedCookies, null, 2), 'utf8'
    );
    if (provider === 'bilibili') {
      this.biliCookie = '';
      this.biliCookieAt = 0;
      this.biliWbi = '';
      this.biliWbiAt = 0;
    }
    return { ok: true, provider, cookieCount: list.length };
  }

  async writeBrowserCookieFile(provider, cookies) {
    const domain = provider === 'bilibili' ? '.bilibili.com' : '.youtube.com';
    const lines = ['# Netscape HTTP Cookie File'];
    for (const cookie of cookies) {
      const cookieDomain = String(cookie.domain || domain);
      const includeSub = cookieDomain.startsWith('.') ? 'TRUE' : 'FALSE';
      const expires = Number(cookie.expires) > 0
        ? Math.floor(Number(cookie.expires)) : 0;
      const prefix = cookie.httpOnly ? '#HttpOnly_' : '';
      lines.push([
        prefix + cookieDomain,
        includeSub,
        cookie.path || '/',
        cookie.secure ? 'TRUE' : 'FALSE',
        expires,
        cookie.name,
        cookie.value
      ].join('\t'));
    }
    await fsp.mkdir(this.cookieDir, { recursive: true });
    await fsp.writeFile(this.cookiePath(provider), `${lines.join('\n')}\n`, 'utf8');
  }

  childEnv() {
    return {
      ...process.env,
      PYTHONUTF8: '1',
      PYTHONIOENCODING: 'utf-8',
      PATH: this.ffmpegDir
        ? `${this.ffmpegDir}${path.delimiter}${process.env.PATH || ''}`
        : process.env.PATH || ''
    };
  }

  async ytdlpJson(args, options = {}) {
    await this.detectTools();
    if (!this.tools.ytdlp) {
      throw new SourceError(503, 'ytdlp_missing',
        '服务端没有找到 yt-dlp，请先安装：pip install -U yt-dlp');
    }
    const runYtdlp = async () => {
      const { stdout } = await execFileAsync(this.ytdlpPath, [
        '--no-warnings',
        '--no-progress',
        '--ignore-config',
        ...(options.flat ? ['--flat-playlist'] : []),
        '--dump-single-json',
        ...args
      ], {
        timeout: options.timeoutMs || 60000,
        signal: options.signal,
        maxBuffer: 32 * 1024 * 1024,
        windowsHide: true,
        env: this.childEnv()
      });
      return JSON.parse(stdout);
    };
    return this.ytdlpSemaphore && typeof this.ytdlpSemaphore.run === 'function'
      ? this.ytdlpSemaphore.run(runYtdlp)
      : runYtdlp();
  }

  async ensureBiliCookie(force = false) {
    if (!force && this.biliCookie && Date.now() - this.biliCookieAt < 3600000) {
      return this.biliCookie;
    }
    const data = await fetchJson('https://api.bilibili.com/x/frontend/finger/spi', {
      headers: {
        'User-Agent': UA,
        Referer: 'https://www.bilibili.com/',
        Accept: 'application/json, text/plain, */*'
      }
    }, 15000);
    if (!data || data.code !== 0 || !data.data || !data.data.b_3 || !data.data.b_4) {
      throw new SourceError(502, 'bilibili_cookie_failed',
        '无法获取 B站匿名 cookie');
    }
    this.biliCookie = `buvid3=${data.data.b_3}; buvid4=${data.data.b_4}`;
    this.biliCookieAt = Date.now();
    return this.biliCookie;
  }

  mergeCookie(base, extra) {
    const parts = String(base || '').split(';').map(part => part.trim()).filter(Boolean);
    const names = new Set(parts.map(part => part.split('=')[0].trim()));
    for (const part of String(extra || '').split(';').map(item => item.trim()).filter(Boolean)) {
      const name = part.split('=')[0].trim();
      if (!names.has(name)) parts.push(part);
    }
    return parts.join('; ');
  }

  biliHeaders() {
    const cookie = this.mergeCookie(this.cookieFor('bilibili'), this.biliCookie);
    return {
      'User-Agent': UA,
      Referer: 'https://search.bilibili.com/',
      Accept: 'application/json, text/plain, */*',
      Cookie: cookie
    };
  }

  async search(provider, query) {
    const keyword = cleanText(query, 120);
    if (!keyword) {
      throw new SourceError(400, 'query_required', '请输入搜索关键词');
    }
    if (provider === 'archive') return this.searchArchive(keyword);
    if (provider === 'youtube') return this.searchYoutube(keyword);
    if (provider === 'bilibili') return this.searchBilibili(keyword);
    throw new SourceError(400, 'invalid_provider', '未知片源');
  }

  async searchArchive(query) {
    const phrase = cleanText(query, 120).replace(/"/g, '').trim();
    const exact = await this.searchArchiveOnce(`"${phrase}"`);
    return exact.length >= 4 ? exact : this.searchArchiveOnce(query);
  }

  async searchArchiveOnce(query) {
    const url = new URL('https://archive.org/advancedsearch.php');
    url.searchParams.set(
      'q', `mediatype:movies AND (${query}) AND -identifier:youtube-*`
    );
    for (const field of [
      'identifier', 'title', 'description', 'creator', 'year',
      'downloads', 'runtime', 'subject', 'language', 'format'
    ]) {
      url.searchParams.append('fl[]', field);
    }
    url.searchParams.set('rows', '24');
    url.searchParams.set('output', 'json');
    url.searchParams.set('sort[]', 'downloads desc');
    const data = await fetchJson(url, {
      headers: {
        'User-Agent': UA,
        Accept: 'application/json'
      }
    }, 25000);
    const docs = data && data.response && Array.isArray(data.response.docs)
      ? data.response.docs : [];
    const withFiles = docs.filter(doc => (
      doc && doc.identifier && archiveHasVideo(doc)
    ));
    const usable = withFiles.length ? withFiles
      : docs.filter(doc => doc && doc.identifier);
    return usable.map(doc => ({
      provider: 'archive',
      id: cleanText(doc.identifier, 240),
      title: cleanText(doc.title, 240) || cleanText(doc.identifier, 240),
      author: cleanText(doc.creator, 160),
      description: stripHtml(doc.description),
      duration: parseRuntime(doc.runtime),
      cover: `https://archive.org/services/img/${encodeURIComponent(doc.identifier)}`,
      pageUrl: `https://archive.org/details/${encodeURIComponent(doc.identifier)}`,
      views: Number(doc.downloads) || 0,
      year: Number(doc.year) || 0
    }));
  }

  async searchYoutube(query) {
    const cookies = this.cookieArgs('youtube');
    const search = args => this.ytdlpJson([...args, `ytsearch24:${query}`],
      {flat:true, timeoutMs:30000});
    let data;
    try {
      data = await search(cookies);
    } catch (error) {
      if (!cookies.length) throw error;
      data = await search([]);
    }
    const entries = Array.isArray(data && data.entries) ? data.entries : [];
    return entries.filter(entry => entry && entry.id).map(entry => ({
      provider: 'youtube',
      id: cleanText(entry.id, 120),
      title: cleanText(entry.title, 240) || cleanText(entry.id, 120),
      author: cleanText(entry.channel || entry.uploader, 160),
      authorId: cleanText(entry.channel_id, 120),
      description: cleanText(entry.description, 500),
      duration: parseDuration(entry.duration),
      cover: this.youtubeCover(entry),
      pageUrl: `https://www.youtube.com/watch?v=${encodeURIComponent(entry.id)}`,
      views: Number(entry.view_count) || 0,
      year: entry.release_year ? Number(entry.release_year) : 0
    }));
  }

  async youtubeChannel(handle) {
    const clean = cleanText(handle, 80).replace(/^@+/, '').replace(/\/.*$/, '');
    if (!/^[A-Za-z0-9_.-]+$/.test(clean)) {
      throw new SourceError(400, 'invalid_handle', '频道 handle 无效');
    }
    const channelUrl = `https://www.youtube.com/@${clean}/videos`;
    const data = await this.ytdlpJson([
      '--playlist-end', '24',
      channelUrl
    ], {
      flat: true,
      timeoutMs: 90000
    });
    const entries = Array.isArray(data && data.entries) ? data.entries : [];
    const results = entries.filter(entry => entry && entry.id).map(entry => ({
      provider: 'youtube',
      id: cleanText(entry.id, 120),
      title: cleanText(entry.title, 240) || cleanText(entry.id, 120),
      author: cleanText(entry.channel || entry.uploader, 160) || `@${clean}`,
      authorId: cleanText(entry.channel_id, 120),
      description: cleanText(entry.description, 500),
      duration: parseDuration(entry.duration),
      cover: this.youtubeCover(entry),
      pageUrl: `https://www.youtube.com/watch?v=${encodeURIComponent(entry.id)}`,
      views: Number(entry.view_count) || 0,
      year: entry.release_year ? Number(entry.release_year) : 0
    }));
    return {
      provider: 'youtube',
      handle: clean,
      channelUrl,
      title: cleanText(data && data.title, 200) || `@${clean}`,
      results
    };
  }

  youtubeCover(entry) {
    const thumbnails = Array.isArray(entry.thumbnails) ? entry.thumbnails : [];
    const best = thumbnails
      .filter(item => item && item.url)
      .sort((first, second) => (second.height || 0) - (first.height || 0))[0];
    return best ? best.url
      : `https://i.ytimg.com/vi/${encodeURIComponent(entry.id)}/hqdefault.jpg`;
  }

  async health() {
    const started = Date.now();
    const probe = async (provider, action) => {
      const begin = Date.now();
      try {
        const extra = await action();
        return {
          provider,
          ok: true,
          latency: Date.now() - begin,
          ...extra
        };
      } catch (error) {
        return {
          provider,
          ok: false,
          latency: Date.now() - begin,
          message: cleanText(error.message, 200)
        };
      }
    };
    const [archive, youtube, bilibili, pt] = await Promise.all([
      probe('archive', async () => {
        const data = await fetchJson(
          'https://archive.org/metadata/5-seconds-blank-black',
          { headers: { 'User-Agent': UA, Accept: 'application/json' } },
          20000
        );
        const files = Array.isArray(data && data.files) ? data.files : [];
        if (!pickArchiveFile(files)) throw new Error('测试条目没有视频文件');
        return { count: files.length, message: '元数据与直链可用' };
      }),
      probe('youtube', async () => {
        const data = await this.ytdlpJson(['ytsearch1:documentary'], {
          flat: true,
          timeoutMs: 45000
        });
        const entries = Array.isArray(data && data.entries) ? data.entries : [];
        if (!entries.length) throw new Error('搜索没有返回结果');
        return { count: entries.length, message: '搜索与解析可用' };
      }),
      probe('bilibili', async () => {
        const results = await this.searchBilibili('纪录片');
        if (!results.length) throw new Error('WBI 搜索没有返回结果');
        return { count: results.length, message: 'WBI 搜索可用' };
      }),
      probe('pt', async () => {
        if (!fs.existsSync(this.ptDir)) throw new Error('PT 目录尚未创建');
        const entries = await fsp.readdir(this.ptDir);
        const count = entries.filter(name => isVideoFile(name)).length;
        return { count, message: '目录可用' };
      })
    ]);
    const providers = { archive, youtube, bilibili, pt };
    return {
      ok: Object.values(providers).every(item => item.ok),
      checkedAt: new Date().toISOString(),
      latency: Date.now() - started,
      providers
    };
  }

  async ensureBiliWbi(force = false) {
    if (!force && this.biliWbi && Date.now() - this.biliWbiAt < 3600000) {
      return this.biliWbi;
    }
    await this.ensureBiliCookie();
    const data = await fetchJson(
      'https://api.bilibili.com/x/web-interface/nav',
      { headers: this.biliHeaders() },
      15000
    );
    const image = data && data.data && data.data.wbi_img;
    if (!image || !image.img_url || !image.sub_url) {
      throw new SourceError(502, 'bilibili_wbi_failed',
        '无法获取 B站 WBI 签名参数');
    }
    const rawKey = wbiFileName(image.img_url) + wbiFileName(image.sub_url);
    this.biliWbi = wbiMixinKey(rawKey);
    this.biliWbiAt = Date.now();
    return this.biliWbi;
  }

  async biliPlayback(url) {
    const match = /^https:\/\/www\.bilibili\.com\/video\/(BV[a-zA-Z0-9]{10})(?:\?p=(\d+))?/.exec(url);
    const bvid = match?.[1];
    const pageNum = match?.[2] ? Number(match[2]) : 1;
    if (!bvid) return '';
    const api = path => fetchJson(`https://api.bilibili.com/x/${path}`, {
      headers:{...this.biliHeaders(), Referer:url}, redirect:'error'
    }, 8000);
    const view = await api(`web-interface/view?bvid=${bvid}`);
    if (view.code !== 0 || !view.data) return '';
    let cid = view.data.cid;
    if (pageNum > 1 && Array.isArray(view.data.pages)) {
      const part = view.data.pages.find(pg => Number(pg.page) === pageNum);
      if (part && Number.isSafeInteger(part.cid)) cid = part.cid;
    }
    if (!Number.isSafeInteger(cid)) return '';
    const result = await api(`player/playurl?bvid=${bvid}&cid=${cid}&qn=64&platform=html5`);
    const data = result.data;
    if (result.code !== 0 || !data?.format?.startsWith('mp4') || data.durl?.length !== 1) return '';
    const address = data.durl[0].url;
    return /^https:\/\/[\w.-]+\.bilivideo\.com\//i.test(address) ? address : '';
  }

  async expandBiliSeries(bvid, options = {}) {
    const cleanBvid = cleanText(bvid, 40);
    if (!/^BV[a-zA-Z0-9]{10}$/.test(cleanBvid)) return [];
    const maxEpisodes = Math.max(2, Math.min(20, Number(options.maxEpisodes) || 8));
    const startAfter = Math.max(0, Number(options.startAfterEpisode) || 0);
    const view = await fetchJson(
      `https://api.bilibili.com/x/web-interface/view?bvid=${encodeURIComponent(cleanBvid)}`,
      { headers: { ...this.biliHeaders(), Referer: `https://www.bilibili.com/video/${cleanBvid}` } },
      12000
    );
    if (!view || view.code !== 0 || !view.data) return [];
    const data = view.data;
    const owner = data.owner || {};
    const author = cleanText(owner.name, 160);
    const authorId = String(owner.mid || '');
    const baseCover = String(data.pic || '').replace(/^\/\//, 'https://');
    const baseTitle = stripHtml(data.title);
    const baseDesc = stripHtml(data.desc);

    // Case 1: Bilibili ugc_season (official creator collection / series)
    const season = data.ugc_season;
    if (season && Array.isArray(season.sections) && season.sections.length) {
      const section = season.sections.find(sec =>
        Array.isArray(sec.episodes) && sec.episodes.some(ep => ep.bvid === cleanBvid)
      ) || season.sections[0];
      const eps = Array.isArray(section?.episodes) ? section.episodes : [];
      if (eps.length >= 2) {
        const seasonId = `season-${season.id || section.id || cleanBvid}`;
        const seasonTitle = cleanText(season.title || section.title || baseTitle, 120);
        const mapped = [];
        for (let i = 0; i < eps.length; i += 1) {
          const ep = eps[i];
          const epNo = i + 1;
          if (epNo <= startAfter) continue;
          const epBvid = cleanText(ep?.bvid, 40);
          if (!/^BV[a-zA-Z0-9]{10}$/.test(epBvid)) continue;
          const dur = parseDuration(ep.arc?.duration || ep.page?.duration || 0);
          if (dur < 90 || dur > 5400) continue;
          const epCover = String(ep.arc?.pic || baseCover).replace(/^\/\//, 'https://');
          const rawTitle = stripHtml(ep.title || ep.arc?.title || '');
          const fullTitle = rawTitle.includes(seasonTitle)
            ? rawTitle
            : `${seasonTitle} 第${epNo}集 ${rawTitle}`.trim();
          mapped.push({
            provider: 'bilibili',
            id: epBvid,
            title: cleanText(fullTitle, 240),
            author,
            authorId,
            collectionId: seasonId,
            collectionTitle: seasonTitle,
            episode: epNo,
            description: stripHtml(ep.arc?.desc || baseDesc),
            duration: dur,
            cover: epCover,
            pageUrl: `https://www.bilibili.com/video/${epBvid}`
          });
          if (mapped.length >= maxEpisodes) break;
        }
        if (mapped.length >= 2) return mapped;
      }
    }

    // Case 2: Bilibili multi-part video (分P pages)
    const pages = Array.isArray(data.pages) ? data.pages : [];
    if (pages.length >= 2) {
      const colId = `multip-${cleanBvid}`;
      const mapped = [];
      for (const pg of pages) {
        const pageNo = Math.max(1, Number(pg.page) || 0);
        if (pageNo <= startAfter) continue;
        const dur = parseDuration(pg.duration || 0);
        if (dur < 90 || dur > 5400) continue;
        const partTitle = stripHtml(pg.part || '');
        const fullTitle = partTitle && partTitle !== baseTitle
          ? `${baseTitle} 第${pageNo}集 ${partTitle}`
          : `${baseTitle} 第${pageNo}集`;
        mapped.push({
          provider: 'bilibili',
          id: cleanBvid,
          page: pageNo,
          episode: pageNo,
          title: cleanText(fullTitle, 240),
          author,
          authorId,
          collectionId: colId,
          collectionTitle: cleanText(baseTitle, 120),
          description: baseDesc,
          duration: dur,
          cover: baseCover,
          pageUrl: pageNo > 1
            ? `https://www.bilibili.com/video/${cleanBvid}?p=${pageNo}`
            : `https://www.bilibili.com/video/${cleanBvid}`
        });
        if (mapped.length >= maxEpisodes) break;
      }
      if (mapped.length >= 2) return mapped;
    }

    return [];
  }

  async expandYoutubeSeries(item, options = {}) {
    const maxEpisodes = Math.max(2, Math.min(16, Number(options.maxEpisodes) || 8));
    const channelId = cleanText(item?.authorId, 120);
    const playlistId = cleanText(item?.collectionId, 120);
    let targetUrl = '';
    if (playlistId && /^(PL|UU|OLAK|RDCLAK)[A-Za-z0-9_-]+$/.test(playlistId)) {
      targetUrl = `https://www.youtube.com/playlist?list=${encodeURIComponent(playlistId)}`;
    } else if (channelId && /^UC[A-Za-z0-9_-]{20,}$/.test(channelId)) {
      targetUrl = `https://www.youtube.com/channel/${encodeURIComponent(channelId)}/videos`;
    } else {
      return [];
    }
    const data = await this.ytdlpJson([
      '--playlist-end', String(Math.min(24, maxEpisodes * 2)),
      targetUrl
    ], { flat: true, timeoutMs: 35000 });
    const entries = Array.isArray(data?.entries) ? data.entries : [];
    const colId = playlistId || (channelId ? `ytch-${channelId}` : '');
    const colTitle = cleanText(data?.title || item?.collectionTitle || item?.author || '', 120);
    const mapped = [];
    for (let i = 0; i < entries.length; i += 1) {
      const entry = entries[i];
      if (!entry || !entry.id || !/^[\w-]{11}$/.test(entry.id)) continue;
      const dur = parseDuration(entry.duration);
      if (dur < 90 || dur > 5400) continue;
      mapped.push({
        provider: 'youtube',
        id: cleanText(entry.id, 120),
        title: cleanText(entry.title, 240) || cleanText(entry.id, 120),
        author: cleanText(entry.channel || entry.uploader || item?.author, 160),
        authorId: cleanText(entry.channel_id || channelId, 120),
        collectionId: colId,
        collectionTitle: colTitle,
        episode: playlistId ? i + 1 : 0,
        description: cleanText(entry.description, 500),
        duration: dur,
        cover: this.youtubeCover(entry),
        pageUrl: `https://www.youtube.com/watch?v=${encodeURIComponent(entry.id)}`
      });
      if (mapped.length >= maxEpisodes) break;
    }
    return mapped.length >= 2 ? mapped : [];
  }

  async expandSeries(item, options = {}) {
    if (!item || typeof item !== 'object') return [];
    const provider = item.provider || item.source || '';
    if (provider === 'bilibili') {
      const bvid = /^https:\/\/www\.bilibili\.com\/video\/(BV[a-zA-Z0-9]{10})/.exec(item.url || '')?.[1]
        || (/^BV[a-zA-Z0-9]{10}$/.test(String(item.id || '')) ? String(item.id) : '');
      if (!bvid) return [];
      return this.expandBiliSeries(bvid, options);
    }
    if (provider === 'youtube') {
      return this.expandYoutubeSeries(item, options);
    }
    return [];
  }

  async searchBilibiliOnce(query, tid) {
    const params = {
      search_type: 'video',
      keyword: query,
      page: '1',
      page_size: '24',
      order: 'totalrank'
    };
    if (tid) params.tid = String(tid);
    return this.biliQuery('web-interface/wbi/search/type',params);
  }

  async biliAuthor(uid) {
    const result = await this.biliQuery('space/wbi/acc/info',{mid:uid});
    const data = result?.data;
    if (result?.code !== 0 || String(data?.mid) !== uid || !data.name) {
      throw new SourceError(502,'author_failed',`无法读取 UP 主资料 (${result?.code})`);
    }
    return {uid,name:cleanText(data.name,80),avatar:cleanText(data.face,500)};
  }

  async biliPosts(uid,page) {
    const result = await this.biliQuery('space/wbi/arc/search',
      {mid:uid,pn:String(page),ps:'30',order:'pubdate',tid:'0'});
    const list = result?.data?.list?.vlist;
    const total = result?.data?.page?.count;
    if (result?.code !== 0 || !Array.isArray(list) || !Number.isInteger(total) ||
        (!list.length && total > (page-1)*30) || list.some(e=>String(e.mid)!==uid || !e.bvid)) {
      throw new SourceError(502,'posts_failed',`无法确认投稿列表 (${result?.code})`);
    }
    return {more:page*30<total,entries:list.map(e=>({
      id:e.bvid,provider:'bilibili',authorId:uid,author:cleanText(e.author,80),
      title:stripHtml(e.title),description:stripHtml(e.description),duration:parseDuration(e.length),
      cover:String(e.pic || '').replace(/^\/\//,'https://'),collectionId:e.season_id || ''
    }))};
  }

  async biliQuery(path,params) {
    const mixinKey = await this.ensureBiliWbi();
    params.wts = String(Math.floor(Date.now() / 1000));
    const pairs = Object.keys(params).sort().map(key => [
      key, wbiFilterValue(params[key])
    ]);
    const signedQuery = pairs
      .map(([key, value]) => (
        `${encodeURIComponent(key)}=${encodeURIComponent(value)}`
      ))
      .join('&');
    const wRid = crypto.createHash('md5')
      .update(signedQuery + mixinKey, 'utf8')
      .digest('hex');
    return fetchJson(
      `https://api.bilibili.com/x/${path}?${signedQuery}&w_rid=${wRid}`,
      { headers: this.biliHeaders() },
      20000
    );
  }

  async searchBilibili(query) {
    let data;
    try {
      data = await this.searchBilibiliOnce(query, BILIBILI_DOC_TID);
    } catch (error) {
      throw new SourceError(502, 'bilibili_search_failed',
        `B站搜索失败：${error.message}`);
    }
    if (!data || data.code !== 0) {
      if (data && data.code === -412) {
        await this.ensureBiliCookie(true);
        data = await this.searchBilibiliOnce(query, BILIBILI_DOC_TID);
      }
      if (!data || data.code !== 0) {
        throw new SourceError(502, 'bilibili_search_failed',
          `B站搜索失败：${(data && data.message) || '接口风控'}。`
          + '可以在片源设置里用浏览器登录后重试。');
      }
    }
    let result = data && data.data && Array.isArray(data.data.result)
      ? data.data.result : [];
    if (result.length < 6) {
      const broad = await this.searchBilibiliOnce(query, '').catch(() => null);
      if (broad && broad.code === 0 && broad.data
        && Array.isArray(broad.data.result)) {
        result = broad.data.result;
      }
    }
    const seen = new Set();
    return result
      .filter(entry => {
        if (!entry || entry.type !== 'video' || !entry.bvid) return false;
        if (seen.has(entry.bvid)) return false;
        seen.add(entry.bvid);
        return true;
      })
      .map(entry => ({
        provider: 'bilibili',
        id: cleanText(entry.bvid, 40),
        title: stripHtml(entry.title) || cleanText(entry.bvid, 40),
        author: cleanText(entry.author, 160),
        authorId: String(entry.mid || ''),
        collectionId: String(entry.season_id || ''),
        description: stripHtml(entry.description),
        duration: parseDuration(entry.duration),
        cover: /^https?:/i.test(String(entry.pic || ''))
          ? entry.pic
          : `https:${entry.pic || ''}`,
        pageUrl: `https://www.bilibili.com/video/${encodeURIComponent(entry.bvid)}`,
        views: Number(entry.play) || 0,
        year: entry.pubdate
          ? new Date(entry.pubdate * 1000).getFullYear() : 0
      }));
  }

  async resolve(provider, input = {}) {
    if (provider === 'archive') {
      return this.resolveArchive(input.id || input.identifier || input.url);
    }
    if (provider === 'youtube' || provider === 'bilibili') {
      return this.resolveVideo(provider, input);
    }
    throw new SourceError(400, 'invalid_provider', '未知片源');
  }

  async resolveArchive(identifier) {
    const id = archiveIdentifierFrom(identifier);
    if (!id || !/^[A-Za-z0-9_.-]+$/.test(id)) {
      throw new SourceError(400, 'invalid_identifier', 'Archive 条目标识无效');
    }
    let data;
    try {
      data = await fetchJson(
        `https://archive.org/metadata/${encodeURIComponent(id)}`,
        { headers: { 'User-Agent': UA, Accept: 'application/json' } },
        25000
      );
    } catch (error) {
      throw new SourceError(502, 'archive_failed',
        `Archive 读取失败：${error.message}`);
    }
    const files = Array.isArray(data && data.files) ? data.files : [];
    const picked = pickArchiveFile(files);
    if (!picked) {
      throw new SourceError(404, 'no_video_file', '该 Archive 条目没有可播放的视频文件');
    }
    const metadata = (data && data.metadata) || {};
    const title = cleanText(metadata.title, 240)
      || cleanText(picked.file.name, 240) || id;
    const server = cleanText(data && (data.d1 || data.server), 120);
    const dir = cleanText(data && data.dir, 500).replace(/\/$/, '');
    const filePath = encodeArchivePath(picked.file.name);
    const downloadUrl = server && dir
      ? `https://${server}${dir}/${filePath}`
      : `https://archive.org/download/${encodeURIComponent(id)}/${filePath}`;
    return {
      provider: 'archive',
      source: 'archive',
      id,
      url: downloadUrl,
      pageUrl: `https://archive.org/details/${encodeURIComponent(id)}`,
      title,
      ext: picked.ext,
      cover: `https://archive.org/services/img/${encodeURIComponent(id)}`,
      author: cleanText(metadata.creator, 160),
      description: stripHtml(metadata.description),
      duration: parseRuntime(metadata.runtime),
      size: picked.size
    };
  }

  async resolveVideo(provider, input) {
    const id = cleanText(input.id, 240);
    const title = cleanText(input.title, 240);
    const pageUrl = cleanText(input.pageUrl || input.url, 2000);
    const url = pageUrl || (provider === 'youtube'
      ? `https://www.youtube.com/watch?v=${encodeURIComponent(id)}`
      : `https://www.bilibili.com/video/${encodeURIComponent(id)}`);
    if (!/^https?:\/\//i.test(url)) {
      throw new SourceError(400, 'invalid_url', '请输入有效的视频页面地址');
    }
    if (title && id) {
      return {
        provider,
        source: provider,
        id,
        url,
        pageUrl: url,
        title,
        ext: 'mp4',
        cover: cleanText(input.cover, 2000),
        author: cleanText(input.author, 160),
        authorId: cleanText(input.authorId, 120),
        description: cleanText(input.description, 1000),
        duration: Number(input.duration) || 0,
        views: Number(input.views) || 0
      };
    }
    const meta = await this.probeVideo(provider, url);
    return {
      provider,
      source: provider,
      id: cleanText(meta.id, 240) || id,
      url: cleanText(meta.webpage_url, 2000) || url,
      pageUrl: cleanText(meta.webpage_url, 2000) || url,
      title: cleanText(meta.title, 240) || title || url,
      ext: 'mp4',
      cover: cleanText(meta.thumbnail, 2000),
      author: cleanText(meta.uploader || meta.channel, 160),
      authorId: cleanText(meta.channel_id || meta.uploader_id, 120),
      description: cleanText(meta.description, 1000),
      duration: parseDuration(meta.duration),
      views: Number(meta.view_count) || 0
    };
  }

  async playbackTracks(link, signal) {
    for (const cookies of this.cookieAttempts(link.source)) {
      try {
        const info = await this.ytdlpJson([
          ...cookies, '--no-playlist', '--skip-download', '--no-cache-dir',
          '-f', 'b[protocol=https][ext=mp4][height<=720]/bv[protocol=https][vcodec^=avc1][height<=720]+ba[protocol=https][ext=m4a]',
          link.url
        ], { signal, timeoutMs: 45000 });
        const tracks = info.requested_formats || [info];
        if (tracks.length && tracks.every(track => /^https:\/\//i.test(track.url))) {
          return tracks;
        }
      } catch (error) {
        if (signal.aborted) throw error;
      }
    }
    throw new SourceError(502, 'no_tracks', '暂时无法获取音视频地址');
  }

  async probeVideo(provider, url) {
    const attempts = this.cookieAttempts(provider);
    const failures = [];
    for (const cookieArgs of attempts) {
      try {
        return await this.ytdlpJson([
          ...cookieArgs,
          '--no-playlist',
          '--skip-download',
          url
        ], { timeoutMs: 90000 });
      } catch (error) {
        failures.push(error.message);
      }
    }
    throw new SourceError(502, 'video_probe_failed',
      `视频信息读取失败：${failures.join('；') || '未知错误'}`);
  }

}

module.exports = {
  SourceService,
  SourceError,
  PROVIDERS
};
