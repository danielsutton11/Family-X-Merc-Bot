-- Test contracts (scope doc 11.1): run on the real code, but nothing reaches anyone but testers.
ALTER TABLE contract ADD COLUMN is_test BOOLEAN NOT NULL DEFAULT FALSE;
CREATE INDEX contract_test_idx ON contract (is_test) WHERE is_test;
-- T-0001 onwards, so the C- numbers keep no gaps.
CREATE SEQUENCE test_contract_ref_seq;
-- Hits on test contracts (simulated) are kept out of reports, merc stats and the leaderboard.
ALTER TABLE hit ADD COLUMN is_test BOOLEAN NOT NULL DEFAULT FALSE;
