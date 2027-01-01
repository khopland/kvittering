# Kvittering

Transactional HTTP idempotency for Java 21, Postgres 15+ and Spring Boot 4.

## Commands

```bash
mvn test
mvn install
mvn -pl kvittering-test surefire:test -Dtest=KvitteringCoreTest
```

## Rules

- **`kvittering-core` depends only on the Postgres driver, SLF4J, and JSpecify** (plus compile-only `checker-qual` for pgjdbc).
- **No stored procedures.** Plain SQL in `sql/`, explicit column lists (never `SELECT *`), idempotent scripts in `schema/`.
- **Fence every completion, release, takeover, and lease extension** on `fence_token`.
- **Never hold a DB connection while waiting (`OnConcurrent.WAIT`) or in `NON_TRANSACTIONAL` handlers.**
- **All time checks use the injected `Clock`** so tests stay deterministic with `MutableClock`.
- **Every package is `@NullMarked`** and compiled with Error Prone + NullAway + `-Werror`.
