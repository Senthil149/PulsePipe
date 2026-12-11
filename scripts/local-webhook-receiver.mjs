#!/usr/bin/env node
/**
 * PulsePipe Local Webhook Receiver (development and E2E testing only)
 *
 * Uses Node.js built-in modules only (no npm dependencies).
 *
 * Usage (PowerShell):
 *   $env:PULSEPIPE_WEBHOOK_SECRET = "<paste one-time signing secret from PulsePipe>"
 *   node scripts/local-webhook-receiver.mjs
 *
 * Optional environment variables:
 *   HOST                           Bind host (default: 127.0.0.1)
 *   PORT                           Bind port (default: 9000)
 *   PULSEPIPE_WEBHOOK_SECRET       Primary active HMAC-SHA256 signing secret (required for verification)
 *   PULSEPIPE_WEBHOOK_PREV_SECRET  Optional previous secret during secret rotation grace testing
 *   WEBHOOK_TEST_MODE              Response status code: 200 (default), 400, 422, 429, 500, or 503
 *   WEBHOOK_DELAY_MS               Artificial response delay in milliseconds (default: 0)
 *   WEBHOOK_MAX_BODY_BYTES         Max request payload bytes (default: 1048576 / 1 MiB)
 *   WEBHOOK_TOLERANCE_SECONDS      Max signature timestamp drift in seconds (default: 300)
 *
 * Runtime mode switching (loopback testing convenience):
 *   POST http://127.0.0.1:9000/_control  with JSON {"mode": 503, "delayMs": 0}
 *   PUT  http://127.0.0.1:9000/_control  with JSON {"secrets": ["<new>", "<old>"]}
 *
 * SECURITY NOTICE:
 *   Delivering webhooks to http://127.0.0.1:9000/webhook requires starting PulsePipe
 *   with PULSEPIPE_WEBHOOK_ALLOW_LOCAL_TARGETS=true. Keep that flag false in production
 *   so outbound deliveries always enforce HTTPS and block loopback/private targets.
 *   Never commit real signing secrets or paste customer data into local test tools.
 */

import http from 'node:http'
import crypto from 'node:crypto'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

export const SUPPORTED_MODES = new Set([200, 400, 422, 429, 500, 503])
const DEFAULT_MAX_BODY_BYTES = 1024 * 1024
const DEFAULT_TOLERANCE_SECONDS = 300
const MAX_TRACKED_KEYS = 10_000

/**
 * Verifies X-PulsePipe-Signature against exact raw UTF-8 request bytes.
 * Header format: t=<unixSeconds>,v1=<hex>[,v1=<previousHex>]
 * Canonical signing input: "<timestamp>.<eventId>.<rawBody>"
 */
export function verifyPulsePipeSignature({
  signatureHeader,
  eventId,
  rawBody,
  secrets,
  nowSeconds = () => Math.floor(Date.now() / 1000),
  toleranceSeconds = DEFAULT_TOLERANCE_SECONDS,
}) {
  if (!signatureHeader || typeof signatureHeader !== 'string' || !eventId || typeof eventId !== 'string') {
    return { valid: false, reason: 'missing_signature_or_event_id' }
  }

  const activeSecrets = (Array.isArray(secrets) ? secrets : [secrets])
    .filter((s) => typeof s === 'string' && s.trim().length > 0)
  if (activeSecrets.length === 0) {
    return { valid: false, reason: 'no_configured_secret' }
  }

  let timestamp = null
  const candidateHexSigs = []
  for (const part of signatureHeader.split(',')) {
    const trimmed = part.trim()
    if (trimmed.startsWith('t=')) {
      const parsed = Number(trimmed.slice(2))
      if (!Number.isInteger(parsed) || parsed < 0) {
        return { valid: false, reason: 'invalid_timestamp' }
      }
      timestamp = parsed
    } else if (trimmed.startsWith('v1=')) {
      const hex = trimmed.slice(3).trim().toLowerCase()
      if (/^[0-9a-f]{64}$/.test(hex)) {
        candidateHexSigs.push(hex)
      }
    }
  }

  if (timestamp === null || candidateHexSigs.length === 0) {
    return { valid: false, reason: 'malformed_signature_header' }
  }

  const drift = Math.abs(nowSeconds() - timestamp)
  if (drift > toleranceSeconds) {
    return { valid: false, reason: 'expired_timestamp', driftSeconds: drift }
  }

  const bodyBuf = Buffer.isBuffer(rawBody) ? rawBody : Buffer.from(rawBody ?? '', 'utf8')
  const prefixBuf = Buffer.from(`${timestamp}.${eventId}.`, 'utf8')
  const signedBytes = Buffer.concat([prefixBuf, bodyBuf])

  for (const secret of activeSecrets) {
    const expectedBuf = crypto.createHmac('sha256', Buffer.from(secret, 'utf8')).update(signedBytes).digest()
    for (const candidateHex of candidateHexSigs) {
      const candidateBuf = Buffer.from(candidateHex, 'hex')
      if (candidateBuf.length === expectedBuf.length && crypto.timingSafeEqual(candidateBuf, expectedBuf)) {
        return { valid: true, timestamp }
      }
    }
  }

  return { valid: false, reason: 'signature_mismatch' }
}

function readBoundedBody(req, maxBytes) {
  return new Promise((resolve, reject) => {
    const declaredLength = req.headers['content-length'] ? Number(req.headers['content-length']) : null
    if (declaredLength !== null && Number.isFinite(declaredLength) && declaredLength > maxBytes) {
      const err = new Error(`Payload exceeds ${maxBytes} byte limit`)
      err.code = 'PAYLOAD_TOO_LARGE'
      req.pause()
      reject(err)
      return
    }

    const chunks = []
    let total = 0
    let done = false

    req.on('data', (chunk) => {
      if (done) return
      total += chunk.length
      if (total > maxBytes) {
        done = true
        const err = new Error(`Payload exceeds ${maxBytes} byte limit`)
        err.code = 'PAYLOAD_TOO_LARGE'
        req.pause()
        reject(err)
        return
      }
      chunks.push(chunk)
    })

    req.on('end', () => {
      if (!done) {
        done = true
        resolve(Buffer.concat(chunks))
      }
    })

    req.on('error', (err) => {
      if (!done) {
        done = true
        reject(err)
      }
    })
  })
}

function sendJson(res, statusCode, payload, closeAfter = false) {
  const body = Buffer.from(JSON.stringify(payload), 'utf8')
  const headers = {
    'Content-Type': 'application/json; charset=utf-8',
    'Content-Length': body.length,
    'Cache-Control': 'no-store',
  }
  if (closeAfter) {
    headers.Connection = 'close'
  }
  res.writeHead(statusCode, headers)
  res.end(body, () => {
    if (closeAfter && res.socket) {
      res.socket.end()
    }
  })
}

export function createWebhookReceiver(options = {}) {
  const host = options.host ?? '127.0.0.1'
  const port = options.port ?? 9000
  const maxBodyBytes = options.maxBodyBytes ?? DEFAULT_MAX_BODY_BYTES
  const toleranceSeconds = options.toleranceSeconds ?? DEFAULT_TOLERANCE_SECONDS
  const nowSeconds = options.nowSeconds ?? (() => Math.floor(Date.now() / 1000))
  const log = options.logger ?? console.log

  let currentMode = SUPPORTED_MODES.has(Number(options.mode ?? 200)) ? Number(options.mode ?? 200) : 200
  let delayMs = Math.max(0, Number(options.delayMs ?? 0) || 0)
  let secrets = (Array.isArray(options.secrets) ? options.secrets : [options.secret])
    .filter((s) => typeof s === 'string' && s.trim().length > 0)

  const seenIdempotencyKeys = new Map()
  const deliveries = []

  function rememberKey(key, record) {
    if (!key) return
    if (seenIdempotencyKeys.size >= MAX_TRACKED_KEYS) {
      const oldest = seenIdempotencyKeys.keys().next().value
      if (oldest !== undefined) seenIdempotencyKeys.delete(oldest)
    }
    seenIdempotencyKeys.set(key, record)
  }

  const server = http.createServer(async (req, res) => {
    const reqUrl = new URL(req.url ?? '/', `http://${req.headers.host ?? '127.0.0.1'}`)

    if (req.method === 'GET' && reqUrl.pathname === '/health') {
      sendJson(res, 200, {
        status: 'ok',
        mode: currentMode,
        delayMs,
        secretsConfigured: secrets.length,
        deliveriesRecorded: deliveries.length,
        dedupKeysTracked: seenIdempotencyKeys.size,
      })
      return
    }

    if ((req.method === 'POST' || req.method === 'PUT') && reqUrl.pathname === '/_control') {
      try {
        const raw = await readBoundedBody(req, 16_384)
        const ctrl = JSON.parse(raw.toString('utf8') || '{}')
        if (ctrl.mode !== undefined) {
          const nextMode = Number(ctrl.mode)
          if (!SUPPORTED_MODES.has(nextMode)) {
            sendJson(res, 400, { error: 'unsupported_mode', supportedModes: [...SUPPORTED_MODES] })
            return
          }
          currentMode = nextMode
        }
        if (ctrl.delayMs !== undefined) {
          delayMs = Math.max(0, Number(ctrl.delayMs) || 0)
        }
        if (Array.isArray(ctrl.secrets)) {
          secrets = ctrl.secrets.filter((s) => typeof s === 'string' && s.trim().length > 0)
        }
        if (ctrl.clearSeen === true) {
          seenIdempotencyKeys.clear()
        }
        sendJson(res, 200, { mode: currentMode, delayMs, secretsConfigured: secrets.length })
      } catch {
        sendJson(res, 400, { error: 'invalid_control_payload' })
      }
      return
    }

    if (req.method !== 'POST' || reqUrl.pathname !== '/webhook') {
      sendJson(res, 404, { error: 'not_found' })
      return
    }

    let rawBody
    try {
      rawBody = await readBoundedBody(req, maxBodyBytes)
    } catch (err) {
      if (err?.code === 'PAYLOAD_TOO_LARGE') {
        log(`[webhook] rejected oversized payload (> ${maxBodyBytes} bytes) -> HTTP 413`)
        if (!res.headersSent) {
          sendJson(res, 413, { accepted: false, error: 'payload_too_large', maxBodyBytes }, true)
        }
        return
      }
      sendJson(res, 400, { accepted: false, error: 'read_failed' })
      return
    }

    const sigHeader = req.headers['x-pulsepipe-signature']
    const eventId = String(req.headers['x-pulsepipe-event-id'] ?? '')
    const eventType = String(req.headers['x-pulsepipe-event-type'] ?? '')
    const attempt = String(req.headers['x-pulsepipe-delivery-attempt'] ?? '')
    const idempotencyKey = String(req.headers['idempotency-key'] ?? eventId)

    const verification = verifyPulsePipeSignature({
      signatureHeader: typeof sigHeader === 'string' ? sigHeader : '',
      eventId,
      rawBody,
      secrets,
      nowSeconds,
      toleranceSeconds,
    })

    if (!verification.valid) {
      log(`[webhook] rejected eventId=${eventId || 'unknown'} type=${eventType || 'unknown'} reason=${verification.reason} -> HTTP 401`)
      sendJson(res, 401, { accepted: false, error: verification.reason })
      return
    }

    const queryMode = reqUrl.searchParams.get('mode')
    const parsedQueryMode = queryMode ? Number(queryMode) : null
    const effectiveMode = parsedQueryMode && SUPPORTED_MODES.has(parsedQueryMode) ? parsedQueryMode : currentMode

    if (delayMs > 0) {
      await new Promise((r) => setTimeout(r, delayMs))
    }

    const isTestPing = eventType === 'PULSEPIPE_TEST'
    if (effectiveMode >= 200 && effectiveMode < 300 && !isTestPing && idempotencyKey && seenIdempotencyKeys.has(idempotencyKey)) {
      const prior = seenIdempotencyKeys.get(idempotencyKey)
      deliveries.push({
        receivedAt: new Date().toISOString(),
        eventId,
        eventType,
        attempt,
        idempotencyKey,
        status: 200,
        deduplicated: true,
        bodyBytes: rawBody.length,
      })
      log(`[webhook] duplicate eventId=${eventId} type=${eventType} idempotencyKey=${idempotencyKey} -> HTTP 200 (deduplicated)`)
      sendJson(res, 200, {
        accepted: true,
        deduplicated: true,
        firstReceivedAt: prior.receivedAt,
        eventId,
      })
      return
    }

    const record = {
      receivedAt: new Date().toISOString(),
      eventId,
      eventType,
      attempt,
      idempotencyKey,
      status: effectiveMode,
      deduplicated: false,
      bodyBytes: rawBody.length,
    }
    deliveries.push(record)

    if (effectiveMode >= 200 && effectiveMode < 300 && !isTestPing) {
      rememberKey(idempotencyKey, record)
    }

    // Never log signing secrets, signature headers, or full sensitive payloads.
    log(`[webhook] eventId=${eventId} type=${eventType} attempt=${attempt || '-'} idempotencyKey=${idempotencyKey || '-'} bytes=${rawBody.length} -> HTTP ${effectiveMode}`)
    sendJson(res, effectiveMode, {
      accepted: effectiveMode >= 200 && effectiveMode < 300,
      deduplicated: false,
      status: effectiveMode,
      eventId,
      eventType,
    })
  })

  return {
    server,
    setMode(mode) {
      const next = Number(mode)
      if (!SUPPORTED_MODES.has(next)) {
        throw new Error(`Unsupported mode: ${mode}`)
      }
      currentMode = next
    },
    setDelayMs(ms) {
      delayMs = Math.max(0, Number(ms) || 0)
    },
    setSecrets(nextSecrets) {
      secrets = nextSecrets.filter((s) => typeof s === 'string' && s.trim().length > 0)
    },
    getDeliveries() {
      return [...deliveries]
    },
    start() {
      return new Promise((resolve) => {
        server.listen(port, host, () => {
          const addr = server.address()
          resolve({ host, port: typeof addr === 'object' && addr ? addr.port : port })
        })
      })
    },
    stop() {
      return new Promise((resolve, reject) => {
        server.close((err) => (err ? reject(err) : resolve()))
      })
    },
  }
}

const isCli = process.argv[1] && path.resolve(process.argv[1]) === path.resolve(fileURLToPath(import.meta.url))
if (isCli) {
  if (process.argv.includes('--help') || process.argv.includes('-h')) {
    console.log(
      'PulsePipe Local Webhook Receiver\n' +
      'Env vars: PULSEPIPE_WEBHOOK_SECRET, PULSEPIPE_WEBHOOK_PREV_SECRET, HOST (127.0.0.1), PORT (9000),\n' +
      '          WEBHOOK_TEST_MODE (200|400|422|429|500|503), WEBHOOK_DELAY_MS (0), WEBHOOK_MAX_BODY_BYTES (1048576)\n' +
      'Security: Requires PULSEPIPE_WEBHOOK_ALLOW_LOCAL_TARGETS=true in PulsePipe (local dev only; never in production).',
    )
    process.exit(0)
  }

  const secretList = [
    process.env.PULSEPIPE_WEBHOOK_SECRET ?? '',
    process.env.PULSEPIPE_WEBHOOK_PREV_SECRET ?? '',
  ].filter(Boolean)

  if (secretList.length === 0) {
    console.error('Error: Set PULSEPIPE_WEBHOOK_SECRET before starting the local webhook receiver.')
    process.exit(1)
  }

  const receiver = createWebhookReceiver({
    host: process.env.HOST ?? '127.0.0.1',
    port: Number(process.env.PORT ?? 9000),
    secrets: secretList,
    mode: Number(process.env.WEBHOOK_TEST_MODE ?? 200),
    delayMs: Number(process.env.WEBHOOK_DELAY_MS ?? 0),
    maxBodyBytes: Number(process.env.WEBHOOK_MAX_BODY_BYTES ?? DEFAULT_MAX_BODY_BYTES),
    toleranceSeconds: Number(process.env.WEBHOOK_TOLERANCE_SECONDS ?? DEFAULT_TOLERANCE_SECONDS),
  })

  receiver.start().then(({ host, port }) => {
    console.log(`PulsePipe local webhook receiver listening on http://${host}:${port}/webhook`)
    console.log('Security notice: Local HTTP targets require PULSEPIPE_WEBHOOK_ALLOW_LOCAL_TARGETS=true (local dev only, never production).')
  })

  const shutdown = () => {
    receiver.stop().then(() => process.exit(0))
  }
  process.on('SIGINT', shutdown)
  process.on('SIGTERM', shutdown)
}
