-- Personal ping settings: which kinds, a BSP limit for target pings, a cooldown between target
-- pings, and quiet hours (TCT, minutes after midnight; a range may wrap past midnight).
ALTER TABLE merc ADD COLUMN ping_new_contracts BOOLEAN NOT NULL DEFAULT TRUE;
ALTER TABLE merc ADD COLUMN ping_starting_soon BOOLEAN NOT NULL DEFAULT TRUE;
ALTER TABLE merc ADD COLUMN ping_targets_back BOOLEAN NOT NULL DEFAULT TRUE;
ALTER TABLE merc ADD COLUMN ping_coming_up BOOLEAN NOT NULL DEFAULT TRUE;
ALTER TABLE merc ADD COLUMN ping_max_bsp BIGINT;
ALTER TABLE merc ADD COLUMN ping_cooldown_minutes INT NOT NULL DEFAULT 0;
ALTER TABLE merc ADD COLUMN quiet_from_minute INT;
ALTER TABLE merc ADD COLUMN quiet_to_minute INT;
ALTER TABLE merc ADD COLUMN last_target_ping_at TIMESTAMPTZ;

-- Carry over the old single setting.
UPDATE merc SET ping_targets_back = FALSE, ping_coming_up = FALSE WHERE ping_pref = 'NEW_ONLY';
UPDATE merc SET ping_new_contracts = FALSE, ping_starting_soon = FALSE, ping_targets_back = FALSE,
                ping_coming_up = FALSE WHERE ping_pref = 'OFF';
