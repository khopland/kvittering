# Contributing

## Build and test

Requires **Java 21+** and **Maven 3.9+**. Tests run against an embedded Postgres 17 instance with no Docker
required:

```bash
mvn verify
```

## Coding standards

- All packages are `@NullMarked` (JSpecify) and compiled with Error Prone, NullAway, and `-Werror`.
- `kvittering-core` must depend only on the Postgres JDBC driver, SLF4J, and JSpecify.
- SQL lives in plain `.sql` files with explicit column lists (never `SELECT *`), no stored procedures, and
  lowercase schema identifiers.
- Always roll back uncommitted JDBC transactions in `finally` before restoring autocommit.
- User-visible changes go under `## [Unreleased]` in `CHANGELOG.md`.
