'use strict';

const fs = require('node:fs');
const path = require('node:path');
const { DatabaseSync } = require('node:sqlite');

const root = path.resolve(__dirname, '..');
const srcData = process.env.PREVIEW_SOURCE_DIR
  ? path.resolve(process.env.PREVIEW_SOURCE_DIR)
  : path.join(root, 'server', 'data');
const srcSafe = process.env.PREVIEW_SAFE_MEDIA_DIR
  ? path.resolve(process.env.PREVIEW_SAFE_MEDIA_DIR)
  : path.join(root, 'server', 'media', 'safe');
const dir = process.env.PREVIEW_DATA_DIR
  ? path.resolve(process.env.PREVIEW_DATA_DIR)
  : path.join(root, 'build', 'preview-data');
const backup = process.env.PREVIEW_BACKUP_DIR
  ? path.resolve(process.env.PREVIEW_BACKUP_DIR)
  : path.join(root, 'build', 'preview-backup');

function cloneSqliteSafely(sourceDbFile, backupDbFile) {
  if (!fs.existsSync(sourceDbFile)) return false;
  try {
    if (fs.existsSync(backupDbFile)) fs.unlinkSync(backupDbFile);
    const srcDb = new DatabaseSync(sourceDbFile, { open: true });
    try {
      const escaped = backupDbFile.replace(/'/g, "''");
      srcDb.exec(`VACUUM INTO '${escaped}'`);
      return true;
    } finally {
      srcDb.close();
    }
  } catch {
    for (const suffix of ['', '-wal', '-shm']) {
      const from = sourceDbFile + suffix;
      if (fs.existsSync(from)) {
        fs.copyFileSync(from, backupDbFile + suffix);
      }
    }
    return fs.existsSync(backupDbFile);
  }
}

function disableBackgroundJobsInDb(dbFile) {
  if (!fs.existsSync(dbFile)) return;
  const db = new DatabaseSync(dbFile);
  try {
    const tables = new Set(
      db.prepare("SELECT name FROM sqlite_master WHERE type = 'table'").all().map(r => r.name)
    );
    const now = Date.now();
    if (tables.has('kv_store')) {
      const row = db.prepare("SELECT value FROM kv_store WHERE key = 'config'").get();
      if (row) {
        const cfg = { ...JSON.parse(row.value), autoSearch: [], mediaAutoSync: false, subscriptions: [] };
        db.prepare("UPDATE kv_store SET value = ?, updated_at = ? WHERE key = 'config'")
          .run(JSON.stringify(cfg), now);
      }
    }
    if (tables.has('smart_state')) {
      const row = db.prepare("SELECT value_json FROM smart_state WHERE key = 'config'").get();
      if (row) {
        const smartCfg = { ...JSON.parse(row.value_json), autoRecommend: false };
        db.prepare("UPDATE smart_state SET value_json = ?, updated_at = ? WHERE key = 'config'")
          .run(JSON.stringify(smartCfg), now);
      }
    }
  } catch {} finally {
    db.close();
  }
}

if (!fs.existsSync(dir)) {
  fs.mkdirSync(backup, { recursive: true });
  fs.mkdirSync(dir, { recursive: true });

  const srcDbFile = path.join(srcData, 'family-tv.db');
  const backupDbFile = path.join(backup, 'family-tv.db');
  cloneSqliteSafely(srcDbFile, backupDbFile);

  for (const name of ['config', 'smart', 'devices', 'progress', 'watch', 'playlist', 'reviews', 'history']) {
    const file = `${name}.json`;
    const from = path.join(srcData, file);
    const to = path.join(backup, file);
    if (fs.existsSync(from) && !fs.existsSync(to)) {
      fs.copyFileSync(from, to);
    }
  }

  fs.cpSync(backup, dir, { recursive: true });
  disableBackgroundJobsInDb(path.join(dir, 'family-tv.db'));

  for (const [name, settings] of Object.entries({
    config: { autoSearch: [], mediaAutoSync: false, subscriptions: [] },
    smart: { autoRecommend: false }
  })) {
    const file = path.join(dir, `${name}.json`);
    if (fs.existsSync(file)) {
      try {
        const merged = { ...JSON.parse(fs.readFileSync(file, 'utf8')), ...settings };
        fs.writeFileSync(file, JSON.stringify(merged, null, 2), 'utf8');
      } catch {}
    }
  }
}

const safe = path.join(dir, 'media', 'safe');
if (fs.existsSync(srcSafe) && !fs.existsSync(safe)) {
  fs.cpSync(srcSafe, safe, { recursive: true });
}

Object.assign(process.env, {
  PORT: process.env.PORT || '18788',
  DATA_DIR: dir,
  CACHE_DIR: path.join(dir, 'cache'),
  CHROME_PROFILE_DIR: path.join(dir, 'chrome'),
  CHROME_PORT: process.env.CHROME_PORT || '19254',
  MEDIA_DIR: path.join(dir, 'media'),
  LLM_API_KEY: ''
});

module.exports = require('../server/server');
