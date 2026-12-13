-- Hits by mercs in a contract's target faction aren't billed (reject_reason 'own faction member').
-- Each is listed once, on the next invoice for that contract, so the requester can settle it inside the faction.
ALTER TABLE hit ADD COLUMN listed_invoice_id BIGINT REFERENCES invoice (id);
CREATE INDEX hit_listed_invoice_idx ON hit (listed_invoice_id) WHERE listed_invoice_id IS NOT NULL;
