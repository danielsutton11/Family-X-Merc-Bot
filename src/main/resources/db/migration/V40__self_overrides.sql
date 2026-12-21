-- A one-hit override the target asked for themself (Hit Me on the war page). Only these can be taken
-- back with Undo Hit Me; one the requester added (Hit specific user) stays theirs to remove.
ALTER TABLE target_override ADD COLUMN by_target BOOLEAN NOT NULL DEFAULT FALSE;
