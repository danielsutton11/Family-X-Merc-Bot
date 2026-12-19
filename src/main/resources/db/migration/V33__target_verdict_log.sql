-- How each target stood on the board over time (changes only), so a hit judged late (the 10-minute
-- re-read, a leader's missed-hit check, a restart) is checked against how the target stood when it
-- started. seen_until is moved on while the verdict holds; a gap means the board wasn't watching.
CREATE TABLE target_verdict (
    id          BIGSERIAL   PRIMARY KEY,
    target_id   BIGINT      NOT NULL REFERENCES contract_target (id) ON DELETE CASCADE,
    verdict     TEXT        NOT NULL,
    from_at     TIMESTAMPTZ NOT NULL,
    seen_until  TIMESTAMPTZ NOT NULL
);
CREATE INDEX target_verdict_lookup_idx ON target_verdict (target_id, from_at DESC);
