-- When a key stopped working, so keys that stay broken for 7 days can be removed.
ALTER TABLE api_key ADD COLUMN unhealthy_since TIMESTAMPTZ;
UPDATE api_key SET unhealthy_since = COALESCE(last_checked_at, now()) WHERE NOT healthy;
