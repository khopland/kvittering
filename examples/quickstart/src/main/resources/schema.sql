CREATE TABLE IF NOT EXISTS orders (
    id          UUID        PRIMARY KEY,
    item        TEXT        NOT NULL,
    amount_ore  INT         NOT NULL,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);
