DELETE FROM {{schema}}.record
WHERE scope = ?
  AND idempotency_key = ?
  AND status = 'IN_PROGRESS'
  AND fence_token = ?
