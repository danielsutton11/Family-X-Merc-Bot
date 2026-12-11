-- Simplification round (Dec 2026).

-- War target mode: picked members until the war starts, then every member. While set, the
-- contract is PICKED with the other members stored as EXCLUDED; at this time it becomes ALL.
ALTER TABLE contract ADD COLUMN all_members_at TIMESTAMPTZ;

-- New condition: players abroad can be hit (mercs fly out to them).
ALTER TABLE contract ADD COLUMN allow_overseas BOOLEAN NOT NULL DEFAULT FALSE;

-- Each live contract's private thread in #merc-contract-chat (replaces the inbox).
ALTER TABLE contract ADD COLUMN thread_id BIGINT;

-- Every Duration contract now ends 48 hours from now by default. Saved request defaults that
-- still hold the old default (24 h, or no end for "another faction, no war") move to 48 h.
UPDATE settings SET value = jsonb_set(value, '{lengthHours}', '48'::jsonb), changed_at = now()
WHERE key IN ('requests.defaults.A', 'requests.defaults.G_DEF') AND value->>'lengthHours' = '24';
UPDATE settings SET value = jsonb_set(value, '{lengthHours}', '48'::jsonb), changed_at = now()
WHERE key = 'requests.defaults.E' AND (value->'lengthHours' IS NULL OR value->'lengthHours' = 'null'::jsonb);
