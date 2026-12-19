-- "Hit specific user" on a contract below Gold can be a Stricken (Gold) hit: shown on the Gold board
-- only, billed at Gold when made at Gold, otherwise at the contract's own tier.
ALTER TABLE target_override ADD COLUMN tier_id INT REFERENCES tier (id);
