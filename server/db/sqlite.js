'use strict';

const fs = require('node:fs');
const path = require('node:path');
const { DatabaseSync } = require('node:sqlite');

const SCHEMA_FILE = path.join(__dirname, 'schema.sql');

function normalizeDurationSec(value) {
  const num = Math.max(0, Math.round(Number(value) || 0));
  return num > 86400 ? Math.round(num / 1000) : num;
}

class AppDatabase {
  constructor(dbPath) {
    this.dbPath = dbPath;
    this.closed = false;
    this._lastPlaylistJson = null;
    if (dbPath !== ':memory:') {
      fs.mkdirSync(path.dirname(dbPath), { recursive: true });
    }
    this.db = new DatabaseSync(dbPath);
    if (dbPath !== ':memory:') {
      this.db.exec('PRAGMA journal_mode = WAL;');
    }
    this.db.exec('PRAGMA synchronous = NORMAL;');
    this.db.exec('PRAGMA busy_timeout = 5000;');
    this.db.exec('PRAGMA foreign_keys = ON;');
    const schema = fs.readFileSync(SCHEMA_FILE, 'utf8');
    this.db.exec(schema);
    this._migrateLegacyTables();
    this.db.exec('CREATE INDEX IF NOT EXISTS idx_verdicts_rule_key ON review_verdicts(rule_key);');
    this._prepareStatements();
  }

  _hasColumn(table, column) {
    const cols = this.db.prepare(`PRAGMA table_info(${table})`).all();
    return cols.some(col => col.name === column);
  }

  _migrateLegacyTables() {
    // Seamless upgrade from Phase 1 single-PK review_verdicts / challenges tables
    if (!this._hasColumn('review_verdicts', 'profile_id')) {
      this.transaction(() => {
        this.db.exec('ALTER TABLE review_verdicts RENAME TO review_verdicts_v1;');
        this.db.exec(`
          CREATE TABLE review_verdicts (
            item_id TEXT NOT NULL,
            profile_id TEXT NOT NULL DEFAULT 'default',
            rule_key TEXT DEFAULT '',
            decision TEXT NOT NULL,
            audience TEXT DEFAULT 'general',
            age_min INTEGER DEFAULT 0,
            age_max INTEGER DEFAULT 18,
            tier TEXT DEFAULT '',
            schoolish INTEGER DEFAULT 0,
            language_score INTEGER DEFAULT 0,
            safety_score INTEGER DEFAULT 0,
            pacing_score INTEGER DEFAULT 0,
            growth_score INTEGER DEFAULT 0,
            appeal INTEGER DEFAULT 0,
            confidence REAL DEFAULT 0,
            basis TEXT DEFAULT 'metadata_only',
            reason TEXT DEFAULT '',
            reviewed_by TEXT DEFAULT 'llm',
            verdict_json TEXT DEFAULT '{}',
            expires_at INTEGER DEFAULT 0,
            reviewed_at INTEGER NOT NULL,
            PRIMARY KEY (item_id, profile_id)
          );
        `);
        this.db.exec(`
          INSERT INTO review_verdicts(
            item_id, profile_id, decision, audience, age_min, age_max,
            language_score, safety_score, pacing_score, growth_score,
            confidence, basis, reason, reviewed_by, reviewed_at
          )
          SELECT
            item_id, 'default', decision, audience, age_min, age_max,
            language_score, safety_score, pacing_score, growth_score,
            confidence, basis, reason, reviewed_by, reviewed_at
          FROM review_verdicts_v1;
        `);
        this.db.exec('DROP TABLE review_verdicts_v1;');
      });
    } else {
      for (const [col, def] of [
        ['rule_key', "TEXT DEFAULT ''"],
        ['tier', "TEXT DEFAULT ''"],
        ['schoolish', 'INTEGER DEFAULT 0'],
        ['appeal', 'INTEGER DEFAULT 0'],
        ['verdict_json', "TEXT DEFAULT '{}'"],
        ['expires_at', 'INTEGER DEFAULT 0']
      ]) {
        if (!this._hasColumn('review_verdicts', col)) {
          this.db.exec(`ALTER TABLE review_verdicts ADD COLUMN ${col} ${def};`);
        }
      }
    }

    if (!this._hasColumn('challenges', 'profile_id')) {
      this.transaction(() => {
        this.db.exec('ALTER TABLE challenges RENAME TO challenges_v1;');
        this.db.exec(`
          CREATE TABLE challenges (
            item_id TEXT NOT NULL,
            profile_id TEXT NOT NULL DEFAULT 'default',
            type TEXT NOT NULL DEFAULT 'quiz',
            question TEXT NOT NULL,
            options_json TEXT NOT NULL DEFAULT '[]',
            answer_index INTEGER DEFAULT 0,
            explanation TEXT DEFAULT '',
            action_tip TEXT DEFAULT '',
            answered_at INTEGER DEFAULT 0,
            correct INTEGER DEFAULT 0,
            created_at INTEGER NOT NULL,
            PRIMARY KEY (item_id, profile_id)
          );
        `);
        this.db.exec(`
          INSERT INTO challenges(
            item_id, profile_id, type, question, options_json, answer_index,
            explanation, action_tip, answered_at, correct, created_at
          )
          SELECT
            item_id, 'default', type, question, options_json, answer_index,
            explanation, action_tip, answered_at, correct, created_at
          FROM challenges_v1;
        `);
        this.db.exec('DROP TABLE challenges_v1;');
      });
    }
  }

  _prepareStatements() {
    this.stmts = {
      getMeta: this.db.prepare('SELECT value FROM meta WHERE key = ?'),
      setMeta: this.db.prepare(
        'INSERT INTO meta(key, value, updated_at) VALUES(?, ?, ?) '
        + 'ON CONFLICT(key) DO UPDATE SET value = excluded.value, updated_at = excluded.updated_at'
      ),
      getKv: this.db.prepare('SELECT value FROM kv_store WHERE key = ?'),
      setKv: this.db.prepare(
        'INSERT INTO kv_store(key, value, updated_at) VALUES(?, ?, ?) '
        + 'ON CONFLICT(key) DO UPDATE SET value = excluded.value, updated_at = excluded.updated_at'
      ),
      getSmartState: this.db.prepare('SELECT value_json FROM smart_state WHERE key = ?'),
      setSmartState: this.db.prepare(
        'INSERT INTO smart_state(key, value_json, updated_at) VALUES(?, ?, ?) '
        + 'ON CONFLICT(key) DO UPDATE SET value_json = excluded.value_json, updated_at = excluded.updated_at'
      ),
      upsertMedia: this.db.prepare(
        'INSERT INTO media_items('
        + 'id, provider, external_id, series_key, series_title, episode_no, '
        + 'title, clean_title, author, author_id, duration_sec, cover, url, '
        + 'media_kind, topic, description, subtitle_excerpt, status, raw_json, updated_at'
        + ') VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) '
        + 'ON CONFLICT(id) DO UPDATE SET '
        + 'provider=excluded.provider, external_id=excluded.external_id, '
        + 'series_key=excluded.series_key, series_title=excluded.series_title, '
        + 'episode_no=excluded.episode_no, title=excluded.title, clean_title=excluded.clean_title, '
        + 'author=excluded.author, author_id=excluded.author_id, duration_sec=excluded.duration_sec, '
        + 'cover=excluded.cover, url=excluded.url, media_kind=excluded.media_kind, '
        + 'topic=excluded.topic, '
        + 'description=CASE WHEN excluded.description != \'\' THEN excluded.description ELSE media_items.description END, '
        + 'subtitle_excerpt=CASE WHEN excluded.subtitle_excerpt != \'\' THEN excluded.subtitle_excerpt ELSE media_items.subtitle_excerpt END, '
        + 'status=excluded.status, raw_json=excluded.raw_json, updated_at=excluded.updated_at'
      ),
      listMediaIds: this.db.prepare('SELECT id FROM media_items'),
      deleteMediaById: this.db.prepare('DELETE FROM media_items WHERE id = ?'),
      getMediaTextFromItems: this.db.prepare('SELECT description, subtitle_excerpt FROM media_items WHERE id = ?'),
      getSubtitleCache: this.db.prepare('SELECT description, subtitle_excerpt, basis FROM subtitles_cache WHERE item_id = ?'),
      upsertSubtitleCache: this.db.prepare(
        'INSERT INTO subtitles_cache(item_id, description, subtitle_excerpt, basis, updated_at) '
        + 'VALUES(?, ?, ?, ?, ?) '
        + 'ON CONFLICT(item_id) DO UPDATE SET '
        + 'description=CASE WHEN excluded.description != \'\' THEN excluded.description ELSE subtitles_cache.description END, '
        + 'subtitle_excerpt=CASE WHEN excluded.subtitle_excerpt != \'\' THEN excluded.subtitle_excerpt ELSE subtitles_cache.subtitle_excerpt END, '
        + 'basis=CASE WHEN excluded.basis != \'\' THEN excluded.basis ELSE subtitles_cache.basis END, '
        + 'updated_at=excluded.updated_at'
      ),
      updateMediaTextInItems: this.db.prepare(
        'UPDATE media_items SET '
        + 'description = CASE WHEN ? != \'\' THEN ? ELSE description END, '
        + 'subtitle_excerpt = CASE WHEN ? != \'\' THEN ? ELSE subtitle_excerpt END, '
        + 'updated_at = ? WHERE id = ?'
      ),
      upsertVerdict: this.db.prepare(
        'INSERT INTO review_verdicts('
        + 'item_id, profile_id, rule_key, decision, audience, age_min, age_max, '
        + 'tier, schoolish, language_score, safety_score, pacing_score, growth_score, appeal, '
        + 'confidence, basis, reason, reviewed_by, verdict_json, expires_at, reviewed_at'
        + ') VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) '
        + 'ON CONFLICT(item_id, profile_id) DO UPDATE SET '
        + 'rule_key=CASE WHEN excluded.rule_key != \'\' THEN excluded.rule_key ELSE review_verdicts.rule_key END, '
        + 'decision=excluded.decision, audience=excluded.audience, age_min=excluded.age_min, '
        + 'age_max=excluded.age_max, tier=excluded.tier, schoolish=excluded.schoolish, '
        + 'language_score=excluded.language_score, safety_score=excluded.safety_score, '
        + 'pacing_score=excluded.pacing_score, growth_score=excluded.growth_score, '
        + 'appeal=excluded.appeal, confidence=excluded.confidence, basis=excluded.basis, '
        + 'reason=excluded.reason, reviewed_by=excluded.reviewed_by, '
        + 'verdict_json=excluded.verdict_json, '
        + 'expires_at=CASE WHEN excluded.expires_at > 0 THEN excluded.expires_at ELSE review_verdicts.expires_at END, '
        + 'reviewed_at=excluded.reviewed_at'
      ),
      getVerdict: this.db.prepare('SELECT * FROM review_verdicts WHERE item_id = ? AND profile_id = ?'),
      getVerdictAny: this.db.prepare('SELECT * FROM review_verdicts WHERE item_id = ? ORDER BY reviewed_at DESC LIMIT 1'),
      loadCachedVerdicts: this.db.prepare(
        'SELECT rule_key, verdict_json, expires_at FROM review_verdicts '
        + 'WHERE rule_key != \'\' AND expires_at > ? ORDER BY expires_at DESC LIMIT ?'
      ),
      upsertReviewQueue: this.db.prepare(
        'INSERT INTO review_queue('
        + 'id, profile_id, device_id, status, source, attempts, next_attempt, '
        + 'decided_by, decided_at, item_json, verdict_json, created_at, updated_at'
        + ') VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) '
        + 'ON CONFLICT(id) DO UPDATE SET '
        + 'profile_id=excluded.profile_id, device_id=excluded.device_id, status=excluded.status, '
        + 'source=excluded.source, attempts=excluded.attempts, next_attempt=excluded.next_attempt, '
        + 'decided_by=excluded.decided_by, decided_at=excluded.decided_at, '
        + 'item_json=excluded.item_json, verdict_json=excluded.verdict_json, '
        + 'updated_at=excluded.updated_at'
      ),
      loadReviewQueue: this.db.prepare('SELECT * FROM review_queue'),
      listReviewIds: this.db.prepare('SELECT id, updated_at, status FROM review_queue'),
      deleteReviewById: this.db.prepare('DELETE FROM review_queue WHERE id = ?'),
      upsertWatchSession: this.db.prepare(
        'INSERT INTO watch_sessions(device_id, profile_id, item_id, date, watched_ms, last_position_ms, completed, stop_reason, updated_at) '
        + 'VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?) '
        + 'ON CONFLICT(device_id, profile_id, item_id, date) DO UPDATE SET '
        + 'watched_ms = watch_sessions.watched_ms + excluded.watched_ms, '
        + 'last_position_ms = CASE WHEN excluded.last_position_ms > 0 THEN excluded.last_position_ms ELSE watch_sessions.last_position_ms END, '
        + 'completed = CASE WHEN excluded.completed = 1 THEN 1 ELSE watch_sessions.completed END, '
        + 'stop_reason = CASE WHEN excluded.stop_reason != \'\' THEN excluded.stop_reason ELSE watch_sessions.stop_reason END, '
        + 'updated_at = excluded.updated_at'
      ),
      upsertWatchHistory: this.db.prepare(
        'INSERT INTO watch_history('
        + 'device_id, item_id, title, duration_sec, author, keyword, watched_ms, '
        + 'completed_at, skipped_at, disliked_at, liked_at, last_at, play_count'
        + ') VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) '
        + 'ON CONFLICT(device_id, item_id) DO UPDATE SET '
        + 'title=excluded.title, duration_sec=excluded.duration_sec, author=excluded.author, '
        + 'keyword=excluded.keyword, watched_ms=excluded.watched_ms, '
        + 'completed_at=excluded.completed_at, skipped_at=excluded.skipped_at, '
        + 'disliked_at=excluded.disliked_at, liked_at=excluded.liked_at, '
        + 'last_at=excluded.last_at, play_count=excluded.play_count'
      ),
      loadWatchHistory: this.db.prepare('SELECT * FROM watch_history'),
      deleteDeviceWatchHistory: this.db.prepare('DELETE FROM watch_history WHERE device_id = ?'),
      deleteWatchHistoryRow: this.db.prepare('DELETE FROM watch_history WHERE device_id = ? AND item_id = ?'),
      getChallenge: this.db.prepare('SELECT * FROM challenges WHERE item_id = ? AND profile_id = ?'),
      upsertChallenge: this.db.prepare(
        'INSERT INTO challenges('
        + 'item_id, profile_id, type, question, options_json, answer_index, explanation, action_tip, '
        + 'answered_at, correct, created_at'
        + ') VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) '
        + 'ON CONFLICT(item_id, profile_id) DO UPDATE SET '
        + 'type=excluded.type, question=excluded.question, options_json=excluded.options_json, '
        + 'answer_index=excluded.answer_index, explanation=excluded.explanation, '
        + 'action_tip=excluded.action_tip'
      ),
      answerChallenge: this.db.prepare(
        'UPDATE challenges SET answered_at = ?, correct = ? WHERE item_id = ? AND profile_id = ?'
      ),
      addLedger: this.db.prepare(
        'INSERT INTO growth_ledger(profile_id, kind, topic, item_id, series_key, points, label, created_at) '
        + 'VALUES(?, ?, ?, ?, ?, ?, ?, ?)'
      ),
      hasLedger: this.db.prepare(
        'SELECT 1 FROM growth_ledger WHERE profile_id = ? AND kind = ? AND item_id = ? AND series_key = ? LIMIT 1'
      ),
      listLedger: this.db.prepare(
        'SELECT * FROM growth_ledger WHERE profile_id = ? ORDER BY created_at DESC LIMIT ?'
      ),
      topicStars: this.db.prepare(
        'SELECT topic, COALESCE(SUM(points), 0) AS stars, COUNT(*) AS events '
        + 'FROM growth_ledger WHERE profile_id = ? AND kind IN (\'star\', \'challenge\', \'watch_complete\', \'series_complete\', \'reward_ticket\') '
        + 'AND topic != \'\' GROUP BY topic ORDER BY stars DESC'
      ),
      completedSeries: this.db.prepare(
        'SELECT series_key, topic, label, created_at FROM growth_ledger '
        + 'WHERE profile_id = ? AND kind = \'series_complete\' ORDER BY created_at DESC'
      ),
      getDigest: this.db.prepare('SELECT * FROM daily_digests WHERE date = ? AND profile_id = ?'),
      upsertDigest: this.db.prepare(
        'INSERT INTO daily_digests(date, profile_id, dinner_topics_json, summary_text, created_at) '
        + 'VALUES(?, ?, ?, ?, ?) '
        + 'ON CONFLICT(date, profile_id) DO UPDATE SET '
        + 'dinner_topics_json=excluded.dinner_topics_json, summary_text=excluded.summary_text, '
        + 'created_at=excluded.created_at'
      )
    };
  }

  transaction(fn) {
    this.db.exec('BEGIN IMMEDIATE');
    try {
      const result = fn();
      this.db.exec('COMMIT');
      return result;
    } catch (error) {
      try { this.db.exec('ROLLBACK'); } catch {}
      throw error;
    }
  }

  getMeta(key, fallback = '') {
    const row = this.stmts.getMeta.get(key);
    return row ? row.value : fallback;
  }

  setMeta(key, value) {
    this.stmts.setMeta.run(key, String(value), Date.now());
  }

  getJson(key, fallback) {
    const row = this.stmts.getKv.get(key);
    if (!row) return fallback;
    try {
      return JSON.parse(row.value);
    } catch {
      return fallback;
    }
  }

  setJson(key, value) {
    this.stmts.setKv.run(key, JSON.stringify(value), Date.now());
  }

  hasKv(key) {
    return Boolean(this.stmts.getKv.get(key));
  }

  getSmartState(key, fallback = null) {
    const row = this.stmts.getSmartState.get(String(key));
    if (!row) return fallback;
    try {
      return JSON.parse(row.value_json);
    } catch {
      return fallback;
    }
  }

  setSmartState(key, value) {
    this.stmts.setSmartState.run(String(key), JSON.stringify(value), Date.now());
  }

  hasSmartState(key) {
    return Boolean(this.stmts.getSmartState.get(String(key)));
  }

  syncPlaylistItems(items, describeFn) {
    const list = Array.isArray(items) ? items : [];
    const serialized = JSON.stringify(list);
    if (this._lastPlaylistJson === serialized) return;
    const now = Date.now();
    this.transaction(() => {
      this.stmts.setKv.run('playlist', serialized, now);
      const activeIds = new Set();
      for (const item of list) {
        if (!item || !item.id) continue;
        const id = String(item.id);
        activeIds.add(id);
        const info = describeFn ? describeFn(item) : {};
        this.stmts.upsertMedia.run(
          id,
          String(item.provider || ''),
          String(item.externalId || item.bvid || ''),
          String(info.seriesKey || ''),
          String(info.series || ''),
          Number(info.episode) || 0,
          String(item.title || ''),
          String(info.cleanTitle || item.title || ''),
          String(item.author || ''),
          String(item.authorId || ''),
          normalizeDurationSec(item.duration),
          String(item.cover || ''),
          String(item.url || ''),
          String(item.mediaKind || 'remote'),
          String(info.topic || item.topic || ''),
          String(item.description || ''),
          String(item.subtitleExcerpt || ''),
          'active',
          JSON.stringify(item),
          Number(item.updatedAt || item.addedAt) || now
        );
      }
      const existingRows = this.stmts.listMediaIds.all();
      for (const row of existingRows) {
        if (!activeIds.has(row.id)) {
          this.stmts.deleteMediaById.run(row.id);
        }
      }
    });
    this._lastPlaylistJson = serialized;
  }

  getMediaText(itemId) {
    const id = String(itemId);
    const cached = this.stmts.getSubtitleCache.get(id);
    const media = this.stmts.getMediaTextFromItems.get(id);
    return {
      description: (cached && cached.description) || (media && media.description) || '',
      subtitle_excerpt: (cached && cached.subtitle_excerpt) || (media && media.subtitle_excerpt) || '',
      basis: (cached && cached.basis) || ((cached?.subtitle_excerpt || media?.subtitle_excerpt) ? 'subtitle_checked' : 'metadata_only')
    };
  }

  updateMediaText(itemId, description, subtitleExcerpt, basis = '') {
    const id = String(itemId);
    const desc = String(description || '');
    const sub = String(subtitleExcerpt || '');
    const resolvedBasis = basis || (sub ? 'subtitle_checked' : (desc ? 'description_checked' : 'metadata_only'));
    const now = Date.now();
    this.stmts.upsertSubtitleCache.run(id, desc, sub, resolvedBasis, now);
    this.stmts.updateMediaTextInItems.run(desc, desc, sub, sub, now, id);
  }

  saveVerdict(itemId, v, profileId) {
    if (!v || typeof v !== 'object') return;
    const pid = String(profileId || v.profileId || 'default');
    this.stmts.upsertVerdict.run(
      String(itemId),
      pid,
      String(v.ruleKey || ''),
      String(v.decision || 'review'),
      String(v.audience || 'general'),
      Number(v.ageMin) || 0,
      Number(v.ageMax ?? 18),
      String(v.tier || ''),
      v.schoolish ? 1 : 0,
      Number(v.languageScore ?? v.scores?.languageHealth ?? 0),
      Number(v.safetyScore ?? v.scores?.behaviorSafety ?? 0),
      Number(v.pacingScore ?? v.scores?.pacingQuality ?? 0),
      Number(v.growthScore ?? v.scores?.growthValue ?? 0),
      Number(v.appeal ?? v.scores?.appeal ?? 0),
      Number(v.confidence) || 0,
      String(v.basis || 'metadata_only'),
      String(v.reason || ''),
      String(v.reviewedBy || v.source || 'llm'),
      JSON.stringify(v),
      Number(v.expiresAt) || 0,
      Number(v.reviewedAt || v.at) || Date.now()
    );
  }

  saveCachedVerdict(ruleKey, verdict, expiresAt, profileId) {
    if (!ruleKey || !verdict) return;
    const itemId = String(verdict.id || ruleKey);
    const pid = String(profileId || verdict.profileId || 'default');
    this.saveVerdict(itemId, { ...verdict, ruleKey, expiresAt }, pid);
  }

  loadCachedVerdicts(now = Date.now(), limit = 3000) {
    const map = new Map();
    const rows = this.stmts.loadCachedVerdicts.all(now, limit);
    for (const row of rows) {
      if (!row.rule_key) continue;
      try {
        const verdict = JSON.parse(row.verdict_json || '{}');
        if (verdict && verdict.decision) {
          map.set(row.rule_key, { verdict, expires: Number(row.expires_at) || 0 });
        }
      } catch {}
    }
    return map;
  }

  getVerdict(itemId, profileId = 'default') {
    const id = String(itemId);
    if (profileId) {
      const exact = this.stmts.getVerdict.get(id, String(profileId));
      if (exact) return exact;
    }
    return this.stmts.getVerdictAny.get(id) || null;
  }

  upsertReview(review) {
    if (!review || !review.id) return;
    const now = Date.now();
    this.stmts.upsertReviewQueue.run(
      String(review.id),
      String(review.profileId || review.verdict?.profileId || ''),
      String(review.deviceId || ''),
      String(review.status || 'retry'),
      String(review.source || 'search'),
      Number(review.attempts) || 0,
      Number(review.nextAttempt) || 0,
      String(review.decidedBy || ''),
      Number(review.decidedAt) || 0,
      JSON.stringify(review.item || {}),
      JSON.stringify(review.verdict || null),
      Number(review.createdAt) || now,
      Number(review.updatedAt) || now
    );
  }

  deleteReview(id) {
    this.stmts.deleteReviewById.run(String(id));
  }

  syncReviews(reviewsObj) {
    const source = reviewsObj && typeof reviewsObj === 'object' ? reviewsObj : {};
    this.transaction(() => {
      const existing = new Map();
      for (const row of this.stmts.listReviewIds.all()) {
        existing.set(row.id, { updatedAt: row.updated_at, status: row.status });
      }
      const activeIds = new Set();
      for (const [id, review] of Object.entries(source)) {
        if (!review || !review.id) continue;
        const key = String(review.id || id);
        activeIds.add(key);
        const prev = existing.get(key);
        const updatedAt = Number(review.updatedAt) || 0;
        if (prev && prev.updatedAt === updatedAt && prev.status === String(review.status || 'retry')) {
          continue;
        }
        this.upsertReview(review);
      }
      for (const oldId of existing.keys()) {
        if (!activeIds.has(oldId)) {
          this.stmts.deleteReviewById.run(oldId);
        }
      }
    });
  }

  loadReviews() {
    const result = {};
    for (const row of this.stmts.loadReviewQueue.all()) {
      let item = null;
      let verdict = null;
      try { item = JSON.parse(row.item_json || 'null'); } catch {}
      try { verdict = JSON.parse(row.verdict_json || 'null'); } catch {}
      const entry = {
        id: row.id,
        status: row.status,
        source: row.source,
        deviceId: row.device_id,
        createdAt: row.created_at,
        updatedAt: row.updated_at
      };
      if (row.profile_id) entry.profileId = row.profile_id;
      if (item && Object.keys(item).length) entry.item = item;
      if (verdict) entry.verdict = verdict;
      if (row.attempts) entry.attempts = row.attempts;
      if (row.next_attempt) entry.nextAttempt = row.next_attempt;
      if (row.decided_by) entry.decidedBy = row.decided_by;
      if (row.decided_at) entry.decidedAt = row.decided_at;
      result[row.id] = entry;
    }
    return result;
  }

  recordWatchSession({ deviceId, profileId, itemId, date, watchedMs = 0, positionMs = 0, completed = false, stopReason = '' }) {
    if (!deviceId || !itemId || !date) return;
    this.stmts.upsertWatchSession.run(
      String(deviceId),
      String(profileId || 'default'),
      String(itemId),
      String(date),
      Math.max(0, Math.round(Number(watchedMs) || 0)),
      Math.max(0, Math.round(Number(positionMs) || 0)),
      completed ? 1 : 0,
      String(stopReason || ''),
      Date.now()
    );
  }

  upsertWatchHistory(deviceId, entry) {
    if (!deviceId || !entry || !entry.id) return;
    this.stmts.upsertWatchHistory.run(
      String(deviceId),
      String(entry.id),
      String(entry.title || ''),
      normalizeDurationSec(entry.duration),
      String(entry.author || ''),
      String(entry.keyword || ''),
      Math.max(0, Math.round(Number(entry.watchedMs) || 0)),
      Number(entry.completedAt) || 0,
      Number(entry.skippedAt) || 0,
      Number(entry.dislikedAt) || 0,
      Number(entry.likedAt) || 0,
      Number(entry.lastAt) || Date.now(),
      Math.max(1, Math.round(Number(entry.playCount) || 1))
    );
  }

  syncWatchHistory(historyStore) {
    const devices = historyStore?.devices && typeof historyStore.devices === 'object'
      ? historyStore.devices : {};
    this.transaction(() => {
      const existing = this.stmts.loadWatchHistory.all();
      const keep = new Set();
      for (const [deviceId, entries] of Object.entries(devices)) {
        if (!entries || typeof entries !== 'object') continue;
        for (const [itemId, entry] of Object.entries(entries)) {
          if (!entry || !entry.id) continue;
          keep.add(`${deviceId}\0${itemId}`);
          this.upsertWatchHistory(deviceId, entry);
        }
      }
      for (const row of existing) {
        if (!keep.has(`${row.device_id}\0${row.item_id}`)) {
          this.stmts.deleteWatchHistoryRow.run(row.device_id, row.item_id);
        }
      }
    });
  }

  loadWatchHistory() {
    const devices = {};
    for (const row of this.stmts.loadWatchHistory.all()) {
      const bucket = devices[row.device_id] || (devices[row.device_id] = {});
      bucket[row.item_id] = {
        id: row.item_id,
        title: row.title,
        duration: normalizeDurationSec(row.duration_sec),
        author: row.author,
        keyword: row.keyword,
        watchedMs: Number(row.watched_ms) || 0,
        completedAt: Number(row.completed_at) || 0,
        skippedAt: Number(row.skipped_at) || 0,
        dislikedAt: Number(row.disliked_at) || 0,
        likedAt: Number(row.liked_at) || 0,
        lastAt: Number(row.last_at) || 0,
        playCount: Math.max(1, Number(row.play_count) || 1)
      };
    }
    return { version: 1, devices };
  }

  getChallenge(itemId, profileId = 'default') {
    const pid = String(profileId || 'default');
    let row = this.stmts.getChallenge.get(String(itemId), pid);
    if (!row && pid !== 'default') {
      row = this.stmts.getChallenge.get(String(itemId), 'default');
    }
    if (!row) return null;
    let options = [];
    try { options = JSON.parse(row.options_json || '[]'); } catch {}
    return {
      itemId: row.item_id,
      profileId: row.profile_id,
      type: row.type,
      question: row.question,
      options,
      answerIndex: row.answer_index,
      explanation: row.explanation,
      actionTip: row.action_tip,
      answeredAt: row.answered_at,
      correct: Boolean(row.correct),
      createdAt: row.created_at
    };
  }

  saveChallenge(itemId, challenge, profileId = 'default') {
    const pid = String(profileId || 'default');
    this.stmts.upsertChallenge.run(
      String(itemId),
      pid,
      String(challenge.type || 'quiz'),
      String(challenge.question || ''),
      JSON.stringify(Array.isArray(challenge.options) ? challenge.options : []),
      Number(challenge.answerIndex) || 0,
      String(challenge.explanation || ''),
      String(challenge.actionTip || ''),
      0,
      0,
      Date.now()
    );
    return this.getChallenge(itemId, pid);
  }

  recordChallengeAnswer(itemId, correct, profileId = 'default') {
    const id = String(itemId);
    const pid = String(profileId || 'default');
    let existing = this.stmts.getChallenge.get(id, pid);
    if (!existing && pid !== 'default') {
      const fallback = this.stmts.getChallenge.get(id, 'default');
      if (fallback) {
        this.stmts.upsertChallenge.run(
          id,
          pid,
          fallback.type,
          fallback.question,
          fallback.options_json,
          fallback.answer_index,
          fallback.explanation,
          fallback.action_tip,
          0,
          0,
          fallback.created_at
        );
        existing = this.stmts.getChallenge.get(id, pid);
      }
    }
    this.stmts.answerChallenge.run(Date.now(), correct ? 1 : 0, id, pid);
    return this.getChallenge(id, pid);
  }

  awardLedgerOnce({ profileId, kind, topic = '', itemId = '', seriesKey = '', points = 1, label = '' }) {
    const existing = this.stmts.hasLedger.get(profileId, kind, itemId, seriesKey);
    if (existing) return false;
    this.stmts.addLedger.run(profileId, kind, topic, itemId, seriesKey, points, label, Date.now());
    return true;
  }

  addLedgerEntry({ profileId, kind, topic = '', itemId = '', seriesKey = '', points = 0, label = '' }) {
    this.stmts.addLedger.run(profileId, kind, topic, itemId, seriesKey, points, label, Date.now());
  }

  getPassport(profileId) {
    const topics = this.stmts.topicStars.all(profileId).map(row => {
      const stars = Number(row.stars) || 0;
      const level = Math.floor(stars / 5) + 1;
      return { topic: row.topic, stars, level, nextLevelStars: level * 5, events: Number(row.events) || 0 };
    });
    const completedSeries = this.stmts.completedSeries.all(profileId).map(row => ({
      seriesKey: row.series_key,
      topic: row.topic,
      label: row.label,
      completedAt: row.created_at
    }));
    const recent = this.stmts.listLedger.all(profileId, 20).map(row => ({
      id: row.id,
      kind: row.kind,
      topic: row.topic,
      itemId: row.item_id,
      seriesKey: row.series_key,
      points: row.points,
      label: row.label,
      createdAt: row.created_at
    }));
    const totalStars = topics.reduce((sum, t) => sum + t.stars, 0);
    const explorerLevel = Math.floor(totalStars / 10) + 1;
    return {
      profileId,
      totalStars,
      explorerLevel,
      nextLevelStars: explorerLevel * 10,
      topics,
      completedSeries,
      recent
    };
  }

  getDailyDigest(date, profileId) {
    const row = this.stmts.getDigest.get(date, profileId);
    if (!row) return null;
    let dinnerTopics = [];
    try { dinnerTopics = JSON.parse(row.dinner_topics_json || '[]'); } catch {}
    return {
      date: row.date,
      profileId: row.profile_id,
      dinnerTopics,
      summaryText: row.summary_text,
      createdAt: row.created_at
    };
  }

  saveDailyDigest(date, profileId, dinnerTopics, summaryText) {
    this.stmts.upsertDigest.run(
      date,
      profileId,
      JSON.stringify(Array.isArray(dinnerTopics) ? dinnerTopics : []),
      String(summaryText || ''),
      Date.now()
    );
    return this.getDailyDigest(date, profileId);
  }

  stats() {
    const count = table => Number(this.db.prepare(`SELECT COUNT(*) AS c FROM ${table}`).get().c) || 0;
    return {
      dbPath: this.dbPath,
      migratedAt: this.getMeta('json_migrated_v1', ''),
      migratedV2At: this.getMeta('json_migrated_v2', ''),
      tables: {
        kv_store: count('kv_store'),
        smart_state: count('smart_state'),
        media_items: count('media_items'),
        subtitles_cache: count('subtitles_cache'),
        review_queue: count('review_queue'),
        review_verdicts: count('review_verdicts'),
        watch_sessions: count('watch_sessions'),
        watch_history: count('watch_history'),
        challenges: count('challenges'),
        growth_ledger: count('growth_ledger'),
        daily_digests: count('daily_digests')
      }
    };
  }

  close() {
    if (this.closed) return;
    this.closed = true;
    try { this.db.close(); } catch {}
  }
}

module.exports = { AppDatabase, normalizeDurationSec };
