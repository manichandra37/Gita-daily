-- "Ask the Gita" chat and the daily streak.

-- Streak: consecutive days (in the user's own time zone) they opened today's verse or used the chat.
ALTER TABLE app_user
  ADD COLUMN streak_days     INT  NOT NULL DEFAULT 0,
  ADD COLUMN best_streak     INT  NOT NULL DEFAULT 0,
  ADD COLUMN last_active_day DATE;

-- Chat history, so short follow-ups work. Deleted with the account, or with "Clear chat".
CREATE TABLE chat_message (
  id         BIGSERIAL PRIMARY KEY,
  user_id    TEXT NOT NULL REFERENCES app_user(id) ON DELETE CASCADE,
  role       TEXT NOT NULL CHECK (role IN ('user', 'assistant')),
  body       TEXT NOT NULL,                      -- assistant replies cite verses as [2.47]
  verse_ids  TEXT[] NOT NULL DEFAULT '{}',       -- the verses cited, checked against verses.json
  helpline   BOOLEAN NOT NULL DEFAULT false,     -- show the helpline box under this reply
  created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_chat_user ON chat_message(user_id, id);

-- Chat messages answered per person per local day (kept when the chat is cleared, so the cap holds).
CREATE TABLE chat_usage (
  user_id TEXT NOT NULL REFERENCES app_user(id) ON DELETE CASCADE,
  day     DATE NOT NULL,
  count   INT  NOT NULL DEFAULT 0,
  PRIMARY KEY (user_id, day)
);
