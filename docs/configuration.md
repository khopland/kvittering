# Configuration & Schema Migration

## Schema migration

By default (`kvittering.auto-migrate=true`), Kvittering creates its schema and tables on startup under a
transaction-scoped Postgres advisory lock, then verifies schema version compatibility.

If your application manages its database with **Flyway** or **Liquibase**, disable built-in migration:

```yaml
kvittering:
  auto-migrate: false
```

`Kvittering` is annotated with `@DependsOnDatabaseInitialization`, so Spring Boot guarantees Flyway or
Liquibase finishes before `Kvittering.start()` verifies `<schema>.schema_version`.

All three paths (built-in migrator, Flyway, and Liquibase) execute the exact same idempotent SQL script under
`io/github/khopland/kvittering/db/R__kvittering_001_schema.sql`. Schema names must be lowercase
(`[a-z_][a-z0-9_]{0,62}`).

### Flyway

#### Default `kvittering` schema

Because Kvittering ships its DDL as a Flyway **repeatable** migration (`R__kvittering_001_schema.sql`), it
never clashes with your application's `V1__*.sql` migrations and requires neither `out-of-order` nor special
baseline configuration:

```yaml
spring:
  flyway:
    locations:
      - classpath:db/migration
      - classpath:io/github/khopland/kvittering/db
```

Or programmatically:

```java
Flyway.configure()
    .dataSource(dataSource)
    .locations("classpath:db/migration", KvitteringSchema.FLYWAY_LOCATION)
    .load()
    .migrate();
```

#### Custom schema (e.g. `orders_idem`)

Wrap `KvitteringSchema.scripts("orders_idem")` in repeatable Flyway `JavaMigration`s (`getVersion() == null`)
so each script is rendered for your schema and tracked in `flyway_schema_history`:

```java
JavaMigration[] kvitteringMigrations = KvitteringSchema.scripts("orders_idem").stream()
    .map(script -> new JavaMigration() {
        @Override public MigrationVersion getVersion() { return null; }
        @Override public String getDescription() { return "kvittering_" + script.version() + "_orders_idem"; }
        @Override public Integer getChecksum() { return script.sql().hashCode(); }
        @Override public boolean canExecuteInTransaction() { return true; }
        @Override public void migrate(Context context) throws Exception {
            try (Statement st = context.getConnection().createStatement()) {
                st.execute(script.sql());
            }
        }
    })
    .toArray(JavaMigration[]::new);
```

And set `kvittering.schema=orders_idem`.

### Liquibase

Include `KvitteringSchema.LIQUIBASE_CHANGELOG` (`io/github/khopland/kvittering/db/liquibase/kvittering-changelog.xml`)
in your application's master changelog:

```xml
<databaseChangeLog
    xmlns="http://www.liquibase.org/xml/ns/dbchangelog"
    xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
    xsi:schemaLocation="http://www.liquibase.org/xml/ns/dbchangelog
                        https://www.liquibase.org/xml/ns/dbchangelog/dbchangelog-latest.xsd">

    <include file="io/github/khopland/kvittering/db/liquibase/kvittering-changelog.xml"/>

</databaseChangeLog>
```

#### Custom schema with Liquibase

Set the `kvittering.schema` Liquibase property before including the changelog, or pass it via Spring Boot:

```yaml
spring:
  liquibase:
    parameters:
      kvittering.schema: orders_idem

kvittering:
  schema: orders_idem
  auto-migrate: false
```

## Spring Boot properties

| Property | Default | Description |
| --- | --- | --- |
| `kvittering.enabled` | `true` | Enable/disable Kvittering auto-configuration |
| `kvittering.schema` | `kvittering` | Lowercase PostgreSQL schema name |
| `kvittering.auto-migrate` | `true` | Run built-in DDL migration on startup (always verifies schema version) |
| `kvittering.data-source` | *(primary)* | Optional Spring bean name of the `DataSource` to use |
| `kvittering.header` | `Idempotency-Key` | HTTP header carrying the idempotency key |
| `kvittering.replay-header` | `Idempotency-Replayed` | Response header added on replayed responses (blank disables) |
| `kvittering.default-ttl` | `24h` | Default receipt retention duration |
| `kvittering.lease-duration` | `30s` | Lease window for `IN_PROGRESS` claims before takeover |
| `kvittering.default-wait-timeout` | `5s` | Default wait timeout for `OnConcurrent.WAIT` |
| `kvittering.sweep-interval` | `5m` | Interval between batched expiry sweeps (`0s` disables) |
| `kvittering.max-request-body-bytes` | `1048576` | Max request body buffered for fingerprinting (`413` if exceeded) |
| `kvittering.max-response-body-bytes` | `1048576` | Max response body stored in Postgres |
| `kvittering.cache-client-errors` | `false` | Store returned `4xx` responses (other than `401`/`403`/`429`); thrown exceptions always roll back and release |

## Micrometer metrics

Add `kvittering-micrometer` to your dependencies. When a Micrometer `MeterRegistry` is present, Spring Boot
auto-registers `MicrometerKvitteringObserver` and `KvitteringMetricsBinder`:

- Counters: `kvittering.claims`, `kvittering.lease.takeovers`, `kvittering.replays`, `kvittering.conflicts`,
  `kvittering.fingerprint.mismatches`, `kvittering.completions`, `kvittering.releases`,
  `kvittering.fence.lost`, `kvittering.swept`
- Timer: `kvittering.wait.duration`
- Summary: `kvittering.response.bytes`
- Gauges (10s cached): `kvittering.in_progress`, `kvittering.expired_in_progress`

## Operations (`KvitteringAdmin`)

`KvitteringAdmin` is registered as a Spring bean (and available via `kvittering.admin()`):

- `listInProgress(limit)` / `listExpiredInProgress(limit)` / `listRecent(limit)` — returns lightweight
  `IdempotencySummary` rows without loading response bodies
- `inspect(key)` — loads full `IdempotencyRecord` including stored response
- `forceUnlock(key)` — clears a stuck `IN_PROGRESS` lock
- `delete(key)` — removes a record regardless of status
- `purgeExpired()` — drains all expired completed and orphaned in-progress rows in batches
