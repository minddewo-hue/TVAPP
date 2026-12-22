-- Family TV v4 Unified SQLite Schema (Node 22.5+ / 24 built-in node:sqlite)

CREATE TABLE IF NOT EXISTS meta (
  key TEXT PRIMARY KEY,
  value TEXT NOT NULL,
  updated_at INTEGER NOT NULL
);

-- Backward-compatible structured state store (config, devices, progress, watch, playlist)
CREATE TABLE IF NOT EXISTS kv_store (
  key TEXT PRIMARY KEY,
  value TEXT NOT NULL,
  updated_at INTEGER NOT NULL
);

-- SmartService structured state (smart config, query_history, llm_usage, smart_stats, cache_index, cache_meta)
CREATE TABLE IF NOT EXISTS smart_state (
  key TEXT PRIMARY KEY,
  value_json TEXT NOT NULL,
  updated_at INTEGER NOT NULL
);

-- Trusted channels / UP creators / playlists (80% main library backbone)
CREATE TABLE IF NOT EXISTS channels (
  id TEXT PRIMARY KEY,
  provider TEXT NOT NULL,
  external_id TEXT NOT NULL,
  name TEXT NOT NULL,
  avatar TEXT DEFAULT '',
  topic TEXT DEFAULT '',
  trust_level TEXT DEFAULT 'trusted',
  paused INTEGER DEFAULT 0,
  last_sync_at INTEGER DEFAULT 0,
  next_sync_at INTEGER DEFAULT 0,
  scope TEXT DEFAULT '',
  error TEXT DEFAULT '',
  created_at INTEGER NOT NULL,
  updated_at INTEGER NOT NULL,
  UNIQUE(provider, external_id)
);

-- Series / collections for sequential watching
CREATE TABLE IF NOT EXISTS series (
  id TEXT PRIMARY KEY,
  channel_id TEXT DEFAULT '',
  series_key TEXT UNIQUE,
  title TEXT NOT NULL,
  topic TEXT DEFAULT '',
  cover TEXT DEFAULT '',
  total_episodes INTEGER DEFAULT 0,
  trusted INTEGER DEFAULT 0,
  completed_at INTEGER DEFAULT 0,
  updated_at INTEGER NOT NULL
);

-- Unified media catalog index
CREATE TABLE IF NOT EXISTS media_items (
  id TEXT PRIMARY KEY,
  provider TEXT DEFAULT '',
  external_id TEXT DEFAULT '',
  series_key TEXT DEFAULT '',
  series_title TEXT DEFAULT '',
  episode_no INTEGER DEFAULT 0,
  title TEXT NOT NULL,
  clean_title TEXT DEFAULT '',
  author TEXT DEFAULT '',
  author_id TEXT DEFAULT '',
  duration_sec INTEGER DEFAULT 0,
  cover TEXT DEFAULT '',
  url TEXT DEFAULT '',
  media_kind TEXT DEFAULT 'remote',
  topic TEXT DEFAULT '',
  description TEXT DEFAULT '',
  subtitle_excerpt TEXT DEFAULT '',
  status TEXT DEFAULT 'active',
  raw_json TEXT NOT NULL,
  updated_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_media_series ON media_items(series_key);
CREATE INDEX IF NOT EXISTS idx_media_topic ON media_items(topic);
CREATE INDEX IF NOT EXISTS idx_media_provider ON media_items(provider);

-- Pre-playlist & in-library extracted descriptions and subtitle excerpts
CREATE TABLE IF NOT EXISTS subtitles_cache (
  item_id TEXT PRIMARY KEY,
  description TEXT DEFAULT '',
  subtitle_excerpt TEXT DEFAULT '',
  basis TEXT DEFAULT 'metadata_only',
  updated_at INTEGER NOT NULL
);

-- Review queue (replaces 3.5 MB reviews.json full-file rewrites)
CREATE TABLE IF NOT EXISTS review_queue (
  id TEXT PRIMARY KEY,
  profile_id TEXT NOT NULL DEFAULT '',
  device_id TEXT DEFAULT '',
  status TEXT NOT NULL DEFAULT 'retry',
  source TEXT DEFAULT 'search',
  attempts INTEGER DEFAULT 0,
  next_attempt INTEGER DEFAULT 0,
  decided_by TEXT DEFAULT '',
  decided_at INTEGER DEFAULT 0,
  item_json TEXT NOT NULL DEFAULT '{}',
  verdict_json TEXT NOT NULL DEFAULT 'null',
  created_at INTEGER NOT NULL,
  updated_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_review_queue_status ON review_queue(status, next_attempt);

-- 5-dimensional health review verdicts & verdict cache (per item + profile)
CREATE TABLE IF NOT EXISTS review_verdicts (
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

-- Granular watch sessions per day
CREATE TABLE IF NOT EXISTS watch_sessions (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  device_id TEXT NOT NULL,
  profile_id TEXT NOT NULL,
  item_id TEXT NOT NULL,
  date TEXT NOT NULL,
  watched_ms INTEGER DEFAULT 0,
  last_position_ms INTEGER DEFAULT 0,
  completed INTEGER DEFAULT 0,
  stop_reason TEXT DEFAULT '',
  updated_at INTEGER NOT NULL,
  UNIQUE(device_id, profile_id, item_id, date)
);
CREATE INDEX IF NOT EXISTS idx_watch_date ON watch_sessions(profile_id, date);

-- Per-device item watch history (replaces history.json)
CREATE TABLE IF NOT EXISTS watch_history (
  device_id TEXT NOT NULL,
  item_id TEXT NOT NULL,
  title TEXT DEFAULT '',
  duration_sec INTEGER DEFAULT 0,
  author TEXT DEFAULT '',
  keyword TEXT DEFAULT '',
  watched_ms INTEGER DEFAULT 0,
  completed_at INTEGER DEFAULT 0,
  skipped_at INTEGER DEFAULT 0,
  disliked_at INTEGER DEFAULT 0,
  liked_at INTEGER DEFAULT 0,
  last_at INTEGER NOT NULL,
  play_count INTEGER DEFAULT 1,
  PRIMARY KEY (device_id, item_id)
);
CREATE INDEX IF NOT EXISTS idx_watch_history_last ON watch_history(device_id, last_at DESC);

-- Post-watch 10-second fun challenges / real-world sparks (per item + profile)
CREATE TABLE IF NOT EXISTS challenges (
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

-- Growth ledger: exploration stars, badges, series completions, positive habit stars
CREATE TABLE IF NOT EXISTS growth_ledger (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  profile_id TEXT NOT NULL,
  kind TEXT NOT NULL,
  topic TEXT DEFAULT '',
  item_id TEXT DEFAULT '',
  series_key TEXT DEFAULT '',
  points INTEGER DEFAULT 0,
  label TEXT DEFAULT '',
  created_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_ledger_profile ON growth_ledger(profile_id, kind);

-- Daily parent dinner-table conversation cards & summaries
CREATE TABLE IF NOT EXISTS daily_digests (
  date TEXT NOT NULL,
  profile_id TEXT NOT NULL,
  dinner_topics_json TEXT NOT NULL DEFAULT '[]',
  summary_text TEXT DEFAULT '',
  created_at INTEGER NOT NULL,
  PRIMARY KEY (date, profile_id)
);
