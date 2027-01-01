SELECT
    scope,
    idempotency_key,
    status,
    fence_token,
    attempt,
    request_fingerprint,
    http_status,
    content_type,
    response_headers::text AS response_headers,
    response_body,
    body_encoding,
    created_at,
    started_at,
    lease_until,
    completed_at,
    expires_at
FROM {{schema}}.record
WHERE status = 'IN_PROGRESS'
  AND lease_until <= ?
ORDER BY lease_until ASC
LIMIT ?
