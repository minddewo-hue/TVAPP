'use strict';

const { execFile } = require('node:child_process');
const { promisify } = require('node:util');
const { safeFetch } = require('../../src/security/safe-fetch');

const execFileAsync = promisify(execFile);

function stripSubtitleMarkup(text) {
  return String(text || '')
    .replace(/WEBVTT[\s\S]*?\n\n/i, '')
    .replace(/\d{2}:\d{2}:\d{2}[.,]\d{3}\s*-->\s*\d{2}:\d{2}:\d{2}[.,]\d{3}[^\n]*/g, ' ')
    .replace(/<[^>]+>/g, ' ')
    .replace(/^\d+\s*$/gm, ' ')
    .replace(/\s+/g, ' ')
    .trim();
}

async function fetchSubtitleFromTrack(tracks) {
  if (!tracks || typeof tracks !== 'object') return '';
  const preferredLangs = ['zh-Hans', 'zh-CN', 'zh', 'ai-zh', 'zh-Hant', 'en', 'en-US'];
  const keys = Object.keys(tracks);
  const lang = preferredLangs.find(l => keys.includes(l)) || keys[0];
  if (!lang || !Array.isArray(tracks[lang])) return '';
  const candidate = tracks[lang].find(t => t && t.url && /^(vtt|srt|json3|srv1)$/.test(String(t.ext || '').toLowerCase()))
    || tracks[lang].find(t => t && t.url);
  if (!candidate || !candidate.url) return '';
  const response = await safeFetch(
    candidate.url,
    { signal: AbortSignal.timeout(6000) },
    { allowPrivate: process.env.ALLOW_PRIVATE_MEDIA_URLS === '1' }
  );
  if (!response.ok) return '';
  const raw = await response.text();
  if (candidate.ext === 'json3') {
    try {
      const parsed = JSON.parse(raw);
      const chunks = [];
      for (const ev of parsed.events || []) {
        for (const seg of ev.segs || []) {
          if (seg.utf8) chunks.push(seg.utf8);
        }
      }
      return chunks.join(' ').replace(/\s+/g, ' ').trim().slice(0, 1500);
    } catch {
      return '';
    }
  }
  return stripSubtitleMarkup(raw).slice(0, 1500);
}

/**
 * Lightweight description + subtitle excerpt extractor using yt-dlp --skip-download --dump-single-json.
 * Results are cached in SQLite subtitles_cache (and synced to media_items) so pre-playlist
 * candidates are cached reliably without matching 0 rows.
 */
async function enrichItemText(item, {
  db,
  ytDlpPath = 'yt-dlp',
  cookieArgs = [],
  env = process.env,
  proxy = '',
  semaphore = null,
  timeoutMs = 10000
} = {}) {
  if (!item || !item.id) return { description: item?.description || '', subtitleExcerpt: '', basis: 'metadata_only' };
  if (item.mediaKind === 'local') {
    return { description: item.description || '', subtitleExcerpt: item.subtitleExcerpt || '', basis: 'local_file' };
  }
  if (db) {
    const cached = db.getMediaText(item.id);
    if (cached && cached.subtitle_excerpt) {
      return {
        description: cached.description || item.description || '',
        subtitleExcerpt: cached.subtitle_excerpt,
        basis: 'subtitle_checked'
      };
    }
  }
  if (!item.url || !/^https?:\/\//.test(item.url)) {
    return { description: item.description || '', subtitleExcerpt: '', basis: 'metadata_only' };
  }

  const runProbe = async () => {
    const args = [
      '--ignore-config',
      '--skip-download',
      '--dump-single-json',
      '--no-warnings',
      '--no-playlist',
      '--socket-timeout', '8'
    ];
    if (Array.isArray(cookieArgs) && cookieArgs.length) {
      args.push(...cookieArgs);
    }
    if (proxy) {
      args.push('--proxy', proxy);
    }
    args.push(item.url);

    const bin = /\.m?js$/i.test(String(ytDlpPath)) ? process.execPath : ytDlpPath;
    const binArgs = bin === process.execPath ? [ytDlpPath, ...args] : args;
    const { stdout } = await execFileAsync(bin, binArgs, {
      timeout: timeoutMs,
      maxBuffer: 4 * 1024 * 1024,
      windowsHide: true,
      env
    });
    const info = JSON.parse(stdout);
    const description = String(info.description || item.description || '').replace(/\s+/g, ' ').trim().slice(0, 800);
    let subtitleExcerpt = await fetchSubtitleFromTrack(info.subtitles);
    if (!subtitleExcerpt) {
      subtitleExcerpt = await fetchSubtitleFromTrack(info.automatic_captions);
    }
    const basis = subtitleExcerpt ? 'subtitle_checked' : (description ? 'description_checked' : 'metadata_only');
    if (db && (description || subtitleExcerpt)) {
      db.updateMediaText(item.id, description, subtitleExcerpt, basis);
    }
    return {
      description,
      subtitleExcerpt,
      basis
    };
  };

  try {
    return semaphore && typeof semaphore.run === 'function'
      ? await semaphore.run(runProbe)
      : await runProbe();
  } catch {
    return {
      description: item.description || '',
      subtitleExcerpt: '',
      basis: item.description ? 'description_checked' : 'metadata_only'
    };
  }
}

module.exports = { enrichItemText, stripSubtitleMarkup };
