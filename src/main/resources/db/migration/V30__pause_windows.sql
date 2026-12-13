-- Each pause of a contract, so hits are judged by when the attack started (even after a restart).
CREATE TABLE contract_pause (
    id          BIGSERIAL PRIMARY KEY,
    contract_id BIGINT      NOT NULL REFERENCES contract (id) ON DELETE CASCADE,
    paused_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    resumed_at  TIMESTAMPTZ
);
CREATE INDEX contract_pause_contract_idx ON contract_pause (contract_id);

-- A claim held when its contract was paused or ended: it stays live until its lock runs out.
ALTER TABLE claim ADD COLUMN kept_after_stop BOOLEAN NOT NULL DEFAULT FALSE;
