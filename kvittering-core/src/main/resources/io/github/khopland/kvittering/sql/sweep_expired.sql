DELETE FROM {{schema}}.record
WHERE (scope, idempotency_key) IN (
    SELECT scope, idempotency_key
    FROM {{schema}}.record
    WHERE status = 'COMPLETED'
      AND expires_at <= ?
    LIMIT ?
)
