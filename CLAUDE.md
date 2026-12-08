# CLAUDE.md: working on PulsePipe

Read [design.md](design.md) before changing processing, retry, circuit or approval code. The invariants
below are what the tests protect. Do not weaken them to make a test pass.

## Commands

| Task | Command |
|---|---|
| Backend tests (Testcontainers; needs Docker) | `cd backend && mvn verify` |
| Backend tests against an existing DB | `PULSEPIPE_TEST_DB_URL=jdbc:postgresql://localhost:5432/pulsepipe_test PULSEPIPE_TEST_DB_USERNAME=… PULSEPIPE_TEST_DB_PASSWORD=… mvn verify` (truncates tables) |
| One backend test class | `mvn test -Dtest=PipelineScenariosIntegrationTest` |
| Run backend | `cd backend && mvn spring-boot:run` with `PULSEPIPE_DB_*`, `PULSEPIPE_JWT_SECRET`, `PULSEPIPE_ADMIN_PASSWORD` set |
| Frontend dev server | `cd frontend && npm run dev` (proxies `/api/` → `:8080`) |
| Frontend tests / typecheck / build | `npm test` · `npx tsc -b` · `npm run build` |
| Full stack | `cp .env.example .env` (fill in) then `docker compose up --build` → http://localhost:3000 |
| Benchmark | `PP_ADMIN_PASSWORD=… node benchmark/bench.mjs ingest --n 5000 --c 16`, then `psql -v tenant=<printed tenant> -f benchmark/report.sql` |

## Invariants (do not break)

1. **State changes out of `PROCESSING` are guarded** with `status = 'PROCESSING' AND locked_by = :worker` (see `EventStateRepository`). Never write an event's outcome without that guard.
2. **Claims use `FOR UPDATE SKIP LOCKED`** and skip destinations whose circuit is `OPEN`. Do not add a claim path that bypasses either.
3. **Lease expiry does not consume a retry**, but `attempt_count ≥ max_retries + 5` dead-letters, so poison events stay bounded.
4. **PERMANENT failures never retry and never trip the breaker.**
5. **Circuit and approval transitions are single conditional updates or row-locked decisions**, so exactly one caller wins.
6. **Bulk replay and policy changes always go through `ApprovalService`.** The approver must differ from the requester, and the event set is fixed at request time.
7. **Nothing derived from an LLM may call a mutating API.** `NarrativeGenerator` returns text only. Recommendations come from rules.
8. **SSE signals are published after commit** and dropped when the queue is full. Never block processing on observers.
9. **No payloads or secrets in logs.** Log ids, types, codes and counts.
10. **Dashboard numbers come from the database or the stream**, never hardcoded or sampled.

## Conventions

- Backend: Java 17, Spring Boot 3.5. Packages are organised by capability (`worker`, `recovery`, `circuitbreaker`, `intelligence`, …).
  Hot-path state changes use JDBC; everything else uses JPA. Schema changes go through a new Flyway migration (`V3__…`); never edit an applied one.
- Configuration lives in `PulsePipeProperties` (`pulsepipe.*`), and every secret is an environment variable. Nothing secret goes in `application.yml`, tests excepted (`application-test.yml` uses obviously fake values on throwaway databases).
- Errors are `ApiException` with a stable `code`. Messages are user-facing and must not include internals.
- Frontend: React 19, `react-router` v8 (import from `react-router`), Tailwind 4 tokens in `src/index.css`.
  Status colours (`ok`, `warn`, `bad`, `quarantine`) mean state only. Chart series colours are `series-1..3` (validated for CVD on the dark surface).
  Every data view needs loading, empty and error states. Motion must reflect a real state change and respect reduced motion.
- Tests: integration tests extend `AbstractIntegrationTest` (shared context, tables truncated per test, fast timings from `application-test.yml`).

## Status

| Phase | State |
|---|---|
| Backend: schema, ingestion, workers, retry, circuit breaker, DLQ, playbooks, approvals, PulsePilot, SSE | Done. 77 tests passing |
| Frontend: 15 pages, live pipeline, charts | Done. 16 tests passing; every page checked in a browser against the real backend |
| E2E scenarios S1–S10 | Automated in `PipelineScenariosIntegrationTest`; also exercised manually and through the UI (approval flow) |
| Benchmark | Done on a 4-vCPU dev container: `docs/benchmark.md` |
| Docker / Compose / CI | Written. Runtime images and Compose verified locally; **build stages unverified here** (sandbox TLS interception and Docker Hub rate limits). CI not yet run because pushing to GitHub was blocked |
| Docs | README, design.md, benchmark, engineering report |

## Next steps (in priority order)

1. Push the branch, then confirm the CI run passes, including the `images` job that builds both Dockerfiles from scratch.
2. Replace the consecutive-failure breaker trigger with a failure-rate window (for example, ≥ 50% of the last 20 calls, with a minimum of 10 calls). The benchmark shows false trips under partial failure.
3. Optional LLM `NarrativeGenerator` behind a flag: it would receive the aggregated analysis only and its output must be labelled.
4. Shared rate limiting and failure injection for multiple instances (PostgreSQL-backed), plus a cluster-wide worker view.
5. Multi-instance and soak benchmarks on dedicated hardware.
