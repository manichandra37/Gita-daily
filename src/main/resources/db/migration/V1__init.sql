-- Gita Daily schema (PostgreSQL). Verses live in verses.json, loaded into memory at startup.

CREATE TABLE app_user (
  id             TEXT PRIMARY KEY,
  token_hash     TEXT NOT NULL,
  reasons        TEXT[] NOT NULL,                 -- keys from meta.signup_reasons
  language       TEXT NOT NULL DEFAULT 'en',
  notify_time    TIME NOT NULL DEFAULT '07:00',   -- in the user's own time zone
  timezone       TEXT NOT NULL DEFAULT 'Asia/Kolkata',
  source         TEXT,                            -- ?ref= / utm_source they first arrived with
  last_push_day  DATE,                            -- user's local day of the last daily push
  created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
  trial_ends_at  TIMESTAMPTZ                      -- unused until billing is added
);

CREATE TABLE push_subscription (
  endpoint   TEXT PRIMARY KEY,
  user_id    TEXT NOT NULL REFERENCES app_user(id) ON DELETE CASCADE,
  created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_push_user ON push_subscription(user_id);

CREATE TABLE daily_verse (
  user_id   TEXT NOT NULL REFERENCES app_user(id) ON DELETE CASCADE,
  day       DATE NOT NULL,
  verse_id  TEXT NOT NULL,
  opened_at TIMESTAMPTZ,
  PRIMARY KEY (user_id, day)
);

CREATE TABLE explanation (
  verse_id   TEXT NOT NULL,
  language   TEXT NOT NULL,
  body       TEXT NOT NULL,
  model      TEXT NOT NULL,
  created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  PRIMARY KEY (verse_id, language)
);

CREATE TABLE ai_usage (
  user_id TEXT NOT NULL REFERENCES app_user(id) ON DELETE CASCADE,
  day     DATE NOT NULL,
  count   INT NOT NULL DEFAULT 0,
  PRIMARY KEY (user_id, day)
);

-- First-party analytics: no cookies, no third party. Read with GET /api/admin/stats.
CREATE TABLE event (
  id         BIGSERIAL PRIMARY KEY,
  name       TEXT NOT NULL,
  anon_id    TEXT,          -- random id kept in the browser, not tied to a person
  user_id    TEXT,
  props      JSONB,
  created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_event_name_time ON event(name, created_at);

-- Crash and error reports from the browser, the service worker and the server.
CREATE TABLE error_report (
  id         BIGSERIAL PRIMARY KEY,
  source     TEXT NOT NULL,  -- client | sw | server | push
  message    TEXT NOT NULL,
  stack      TEXT,
  url        TEXT,
  user_agent TEXT,
  created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_error_time ON error_report(created_at);
