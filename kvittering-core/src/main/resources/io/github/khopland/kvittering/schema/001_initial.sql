CREATE SCHEMA IF NOT EXISTS {{schema}};

CREATE TABLE IF NOT EXISTS {{schema}}.record (
    scope               TEXT        NOT NULL,
    idempotency_key     TEXT        NOT NULL,
    status              TEXT        NOT NULL CHECK (status IN ('IN_PROGRESS', 'COMPLETED')),
    fence_token         UUID        NOT NULL,
    attempt             INT         NOT NULL DEFAULT 1,
    request_fingerprint BYTEA       NOT NULL,
    http_status         SMALLINT,
    content_type        TEXT,
    response_headers    JSONB,
    response_body       BYTEA,
    body_encoding       TEXT        NOT NULL DEFAULT 'IDENTITY' CHECK (body_encoding IN ('IDENTITY', 'GZIP')),
    created_at          TIMESTAMPTZ NOT NULL,
    started_at          TIMESTAMPTZ NOT NULL,
    lease_until         TIMESTAMPTZ,
    completed_at        TIMESTAMPTZ,
    expires_at          TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (scope, idempotency_key)
);

CREATE INDEX IF NOT EXISTS idx_kvittering_record_expires
    ON {{schema}}.record (expires_at)
    WHERE status = 'COMPLETED';

CREATE INDEX IF NOT EXISTS idx_kvittering_record_in_progress
    ON {{schema}}.record (lease_until)
    WHERE status = 'IN_PROGRESS';
