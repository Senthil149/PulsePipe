#!/usr/bin/env node
// PulsePipe load benchmark. Measures what it sends and what the database recorded; prints JSON.
//
//   PP_URL=http://localhost:8080 PP_ADMIN_PASSWORD=... node benchmark/bench.mjs <scenario> [options]
//
// Scenarios:
//   ingest   single-event POST /events, N events at concurrency C          (--n 5000 --c 16)
//   batch    POST /events/batch, B batches of S events at concurrency C     (--batches 50 --size 100 --c 4)
//   failure  inject NETWORK_ERROR at R% into orders-service, then ingest N  (--n 1000 --c 8 --rate 30)
//
// Each run creates its own API key and tenant (bench-<timestamp>), so the SQL in report.sql
// isolates exactly this run's rows. Requires Node 18+ (global fetch).

const args = Object.fromEntries(process.argv.slice(3).reduce((a, v, i, arr) => (v.startsWith('--') ? [...a, [v.slice(2), arr[i + 1]]] : a), []))
const scenario = process.argv[2] ?? 'ingest'
const BASE = (process.env.PP_URL ?? 'http://localhost:8080') + '/api/v1'
const ADMIN_PW = process.env.PP_ADMIN_PASSWORD
if (!ADMIN_PW) { console.error('Set PP_ADMIN_PASSWORD'); process.exit(2) }

const num = (k, d) => Number(args[k] ?? d)
const tenant = `bench-${Date.now()}`

async function json(path, init = {}) {
  const r = await fetch(BASE + path, { ...init, headers: { 'Content-Type': 'application/json', ...(init.headers ?? {}) } })
  const body = await r.text()
  if (!r.ok) throw new Error(`${init.method ?? 'GET'} ${path} -> ${r.status} ${body.slice(0, 200)}`)
  return body ? JSON.parse(body) : null
}

function order(i) {
  return {
    eventType: 'ORDER_CREATED',
    payload: { orderId: `ord-${tenant}-${i}`, customerId: `cust-${i % 97}`, items: [{ sku: `sku-${i % 13}`, quantity: 1 + (i % 3) }], totalAmount: 10 + (i % 50) },
  }
}

function pct(sorted, p) {
  if (!sorted.length) return null
  return sorted[Math.min(sorted.length - 1, Math.ceil((p / 100) * sorted.length) - 1)]
}
function summary(lat) {
  const s = [...lat].sort((a, b) => a - b)
  const r = (x) => (x === null ? null : Math.round(x * 10) / 10)
  return { count: s.length, p50: r(pct(s, 50)), p95: r(pct(s, 95)), p99: r(pct(s, 99)), max: r(s.at(-1) ?? null) }
}

async function pool(total, concurrency, fn) {
  let next = 0
  await Promise.all(Array.from({ length: concurrency }, async () => {
    for (;;) { const i = next++; if (i >= total) return; await fn(i) }
  }))
}

async function main() {
  const { token } = await json('/auth/login', { method: 'POST', body: JSON.stringify({ username: process.env.PP_ADMIN_USER ?? 'admin', password: ADMIN_PW }) })
  const auth = { Authorization: `Bearer ${token}` }
  const { plaintextKey } = await json('/api-keys', { method: 'POST', headers: auth, body: JSON.stringify({ name: tenant, tenantId: tenant }) })
  const keyHeaders = { 'X-API-Key': plaintextKey }

  if (scenario === 'failure') {
    await json('/simulator/injections/orders-service', { method: 'PUT', headers: auth, body: JSON.stringify({ mode: 'NETWORK_ERROR', failureRatePercent: num('rate', 30), durationSeconds: num('inject-seconds', 600) }) })
  }

  const statuses = {}
  const lat = []
  const t0 = performance.now()
  const startedAt = new Date().toISOString()

  if (scenario === 'batch') {
    const batches = num('batches', 50), size = num('size', 100)
    await pool(batches, num('c', 4), async (b) => {
      const events = Array.from({ length: size }, (_, j) => ({ ...order(b * size + j), idempotencyKey: `${tenant}-${b * size + j}` }))
      const s = performance.now()
      const r = await fetch(BASE + '/events/batch', { method: 'POST', headers: { 'Content-Type': 'application/json', ...keyHeaders }, body: JSON.stringify({ events }) })
      await r.arrayBuffer()
      lat.push(performance.now() - s)
      statuses[r.status] = (statuses[r.status] ?? 0) + 1
    })
  } else {
    await pool(num('n', scenario === 'failure' ? 1000 : 5000), num('c', scenario === 'failure' ? 8 : 16), async (i) => {
      const s = performance.now()
      const r = await fetch(BASE + '/events', {
        method: 'POST', headers: { 'Content-Type': 'application/json', 'Idempotency-Key': `${tenant}-${i}`, ...keyHeaders }, body: JSON.stringify(order(i)),
      })
      await r.arrayBuffer()
      lat.push(performance.now() - s)
      statuses[r.status] = (statuses[r.status] ?? 0) + 1
    })
  }

  const seconds = (performance.now() - t0) / 1000
  console.log(JSON.stringify({
    scenario, tenant, startedAt, args, wallSeconds: Math.round(seconds * 100) / 100,
    requestsPerSecond: Math.round((lat.length / seconds) * 10) / 10,
    httpStatus: statuses, requestLatencyMs: summary(lat),
  }, null, 2))
}

main().catch((e) => { console.error(e.message); process.exit(1) })
