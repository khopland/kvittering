INSERT INTO {{schema}}.record (
    scope,
    idempotency_key,
    status,
    fence_token,
    attempt,
    request_fingerprint,
    body_encoding,
    created_at,
    started_at,
    lease_until,
    expires_at
)
VALUES (?, ?, 'IN_PROGRESS', ?, 1, ?, 'IDENTITY', ?, ?, ?, ?)
ON CONFLICT (scope, idempotency_key) DO NOTHING
