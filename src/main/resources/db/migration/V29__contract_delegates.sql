-- Requesters can share control of a contract with members of their faction who are in our Discord.
CREATE TABLE contract_delegate (
    contract_id  BIGINT      NOT NULL REFERENCES contract (id) ON DELETE CASCADE,
    discord_id   BIGINT      NOT NULL,
    torn_id      BIGINT      NOT NULL,
    name         TEXT,
    added_by     BIGINT,
    added_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (contract_id, discord_id)
);
