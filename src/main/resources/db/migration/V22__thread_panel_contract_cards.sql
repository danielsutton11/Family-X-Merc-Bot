-- The requester's control panel moves from a DM into the contract's thread, and mercs get a
-- read-only card per contract in #merc-contracts.
ALTER TABLE contract ADD COLUMN panel_message_id BIGINT;       -- the panel, in the contract's thread
ALTER TABLE contract ADD COLUMN contracts_card_id BIGINT;      -- the card in #merc-contracts
