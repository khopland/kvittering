# Kvittering

Transactional HTTP idempotency for Java 21, Postgres 15+ and Spring Boot 4.

## Commands

```bash
mvn verify
mvn install
mvn -pl kvittering-test surefire:test -Dtest=KvitteringCoreTest
```

## Rules

- **`kvittering-core` depends only on the Postgres driver, SLF4J, and JSpecify.**
- **No stored procedures.** Plain SQL in `sql/`, explicit column lists (never `SELECT *`), idempotent repeatable DDL in `db/R__kvittering_001_schema.sql`, lowercase schema names only.
- **Fence every completion, release, reclaim, and lease extension** on `fence_token`.
- **Never hold a DB connection while waiting (`OnConcurrent.WAIT`) or in `NON_TRANSACTIONAL` handlers.**
- **Always roll back in `finally` when `!committed`** (including on `Error`) before restoring autocommit.
- **All time checks use the injected `Clock`** so tests stay deterministic with `MutableClock`.
- **Every package is `@NullMarked`** and compiled with Error Prone + NullAway + `-Werror`.
