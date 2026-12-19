-- Each tier's board channel gets an "Active contracts" thread listing that tier's open contracts
-- (the all-tiers channel moves to the Merc Managers' section).
ALTER TABLE tier ADD COLUMN contracts_thread_id BIGINT;
CREATE TABLE contract_tier_card (
    contract_id BIGINT PRIMARY KEY REFERENCES contract (id) ON DELETE CASCADE,
    tier_id     INT    NOT NULL,
    message_id  BIGINT NOT NULL
);
