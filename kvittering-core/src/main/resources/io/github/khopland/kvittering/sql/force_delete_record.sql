DELETE FROM {{schema}}.record
WHERE scope = ?
  AND idempotency_key = ?
