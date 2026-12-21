-- A member who isn't on a faction contract (not picked) can be given one hit: their row is made
-- ACTIVE just for that hit (Hit specific user, or their own Hit Me) and goes back to EXCLUDED once
-- the hit is made or the one-off hit is taken back (removed, expired or the contract paused).
ALTER TABLE contract_target ADD COLUMN one_off BOOLEAN NOT NULL DEFAULT FALSE;
-- When the row was made a one-off: one left without its override (a screen closed half way) goes after 15 minutes.
ALTER TABLE contract_target ADD COLUMN one_off_since TIMESTAMPTZ;
