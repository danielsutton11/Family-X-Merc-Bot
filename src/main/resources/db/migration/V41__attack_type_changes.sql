-- Each change of a live contract's attack type, so hits are judged by the type when the attack started.
CREATE TABLE contract_attack_change (
    id          BIGSERIAL PRIMARY KEY,
    contract_id BIGINT      NOT NULL REFERENCES contract (id) ON DELETE CASCADE,
    from_attack TEXT        NOT NULL,
    changed_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX contract_attack_change_contract_idx ON contract_attack_change (contract_id);
