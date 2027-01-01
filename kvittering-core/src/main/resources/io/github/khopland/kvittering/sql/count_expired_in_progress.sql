SELECT COUNT(*) AS cnt
FROM {{schema}}.record
WHERE status = 'IN_PROGRESS'
  AND lease_until <= ?
