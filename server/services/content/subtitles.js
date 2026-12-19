'use strict';

const { execFile } = require('node:child_process');
const { promisify } = require('node:util');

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
  const response = await fetch(candidate.url, { signal: AbortSignal.timeout(6000) });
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
 * Lightweight description + subtitle excerpt extractor using yt-dlp --skip-download --dump-json.
 * Results are cached in SQLite media_items so each video is inspected at most once.
 */
async function enrichItemText(item, { db, ytDlpPath = 'yt-dlp', timeoutMs = 10000 } = {}) {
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
  try {
    const { stdout } = await execFileAsync(ytDlpPath, [
      '--skip-download',
      '--dump-single-json',
      '--no-warnings',
      '--no-playlist',
      '--socket-timeout', '8',
      item.url
    ], { timeout: timeoutMs, maxBuffer: 4 * 1024 * 1024 });
    const info = JSON.parse(stdout);
    const description = String(info.description || item.description || '').replace(/\s+/g, ' ').trim().slice(0, 800);
    let subtitleExcerpt = await fetchSubtitleFromTrack(info.subtitles);
    if (!subtitleExcerpt) {
      subtitleExcerpt = await fetchSubtitleFromTrack(info.automatic_captions);
    }
    if (db) {
      db.updateMediaText(item.id, description, subtitleExcerpt);
    }
    return {
      description,
      subtitleExcerpt,
      basis: subtitleExcerpt ? 'subtitle_checked' : (description ? 'description_checked' : 'metadata_only')
    };
  } catch {
    return {
      description: item.description || '',
      subtitleExcerpt: '',
      basis: item.description ? 'description_checked' : 'metadata_only'
    };
  }
}

module.exports = { enrichItemText, stripSubtitleMarkup };
