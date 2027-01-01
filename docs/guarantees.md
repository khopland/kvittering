# Guarantees

This document states what Kvittering guarantees and where its limits are.

## Atomicity (`TRANSACTIONAL` mode, default)

1. **Claim (Phase 1)** runs in its own short committed transaction before the handler starts. Concurrent
   requests on any node immediately observe `IN_PROGRESS`.
2. **Execution + Serialization + Completion (Phase 2)** runs inside a single Spring database transaction
   (via `KvitteringHandlerAdapter` / `KvitteringInvocableHandlerMethod`). Spring MVC invokes the controller
   and writes the exact HTTP status, headers, and bytes into `ContentCachingResponseWrapper`, then Kvittering
   executes `UPDATE kvittering.record SET status = 'COMPLETED' ... WHERE ... AND fence_token = ?` on the
   **same JDBC connection** and commits atomically.
3. **DataSource verification:** Before running handler code, Kvittering verifies that the active
   `PlatformTransactionManager` actually manages Kvittering's `DataSource` (preventing silent split-brain
   autocommits).
4. **Failure & `RELEASE` rollback:** If the handler throws an exception — or returns a status classified as
   `RELEASE` (such as `503` or `422` by default) — the database transaction is rolled back (`setRollbackOnly`)
   and the `IN_PROGRESS` claim is released (fenced by `fence_token`), so the client can safely retry with the
   same key without duplicating database writes.
5. **Fence loss:** If a node stalls past `lease-duration` and another node takes over the key with a new
   `fence_token`, the stale node's completion `UPDATE` matches 0 rows and throws
   `IdempotencyFenceLostException`. Spring rolls back the stale node's entire transaction and clears the
   buffered response so the client receives `409 Conflict`.
6. **Lease duration vs handler runtime:** `TRANSACTIONAL` mode intentionally does **not** run a background
   lease heartbeat (extending the row from another connection would break `REPEATABLE READ` completions).
   Keep `kvittering.lease-duration` comfortably larger than your slowest transactional endpoint, or move slow
   external I/O to a background task queue (such as Varde) pushed inside the same transaction.
7. **Synchronous response bodies only:** `TRANSACTIONAL` mode requires a synchronous HTTP response body.
   Async/streaming return types (`CompletableFuture`, `StreamingResponseBody`, etc.) are rejected at startup,
   and MVC views (such as `redirect:/...`) fail and roll back cleanly.

## Non-Transactional Mode (`NON_TRANSACTIONAL`)

- No database transaction or connection is held while the handler executes.
- A dedicated virtual-thread heartbeat extends `lease_until` while the handler runs (capped at 10 minutes).
- After the handler writes its response, Kvittering persists the receipt in a short transaction before
  flushing the response body to the client.
- **No release after success:** If storing a receipt fails after a `2xx`/`3xx` side effect already succeeded
  (for example, response body exceeds `max-response-body-bytes`), Kvittering stores status + headers with an
  empty body (or leaves the lock intact on DB error) rather than releasing the key and inviting duplicate side
  effects.
- If the process crashes after performing an external side effect but before storing the receipt, a retry
  after `lease-duration` expires will re-execute the handler (**at-least-once**).

## Concurrent Duplicates

- `OnConcurrent.CONFLICT` (default): returns `409 Conflict` with `Retry-After` immediately.
- `OnConcurrent.WAIT`: polls Postgres by primary key in short 100 ms slices (holding zero database
  connections between checks) until completion, release, mid-wait lease expiry, or `waitTimeout` elapses.

## Scope, Auth, Clocks & Security

- **Principal scoping:** By default (`ScopeMode.PRINCIPAL_AND_ROUTE`), keys are scoped by
  `HttpServletRequest#getUserPrincipal()` + HTTP method + route pattern, preventing cross-user replay.
  Unauthenticated requests share the `anonymous` scope (so if an unauthenticated endpoint accepts user-chosen
  keys, prefer `UUID` keys or a custom `ScopeResolver`).
- **Interceptor order & authorization:** `KvitteringHandlerInterceptor` runs at `Ordered.LOWEST_PRECEDENCE`,
  after Spring Security filters and other `HandlerInterceptor`s, and never stores rejections when the handler
  was not invoked. Note that replayed responses short-circuit before method invocation, so method-level
  `@PreAuthorize` annotations on the controller method do **not** run on replays — enforce authorization at
  the filter/route level or in an earlier `HandlerInterceptor`.
- **Headers & content types:** Only safe headers added *after* `preHandle` are stored; hop-by-hop, CORS
  (`Access-Control-*`), `Vary`, `Set-Cookie`, `Authorization`, and `Live-Token` headers are excluded.
  `application/x-www-form-urlencoded` and `multipart/*` requests are rejected with `415 Unsupported Media Type`
  on `@Idempotent` endpoints because their bodies cannot be safely fingerprinted without interfering with
  servlet parameter/part parsing.
- **Clock skew:** All nodes compare `Clock.instant()` against `lease_until` and `expires_at`. Keep node
  clocks synchronized with NTP; clock skew exceeding `lease-duration` can cause premature lease takeover.
- **Unrelated endpoints:** `KvitteringRequestFilter` only wraps non-safe requests that carry the configured
  idempotency header, so unrelated POSTs (including async, streaming, and large uploads) are completely
  untouched.
