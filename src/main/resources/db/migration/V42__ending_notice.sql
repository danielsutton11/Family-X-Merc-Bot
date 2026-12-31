-- The "ending soon" notice: which end time the requester was told about (a new end is told again),
-- and when a running contract's end was last changed (the share of time left is counted from then).
ALTER TABLE contract ADD COLUMN end_warned_for TIMESTAMPTZ;
ALTER TABLE contract ADD COLUMN end_set_at TIMESTAMPTZ;
