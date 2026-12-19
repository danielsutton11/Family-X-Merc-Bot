-- Each hit's own discount, recorded when it's accepted: a contract's tier and price can change
-- (Change tier, Stricken overrides), so the invoice no longer works it out from the contract.
ALTER TABLE hit ADD COLUMN discount_amount BIGINT;
