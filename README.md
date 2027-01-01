# Kvittering

[![build](https://github.com/khopland/kvittering/actions/workflows/build.yml/badge.svg?branch=main)](https://github.com/khopland/kvittering/actions/workflows/build.yml)

Transactional HTTP idempotency for Java 21, Postgres and Spring Boot 4.

*Kvittering* means "receipt" in Norwegian. Annotate a mutating Spring MVC endpoint with `@Idempotent`, and
Kvittering stores the exact HTTP response in the **same Postgres transaction** as your domain writes, fences
concurrent duplicates across multiple nodes, and replays the receipt byte-for-byte on retries — with no Redis,
no broker, and no extra connection pools to manage.

Requires **Java 21+**, **Postgres 15+** and, for the starter, **Spring Boot 4**.

- **Atomic with your writes.** In `TRANSACTIONAL` mode (the default), Spring MVC runs the controller and
  serializes the response inside a single database transaction, then Kvittering writes the fenced receipt on
  the **same JDBC connection** before commit. Domain writes, Varde tasks, Tidemark events, and the HTTP
  receipt all commit or roll back together.
- **Byte-for-byte replay fidelity.** Captures the actual status, headers, and bytes written by Spring MVC
  (`ResponseEntity`, `ProblemDetail`, `void`, `String` with `produces`, `@JsonView`, `ResponseBodyAdvice`).
- **Zero interference with other endpoints.** Non-idempotent requests (including async, streaming, and large
  uploads) pass straight through untouched.
- **Works with Flyway, Liquibase, or built-in migrations.** Ships a repeatable Flyway migration
  (`R__kvittering_001_schema.sql`, zero `V1__` clashes) and a single Liquibase changelog with custom-schema
  support, ordered automatically with `@DependsOnDatabaseInitialization`.
- **Standards-aligned HTTP & safe by default.** Strict `Idempotency-Key` parsing (plain ASCII tokens and
  RFC 8941 quoted strings), SHA-256 request fingerprinting (`422`), `409 Conflict` + `Retry-After` (or
  `OnConcurrent.WAIT`), RFC 9457 `ProblemDetail` errors, principal+route scoping, and automatic stripping of
  CORS, filter, cookie, and credential headers.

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
  `spring.flyway.locations` (repeatable `R__` migration — never collides with your `V1__` scripts).
- **Liquibase:** include `io/github/khopland/kvittering/db/liquibase/kvittering-changelog.xml`
  (`KvitteringSchema.LIQUIBASE_CHANGELOG`), optionally setting `spring.liquibase.parameters.kvittering.schema`.

See [Configuration & Schema Migration](docs/configuration.md) for custom-schema examples and all properties.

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
| `kvittering-core` | Postgres engine, fencing, fingerprinting, `KvitteringAdmin`, Flyway/Liquibase DDL |
| `kvittering-micrometer` | Micrometer counters, wait timer, response size summary, and cached gauges |
| `kvittering-spring-boot-starter` | `@Idempotent`, `KvitteringHandlerAdapter`, `ProblemDetail` errors, health & metrics auto-config |
| `kvittering-test` | Embedded Postgres (`TestDatabase`), `MutableClock`, and `KvitteringExtension` for JUnit 6 |

## Documentation

- [Quickstart example](examples/quickstart): runnable Spring Boot 4 + Docker Compose Postgres app + tests
- [TanStack Query helper](docs/tanstack-query.md): drop-in ~60-line client helper for automatic retry keys
- [Configuration & Schema Migration](docs/configuration.md): Flyway, Liquibase, properties, Micrometer, `KvitteringAdmin`
- [Guarantees](docs/guarantees.md): atomicity, fencing, failure semantics, and deliberate limits
- [Changelog](CHANGELOG.md), [Releasing](RELEASING.md), [Security](SECURITY.md), and [Contributing](CONTRIBUTING.md)

## Build

```bash
mvn verify
```

Apache License 2.0, see [LICENSE](LICENSE).
