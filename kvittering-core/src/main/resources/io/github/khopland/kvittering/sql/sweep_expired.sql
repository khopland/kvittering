DELETE FROM {{schema}}.record
WHERE (scope, idempotency_key) IN (
    SELECT scope, idempotency_key
    FROM {{schema}}.record
    WHERE expires_at <= ?
      AND (status = 'COMPLETED' OR (status = 'IN_PROGRESS' AND lease_until <= ?))
    ORDER BY expires_at ASC
    LIMIT ?
    FOR UPDATE SKIP LOCKED
)
  AND expires_at <= ?
  AND (status = 'COMPLETED' OR (status = 'IN_PROGRESS' AND lease_until <= ?))
