'use strict';

const fsp = require('node:fs/promises');
const path = require('node:path');

async function readJsonSafe(file, fallback) {
  try {
    return JSON.parse(await fsp.readFile(file, 'utf8'));
  } catch {
    return fallback;
  }
}

/**
 * Lossless migration from legacy JSON files in DATA_DIR into SQLite.
 * Supports incremental v1 -> v2 upgrade so existing Phase 1 DBs also migrate
 * reviews.json, verdict-cache.json, smart.json, history.json, query-history.json,
 * llm-usage.json, smart-stats.json, cache-index.json, and cache-meta.json.
 * Original JSON files are kept intact on disk as safety backups.
 */
async function migrateJsonToSqlite(db, dataDir, describeFn) {
  const v1Done = Boolean(db.getMeta('json_migrated_v1'));
  const v2Done = Boolean(db.getMeta('json_migrated_v2'));
  if (v1Done && v2Done) {
    return { migrated: false, reason: 'already_migrated' };
  }

  const imported = [];

  if (!v1Done) {
    const kvKeys = [
      ['config', 'config.json'],
      ['playlist', 'playlist.json'],
      ['progress', 'progress.json'],
      ['devices', 'devices.json'],
      ['watch', 'watch.json']
    ];
    for (const [key, filename] of kvKeys) {
      if (db.hasKv(key)) continue;
      const data = await readJsonSafe(path.join(dataDir, filename), null);
      if (data === null) continue;
      if (key === 'playlist' && Array.isArray(data)) {
        db.syncPlaylistItems(data, describeFn);
      } else {
        db.setJson(key, data);
      }
      imported.push(key);
    }
    db.setMeta('json_migrated_v1', new Date().toISOString());
  }

  if (!v2Done) {
    const smartFiles = [
      ['config', 'smart.json'],
      ['query_history', 'query-history.json'],
      ['llm_usage', 'llm-usage.json'],
      ['smart_stats', 'smart-stats.json'],
      ['cache_index', 'cache-index.json'],
      ['cache_meta', 'cache-meta.json']
    ];
    for (const [key, filename] of smartFiles) {
      if (db.hasSmartState(key)) continue;
      const data = await readJsonSafe(path.join(dataDir, filename), null);
      if (data === null) continue;
      db.setSmartState(key, data);
      imported.push(key === 'config' ? 'smart' : key);
    }

    const reviews = await readJsonSafe(path.join(dataDir, 'reviews.json'), null);
    if (reviews && typeof reviews === 'object' && !Array.isArray(reviews)) {
      const existingCount = db.stats().tables.review_queue;
      if (!existingCount && Object.keys(reviews).length) {
        db.syncReviews(reviews);
        imported.push('reviews');
      }
    }

    const verdictCache = await readJsonSafe(path.join(dataDir, 'verdict-cache.json'), null);
    if (verdictCache && verdictCache.entries && typeof verdictCache.entries === 'object') {
      const now = Date.now();
      let count = 0;
      db.transaction(() => {
        for (const [ruleKey, entry] of Object.entries(verdictCache.entries)) {
          if (!entry || !entry.verdict) continue;
          const expires = Number(entry.expires) || 0;
          if (expires <= now) continue;
          db.saveCachedVerdict(ruleKey, entry.verdict, expires, entry.verdict.profileId || 'default');
          count += 1;
        }
      });
      if (count) imported.push('verdict_cache');
    }

    const history = await readJsonSafe(path.join(dataDir, 'history.json'), null);
    if (history && history.devices && typeof history.devices === 'object') {
      const existingCount = db.stats().tables.watch_history;
      if (!existingCount && Object.keys(history.devices).length) {
        db.syncWatchHistory(history);
        imported.push('history');
      }
    }

    db.setMeta('json_migrated_v2', new Date().toISOString());
  }

  return { migrated: true, imported };
}

module.exports = { migrateJsonToSqlite };
