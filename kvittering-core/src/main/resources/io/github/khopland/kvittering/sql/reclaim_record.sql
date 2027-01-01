UPDATE {{schema}}.record
SET status = 'IN_PROGRESS',
    fence_token = ?,
    attempt = ?,
    request_fingerprint = ?,
    http_status = NULL,
    content_type = NULL,
    response_headers = NULL,
    response_body = NULL,
    created_at = CASE WHEN ? THEN ? ELSE created_at END,
    started_at = ?,
    lease_until = ?,
    completed_at = NULL,
    expires_at = ?
WHERE scope = ?
  AND idempotency_key = ?
  AND fence_token = ?
  AND (
      (status = 'IN_PROGRESS' AND lease_until <= ?)
      OR (status = 'COMPLETED' AND expires_at <= ?)
  )
