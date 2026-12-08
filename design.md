# PulsePipe design

PulsePipe accepts business events over HTTP, delivers them to downstream destinations through a pool of
workers, and recovers from failures with deterministic rules that a person can inspect and override.
This document explains how it does that and why it was built this way.

Contents: [goals](#goals-and-non-goals) · [architecture](#architecture) · [event lifecycle](#event-lifecycle) ·
[data model](#data-model) · [ingestion](#ingestion-and-idempotency) · [workers](#workers-claims-and-leases) ·
[classification and retry](#failure-classification-and-retry) · [circuit breaker](#circuit-breaker) ·
[recovery and approvals](#recovery-playbooks-and-approvals) · [PulsePilot](#pulsepilot) · [live stream](#live-monitoring) ·
[security](#security) · [frontend](#frontend) · [trade-offs](#trade-offs-and-known-limits)

## Goals and non-goals

**Goals**
- No accepted event is lost or delivered twice by PulsePipe itself, including when a worker crashes.
- Failures are classified, and the class decides the treatment: retry, quarantine or dead-letter.
- A failing destination is isolated so it cannot exhaust retries or workers for everyone else.
- Every automatic action is bounded by rate limits and cooldowns. Large or policy-changing actions need a second person.
- Operators can see what happened to any event and why, from data rather than guesses.

**Non-goals**
- No Kafka, Redis or Kubernetes. PostgreSQL is the queue, the lock manager and the state store.
  That fits up to roughly thousands of events per second per database; beyond that a log-based broker is the right tool.
- Exactly-once delivery to third parties. PulsePipe delivers at-least-once and sends a stable `event_id`
  so destinations can de-duplicate. The built-in simulator does exactly that.
- An LLM that acts. Language models may only describe; rules decide; people approve.

## Architecture

```mermaid
flowchart LR
  subgraph Producers
    P1[Services with API keys]
  end
  subgraph Console[React console]
    UI[Pages] -- JWT --> API
    UI -. SSE .- ST
  end
  subgraph Backend[Spring Boot]
    API[REST API<br/>/api/v1] --> ING[Ingestion<br/>validate · idempotency]
    ING --> DB[(PostgreSQL)]
    WP[Worker pool] -- claim SKIP LOCKED --> DB
    WP --> CB{Circuit breaker}
    CB --> DC[Destination client]
    WP --> CL[Failure classifier] --> PE[Playbook engine]
    PE --> DB
    SCH[Schedulers<br/>lease recovery · circuits · approval expiry] --> DB
    AP[Approval engine] --> EX[Approved action executors] --> DB
    PP[PulsePilot<br/>rules + template] --> DB
    ST[SSE broadcaster]
  end
  P1 -- X-API-Key --> API
  DC --> D1[(Destinations)]
  DB -- after-commit events --> ST
```

One deployable backend holds every module. Workers, schedulers and the API share a process but
coordinate only through PostgreSQL. Several instances can run against one database: claims use row locks,
circuit transitions are conditional updates, and approvals take a row lock before deciding.

## Event lifecycle

```mermaid
stateDiagram-v2
  [*] --> PENDING: accepted (validated, stored)
  PENDING --> PROCESSING: worker claims (lease)
  PROCESSING --> PROCESSED: delivered
  PROCESSING --> RETRY_SCHEDULED: TRANSIENT, retries left
  PROCESSING --> DEAD_LETTER: retries exhausted / UNKNOWN past its limit
  PROCESSING --> QUARANTINED: PERMANENT (bad payload, rejected)
  PROCESSING --> PENDING: lease expired (worker died), no retry consumed
  RETRY_SCHEDULED --> PROCESSING: next_retry_at reached
  DEAD_LETTER --> PENDING: replay (single, or approved bulk)
  QUARANTINED --> PENDING: replay
  FAILED --> PENDING: replay
  PROCESSED --> [*]
```

`RECEIVED` exists in the schema for a future asynchronous-validation path and is not used today. `FAILED` is
reserved for hard stops outside the retry flow. Events waiting on an open circuit stay `PENDING` or
`RETRY_SCHEDULED`: the claim query skips their destination instead of burning their retries.

Every transition out of `PROCESSING` is a guarded update:
`UPDATE events SET … WHERE id = ? AND status = 'PROCESSING' AND locked_by = ?`. A worker whose lease was
recovered by someone else updates zero rows and its result is discarded, so a slow worker cannot overwrite a newer outcome.

## Data model

```mermaid
erDiagram
  EVENT_TYPES ||--o{ EVENTS : "validates"
  EVENTS ||--o{ EVENT_ATTEMPTS : "has"
  EVENTS ||--o{ RECOVERY_ACTIONS : "subject of"
  RECOVERY_PLAYBOOKS ||--o{ RECOVERY_ACTIONS : "produces"
  RECOVERY_ACTIONS ||--o| RECOVERY_APPROVALS : "gated by"
  INCIDENTS ||--o{ RECOVERY_ACTIONS : "linked"
  CIRCUIT_BREAKER_STATES ||--o{ EVENTS : "gates destination"
  USERS ||--o{ AUDIT_LOGS : "acts"
  API_KEYS }o--|| USERS : "created by"
```

| Table | Purpose | Notable constraints |
|---|---|---|
| `events` | The queue and the record | `UNIQUE (tenant_id, idempotency_key)`; partial indexes for claimable, due-retry and expired-lease rows |
| `event_attempts` | One row per delivery attempt: duration, outcome, classification, decision | `UNIQUE (event_id, attempt_number)` |
| `circuit_breaker_states` | One row per destination; the breaker state machine | Transitions are single conditional `UPDATE`s |
| `incidents` | Grouped recurring failures | Partial unique index on `fingerprint` where status ≠ `RESOLVED`, so upserts de-duplicate |
| `recovery_playbooks` | Rules with mode, limits, cooldown | Changed only through approval |
| `recovery_actions` | Everything a rule or person did, with result and affected count | |
| `recovery_approvals` | Four-eyes requests with expiry | Row-locked when decided |
| `api_keys` | SHA-256 hash and lookup prefix only | Plaintext never stored |
| `audit_logs` | Logins, replays, approvals, overrides, key changes | Append-only by convention |

Schema changes go through Flyway (`V1__core_schema.sql`, `V2__reference_data.sql`). Hibernate runs with
`ddl-auto: validate`, and `flyway.clean-disabled` is on.

## Ingestion and idempotency

```mermaid
sequenceDiagram
  participant C as Producer
  participant F as Guard filters
  participant S as IngestionService
  participant DB as PostgreSQL
  C->>F: POST /events (X-API-Key, Idempotency-Key)
  F->>F: auth · size cap (413) · per-key rate limit (429)
  F->>S: request
  S->>S: schema + required fields + payload size (422)
  S->>DB: INSERT … ON CONFLICT (tenant_id, idempotency_key) DO NOTHING RETURNING id
  alt inserted
    S-->>C: 202 Accepted (eventId)
  else existing row, same payload hash
    S-->>C: 200 OK, duplicate=true, original eventId
  else existing row, different payload hash
    S-->>C: 409 Conflict
  end
```

- The payload hash is SHA-256 over canonical JSON with sorted keys, so key order does not create false conflicts.
- Batch ingestion (≤ 500 items) validates each item independently and reports per-item outcomes.
- The body size cap applies to chunked requests too. A counting wrapper aborts with 413 when the cap is passed, instead of trusting `Content-Length`.
- Payloads are stored as JSONB. Logs never contain payloads, only ids, types and error codes.

## Workers, claims and leases

```sql
WITH c AS (
  SELECT id FROM events
   WHERE (status = 'PENDING' OR (status = 'RETRY_SCHEDULED' AND next_retry_at <= now()))
     AND destination NOT IN (SELECT destination FROM circuit_breaker_states WHERE state = 'OPEN')
   ORDER BY priority DESC, created_at
   LIMIT :batch
   FOR UPDATE SKIP LOCKED)
UPDATE events e SET status = 'PROCESSING', locked_by = :worker, lease_expires_at = now() + :lease, …
  FROM c WHERE e.id = c.id RETURNING …
```

- `SKIP LOCKED` lets any number of workers, in any number of instances, claim disjoint rows without blocking.
- Each claimed event carries a lease. Workers renew it during long deliveries. The `LeaseRecoveryScheduler` returns expired leases to `PENDING`, records a `LEASE_EXPIRED` attempt, and does not consume a retry.
- **Poison events are bounded.** An event whose lease keeps expiring, because the delivery hangs or kills the worker, is dead-lettered once `attempt_count ≥ max_retries + 5`.
- Delivery runs on an executor with a hard timeout (`PULSEPIPE_DELIVERY_TIMEOUT_MS`), so a hung destination costs one worker for at most that long.
- Graceful shutdown stops claiming, lets in-flight deliveries finish, and releases the rest.

## Failure classification and retry

The classifier maps each exception to a `FailureCode`, and each code to a category. The category picks the treatment.

| Category | Codes | Treatment |
|---|---|---|
| TRANSIENT | `NETWORK_TIMEOUT`, `CONNECTION_ERROR`, `SERVER_ERROR`, `SERVICE_UNAVAILABLE`, `RATE_LIMITED` | Retry with backoff up to the event type's `max_retries`, then dead letter |
| PERMANENT | `INVALID_PAYLOAD`, `REJECTED_BY_DESTINATION`, `UNSUPPORTED_EVENT_TYPE` | Quarantine immediately: retrying the same payload cannot succeed |
| UNKNOWN | `UNKNOWN_ERROR` | Retry a small number of times (`unknown-max-retries`, default 2), then dead letter for a human |

Every attempt row stores the classification *reason* in plain language, which the console shows next to the error.

**Backoff** is exponential with equal jitter:

```
raw   = base × multiplier^(n−1)          (base 1 s, multiplier 2 by default)
cap   = min(raw, max_delay)              (max 60 s)
delay = cap/2 + random × cap/2
```

Equal jitter keeps a floor of half the delay, so retries are never immediate, and it spreads synchronized
failures so they don't come back as a thundering herd.

## Circuit breaker

```mermaid
stateDiagram-v2
  CLOSED --> OPEN: consecutive TRANSIENT failures ≥ threshold
  OPEN --> HALF_OPEN: open duration elapsed (first caller wins the conditional update)
  HALF_OPEN --> CLOSED: probe successes ≥ success threshold
  HALF_OPEN --> OPEN: any probe fails
  OPEN --> CLOSED: admin force-close (audited)
```

- State lives in `circuit_breaker_states`, so all workers and instances see one breaker per destination.
  Each transition is `UPDATE … WHERE destination = ? AND state = ?`, and exactly one caller wins it.
- Only TRANSIENT failures count. A PERMANENT rejection means the destination is up and saying no, so it counts as a success for breaker purposes.
- Half-open admits at most `half-open-max-calls` concurrent probes.
- **On open:** an incident is opened or updated, and a `DESTINATION_UNAVAILABLE` recovery action is recorded.
  Waiting events are not touched: the claim query skips them.
- **On close:** the incident is resolved, and waiting events are released at `resume-rate-per-second`
  (staggered `next_retry_at`) so the recovered destination isn't flooded. If the `DESTINATION_RECOVERED`
  playbook's guardrail blocks the resume, the action is recorded as `SKIPPED` and events are picked up by the normal claim instead.

> **Measured weakness:** the breaker counts *consecutive* failures. With many parallel workers, a destination
> failing 30% of calls at random trips a threshold of 5 repeatedly. See [docs/benchmark.md](docs/benchmark.md).
> A failure-rate window is the planned fix.

## Recovery playbooks and approvals

Playbooks are rows, not code: a trigger, an action, a mode (`AUTOMATIC` or `APPROVAL`), and guardrails
(`max_executions` per `execution_window_seconds`, `cooldown_seconds`). The registry caches them, refreshes
every 15 s, and refreshes immediately after an approved change.

| Playbook | Mode | What it does |
|---|---|---|
| `NETWORK_TIMEOUT`, `DESTINATION_UNAVAILABLE` | automatic | Schedule a retry / pause the destination via the breaker |
| `INVALID_PAYLOAD` | automatic | Quarantine; never retry |
| `REPEATED_FAILURE`, `UNKNOWN_FAILURE` | automatic | Dead-letter and open or append to an incident |
| `DESTINATION_RECOVERED` | automatic | Resume waiting events (max 20/h, 30 s cooldown) |
| `DLQ_BULK_REPLAY` | **approval** | Replay a fixed set of events |
| `POLICY_CHANGE` | **approval** | Change a playbook's enabled flag or limits |

```mermaid
sequenceDiagram
  participant O as Operator (or PulsePilot suggestion, submitted by a person)
  participant A as Approval engine
  participant AD as Different admin
  participant X as Executor
  O->>A: request bulk replay (filters, reason)
  A->>A: resolve exact event ids now · check guardrail
  A-->>O: 202 approval #id (expires in 60 min)
  AD->>A: approve #id
  A->>A: SELECT … FOR UPDATE · still PENDING? not expired? approver ≠ requester?
  A->>X: execute with stored parameters
  X-->>A: result + affected count (audited)
```

- **Four eyes:** the approver must differ from the requester (403 otherwise). Deciding twice returns 409.
- **What you approve is what runs:** the event set is resolved and stored when the request is made, not re-queried at approval time.
- **Expiry:** a scheduler marks overdue requests `EXPIRED`, and they can no longer be approved.

## PulsePilot

PulsePilot answers "what is going on and what should I do?" without being allowed to do anything.

1. **Facts** are SQL aggregates over the window: attempts, failures, circuit opens, DLQ size. Each fact carries the numbers it came from.
2. **Patterns** group failures by destination and failure code with a *normalised* message: digits, ids and
   quoted values become placeholders, so "order 123 timed out" and "order 456 timed out" are one pattern. Each pattern
   tracks recent vs. baseline rate (trend: `SPIKE`, `RISING`, `STABLE`, `DECLINING`, `SUBSIDED`) and what happened to the affected events.
3. **Suspected causes** come from rules over patterns, for example "all TRANSIENT and all on one destination ⇒ the destination was
   unavailable; the events are likely valid". Each one has a confidence and supporting evidence, and is labelled as a hypothesis.
4. **Recommendations** come from rules that map to playbooks. Approval-gated ones carry the exact parameters.
   The console's "Request approval" button files a normal approval request under the operator's own name.
5. **Narrative**: a `NarrativeGenerator` turns the structured analysis into prose. The shipped implementation is a
   deterministic template. The interface is the seam for an LLM: it would receive only the aggregated analysis
   (no payloads, no secrets), its output would be labelled, and it has no path to the action APIs.
   **No LLM implementation ships today.**

## Live monitoring

- Domain code publishes `PipelineSignal`s. A `@TransactionalEventListener(AFTER_COMMIT)` forwards them only
  after the state change committed, so the stream never shows something the database rolled back.
- A single dispatcher thread drains a bounded queue (5,000) to all SSE subscribers. When full, signals are dropped,
  not blocked: monitoring must never slow processing. Metrics snapshots are pushed every 2 s, so counters self-correct after drops.
- The console uses `fetch` streaming rather than `EventSource`, so the JWT travels in the `Authorization` header and never in a URL or access log.

## Security

| Concern | Approach |
|---|---|
| Console users | JWT (HS256). Secret from `PULSEPIPE_JWT_SECRET`; secrets under 32 bytes are refused; without one, an ephemeral key is generated with a warning (tokens die on restart) |
| Passwords | BCrypt. Login uses a dummy hash for unknown users so timing does not reveal which usernames exist. Login is rate-limited per client IP |
| Producers | `X-API-Key: pp_<prefix>_<secret>`. Only the prefix and a SHA-256 hash are stored. Keys are tenant-scoped and can only ingest and read their own tenant's events |
| Authorization | Role hierarchy ADMIN > OPERATOR > VIEWER, enforced by URL rules plus `@PreAuthorize`. Approvals, force-close and key management are ADMIN only |
| Input | Bean validation, per-type required fields, payload and request size caps (chunked included), 429 per-key ingest limit |
| Errors | Uniform JSON error body; stack traces and exception messages are never returned |
| Configuration | Only through environment variables; `.env.example` holds placeholders; `.env` is git-ignored |
| Audit | Logins (success and failure), replays, approvals, rejections, force-close, key creation and revocation |

## Frontend

React 19, Vite, TypeScript (strict), Tailwind 4, React Router, Recharts, Framer Motion.

- **One live connection.** `LiveProvider` owns the SSE stream and fans signals out to subscribers. Pages fall back to polling when it drops.
- **The pipeline board** is the one place motion carries meaning: each dot is a real event, moved between stages by
  shared-layout animation when its signal arrives. Updates are batched every 120 ms so a load test cannot swamp the
  renderer. Stage counts come from the database, not from the dots. Reduced-motion users get instant moves.
- **Charts** use a categorical palette validated for colour-vision deficiency on the dark surface (all pairs ΔE ≥ 12.8).
  Status colours are reserved for states and never reused as series colours. Every chart has a hidden data table.
- Filters live in the URL, every page has loading, empty and error states, and each route is code-split behind an error boundary.
- **Production serving:** nginx serves the build and proxies `/api/` on the same origin, so CORS is not involved.
  The stream has buffering off and a one-hour read timeout.

## Trade-offs and known limits

| Decision | Benefit | Cost |
|---|---|---|
| PostgreSQL as the queue | One system to run, transactional state + queue, easy inspection | Throughput ceiling of one database; polling adds up to `poll-interval-ms` latency when idle |
| Consecutive-failure breaker | Simple, fast to trip on hard outages | False trips under partial failure with high parallelism (measured) |
| In-memory rate limiter, failure injection, worker registry | No extra infrastructure | Per instance: limits multiply with instances; the console's worker list shows only the instance that served the request |
| SSE drop-when-full | Processing never waits for observers | A busy console can miss individual dots; counters resync from snapshots |
| At-least-once delivery | Survives crashes without distributed transactions | Destinations must de-duplicate on `event_id` |
| Claim query `OR` across two partial indexes | One round-trip for new and due-retry events | Planner may choose a less ideal plan at very large table sizes; untested at that scale |
