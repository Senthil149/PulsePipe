# Benchmark: measured numbers, small machine

These are real measurements from one run on a development container. They are **not** production-capacity
figures and should not be quoted as such. They show how the design behaves and where it saturates first.
Raw output for every run is in [`benchmark/results/`](../benchmark/results/).

## Setup

| | |
|---|---|
| Host | 4 vCPU, 15 GB RAM container; load generator, backend and PostgreSQL **on the same host** (they compete for CPU) |
| Backend | Single instance, `java -jar` (JDK 21 runtime; code targets Java 17), default HikariCP pool |
| Database | PostgreSQL 16, local, untuned |
| Destinations | Built-in simulator: 10 ms base latency + up to 30 ms jitter per delivery (avg. attempt ≈ 26 ms) |
| Non-default settings | `PULSEPIPE_RETRY_BASE_DELAY_MS=500`, `PULSEPIPE_CIRCUIT_OPEN_SECONDS=8` in all runs; others per row below |
| Payload | `ORDER_CREATED`, ~150 bytes, unique idempotency key per event |
| Tool | [`benchmark/bench.mjs`](../benchmark/bench.mjs) (client timings) + [`benchmark/report.sql`](../benchmark/report.sql) (what the database recorded) |

Each run uses its own API key and tenant, so the SQL reads only that run's events.

## Results

### Ingestion (HTTP, client-measured)

| Run | Workers | Rate limit | Requests | Accepted | 429 | Req/s | p50 | p95 | p99 |
|---|---|---|---|---|---|---|---|---|---|
| Single events, 16 concurrent | 4 | on (250/s, burst 500) | 5,000 | 3,278 | 1,722 | 433.6 | 31.9 ms | 76.6 ms | 105.8 ms |
| Single events, 16 concurrent | 4 | off | 5,000 | 5,000 | 0 | 393.1 | 36.4 ms | 77.5 ms | 108.1 ms |
| Single events, 16 concurrent | 16 | off | 5,000 | 5,000 | 0 | 268.5 | 55.1 ms | 107.0 ms | 138.9 ms |
| Batches of 100, 4 concurrent | 16 | off | 50 batches | 5,000 events | 0 | 29.1 batches/s ≈ **2,900 events/s** | 129.6 ms | 212.6 ms | 261.3 ms |

With the limiter on, 3,278 events in 11.5 s is ≈ 284/s, which matches the configured 250/s refill plus the 500-token burst.
Rejected requests got a 429; nothing was stored for them.

### Processing (database-measured: first ingest → last delivery)

| Run | Workers | Processed | Drain | Processed/s | End-to-end p50 | p95 | p99 |
|---|---|---|---|---|---|---|---|
| Rate limit on | 4 | 3,278 / 3,278 | 27.6 s | 118.9 | 9.6 s | 15.5 s | 15.9 s |
| Rate limit off | 4 | 5,000 / 5,000 | 41.0 s | 121.9 | 14.0 s | 26.8 s | 28.0 s |
| Rate limit off | 16 | 5,000 / 5,000 | 18.8 s | 266.0 | **51 ms** | **156 ms** | **286 ms** |
| Batch ingest | 16 | 5,000 / 5,000 | 10.3 s | 485.1 | 4.7 s | 8.2 s | 8.6 s |

End-to-end means `processed_at − created_at`: it includes time spent queued.
With 4 workers, processing is the bottleneck: each worker delivers one event at a time, so the ceiling is
about 4 × (1000 ms ÷ 26 ms) ≈ 154/s, minus claim and commit overhead. Ingest outruns that, so events queue.
With 16 workers, processing keeps pace with single-event ingest and latency collapses to tens of milliseconds.

### Failure and recovery: 30% `NETWORK_ERROR` injected into `orders-service`

1,000 events, 16 workers, rate limit off.

| Circuit threshold | Processed | Dead-lettered | Circuit opens | Drain | E2E p50 | p95 | p99 | Attempts (initial / retry) |
|---|---|---|---|---|---|---|---|---|
| 5 (default) | 1,000 (100%) | 0 | **9** | 87.3 s | 62.9 s | 81.0 s | 82.1 s | 1,000 / 448 |
| 10 | 1,000 (100%) | 0 | 0 | 12.6 s | 67 ms | 1.29 s | 3.21 s | 1,000 / 383 |

The first-attempt failure rate was 31.8% and 27.2%, consistent with the 30% injection. Every failure was
classified TRANSIENT and retried, and every event was delivered. No event was lost, duplicated or dead-lettered.

**Finding:** the circuit breaker counts *consecutive* failures. With 16 workers calling one destination in
parallel, five failures in a row are common even when 70% of calls succeed. At threshold 5 the breaker
opened 9 times in 87 s and paused the healthy 70% along with the failures, so draining took 7× longer.
Raising the threshold to 10 removed the false trips for this load. The durable fix is a failure-*rate* window
(for example, open when ≥ 50% of the last 20 calls fail). See "Next improvements" in the engineering report.

## What these numbers do not tell you

- **Multi-instance behaviour.** Everything ran as one backend instance. The claim query is designed for many
  instances (`FOR UPDATE SKIP LOCKED`), and the concurrency tests check that with competing threads, but no
  multi-instance load test was run.
- **Real destinations.** Simulated latency is uniform and short. Slow or variable real destinations will lower
  per-worker throughput proportionally. Worker count is the lever.
- **Long runs.** Each run lasted seconds to minutes, so no soak test, table-growth or vacuum behaviour was measured.
- **Dedicated hardware.** The load generator shared the CPU with the system under test, which depresses every figure.
