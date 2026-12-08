-- Anonymous outside attacks ("Mugged by someone") are held until the attack logs have been read:
-- if one of our mercs' hits on that target matches, it was ours (stealthed) and doesn't count.
ALTER TABLE outside_attack_event ADD COLUMN pending_until TIMESTAMPTZ;
CREATE INDEX outside_attack_event_pending_idx ON outside_attack_event (pending_until) WHERE pending_until IS NOT NULL;
