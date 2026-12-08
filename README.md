# PulsePipe

**Event processing that explains its own failures and recovers from the predictable ones, with a person in the loop for the rest.**

PulsePipe takes business events over HTTP, delivers them to downstream services through a pool of workers,
and handles what goes wrong: it classifies each failure, retries what can succeed, quarantines what can't,
pauses destinations that are down, and asks a second person before doing anything large.
An operations console shows every event moving through the pipeline as it happens.

![Live pipeline](docs/screenshots/live-pipeline.png)

## What it does

| Area | Behaviour |
|---|---|
| Ingestion | `POST /api/v1/events` (single) and `/events/batch` (≤ 500). Per-type validation, payload size caps, idempotency by key: a duplicate returns the original event, and a conflicting payload returns 409 |
| Processing | Worker pool claiming with `FOR UPDATE SKIP LOCKED`, leases with renewal, and crash recovery that does not consume a retry |
| Failure handling | TRANSIENT → exponential backoff with jitter; PERMANENT → quarantine; UNKNOWN → limited retries then dead letter |
| Destination protection | Per-destination circuit breaker stored in PostgreSQL; events wait instead of burning retries; staggered resume on recovery |
| Recovery | Rule-based playbooks with rate limits and cooldowns; DLQ replay; bulk replay and policy changes need four-eyes approval with expiry |
| PulsePilot | Deterministic analysis: facts with evidence, failure patterns, suspected causes, recommendations that feed the approval queue. It never acts |
| Monitoring | Server-sent events for the live board, metrics snapshots, incidents with de-duplication, full attempt history, audit log |
| Security | JWT for people, hashed tenant-scoped API keys for producers, ADMIN > OPERATOR > VIEWER roles, BCrypt, rate limits, configuration from the environment only |

## Quick start (Docker)

Requires Docker with Compose v2.

```bash
cp .env.example .env
```

Edit `.env` and replace every `change-me` value. For the JWT secret, use the output of:

```bash
openssl rand -base64 48
```

Then start the stack:

```bash
docker compose up --build
```

Open http://localhost:3000 and sign in as `admin` with the `PULSEPIPE_ADMIN_PASSWORD` you set.
The console proxies the API at `/api/`, and Swagger UI is at http://localhost:3000/swagger-ui.html.

To see it work, go to **Live pipeline**, click **Send 25 events**, then inject an outage into one
destination and watch the circuit breaker open, events wait, and everything drain when you heal it.

## Local development

Requires JDK 17+, Maven 3.9+, Node 22+, and PostgreSQL 16 (or Docker for the tests).

Backend (port 8080):

```bash
cd backend
export PULSEPIPE_DB_URL=jdbc:postgresql://localhost:5432/pulsepipe PULSEPIPE_DB_USERNAME=pulsepipe PULSEPIPE_DB_PASSWORD=<your password>
export PULSEPIPE_JWT_SECRET=<32+ bytes> PULSEPIPE_ADMIN_PASSWORD=<choose one> PULSEPIPE_OPERATOR_PASSWORD=<choose one>
mvn spring-boot:run
```

Frontend (port 5173, proxies `/api/` to `localhost:8080`, or to `VITE_PROXY_TARGET` if set):

```bash
cd frontend && npm install && npm run dev
```

## Tests

```bash
cd backend && mvn verify
```

```bash
cd frontend && npm test && npm run build
```

Backend integration tests start PostgreSQL 16 with Testcontainers. Without Docker, point them at an existing
database instead with `PULSEPIPE_TEST_DB_URL`, `PULSEPIPE_TEST_DB_USERNAME` and `PULSEPIPE_TEST_DB_PASSWORD`;
the tests truncate its tables.

| Suite | Tests | Covers |
|---|---|---|
| Unit | 36 | Failure classification, retry/backoff maths, playbook guardrails, handler validation, small components |
| Ingestion | 9 | Durable before 202, validation messages, idempotency (duplicate, header, conflict, concurrent duplicates), size limit, batch per-item results, filters |
| Security | 6 | 401/403 paths, role hierarchy, API-key tenant isolation |
| Pipeline scenarios | 13 | The ten required end-to-end scenarios (S1–S10) plus variants: delivery, duplicate, transient retry and timeout, quarantine, DLQ and bounded unknown errors, circuit open → half-open → close, bulk replay approval with four-eyes and rejection, manual replay, PulsePilot pattern, expired lease recovery |
| Concurrency | 8 | Competing workers never claim the same event, priority + open-circuit skipping, a lost lease cannot overwrite the new owner, concurrent failures open a circuit exactly once, half-open probe limit, incident de-duplication |
| Approval lifecycle | 4 | Expired requests cannot be approved, scheduler expiry, approved policy change takes effect, viewers cannot decide (four-eyes and double-decision are covered in the scenarios) |
| Restart recovery | 1 | Pending and in-flight events survive stopping the application and starting a new one |
| Frontend (Vitest) | 16 | Formatting, UI states, login flow, API hook, live pipeline board |

## API at a glance

```bash
curl -X POST http://localhost:3000/api/v1/events \
  -H "X-API-Key: $PULSEPIPE_API_KEY" -H "Idempotency-Key: order-1001" -H "Content-Type: application/json" \
  -d '{"eventType":"ORDER_CREATED","payload":{"orderId":"1001","customerId":"c-7","items":[{"sku":"A1","quantity":2}],"totalAmount":59.90}}'
```

| Method | Path | Role |
|---|---|---|
| POST | `/api/v1/events`, `/api/v1/events/batch` | API key or OPERATOR |
| GET | `/api/v1/events`, `/api/v1/events/{id}` | API key (own tenant) or VIEWER |
| POST | `/api/v1/events/{id}/retry`, `/api/v1/dlq/{id}/replay` | OPERATOR |
| POST | `/api/v1/dlq/bulk-replay` → approval request | OPERATOR |
| POST | `/api/v1/approvals/{id}/approve` · `/reject` | ADMIN (not the requester) |
| PUT | `/api/v1/recovery/playbooks/{code}` → approval request | OPERATOR |
| GET | `/api/v1/analytics/*`, `/circuits`, `/incidents`, `/pulsepilot/analysis` | VIEWER |
| GET | `/api/v1/stream` (SSE) | VIEWER |
| POST/DELETE | `/api/v1/api-keys` | ADMIN |

The full contract is in Swagger UI.

## Architecture

```mermaid
flowchart LR
  Producers -- X-API-Key --> API[REST API]
  Console[React console] -- JWT --> API
  API --> DB[(PostgreSQL)]
  Workers -- SKIP LOCKED claim --> DB
  Workers --> CB{Circuit breaker} --> Destinations
  Workers --> Rules[Classifier + playbooks] --> DB
  Approvals[Four-eyes approvals] --> DB
  DB -- after commit --> SSE[Live stream] --> Console
```

PostgreSQL is the queue, the lock manager and the state store. There is no Kafka, Redis or Kubernetes.
See [design.md](design.md) for the lifecycle, claim and lease protocol, breaker, approval engine and trade-offs.

## Measured performance

From a single 4-vCPU development container, with client, backend and database on one host. These are
**not** production figures; see [docs/benchmark.md](docs/benchmark.md) for setup, raw data and caveats.

- Ingest: ~390 single-event requests/s (p95 78 ms), ~2,900 events/s in batches of 100.
- Processing: ~120 events/s with 4 workers, ~270–485 events/s with 16, against simulated 10–40 ms destinations.
- With 30% injected network errors, 1,000 of 1,000 events were delivered and none was dead-lettered.
  At the default breaker threshold, the breaker tripped repeatedly and slowed draining 7×. That is a known limitation, with the fix described.

## Screenshots

| | |
|---|---|
| ![Overview](docs/screenshots/overview.png) | ![Circuit breakers](docs/screenshots/circuit-breakers.png) |
| ![PulsePilot](docs/screenshots/pulsepilot.png) | ![Analytics](docs/screenshots/analytics.png) |

## Configuration

Everything is set through environment variables. [.env.example](.env.example) lists the ones Compose uses.
Commonly tuned:

| Variable | Default | Meaning |
|---|---|---|
| `PULSEPIPE_WORKER_COUNT` | 4 | Workers per instance (the main throughput lever) |
| `PULSEPIPE_DELIVERY_TIMEOUT_MS` | 1500 | Hard timeout per delivery |
| `PULSEPIPE_RETRY_BASE_DELAY_MS` / `_MAX_DELAY_MS` | 1000 / 60000 | Backoff bounds |
| `PULSEPIPE_CIRCUIT_FAILURE_THRESHOLD` | 5 | Consecutive transient failures before opening. Raise it with many workers |
| `PULSEPIPE_CIRCUIT_OPEN_SECONDS` | 20 | Cool-off before probing |
| `PULSEPIPE_RATE_LIMIT_ENABLED` | true | Per-key ingest limit (250/s, burst 500) and login limit |
| `PULSEPIPE_SIMULATOR_ENABLED` | true | Built-in demo destinations and failure injection. **Disable for real deployments** |

## Project layout

```
backend/     Spring Boot service (Java 17, Maven, Flyway migrations, tests)
frontend/    React console (Vite, TypeScript, Tailwind, Vitest)
benchmark/   Load script, SQL report and raw results
docs/        Benchmark write-up, screenshots, engineering report
design.md    Architecture and design decisions
CLAUDE.md    Conventions and status for contributors working with Claude Code
```

## Limitations

Destinations in this build are simulated: real integrations implement `DestinationClient`.
Rate limits, failure injection and the worker list are per instance. There is no LLM narrative implementation yet.
The full list, with what was and wasn't verified, is in the [engineering report](docs/ENGINEERING_REPORT.md).
