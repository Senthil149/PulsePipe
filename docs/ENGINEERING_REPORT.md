# PulsePipe engineering report

**The uncomfortable part first:** the product works end to end on one machine. Three things a release depends on
have not been proven: the Docker *build* stages, a CI run on GitHub, and behaviour with more than one backend instance.
The circuit breaker's default trigger also measurably over-reacts to partial failures. Everything else below
is marked by how it was verified.

Confidence tags: **[Certain]** = tested or measured here, with output; **[Likely]** = strong inference from code and
partial tests; **[Guessing]** = reasoned but not checked.

## 1. What was built

| Area | Features | Verification |
|---|---|---|
| Ingestion | Single and batch endpoints, per-type schema checks, size caps (chunked bodies included), idempotency with duplicate/409 conflict, per-key rate limit | [Certain] integration tests + manual curl + benchmark |
| Workers | `SKIP LOCKED` claims, leases with renewal, hard delivery timeout, graceful shutdown, lease recovery without consuming retries, poison-event bound | [Certain] concurrency, scenario and restart tests |
| Failure handling | TRANSIENT / PERMANENT / UNKNOWN classification with a stored reason; exponential backoff with equal jitter; quarantine; DLQ | [Certain] unit + scenario tests, benchmark |
| Circuit breaker | PostgreSQL-backed per destination; half-open probe limit; staggered resume; incident on open; admin force-close | [Certain] tests + live demo. Weakness measured, see §5 |
| Recovery | 8 playbooks with rate limits and cooldowns; single replay; bulk replay and policy change through four-eyes approval with expiry | [Certain] tests + UI end-to-end run (operator requested, admin approved, 53 events requeued) |
| PulsePilot | Facts with evidence, normalised failure patterns with trends, suspected causes with confidence, recommendations wired to the approval queue | [Certain] scenario S9 + checked in the console. **No LLM adapter implementation**: only the interface seam exists |
| Monitoring | After-commit SSE, metrics snapshots, incidents with de-duplication, audit log | [Certain] verified through Vite and through nginx in Compose |
| Security | JWT, BCrypt with timing-safe login, hashed tenant-scoped API keys, RBAC, rate limits, no secrets in the repository | [Certain] security tests; repository grep for secrets before each commit |
| Console | 15 pages, live pipeline board, charts with a CVD-validated palette, loading/empty/error states, code splitting, error boundary | [Certain] 16 Vitest tests; every page screenshotted against the real backend with zero console errors |
| Ops | Multi-stage Dockerfiles, nginx with SSE proxying, Compose with health checks, GitHub Actions CI | Partial, see §4 |

## 2. Architecture and technologies

Spring Boot 3.5 (Java 17) with PostgreSQL 16 as queue, lock manager and state store; Flyway; springdoc.
React 19, Vite, TypeScript, Tailwind 4, React Router, Recharts, Framer Motion. Docker Compose with nginx in front.
No Kafka, Redis or Kubernetes. Details and diagrams are in [design.md](../design.md).

## 3. Tests and actual results

| Suite | Result | Where it ran |
|---|---|---|
| Backend `mvn verify` | **77 run, 0 failures, 0 errors** | This container, PostgreSQL 16 via Testcontainers |
| Frontend `vitest run` | **16 passed** | This container |
| Frontend `tsc -b` + `vite build` | Clean | This container |
| Ten E2E scenarios S1–S10 | Pass, as automated tests (13 including variants) | This container |
| UI end-to-end: four-eyes bulk replay | Pass: the operator saw no Approve button, the admin approved, 53 events requeued | Playwright against the running app |
| Compose stack (runtime images) | Pass: health checks, SPA routes, login, API-key ingest → processed, SSE through nginx | Local images built from the real runtime stages |

## 4. Known bugs, limitations and unverified items

| Item | Status |
|---|---|
| Docker **build** stages (`maven` / `node` base images) | **Unverified.** Docker Hub returned 429 for `node:22-alpine`; the Maven stage failed on `PKIX path building failed` because this sandbox intercepts TLS. Not a Dockerfile bug [Likely], but not proven |
| CI workflow | **Never ran.** Pushing to GitHub was refused (403: the Claude GitHub App has no access to the repository) |
| Breaker trips under partial failure | **Measured:** 30% random errors with 16 workers caused 9 openings in 87 s and 7× slower draining at threshold 5. Threshold 10 removed the effect for this load |
| Multi-instance operation | Designed for it (row locks, conditional updates) and covered by threaded tests [Likely]; never run as two processes under load |
| Per-instance state | Rate limiter, failure injection and worker list are in memory: limits multiply with instances, and the console shows one instance's workers |
| LLM narrative | Not implemented; template only |
| SSE under extreme load | Drops signals by design; counters resync from 2 s snapshots |
| `RECEIVED`, `FAILED` statuses | Reserved; `RECEIVED` is never set |
| Simulated destinations | No real integrations ship. Real ones implement `DestinationClient` |
| Claim query at large table sizes | `OR` across two partial indexes; untested beyond tens of thousands of rows [Guessing that it holds to the low millions] |

Fixed during this phase, after browser and benchmark checks caught them:
- The Vite `/api` proxy also captured the `/api-keys` page route, returning a 401 page.
- The overview multiplied percentages that were already percentages (it showed "8609.6%").
- The Recovery page declared a module-level `window` function, which broke the React dev runtime.
- A crash in the pipeline board animation when shared-layout dots exited.
- Grid overflow on the pipeline page.
- The Analytics label claimed end-to-end latency for what is actually per-attempt delivery time.
- The login rate limit would have keyed on nginx's IP; forwarded headers are now honoured from private proxies only.

## 5. Benchmark (measured, small machine)

From one 4-vCPU container; full setup in [benchmark.md](benchmark.md).

| Measure | Result |
|---|---|
| Single-event ingest | 393 req/s, p95 78 ms (limiter off, 4 workers) |
| Batch ingest | ≈ 2,900 events/s (batches of 100) |
| Processing | 122 events/s with 4 workers; 266–485 events/s with 16 |
| End-to-end at a sustainable rate (16 workers) | p50 51 ms, p95 156 ms |
| 30% network errors | 1,000/1,000 delivered, 0 dead-lettered; drain 87 s at threshold 5 vs 12.6 s at threshold 10 |

[Certain] these numbers are real for this machine. [Guessing] dedicated hardware would raise the ingest figures
substantially, because the load generator shared the CPU. Processing throughput scales with worker count until
PostgreSQL commit latency dominates.

## 6. Deployment

1. Copy the env file: `cp .env.example .env`. Set strong values; generate the JWT secret with `openssl rand -base64 48`.
2. Set `PULSEPIPE_SIMULATOR_ENABLED=false` for anything but a demo, and implement `DestinationClient` for real destinations.
3. Start the stack with `docker compose up --build -d`. The console is served on `PULSEPIPE_HTTP_PORT` (default 3000).
4. Put TLS in front of nginx; the bundled config listens on plain HTTP inside the network.
5. Back up the `pgdata` volume. Flyway migrates on start; `clean` is disabled.
6. Scale processing by raising `PULSEPIPE_WORKER_COUNT` first. Above about 8 workers, raise `PULSEPIPE_CIRCUIT_FAILURE_THRESHOLD` too, until the failure-rate breaker lands.

## 7. Pending items

- Push the branch and get a green CI run, including the image builds.
- Failure-rate circuit breaker (§5).
- Optional LLM narrative adapter behind a flag.
- Multi-instance and soak benchmarks.

## 8. Next improvements, in order of value

1. **Failure-rate breaker window.** It fixes the one measured correctness-of-behaviour problem.
2. **Shared rate limits and injections** (PostgreSQL table with a token bucket), so limits hold across instances.
3. **Outbox-style webhook destinations** with HMAC signing, the most likely real integration.
4. **Partitioning and retention for `events` and `event_attempts`** before tables reach hundreds of millions of rows.
5. **Per-tenant quotas and dashboards**, since tenant scoping already exists for API keys.
