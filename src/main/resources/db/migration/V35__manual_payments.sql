-- Invoice messages that carry the payee trade buttons, kept up to date with each payee's Torn status
-- while the invoice is unpaid.
CREATE TABLE invoice_message (
    id          BIGSERIAL PRIMARY KEY,
    invoice_id  BIGINT      NOT NULL REFERENCES invoice (id) ON DELETE CASCADE,
    channel_id  BIGINT      NOT NULL,
    message_id  BIGINT      NOT NULL,
    dm          BOOLEAN     NOT NULL
);
CREATE INDEX invoice_message_invoice_idx ON invoice_message (invoice_id);

-- Payments marked by hand: a deposit into the mercs pool should follow (or have come just before).
CREATE TABLE deposit_check (
    id          BIGSERIAL PRIMARY KEY,
    invoice_id  BIGINT      NOT NULL REFERENCES invoice (id) ON DELETE CASCADE,
    amount      BIGINT      NOT NULL,
    marked_by   BIGINT,
    marked_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    news_id     TEXT,
    alerted_at  TIMESTAMPTZ
);
