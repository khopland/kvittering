UPDATE {{schema}}.record
SET fence_token = ?,
    attempt = attempt + 1,
    started_at = ?,
    lease_until = ?,
    expires_at = ?
WHERE scope = ?
  AND idempotency_key = ?
  AND status = 'IN_PROGRESS'
  AND fence_token = ?
  AND lease_until <= ?
