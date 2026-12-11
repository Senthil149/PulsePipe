import assert from 'node:assert/strict'
import crypto from 'node:crypto'
import test from 'node:test'
import { createWebhookReceiver, verifyPulsePipeSignature } from './local-webhook-receiver.mjs'

function sign(secret, timestamp, eventId, rawBody) {
  const signedBytes = Buffer.concat([
    Buffer.from(`${timestamp}.${eventId}.`, 'utf8'),
    Buffer.isBuffer(rawBody) ? rawBody : Buffer.from(rawBody, 'utf8'),
  ])
  return crypto.createHmac('sha256', Buffer.from(secret, 'utf8')).update(signedBytes).digest('hex')
}

async function sendSignedWebhook(url, { secret, eventId = 'evt-1', eventType = 'ORDER_CREATED', idempotencyKey = eventId, body = '{"hello":"world"}', timestamp = Math.floor(Date.now() / 1000), sigOverride = null }) {
  const sig = sigOverride ?? `t=${timestamp},v1=${sign(secret, timestamp, eventId, body)}`
  return fetch(url, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      'X-PulsePipe-Event-Id': eventId,
      'X-PulsePipe-Event-Type': eventType,
      'X-PulsePipe-Delivery-Attempt': '1',
      'X-PulsePipe-Timestamp': String(timestamp),
      'X-PulsePipe-Signature': sig,
      'Idempotency-Key': idempotencyKey,
    },
    body,
  })
}

test('accepts valid HMAC, rejects invalid HMAC, and rejects expired timestamps', async () => {
  const logs = []
  const secret = 'whsec_local_receiver_test_key'
  const receiver = createWebhookReceiver({
    host: '127.0.0.1',
    port: 0,
    secrets: [secret],
    toleranceSeconds: 300,
    logger: (line) => logs.push(line),
  })
  const { host, port } = await receiver.start()
  const url = `http://${host}:${port}/webhook`

  try {
    // 1. Valid HMAC
    const ok = await sendSignedWebhook(url, { secret, eventId: 'evt-valid' })
    assert.equal(ok.status, 200)
    const okJson = await ok.json()
    assert.equal(okJson.accepted, true)
    assert.equal(okJson.deduplicated, false)

    // 2. Invalid HMAC
    const bad = await sendSignedWebhook(url, { secret: 'wrong-secret', eventId: 'evt-bad' })
    assert.equal(bad.status, 401)
    assert.equal((await bad.json()).error, 'signature_mismatch')

    // 3. Expired timestamp
    const oldTs = Math.floor(Date.now() / 1000) - 900
    const expired = await sendSignedWebhook(url, { secret, eventId: 'evt-old', timestamp: oldTs })
    assert.equal(expired.status, 401)
    assert.equal((await expired.json()).error, 'expired_timestamp')

    // Verify logs never expose secret
    assert.equal(logs.join('\n').includes(secret), false)
  } finally {
    await receiver.stop()
  }
})

test('deduplicates repeated Idempotency-Key deliveries after 2xx acceptance', async () => {
  const secret = 'whsec_dedup_key'
  const receiver = createWebhookReceiver({
    host: '127.0.0.1',
    port: 0,
    secrets: [secret],
    logger: () => {},
  })
  const { host, port } = await receiver.start()
  const url = `http://${host}:${port}/webhook`

  try {
    const first = await sendSignedWebhook(url, { secret, eventId: 'evt-1', idempotencyKey: 'idem-1' })
    assert.equal(first.status, 200)
    assert.equal((await first.json()).deduplicated, false)

    const second = await sendSignedWebhook(url, { secret, eventId: 'evt-1', idempotencyKey: 'idem-1' })
    assert.equal(second.status, 200)
    assert.equal((await second.json()).deduplicated, true)
  } finally {
    await receiver.stop()
  }
})

test('supports all HTTP test response modes (200, 400, 422, 429, 500, 503) and rotation dual-secrets', async () => {
  const newSecret = 'whsec_new_secret'
  const oldSecret = 'whsec_old_secret'
  const receiver = createWebhookReceiver({
    host: '127.0.0.1',
    port: 0,
    secrets: [newSecret, oldSecret],
    logger: () => {},
  })
  const { host, port } = await receiver.start()
  const url = `http://${host}:${port}/webhook`

  try {
    for (const mode of [400, 422, 429, 500, 503, 200]) {
      receiver.setMode(mode)
      const resp = await sendSignedWebhook(url, {
        secret: oldSecret,
        eventId: `evt-mode-${mode}`,
      })
      assert.equal(resp.status, mode)
    }

    // Dual-signature header where v1 carries both new and old signatures
    const ts = Math.floor(Date.now() / 1000)
    const body = '{"rotated":true}'
    const dualSig = `t=${ts},v1=${sign('unknown', ts, 'evt-dual', body)},v1=${sign(oldSecret, ts, 'evt-dual', body)}`
    const dual = await sendSignedWebhook(url, {
      secret: newSecret,
      eventId: 'evt-dual',
      body,
      timestamp: ts,
      sigOverride: dualSig,
    })
    assert.equal(dual.status, 200)
  } finally {
    await receiver.stop()
  }
})

test('rejects oversized request bodies with HTTP 413', async () => {
  const secret = 'whsec_size_limit'
  const receiver = createWebhookReceiver({
    host: '127.0.0.1',
    port: 0,
    secrets: [secret],
    maxBodyBytes: 128,
    logger: () => {},
  })
  const { host, port } = await receiver.start()
  const url = `http://${host}:${port}/webhook`

  try {
    const bigBody = JSON.stringify({ data: 'x'.repeat(512) })
    const resp = await sendSignedWebhook(url, {
      secret,
      eventId: 'evt-big',
      body: bigBody,
    })
    assert.equal(resp.status, 413)
    const json = await resp.json()
    assert.equal(json.error, 'payload_too_large')
  } finally {
    await receiver.stop()
  }
})

test('verifyPulsePipeSignature validates exact UTF-8 bytes', () => {
  const secret = 'whsec_utf8'
  const ts = 1_700_000_000
  const body = Buffer.from('{"note":"café ✓"}', 'utf8')
  const sig = `t=${ts},v1=${sign(secret, ts, 'evt-utf8', body)}`
  const res = verifyPulsePipeSignature({
    signatureHeader: sig,
    eventId: 'evt-utf8',
    rawBody: body,
    secrets: [secret],
    nowSeconds: () => ts + 10,
  })
  assert.equal(res.valid, true)
})
