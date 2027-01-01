# Guarantees

This document states what Kvittering guarantees and where its limits are.

## Atomicity (`TRANSACTIONAL` mode, default)

1. **Claim (Phase 1)** runs in its own short committed transaction before the controller starts. Concurrent
   requests on any node immediately observe `IN_PROGRESS`.
2. **Execution + Completion (Phase 2)** runs inside a single Spring database transaction. Domain writes and
   the `UPDATE kvittering.record SET status = 'COMPLETED' ... WHERE ... AND fence_token = ?` run on the
   same JDBC connection and commit atomically.
3. **Failure rollback:** If the handler throws an exception, the database transaction rolls back and the
   `IN_PROGRESS` claim is released (fenced by `fence_token`), allowing the client to retry with the same key.
4. **Fence loss:** If a node stalls past `lease-duration` and another node takes over the key with a new
   `fence_token`, the stale node's completion `UPDATE` matches 0 rows and throws
   `IdempotencyFenceLostException`. Spring rolls back the stale node's entire transaction, preventing
   duplicate domain writes.
5. **External side effects:** Postgres transactions cannot roll back external HTTP calls. If an endpoint's
   primary side effect is calling an external API, either push it to a transactional task queue (such as
   Varde) inside the transaction, or use `IdempotencyMode.NON_TRANSACTIONAL`.

## Non-Transactional Mode (`NON_TRANSACTIONAL`)

- No database transaction or connection is held while the handler executes.
- After the handler writes its response, Kvittering persists the receipt in a short transaction before
  flushing the response body to the client.
- If the process crashes after performing an external side effect but before storing the receipt, a retry
  after `lease-duration` expires will re-execute the handler (**at-least-once**).

## Concurrent Duplicates

- `OnConcurrent.CONFLICT` (default): returns `409 Conflict` with `Retry-After` immediately.
- `OnConcurrent.WAIT`: parks the duplicate request on Postgres `LISTEN/NOTIFY` (holding zero database
  connections) until the in-flight request commits or releases, or `waitTimeout` elapses.

## Scope & Security

- By default (`ScopeMode.PRINCIPAL_AND_ROUTE`), keys are scoped by authenticated principal + HTTP method +
  route pattern, preventing cross-user replay even if two users pick the same key.
- Request fingerprints cover HTTP method, request URI, query string, raw request body bytes (up to
  `max-request-body-bytes`), and any headers listed in `fingerprintHeaders`.
- Hop-by-hop and credential/session headers (`Set-Cookie`, `Authorization`, `Live-Token`, etc.) are stripped
  before storage and never replayed.
