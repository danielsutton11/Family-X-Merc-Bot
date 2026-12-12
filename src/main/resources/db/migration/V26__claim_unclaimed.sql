-- A merc can give up a claim they hold ("Unclaim"): recorded as UNCLAIMED, no penalty.
ALTER TABLE claim DROP CONSTRAINT IF EXISTS claim_outcome_check;
ALTER TABLE claim ADD CONSTRAINT claim_outcome_check
    CHECK (outcome IN ('HIT', 'EXPIRED', 'RELEASED', 'NOSHOW', 'UNCLAIMED'));
