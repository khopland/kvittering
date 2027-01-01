# Kvittering

Transactional HTTP idempotency for Java 21, Postgres and Spring Boot 4.

*Kvittering* means "receipt" in Norwegian. Annotate a mutating Spring MVC endpoint with `@Idempotent`, and
Kvittering stores the HTTP response in the **same Postgres transaction** as your domain writes, fences
concurrent duplicates across multiple nodes, and replays the exact receipt on retries — with no Redis,
no broker, and no extra service to run.

Requires **Java 21+**, **Postgres 15+** and, for the starter, **Spring Boot 4**.

- **Atomic with your writes.** In `TRANSACTIONAL` mode (the default), the stored receipt commits on the same
  JDBC connection as your domain writes, Varde tasks, Tidemark events, or Budstikke invalidations. If a
  stale node loses its lease before commit, the transaction rolls back instead of committing duplicate work.
- **No connection held during waits or external I/O.** `OnConcurrent.WAIT` parks duplicate requests on
  Postgres `LISTEN/NOTIFY` without holding a database connection. Use `IdempotencyMode.NON_TRANSACTIONAL`
  for handlers that call external HTTP APIs.
- **Standards-aligned HTTP.** Supports both plain and RFC 8941 structured-field `Idempotency-Key` headers,
  SHA-256 request fingerprinting (`422` on mismatch), `409 Conflict` with `Retry-After` for concurrent
  in-flight calls, and RFC 9457 `ProblemDetail` responses.
- **Safe by default.** Keys are scoped by authenticated principal + HTTP method + route pattern so one user
  can never replay another user's response. Sensitive/hop-by-hop headers (`Set-Cookie`, `Authorization`,
  `Live-Token`, etc.) are never stored or replayed.
- **Plain SQL.** One table (`kvittering.record`), explicit column lists, no stored procedures, transparent
  GZIP compression for larger responses, and batched TTL sweeping.

## Quick start (Spring Boot)

```xml
<dependencyManagement>
  <dependencies>
    <dependency>
      <groupId>io.github.khopland.kvittering</groupId>
      <artifactId>kvittering-bom</artifactId>
      <version>0.1.0-SNAPSHOT</version>
      <type>pom</type>
      <scope>import</scope>
    </dependency>
  </dependencies>
</dependencyManagement>

<dependencies>
  <dependency>
    <groupId>io.github.khopland.kvittering</groupId>
    <artifactId>kvittering-spring-boot-starter</artifactId>
  </dependency>
</dependencies>
```

Annotate any mutating controller method:

```java
@RestController
@RequestMapping("/api/orders")
public class OrderController {

    private final OrderService orders;

    public OrderController(OrderService orders) {
        this.orders = orders;
    }

    @PostMapping
    @Idempotent(ttl = "24h", onConcurrent = OnConcurrent.WAIT)
    public ResponseEntity<OrderView> create(@RequestBody CreateOrder request) {
        OrderView created = orders.create(request);
        return ResponseEntity.created(URI.create("/api/orders/" + created.id())).body(created);
    }
}
```

Kvittering creates the `kvittering.record` table on startup (`kvittering.auto-migrate=true`).

### Without Spring

`kvittering-core` depends only on the Postgres JDBC driver, SLF4J, and JSpecify:

```java
try (Kvittering kvittering = Kvittering.builder(dataSource).build()) {
    kvittering.start();

    Kvittering.ExecutionOutcome outcome = kvittering.execute(
        IdempotencyKey.of("user:42:POST:/api/orders", keyHeader),
        RequestFingerprint.ofPayload(rawBody),
        OnConcurrent.WAIT,
        Duration.ofHours(24),
        conn -> {
            insertOrder(conn, order);
            return StoredResponse.okJson("{\"id\":\"order-42\"}");
        });
}
```

## Configuration

| Property | Default | Description |
| --- | --- | --- |
| `kvittering.enabled` | `true` | Enable/disable auto-configuration |
| `kvittering.schema` | `kvittering` | Postgres schema name |
| `kvittering.auto-migrate` | `true` | Create schema and table on startup |
| `kvittering.header` | `Idempotency-Key` | Default header name |
| `kvittering.replay-header` | `Idempotency-Replayed` | Header set to `true` on replayed responses (blank disables) |
| `kvittering.default-ttl` | `24h` | Default receipt retention |
| `kvittering.lease-duration` | `30s` | Lease window for `IN_PROGRESS` claims before takeover |
| `kvittering.default-wait-timeout` | `5s` | Max wait for `OnConcurrent.WAIT` before returning `409` |
| `kvittering.sweep-interval` | `5m` | Interval between batched expiry sweeps (`0s` disables) |
| `kvittering.max-request-body-bytes` | `1048576` | Max request body buffered for fingerprinting (`413` if exceeded) |
| `kvittering.max-response-body-bytes` | `1048576` | Max response body stored in Postgres |
| `kvittering.compression-threshold-bytes` | `4096` | GZIP stored response bodies at or above this size (`0` disables) |
| `kvittering.cache-client-errors` | `false` | Whether deterministic `4xx` responses (other than `401`/`403`/`429`) are stored |
| `kvittering.enable-listen-notify` | `true` | Use Postgres `LISTEN/NOTIFY` for cross-node `WAIT` wakeups |

## Modules

| Module | What it is |
| --- | --- |
| `kvittering-bom` | Aligns versions across modules |
| `kvittering-core` | Postgres engine, fencing, fingerprinting, `LISTEN/NOTIFY` waiter, plain SQL & schema |
| `kvittering-spring-boot-starter` | `@Idempotent`, Spring MVC & transactional AOP integration, `ProblemDetail` errors, Actuator health |
| `kvittering-test` | Embedded Postgres (`TestDatabase`), `MutableClock`, and `KvitteringExtension` for JUnit 6 |

## Documentation

- [Guarantees](docs/guarantees.md): exact delivery, atomicity, fencing and failure semantics

## Build

```bash
mvn test
```

Apache License 2.0, see [LICENSE](LICENSE).
