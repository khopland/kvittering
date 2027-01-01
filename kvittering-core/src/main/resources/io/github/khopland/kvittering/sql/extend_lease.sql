UPDATE {{schema}}.record
SET lease_until = ?
WHERE scope = ?
  AND idempotency_key = ?
  AND status = 'IN_PROGRESS'
  AND fence_token = ?
