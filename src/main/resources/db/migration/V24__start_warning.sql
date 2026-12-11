-- The "starts in 15 minutes" ping to the tier's mercs, sent once.
ALTER TABLE contract ADD COLUMN start_warned BOOLEAN NOT NULL DEFAULT FALSE;
