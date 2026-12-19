'use strict';

const fs = require('node:fs');
const path = require('node:path');
const { DatabaseSync } = require('node:sqlite');

const SCHEMA_FILE = path.join(__dirname, 'schema.sql');

class AppDatabase {
  constructor(dbPath) {
    this.dbPath = dbPath;
    fs.mkdirSync(path.dirname(dbPath), { recursive: true });
    this.db = new DatabaseSync(dbPath);
    this.db.exec('PRAGMA journal_mode = WAL;');
    this.db.exec('PRAGMA synchronous = NORMAL;');
    this.db.exec('PRAGMA busy_timeout = 5000;');
    this.db.exec('PRAGMA foreign_keys = ON;');
    const schema = fs.readFileSync(SCHEMA_FILE, 'utf8');
    this.db.exec(schema);
    this._prepareStatements();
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
        + 'topic=excluded.topic, description=excluded.description, '
        + 'subtitle_excerpt=CASE WHEN excluded.subtitle_excerpt != \'\' THEN excluded.subtitle_excerpt ELSE media_items.subtitle_excerpt END, '
        + 'status=excluded.status, raw_json=excluded.raw_json, updated_at=excluded.updated_at'
      ),
      getSubtitleExcerpt: this.db.prepare('SELECT description, subtitle_excerpt FROM media_items WHERE id = ?'),
      updateMediaText: this.db.prepare(
        'UPDATE media_items SET description = ?, subtitle_excerpt = ?, updated_at = ? WHERE id = ?'
      ),
      upsertVerdict: this.db.prepare(
        'INSERT INTO review_verdicts('
        + 'item_id, decision, audience, age_min, age_max, language_score, safety_score, '
        + 'pacing_score, growth_score, confidence, basis, reason, reviewed_by, reviewed_at'
        + ') VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) '
        + 'ON CONFLICT(item_id) DO UPDATE SET '
        + 'decision=excluded.decision, audience=excluded.audience, age_min=excluded.age_min, '
        + 'age_max=excluded.age_max, language_score=excluded.language_score, '
        + 'safety_score=excluded.safety_score, pacing_score=excluded.pacing_score, '
        + 'growth_score=excluded.growth_score, confidence=excluded.confidence, '
        + 'basis=excluded.basis, reason=excluded.reason, reviewed_by=excluded.reviewed_by, '
        + 'reviewed_at=excluded.reviewed_at'
      ),
      getVerdict: this.db.prepare('SELECT * FROM review_verdicts WHERE item_id = ?'),
      getChallenge: this.db.prepare('SELECT * FROM challenges WHERE item_id = ?'),
      upsertChallenge: this.db.prepare(
        'INSERT INTO challenges('
        + 'item_id, type, question, options_json, answer_index, explanation, action_tip, '
        + 'answered_at, correct, created_at'
        + ') VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?) '
        + 'ON CONFLICT(item_id) DO UPDATE SET '
        + 'type=excluded.type, question=excluded.question, options_json=excluded.options_json, '
        + 'answer_index=excluded.answer_index, explanation=excluded.explanation, '
        + 'action_tip=excluded.action_tip'
      ),
      answerChallenge: this.db.prepare(
        'UPDATE challenges SET answered_at = ?, correct = ? WHERE item_id = ?'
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
        + 'FROM growth_ledger WHERE profile_id = ? AND kind IN (\'star\', \'challenge\', \'watch_complete\', \'series_complete\') '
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

  syncPlaylistItems(items, describeFn) {
    const now = Date.now();
    this.transaction(() => {
      this.stmts.setKv.run('playlist', JSON.stringify(items), now);
      const activeIds = new Set();
      for (const item of items) {
        if (!item || !item.id) continue;
        activeIds.add(item.id);
        const info = describeFn ? describeFn(item) : {};
        this.stmts.upsertMedia.run(
          String(item.id),
          String(item.provider || ''),
          String(item.externalId || item.bvid || ''),
          String(info.seriesKey || ''),
          String(info.series || ''),
          Number(info.episode) || 0,
          String(item.title || ''),
          String(info.cleanTitle || item.title || ''),
          String(item.author || ''),
          String(item.authorId || ''),
          Math.round(Number(item.duration) || 0),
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
    });
  }

  getMediaText(itemId) {
    return this.stmts.getSubtitleExcerpt.get(String(itemId)) || { description: '', subtitle_excerpt: '' };
  }

  updateMediaText(itemId, description, subtitleExcerpt) {
    this.stmts.updateMediaText.run(
      String(description || ''),
      String(subtitleExcerpt || ''),
      Date.now(),
      String(itemId)
    );
  }

  saveVerdict(itemId, v) {
    this.stmts.upsertVerdict.run(
      String(itemId),
      String(v.decision || 'review'),
      String(v.audience || 'general'),
      Number(v.ageMin) || 0,
      Number(v.ageMax ?? 18),
      Number(v.languageScore ?? v.scores?.languageHealth ?? 0),
      Number(v.safetyScore ?? v.scores?.behaviorSafety ?? 0),
      Number(v.pacingScore ?? v.scores?.pacingQuality ?? 0),
      Number(v.growthScore ?? v.scores?.growthValue ?? 0),
      Number(v.confidence) || 0,
      String(v.basis || 'metadata_only'),
      String(v.reason || ''),
      String(v.reviewedBy || 'llm'),
      Number(v.reviewedAt) || Date.now()
    );
  }

  getVerdict(itemId) {
    return this.stmts.getVerdict.get(String(itemId)) || null;
  }

  getChallenge(itemId) {
    const row = this.stmts.getChallenge.get(String(itemId));
    if (!row) return null;
    let options = [];
    try { options = JSON.parse(row.options_json || '[]'); } catch {}
    return {
      itemId: row.item_id,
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

  saveChallenge(itemId, challenge) {
    this.stmts.upsertChallenge.run(
      String(itemId),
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
    return this.getChallenge(itemId);
  }

  recordChallengeAnswer(itemId, correct) {
    this.stmts.answerChallenge.run(Date.now(), correct ? 1 : 0, String(itemId));
    return this.getChallenge(itemId);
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
      tables: {
        kv_store: count('kv_store'),
        media_items: count('media_items'),
        review_verdicts: count('review_verdicts'),
        challenges: count('challenges'),
        growth_ledger: count('growth_ledger'),
        daily_digests: count('daily_digests')
      }
    };
  }

  close() {
    try { this.db.close(); } catch {}
  }
}

module.exports = { AppDatabase };
