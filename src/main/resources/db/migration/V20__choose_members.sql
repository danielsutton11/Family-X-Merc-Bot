-- Requesters can narrow a whole-faction contract to chosen members: the rest are EXCLUDED
-- (off the boards, not targets) until they put it back to all members.
ALTER TABLE contract_target DROP CONSTRAINT IF EXISTS contract_target_roster_status_check;
ALTER TABLE contract_target ADD CONSTRAINT contract_target_roster_status_check
    CHECK (roster_status IN ('ACTIVE', 'LEFT', 'EXCLUDED'));
