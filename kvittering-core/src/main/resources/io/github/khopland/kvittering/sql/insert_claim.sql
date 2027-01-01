INSERT INTO {{schema}}.record (
    scope,
    idempotency_key,
    status,
    fence_token,
    attempt,
    request_fingerprint,
    created_at,
    started_at,
    lease_until,
    expires_at
)
VALUES (?, ?, 'IN_PROGRESS', ?, 1, ?, ?, ?, ?, ?)
ON CONFLICT (scope, idempotency_key) DO NOTHING
