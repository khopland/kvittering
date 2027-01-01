# Configuration & Schema Migration

## Schema migration

By default (`kvittering.auto-migrate=true`), Kvittering creates its schema and tables on startup using a
transaction-scoped Postgres advisory lock so multiple nodes starting together do not race on DDL.

If your application manages its database with **Flyway** or **Liquibase**, disable built-in migration:

```yaml
kvittering:
  auto-migrate: false
  verify-schema: true   # default: fails fast on startup if migrations haven't run
```

All three paths (built-in migrator, Flyway, and Liquibase) execute the exact same SQL scripts under
`io/github/khopland/kvittering/db/` and record versions in `<schema>.schema_version`.

### Flyway

#### Default `kvittering` schema

Add `KvitteringSchema.FLYWAY_LOCATION` (`classpath:io/github/khopland/kvittering/db`) to your Flyway locations:

```yaml
spring:
  flyway:
    locations:
      - classpath:db/migration
      - classpath:io/github/khopland/kvittering/db
    out-of-order: true
```

Or programmatically:

```java
Flyway.configure()
    .dataSource(dataSource)
    .locations("classpath:db/migration", KvitteringSchema.FLYWAY_LOCATION)
    .outOfOrder(true)
    .load()
    .migrate();
```

> `out-of-order: true` is recommended when adding Kvittering to a database whose existing Flyway migrations
> already have version numbers higher than `V001`.

#### Custom schema (e.g. `orders_idem`)

Wrap `KvitteringSchema.scripts("orders_idem")` in Flyway `JavaMigration`s so each script is rendered for
your schema and tracked in `flyway_schema_history`:

```java
JavaMigration[] kvitteringMigrations = KvitteringSchema.scripts("orders_idem").stream()
    .map(script -> new JavaMigration() {
        @Override public MigrationVersion getVersion() { return MigrationVersion.fromVersion(String.valueOf(script.version())); }
        @Override public String getDescription() { return script.description(); }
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
| `kvittering.schema` | `kvittering` | PostgreSQL schema name |
| `kvittering.auto-migrate` | `true` | Run built-in DDL migration on startup |
| `kvittering.verify-schema` | `true` | When `auto-migrate=false`, verify `schema_version` on startup |
| `kvittering.data-source` | *(primary)* | Optional Spring bean name of the `DataSource` to use |
| `kvittering.header` | `Idempotency-Key` | Default HTTP header carrying the idempotency key |
| `kvittering.replay-header` | `Idempotency-Replayed` | Response header added on replayed responses (blank disables) |
| `kvittering.default-ttl` | `24h` | Default receipt retention duration |
| `kvittering.lease-duration` | `30s` | Lease window for `IN_PROGRESS` claims before takeover |
| `kvittering.default-wait-timeout` | `5s` | Default wait timeout for `OnConcurrent.WAIT` |
| `kvittering.sweep-interval` | `5m` | Interval between batched expiry sweeps (`0s` disables) |
| `kvittering.sweep-batch-size` | `500` | Max rows deleted per sweep batch |
| `kvittering.compression-threshold-bytes` | `4096` | GZIP stored response bodies at or above this size (`0` disables) |
| `kvittering.max-request-body-bytes` | `1048576` | Max request body buffered for fingerprinting (`413` if exceeded) |
| `kvittering.max-response-body-bytes` | `1048576` | Max response body stored in Postgres |
| `kvittering.notify-channel` | `kvittering_events` | Postgres `LISTEN`/`NOTIFY` channel name |
| `kvittering.enable-listen-notify` | `true` | Enable Postgres `LISTEN`/`NOTIFY` for cross-node `WAIT` |
| `kvittering.cache-client-errors` | `false` | Store deterministic `4xx` responses (other than `401`/`403`/`429`) |
| `kvittering.problem-details-enabled` | `true` | Register RFC 9457 `ProblemDetail` exception handler |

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

- `listInProgress(limit)` / `listExpiredInProgress(limit)` / `listRecent(limit)`
- `inspect(key)`
- `forceUnlock(key)` — clears a stuck `IN_PROGRESS` lock and wakes waiting nodes
- `delete(key)` — removes a record regardless of status
- `purgeExpired()` — drains all expired `COMPLETED` rows in batches
