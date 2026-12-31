-- Why a claim was dropped and when (it covers nobody's hit after that), and whether the claimer
-- still has to be told: a hit or a lock running out waits until the attack log has been read.
ALTER TABLE claim ADD COLUMN drop_reason TEXT;
ALTER TABLE claim ADD COLUMN dropped_at TIMESTAMPTZ;
ALTER TABLE claim ADD COLUMN notice_due BOOLEAN NOT NULL DEFAULT FALSE;
CREATE INDEX claim_notice_due_idx ON claim (id) WHERE notice_due;
