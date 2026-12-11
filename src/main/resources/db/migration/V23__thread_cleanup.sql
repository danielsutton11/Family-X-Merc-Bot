-- When a finished, fully paid contract's thread gets deleted (24h after the bot says so in the thread).
ALTER TABLE contract ADD COLUMN thread_closing_at TIMESTAMPTZ;
