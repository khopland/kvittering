UPDATE {{schema}}.record
SET status = 'COMPLETED',
    http_status = ?,
    content_type = ?,
    response_headers = ?,
    response_body = ?,
    lease_until = NULL,
    completed_at = ?,
    expires_at = ?
WHERE scope = ?
  AND idempotency_key = ?
  AND status = 'IN_PROGRESS'
  AND fence_token = ?
