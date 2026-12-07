-- Bot notes posted in a channel that the bot deletes later (e.g. "Merc left the Discord" in #merc-leaders).
CREATE TABLE channel_card (
    id          BIGSERIAL PRIMARY KEY,
    channel_id  BIGINT      NOT NULL,
    message_id  BIGINT      NOT NULL,
    kind        TEXT        NOT NULL,
    delete_at   TIMESTAMPTZ NOT NULL,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX channel_card_due_idx ON channel_card (delete_at);
