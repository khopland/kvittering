# Kvittering Quickstart

Minimal Spring Boot 4 + Postgres example showing `@Idempotent` in `TRANSACTIONAL` mode with `OnConcurrent.WAIT`.

## Run the test (no Docker needed)

First install the snapshot artifacts from the repository root, then test the example:

```bash
mvn install -DskipTests
mvn -f examples/quickstart/pom.xml test
```

## Run locally with Docker Compose

```bash
mvn -f examples/quickstart/pom.xml spring-boot:run
```

Then try sending the same `Idempotency-Key` twice:

```bash
# First request -> 201 Created
curl -i -X POST http://localhost:8080/api/orders \
  -H "Content-Type: application/json" \
  -H "Idempotency-Key: order-123" \
  -d '{"item":"Coffee","amountOre":4900}'

# Duplicate retry -> identical 201 Created + Idempotency-Replayed: true (no second row created)
curl -i -X POST http://localhost:8080/api/orders \
  -H "Content-Type: application/json" \
  -H "Idempotency-Key: order-123" \
  -d '{"item":"Coffee","amountOre":4900}'

# Different payload with same key -> 422 Unprocessable Content (ProblemDetail)
curl -i -X POST http://localhost:8080/api/orders \
  -H "Content-Type: application/json" \
  -H "Idempotency-Key: order-123" \
  -d '{"item":"Tea","amountOre":3500}'
```

## TanStack Query client

See [`frontend/idempotentMutation.ts`](frontend/idempotentMutation.ts) and [`docs/tanstack-query.md`](../../docs/tanstack-query.md) for a zero-dependency ~60-line helper that reuses one `Idempotency-Key` across retries of a `useMutation` call.
