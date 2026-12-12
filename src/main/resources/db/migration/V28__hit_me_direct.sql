-- Hit Me is paid by the requester straight to the merc who hit them, outside the bot: those
-- shares are DIRECT (counted in stats, never invoiced or paid out).
ALTER TABLE hit_share DROP CONSTRAINT IF EXISTS hit_share_state_check;
ALTER TABLE hit_share ADD CONSTRAINT hit_share_state_check CHECK (state IN ('PENDING', 'OWED', 'CREDITED', 'DIRECT'));
