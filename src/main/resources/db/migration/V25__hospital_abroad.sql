-- A target in a hospital abroad ("In a Swiss hospital"): leaves hospital abroad, so a contract that
-- skips players abroad shouldn't count them as coming up.
ALTER TABLE contract_target ADD COLUMN hospital_abroad BOOLEAN NOT NULL DEFAULT FALSE;
