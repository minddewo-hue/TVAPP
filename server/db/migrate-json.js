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
 * Lossless one-time migration from legacy JSON files in DATA_DIR into SQLite.
 * Original JSON files are kept intact on disk as safety backups.
 */
async function migrateJsonToSqlite(db, dataDir, describeFn) {
  if (db.getMeta('json_migrated_v1')) {
    return { migrated: false, reason: 'already_migrated' };
  }

  const keys = [
    ['config', 'config.json', null],
    ['playlist', 'playlist.json', null],
    ['progress', 'progress.json', null],
    ['devices', 'devices.json', null],
    ['watch', 'watch.json', null]
  ];

  const imported = [];
  for (const [key, filename] of keys) {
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
  return { migrated: true, imported };
}

module.exports = { migrateJsonToSqlite };
