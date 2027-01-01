# Changelog

All notable changes to Kvittering are documented in this file.

## [Unreleased]

### Added
- `kvittering-core`: Postgres-backed idempotency engine (`Kvittering`, `KvitteringAdmin`, `KvitteringSchema`,
  `KvitteringObserver`) for Java 21+ and Postgres 15–19, with fenced leases, strict `Idempotency-Key` parsing
  (plain ASCII and RFC 8941 quoted strings), SHA-256 request fingerprinting, short-slice `OnConcurrent.WAIT`
  polling, `FOR UPDATE SKIP LOCKED` expiry sweeping, and dedicated virtual-thread lease heartbeats.
- First-class schema migrations via built-in startup migration, Flyway repeatable migration
  (`R__kvittering_001_schema.sql`), and Liquibase (`kvittering-changelog.xml`), all sharing one SQL source of
  truth with custom lowercase schema support.
- `kvittering-spring-boot-starter`: `@Idempotent` Spring Boot 4 starter with `KvitteringHandlerAdapter`
  single-capture transactional execution, `NON_TRANSACTIONAL` mode, RFC 9457 `ProblemDetail` responses,
  `@DependsOnDatabaseInitialization` ordering, startup endpoint validation, Actuator health, and automatic
  stripping of CORS/filter/cookie/credential headers.
- `kvittering-micrometer`: Micrometer counters, wait timer, response byte summary, and cached gauges.
- `kvittering-test`: Embedded Postgres `TestDatabase`, `MutableClock`, and `KvitteringExtension` for JUnit 6.
- `examples/quickstart` and drop-in TanStack Query `idempotentMutation` helper.
