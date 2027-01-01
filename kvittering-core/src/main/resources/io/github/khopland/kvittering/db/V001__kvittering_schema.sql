-- Kvittering core schema. Pure DDL: no functions, no triggers, no stored procedures.
-- Used directly by KvitteringSchema, Flyway (classpath:io/github/khopland/kvittering/db),
-- and Liquibase (io/github/khopland/kvittering/db/liquibase/kvittering-changelog.xml).

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_namespace WHERE nspname = 'kvittering') THEN
        CREATE SCHEMA kvittering;
    END IF;
END $$;

CREATE TABLE IF NOT EXISTS kvittering.schema_version (
    version      INT         PRIMARY KEY,
    needs        INT         NOT NULL,
    applied_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    module       TEXT        NOT NULL,
    description  TEXT        NOT NULL
);

CREATE TABLE IF NOT EXISTS kvittering.record (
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
    ON kvittering.record (expires_at)
    WHERE status = 'COMPLETED';

CREATE INDEX IF NOT EXISTS idx_kvittering_record_in_progress
    ON kvittering.record (lease_until)
    WHERE status = 'IN_PROGRESS';

INSERT INTO kvittering.schema_version (version, needs, module, description)
VALUES (1, 1, 'kvittering-core', 'Initial Kvittering schema')
ON CONFLICT (version) DO NOTHING;
