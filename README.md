# Kvittering

[![build](https://github.com/khopland/kvittering/actions/workflows/build.yml/badge.svg?branch=main)](https://github.com/khopland/kvittering/actions/workflows/build.yml)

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
  (with automatic lease heartbeats) for handlers that call external HTTP APIs.
- **Works with Flyway, Liquibase, or built-in migrations.** One SQL source of truth under
  `io/github/khopland/kvittering/db/`, with a ready-to-include Liquibase changelog and Flyway classpath
  location (including custom schema support).
- **Standards-aligned HTTP.** Supports both plain and RFC 8941 structured-field `Idempotency-Key` headers,
  SHA-256 request fingerprinting (`422` on mismatch), `409 Conflict` with `Retry-After` for concurrent
  in-flight calls, and RFC 9457 `ProblemDetail` responses.
- **Safe by default.** Keys are scoped by authenticated principal + HTTP method + route pattern so one user
  can never replay another user's response. Sensitive/hop-by-hop headers (`Set-Cookie`, `Authorization`,
  `Live-Token`, etc.) are never stored or replayed.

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

### Flyway & Liquibase

Disable built-in migration (`kvittering.auto-migrate=false`) and point your migration tool at Kvittering:

- **Flyway:** add `classpath:io/github/khopland/kvittering/db` (`KvitteringSchema.FLYWAY_LOCATION`) to
  `spring.flyway.locations` (or wrap `KvitteringSchema.scripts("my_schema")` for a custom schema).
- **Liquibase:** include `io/github/khopland/kvittering/db/liquibase/kvittering-changelog.xml`
  (`KvitteringSchema.LIQUIBASE_CHANGELOG`), optionally setting `spring.liquibase.parameters.kvittering.schema`.

See [Configuration & Schema Migration](docs/configuration.md) for full details.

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

## Modules

| Module | What it is |
| --- | --- |
| `kvittering-bom` | Aligns versions across modules |
| `kvittering-core` | Postgres engine, fencing, fingerprinting, `LISTEN/NOTIFY` waiter, `KvitteringAdmin`, Flyway/Liquibase DDL |
| `kvittering-micrometer` | Micrometer counters, wait timer, response size summary, and cached gauges |
| `kvittering-spring-boot-starter` | `@Idempotent`, Spring MVC & transactional AOP integration, `ProblemDetail` errors, health & metrics auto-config |
| `kvittering-test` | Embedded Postgres (`TestDatabase`), `MutableClock`, and `KvitteringExtension` for JUnit 6 |

## Documentation

- [Configuration & Schema Migration](docs/configuration.md): Flyway, Liquibase, properties, Micrometer, `KvitteringAdmin`
- [Guarantees](docs/guarantees.md): exact delivery, atomicity, fencing and failure semantics

## Build

```bash
mvn verify
```

Apache License 2.0, see [LICENSE](LICENSE).
