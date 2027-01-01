UPDATE {{schema}}.record
SET status = 'COMPLETED',
    http_status = ?,
    content_type = ?,
    response_headers = CAST(? AS jsonb),
    response_body = ?,
    body_encoding = ?,
    lease_until = NULL,
    completed_at = ?,
    expires_at = ?
WHERE scope = ?
  AND idempotency_key = ?
  AND status = 'IN_PROGRESS'
  AND fence_token = ?
