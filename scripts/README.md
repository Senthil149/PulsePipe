# Local Webhook Receiver (Development & E2E Testing Only)

`scripts/local-webhook-receiver.mjs` is a zero-dependency Node.js HTTP webhook receiver for validating PulsePipe's signed `WEBHOOK` delivery locally.

## Start the Receiver

```powershell
$env:PULSEPIPE_WEBHOOK_SECRET = "<paste one-time signing secret from PulsePipe>"
node scripts/local-webhook-receiver.mjs
```

Default listen address: `http://127.0.0.1:9000/webhook`.

## Required PulsePipe Development Flag

By default, PulsePipe blocks non-HTTPS URLs and all loopback/private IP addresses to protect against SSRF.

To test against `http://127.0.0.1:9000/webhook` locally, start the backend with:

```powershell
$env:PULSEPIPE_WEBHOOK_ALLOW_LOCAL_TARGETS = "true"
$env:PULSEPIPE_WEBHOOK_MASTER_KEY = "<base64-encoded-32-byte-key>"
```

**Security warning:** Never enable `PULSEPIPE_WEBHOOK_ALLOW_LOCAL_TARGETS=true` in production. Production destinations must use `https://` endpoints on public hosts.

## Supported Environment Variables

- `HOST` (default `127.0.0.1`)
- `PORT` (default `9000`)
- `PULSEPIPE_WEBHOOK_SECRET`: current HMAC-SHA256 signing secret
- `PULSEPIPE_WEBHOOK_PREV_SECRET`: optional previous signing secret for rotation grace-window verification
- `WEBHOOK_TEST_MODE`: `200` (default), `400`, `422`, `429`, `500`, or `503`
- `WEBHOOK_DELAY_MS`: artificial response delay in milliseconds (default `0`)
- `WEBHOOK_MAX_BODY_BYTES`: maximum accepted payload size in bytes (default `1048576`)
- `WEBHOOK_TOLERANCE_SECONDS`: signature timestamp tolerance in seconds (default `300`)

## Runtime Mode Switching (Loopback Testing)

You can switch status mode or active rotation secrets without restarting:

```powershell
Invoke-RestMethod -Method Post -Uri http://127.0.0.1:9000/_control -ContentType "application/json" -Body '{"mode":503}'
Invoke-RestMethod -Method Post -Uri http://127.0.0.1:9000/_control -ContentType "application/json" -Body '{"mode":200}'
```

## Run Receiver Unit Tests

```powershell
node --test scripts/local-webhook-receiver.test.mjs
```
