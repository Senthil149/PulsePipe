import {
  Activity, AlertTriangle, Check, CheckCircle2, Clock, Copy, Edit3, Globe, KeyRound, Lock, Plus,
  Power, RefreshCw, Search, ShieldAlert, ShieldCheck, Trash2, Webhook, XCircle,
} from 'lucide-react'
import { useMemo, useState } from 'react'
import { api, toApiError } from '../api/client'
import type {
  ApiError, Destination, DestinationMode, DestinationSecretResponse, RotateSecretResponse, WebhookTestResponse,
} from '../api/types'
import { useToast } from '../components/Toast'
import {
  Button, cx, EmptyState, ErrorState, Field, inputClass, Modal, PageHeader, Panel, Skeleton, StatusPill,
} from '../components/ui'
import { useAction } from '../hooks/useAction'
import { useApi } from '../hooks/useApi'
import { useAuth } from '../hooks/AuthContext'
import { fmtDateTime, fmtNumber, relTime } from '../lib/format'

const CODE_REGEX = /^[a-z0-9][a-z0-9_-]{1,62}$/
const HEADER_NAME_REGEX = /^[A-Za-z0-9!#$%&'*+.^_`|~-]+$/
const BLOCKED_HEADERS = new Set([
  'authorization', 'proxy-authorization', 'cookie', 'set-cookie', 'www-authenticate', 'proxy-authenticate',
  'x-api-key', 'api-key', 'apikey', 'x-auth-token', 'auth-token', 'x-csrf-token', 'x-xsrf-token',
  'x-secret', 'x-secret-key', 'x-access-token', 'host', 'content-type', 'content-length', 'connection',
  'keep-alive', 'te', 'trailer', 'transfer-encoding', 'upgrade', 'user-agent', 'idempotency-key',
  'forwarded', 'via',
])
const CREDENTIAL_FRAGMENTS = ['secret', 'password', 'passwd', 'credential', 'token', 'apikey', 'api-key', 'authorization']

interface HeaderRow { id: number; key: string; value: string }

interface SecretRevealState {
  destinationCode: string
  destinationName: string
  signingSecret: string
  warning: string
  rotated: boolean
  previousSecretExpiresAt: string | null
}

function validateForm(fields: {
  isEdit: boolean
  code: string
  name: string
  mode: DestinationMode
  endpointUrl: string
  timeoutMs: number
  headers: HeaderRow[]
}): string[] {
  const errors: string[] = []
  if (!fields.isEdit && !CODE_REGEX.test(fields.code.trim())) {
    errors.push('Destination code must be 2–63 lowercase alphanumeric characters, "-" or "_".')
  }
  if (!fields.name.trim()) {
    errors.push('Destination name is required.')
  }
  if (!Number.isFinite(fields.timeoutMs) || fields.timeoutMs < 500 || fields.timeoutMs > 15000) {
    errors.push('Timeout must be between 500 ms and 15,000 ms.')
  }
  const url = fields.endpointUrl.trim()
  if (fields.mode === 'WEBHOOK') {
    if (!url) {
      errors.push('WEBHOOK destinations require an HTTPS endpoint URL.')
    } else {
      try {
        const parsed = new URL(url)
        if (parsed.protocol !== 'https:' && parsed.protocol !== 'http:') {
          errors.push('Endpoint URL must use https:// (or http:// only when local dev targets are explicitly enabled).')
        }
        if (parsed.username || parsed.password) {
          errors.push('Endpoint URL must not contain embedded user credentials.')
        }
        if (parsed.hash) {
          errors.push('Endpoint URL must not contain a URL fragment (#).')
        }
      } catch {
        errors.push('Endpoint URL is not a valid URL.')
      }
    }
  }
  const seenKeys = new Set<string>()
  for (const row of fields.headers) {
    const k = row.key.trim()
    const v = row.value.trim()
    if (!k && !v) continue
    if (!k) {
      errors.push('Custom header name cannot be blank when a value is provided.')
      continue
    }
    if (!HEADER_NAME_REGEX.test(k)) {
      errors.push(`Header "${k}" contains invalid characters.`)
    }
    const lower = k.toLowerCase()
    if (seenKeys.has(lower)) {
      errors.push(`Duplicate custom header "${k}".`)
    }
    seenKeys.add(lower)
    if (
      BLOCKED_HEADERS.has(lower) ||
      lower.startsWith('x-pulsepipe-') ||
      lower.startsWith('x-forwarded-') ||
      CREDENTIAL_FRAGMENTS.some((f) => lower.includes(f))
    ) {
      errors.push(`Header "${k}" is restricted; custom headers may only contain non-secret metadata.`)
    }
    if (/[\r\n]/.test(row.key) || /[\r\n]/.test(row.value)) {
      errors.push(`Header "${k}" must not contain line breaks or control characters.`)
    }
  }
  return errors
}

export function DestinationsPage() {
  const { can } = useAuth()
  const isAdmin = can('ADMIN')
  const res = useApi<Destination[]>('/destinations')
  const { busy, run } = useAction()
  const toast = useToast()

  const [search, setSearch] = useState('')
  const [modeFilter, setModeFilter] = useState<'ALL' | DestinationMode>('ALL')
  const [statusFilter, setStatusFilter] = useState<'ALL' | 'ENABLED' | 'DISABLED'>('ALL')

  const [editorOpen, setEditorOpen] = useState(false)
  const [editing, setEditing] = useState<Destination | null>(null)
  const [code, setCode] = useState('')
  const [name, setName] = useState('')
  const [mode, setMode] = useState<DestinationMode>('WEBHOOK')
  const [endpointUrl, setEndpointUrl] = useState('')
  const [timeoutMs, setTimeoutMs] = useState(5000)
  const [enabled, setEnabled] = useState(true)
  const [headers, setHeaders] = useState<HeaderRow[]>([])
  const [formServerError, setFormServerError] = useState<ApiError | null>(null)
  const [formTouched, setFormTouched] = useState(false)

  const [secretModal, setSecretModal] = useState<SecretRevealState | null>(null)
  const [secretCopied, setSecretCopied] = useState(false)
  const [confirmDiscardSecret, setConfirmDiscardSecret] = useState(false)

  const [rotateTarget, setRotateTarget] = useState<Destination | null>(null)
  const [testResults, setTestResults] = useState<Record<string, WebhookTestResponse>>({})

  const items = res.data ?? []
  const filtered = useMemo(() => {
    const q = search.trim().toLowerCase()
    return items.filter((d) => {
      if (modeFilter !== 'ALL' && d.mode !== modeFilter) return false
      if (statusFilter === 'ENABLED' && !d.enabled) return false
      if (statusFilter === 'DISABLED' && d.enabled) return false
      if (!q) return true
      return (
        d.code.toLowerCase().includes(q) ||
        d.name.toLowerCase().includes(q) ||
        (d.endpointUrl ?? '').toLowerCase().includes(q)
      )
    })
  }, [items, search, modeFilter, statusFilter])

  const stats = useMemo(() => ({
    total: items.length,
    webhooks: items.filter((d) => d.mode === 'WEBHOOK').length,
    simulated: items.filter((d) => d.mode === 'SIMULATED').length,
    enabled: items.filter((d) => d.enabled).length,
  }), [items])

  const validationErrors = useMemo(() => validateForm({
    isEdit: !!editing,
    code,
    name,
    mode,
    endpointUrl,
    timeoutMs,
    headers,
  }), [editing, code, name, mode, endpointUrl, timeoutMs, headers])

  function openCreate() {
    setEditing(null)
    setCode('')
    setName('')
    setMode('WEBHOOK')
    setEndpointUrl('')
    setTimeoutMs(5000)
    setEnabled(true)
    setHeaders([])
    setFormServerError(null)
    setFormTouched(false)
    setEditorOpen(true)
  }

  function openEdit(d: Destination) {
    setEditing(d)
    setCode(d.code)
    setName(d.name)
    setMode(d.mode)
    setEndpointUrl(d.endpointUrl ?? '')
    setTimeoutMs(d.timeoutMs)
    setEnabled(d.enabled)
    const rows = Object.entries(d.customHeaders ?? {}).map(([k, v], i) => ({ id: i + 1, key: k, value: v }))
    setHeaders(rows)
    setFormServerError(null)
    setFormTouched(false)
    setEditorOpen(true)
  }

  function openSecretReveal(next: SecretRevealState) {
    setSecretCopied(false)
    setConfirmDiscardSecret(false)
    setSecretModal(next)
  }

  function attemptCloseSecretModal() {
    if (!secretModal) return
    if (!secretCopied && !confirmDiscardSecret) {
      setConfirmDiscardSecret(true)
      return
    }
    setSecretModal(null)
    setSecretCopied(false)
    setConfirmDiscardSecret(false)
  }

  async function submitForm() {
    setFormTouched(true)
    setFormServerError(null)
    if (validationErrors.length > 0) return

    const customHeaders: Record<string, string> = {}
    for (const row of headers) {
      const k = row.key.trim()
      if (k) customHeaders[k] = row.value.trim()
    }

    try {
      let response: DestinationSecretResponse
      if (editing) {
        response = await api.put<DestinationSecretResponse>(
          `/destinations/${encodeURIComponent(editing.code)}`,
          {
            name: name.trim(),
            mode,
            endpointUrl: mode === 'WEBHOOK' ? endpointUrl.trim() : (endpointUrl.trim() || null),
            timeoutMs,
            customHeaders,
            enabled,
          },
        ).then((r) => r.data)
        toast('ok', `${response.destination.name} updated`)
      } else {
        response = await api.post<DestinationSecretResponse>(
          '/destinations',
          {
            code: code.trim(),
            name: name.trim(),
            mode,
            endpointUrl: mode === 'WEBHOOK' ? endpointUrl.trim() : (endpointUrl.trim() || null),
            timeoutMs,
            customHeaders,
            enabled,
          },
        ).then((r) => r.data)
        toast('ok', `${response.destination.name} created`)
      }
      setEditorOpen(false)
      await res.reload()
      if (response.signingSecret) {
        openSecretReveal({
          destinationCode: response.destination.code,
          destinationName: response.destination.name,
          signingSecret: response.signingSecret,
          warning: response.warning ?? 'Store this signing secret now; it will not be shown again.',
          rotated: false,
          previousSecretExpiresAt: null,
        })
      }
    } catch (e) {
      const err = toApiError(e)
      setFormServerError(err)
      toast('error', err.message)
    }
  }

  async function toggleEnabled(d: Destination) {
    const updated = await run(
      `toggle-${d.code}`,
      () => api.put<DestinationSecretResponse>(`/destinations/${encodeURIComponent(d.code)}`, {
        name: d.name,
        mode: d.mode,
        endpointUrl: d.endpointUrl,
        timeoutMs: d.timeoutMs,
        customHeaders: d.customHeaders ?? {},
        enabled: !d.enabled,
      }).then((r) => r.data),
      (r) => `${r.destination.name} ${r.destination.enabled ? 'enabled' : 'disabled'}`,
    )
    if (updated) {
      await res.reload()
      if (updated.signingSecret) {
        openSecretReveal({
          destinationCode: updated.destination.code,
          destinationName: updated.destination.name,
          signingSecret: updated.signingSecret,
          warning: updated.warning ?? 'Store this signing secret now; it will not be shown again.',
          rotated: false,
          previousSecretExpiresAt: null,
        })
      }
    }
  }

  async function confirmRotateSecret() {
    if (!rotateTarget) return
    const target = rotateTarget
    const result = await run(
      `rotate-${target.code}`,
      () => api.post<RotateSecretResponse>(`/destinations/${encodeURIComponent(target.code)}/rotate-secret`).then((r) => r.data),
      () => `Signing secret rotated for ${target.code}`,
    )
    if (result) {
      setRotateTarget(null)
      await res.reload()
      openSecretReveal({
        destinationCode: result.destination.code,
        destinationName: result.destination.name,
        signingSecret: result.signingSecret,
        warning: result.warning ?? 'Store this signing secret now; it will not be shown again.',
        rotated: true,
        previousSecretExpiresAt: result.previousSecretExpiresAt,
      })
    }
  }

  async function runWebhookTest(d: Destination) {
    const result = await run(
      `test-${d.code}`,
      () => api.post<WebhookTestResponse>(`/destinations/${encodeURIComponent(d.code)}/test`).then((r) => r.data),
      (r) => r.reachable
        ? `${d.code} reachable (HTTP ${r.statusCode ?? '—'} in ${r.durationMs}ms)`
        : `${d.code} test failed (${r.statusCode ? `HTTP ${r.statusCode}` : 'unreachable'})`,
    )
    if (result) {
      setTestResults((prev) => ({ ...prev, [d.code]: result }))
    }
  }

  return (
    <>
      <PageHeader
        title="Destinations"
        description="Configure simulated services and HMAC-signed HTTPS webhook targets. Signing secrets are encrypted at rest and never exposed after creation."
        actions={
          <div className="flex flex-wrap items-center gap-2">
            <Button variant="secondary" icon={<RefreshCw className="h-4 w-4" />} onClick={res.reload} busy={res.loading && !!res.data}>
              Refresh
            </Button>
            {isAdmin && (
              <Button variant="primary" icon={<Plus className="h-4 w-4" />} onClick={openCreate}>
                Add destination
              </Button>
            )}
          </div>
        }
      />

      {!isAdmin && (
        <div className="mb-5 flex items-center gap-2.5 rounded-[var(--radius-panel)] border border-hairline bg-panel/70 px-4 py-3 text-[13.5px] text-muted">
          <Lock className="h-4 w-4 shrink-0 text-faint" aria-hidden />
          <span>Read-only view. Only administrators can create, edit, rotate secrets, or send webhook test pings.</span>
        </div>
      )}

      {/* Summary KPI strip */}
      <div className="mb-5 grid grid-cols-2 gap-3 sm:grid-cols-4">
        {[
          { label: 'Total destinations', value: stats.total, accent: 'from-signal/25 to-violet/10' },
          { label: 'Real webhooks', value: stats.webhooks, accent: 'from-cyan/25 to-signal/10' },
          { label: 'Simulated', value: stats.simulated, accent: 'from-violet/25 to-signal/10' },
          { label: 'Enabled', value: stats.enabled, accent: 'from-ok/25 to-cyan/10' },
        ].map((card) => (
          <div key={card.label} className="relative overflow-hidden rounded-[var(--radius-panel)] border border-hairline bg-panel/80 px-4 py-3.5">
            <div className={cx('pointer-events-none absolute inset-x-0 top-0 h-[2px] bg-gradient-to-r', card.accent)} />
            <div className="text-[12.5px] text-muted">{card.label}</div>
            <div className="mt-1 text-[24px] font-semibold leading-none tracking-[-0.02em] text-ink tabular">
              {res.data ? fmtNumber(card.value) : '—'}
            </div>
          </div>
        ))}
      </div>

      {/* Search & filter controls */}
      <Panel className="mb-5">
        <div className="flex flex-col gap-3 md:flex-row md:items-center md:justify-between">
          <div className="relative flex-1">
            <Search className="pointer-events-none absolute left-3 top-1/2 h-4 w-4 -translate-y-1/2 text-faint" aria-hidden />
            <input
              type="search"
              aria-label="Search destinations"
              placeholder="Search by name, code, or endpoint URL…"
              className={cx(inputClass, 'pl-9')}
              value={search}
              onChange={(e) => setSearch(e.target.value)}
            />
          </div>
          <div className="flex flex-wrap items-center gap-2">
            <select
              aria-label="Filter by mode"
              className={cx(inputClass, 'w-auto min-w-[140px]')}
              value={modeFilter}
              onChange={(e) => setModeFilter(e.target.value as 'ALL' | DestinationMode)}
            >
              <option value="ALL">All modes</option>
              <option value="WEBHOOK">Webhook</option>
              <option value="SIMULATED">Simulated</option>
            </select>
            <select
              aria-label="Filter by status"
              className={cx(inputClass, 'w-auto min-w-[140px]')}
              value={statusFilter}
              onChange={(e) => setStatusFilter(e.target.value as 'ALL' | 'ENABLED' | 'DISABLED')}
            >
              <option value="ALL">All statuses</option>
              <option value="ENABLED">Enabled</option>
              <option value="DISABLED">Disabled</option>
            </select>
          </div>
        </div>
      </Panel>

      {/* Main list */}
      {res.error ? (
        <ErrorState error={res.error} onRetry={res.reload} />
      ) : !res.data ? (
        <div className="grid gap-4 lg:grid-cols-2">
          <Skeleton className="h-56 rounded-[var(--radius-panel)]" />
          <Skeleton className="h-56 rounded-[var(--radius-panel)]" />
          <Skeleton className="h-56 rounded-[var(--radius-panel)]" />
          <Skeleton className="h-56 rounded-[var(--radius-panel)]" />
        </div>
      ) : items.length === 0 ? (
        <Panel padded={false}>
          <EmptyState
            icon={<Webhook className="h-5 w-5" />}
            title="No destinations configured"
            action={isAdmin ? <Button variant="primary" icon={<Plus className="h-4 w-4" />} onClick={openCreate}>Create first destination</Button> : undefined}
          >
            Add a simulated service or signed HTTPS webhook destination to start routing events.
          </EmptyState>
        </Panel>
      ) : filtered.length === 0 ? (
        <Panel padded={false}>
          <EmptyState
            icon={<Search className="h-5 w-5" />}
            title="No destinations match your filters"
            action={
              <Button variant="secondary" onClick={() => { setSearch(''); setModeFilter('ALL'); setStatusFilter('ALL') }}>
                Reset filters
              </Button>
            }
          >
            Try adjusting your search query, mode filter, or status filter.
          </EmptyState>
        </Panel>
      ) : (
        <div className="grid gap-4 lg:grid-cols-2">
          {filtered.map((d) => {
            const testOutcome = testResults[d.code]
            const customHeaderKeys = Object.keys(d.customHeaders ?? {})
            return (
              <article
                key={d.code}
                className={cx(
                  'relative flex flex-col justify-between overflow-hidden rounded-[var(--radius-panel)] border border-hairline bg-panel/85 p-5 transition-colors hover:border-signal/35',
                  !d.enabled && 'opacity-75',
                )}
              >
                <div
                  className={cx(
                    'pointer-events-none absolute inset-x-0 top-0 h-[2px] bg-gradient-to-r',
                    d.mode === 'WEBHOOK' ? 'from-cyan via-signal to-violet' : 'from-violet/70 to-signal/40',
                  )}
                />

                <div>
                  {/* Title + badges */}
                  <div className="flex flex-wrap items-start justify-between gap-3">
                    <div className="min-w-0">
                      <div className="flex flex-wrap items-center gap-2">
                        <h3 className="text-[16px] font-semibold text-ink">{d.name}</h3>
                        <StatusPill value={d.mode} />
                        <span
                          className={cx(
                            'inline-flex items-center gap-1 rounded-full px-2 py-0.5 text-[12px] font-medium',
                            d.enabled ? 'bg-ok/12 text-ok' : 'bg-bad/12 text-bad',
                          )}
                        >
                          <span className={cx('h-1.5 w-1.5 rounded-full', d.enabled ? 'bg-ok' : 'bg-bad')} aria-hidden />
                          {d.enabled ? 'Enabled' : 'Disabled'}
                        </span>
                      </div>
                      <div className="mt-1 font-mono text-[12.5px] text-faint">{d.code}</div>
                    </div>

                    <div className="flex items-center gap-1.5 text-[12.5px] text-muted tabular">
                      <Clock className="h-3.5 w-3.5 text-faint" aria-hidden />
                      {d.timeoutMs} ms
                    </div>
                  </div>

                  {/* Details grid */}
                  <dl className="mt-4 space-y-2.5 rounded-xl border border-hairline/60 bg-deep/70 p-3.5 text-[13px]">
                    <div className="flex flex-col gap-0.5 sm:flex-row sm:items-center sm:justify-between sm:gap-3">
                      <dt className="shrink-0 text-faint">Endpoint</dt>
                      <dd className="min-w-0 truncate font-mono text-[12.5px] text-ink" title={d.endpointUrl ?? undefined}>
                        {d.mode === 'WEBHOOK'
                          ? (d.endpointUrl ?? 'Not configured')
                          : 'Simulated in-process target'}
                      </dd>
                    </div>

                    <div className="flex flex-wrap items-center justify-between gap-2">
                      <dt className="text-faint">Signing secret</dt>
                      <dd className="flex flex-wrap items-center gap-2">
                        {d.mode === 'SIMULATED' ? (
                          <span className="text-muted">Not used in simulated mode</span>
                        ) : d.hasSecret ? (
                          <>
                            <span className="inline-flex items-center gap-1 text-ok">
                              <ShieldCheck className="h-3.5 w-3.5" aria-hidden />
                              Configured
                            </span>
                            {d.secretPrefix && (
                              <code className="rounded bg-raised px-1.5 py-0.5 font-mono text-[12px] text-muted">
                                {d.secretPrefix}••••
                              </code>
                            )}
                            {d.hasPreviousSecret && d.previousSecretExpiresAt && (
                              <span
                                className="rounded-full bg-warn/12 px-2 py-0.5 text-[11.5px] text-warn"
                                title={`Previous secret active until ${fmtDateTime(d.previousSecretExpiresAt)}`}
                              >
                                Rotating · prev expires {relTime(d.previousSecretExpiresAt)}
                              </span>
                            )}
                          </>
                        ) : (
                          <span className="inline-flex items-center gap-1 text-warn">
                            <ShieldAlert className="h-3.5 w-3.5" aria-hidden />
                            Missing secret
                          </span>
                        )}
                      </dd>
                    </div>

                    {customHeaderKeys.length > 0 && (
                      <div className="flex flex-wrap items-center justify-between gap-2">
                        <dt className="text-faint">Metadata headers</dt>
                        <dd className="flex flex-wrap gap-1.5">
                          {customHeaderKeys.map((k) => (
                            <span key={k} className="rounded-md border border-hairline bg-panel px-1.5 py-0.5 font-mono text-[11.5px] text-muted">
                              {k}
                            </span>
                          ))}
                        </dd>
                      </div>
                    )}

                    <div className="flex flex-wrap items-center justify-between gap-2">
                      <dt className="text-faint">Last updated</dt>
                      <dd className="text-muted">
                        {d.updatedAt ? fmtDateTime(d.updatedAt) : '—'}
                        {d.updatedBy ? <span className="text-faint"> · {d.updatedBy}</span> : null}
                      </dd>
                    </div>
                  </dl>

                  {/* Last Webhook Test outcome (connectivity check only) */}
                  {testOutcome && (
                    <div
                      role="status"
                      className={cx(
                        'mt-3 rounded-xl border p-3 text-[12.5px]',
                        testOutcome.reachable
                          ? 'border-ok/30 bg-ok/8'
                          : 'border-bad/30 bg-bad/8',
                      )}
                    >
                      <div className="flex flex-wrap items-center justify-between gap-2">
                        <span className={cx('inline-flex items-center gap-1.5 font-medium', testOutcome.reachable ? 'text-ok' : 'text-bad')}>
                          {testOutcome.reachable ? <CheckCircle2 className="h-4 w-4" aria-hidden /> : <XCircle className="h-4 w-4" aria-hidden />}
                          {testOutcome.reachable ? 'Reachable' : 'Unreachable'}
                        </span>
                        <span className="font-mono text-muted tabular">
                          {testOutcome.statusCode !== null ? `HTTP ${testOutcome.statusCode}` : 'No HTTP response'} · {testOutcome.durationMs} ms
                        </span>
                      </div>
                      {testOutcome.detail && (
                        <p className="mt-1 break-words text-ink">{testOutcome.detail}</p>
                      )}
                      <p className="mt-1.5 text-[11.5px] text-faint">
                        Connectivity check (PULSEPIPE_TEST) only — no business event created and circuit-breaker health unchanged.
                      </p>
                    </div>
                  )}
                </div>

                {/* Admin actions */}
                {isAdmin && (
                  <div className="mt-4 flex flex-wrap items-center gap-2 border-t border-hairline/60 pt-3.5">
                    <Button variant="secondary" icon={<Edit3 className="h-3.5 w-3.5" />} onClick={() => openEdit(d)}>
                      Edit
                    </Button>
                    <Button
                      variant="ghost"
                      icon={<Power className="h-3.5 w-3.5" />}
                      busy={busy === `toggle-${d.code}`}
                      onClick={() => toggleEnabled(d)}
                    >
                      {d.enabled ? 'Disable' : 'Enable'}
                    </Button>
                    {d.mode === 'WEBHOOK' && (
                      <>
                        <Button
                          variant="secondary"
                          icon={<Activity className="h-3.5 w-3.5" />}
                          busy={busy === `test-${d.code}`}
                          onClick={() => runWebhookTest(d)}
                        >
                          Test webhook
                        </Button>
                        <Button
                          variant="ghost"
                          icon={<KeyRound className="h-3.5 w-3.5" />}
                          busy={busy === `rotate-${d.code}`}
                          onClick={() => setRotateTarget(d)}
                        >
                          Rotate secret
                        </Button>
                      </>
                    )}
                  </div>
                )}
              </article>
            )
          })}
        </div>
      )}

      {/* Create / Edit modal */}
      <Modal
        open={editorOpen}
        onClose={() => setEditorOpen(false)}
        title={editing ? `Edit ${editing.name}` : 'Add destination'}
        footer={
          <>
            <Button variant="ghost" onClick={() => setEditorOpen(false)}>Cancel</Button>
            <Button
              variant="primary"
              onClick={submitForm}
            >
              {editing ? 'Save changes' : 'Create destination'}
            </Button>
          </>
        }
      >
        <div className="max-h-[70vh] space-y-3.5 overflow-y-auto pr-1">
          {formServerError && (
            <ErrorState error={formServerError} />
          )}
          {formTouched && validationErrors.length > 0 && (
            <div role="alert" className="rounded-xl border border-bad/35 bg-bad/10 p-3 text-[13px] text-ink">
              <div className="font-medium text-bad">Please fix the following before saving:</div>
              <ul className="mt-1 list-disc pl-5 text-muted">
                {validationErrors.map((err) => <li key={err}>{err}</li>)}
              </ul>
            </div>
          )}

          <div className="grid gap-3 sm:grid-cols-2">
            <Field
              label="Destination name"
              hint="Human-readable label shown in dashboards"
            >
              <input
                aria-label="Destination name"
                className={inputClass}
                value={name}
                maxLength={100}
                onChange={(e) => setName(e.target.value)}
                placeholder="Billing Webhook"
              />
            </Field>
            <Field
              label="Destination code"
              hint={editing ? 'Code cannot be changed once created' : '2–63 lowercase letters, digits, "-" or "_"'}
            >
              <input
                aria-label="Destination code"
                className={cx(inputClass, 'font-mono text-[13px]', editing && 'opacity-60')}
                value={code}
                disabled={!!editing}
                maxLength={63}
                onChange={(e) => setCode(e.target.value.toLowerCase())}
                placeholder="billing-webhook"
              />
            </Field>
          </div>

          <div className="grid gap-3 sm:grid-cols-2">
            <Field label="Delivery mode">
              <select
                aria-label="Delivery mode"
                className={inputClass}
                value={mode}
                onChange={(e) => setMode(e.target.value as DestinationMode)}
              >
                <option value="WEBHOOK">WEBHOOK (HTTPS signed delivery)</option>
                <option value="SIMULATED">SIMULATED (In-process demo target)</option>
              </select>
            </Field>
            <Field label="Timeout (ms)" hint="500 to 15,000 ms">
              <input
                aria-label="Timeout (ms)"
                type="number"
                min={500}
                max={15000}
                className={inputClass}
                value={timeoutMs}
                onChange={(e) => setTimeoutMs(Number(e.target.value))}
              />
            </Field>
          </div>

          {mode === 'WEBHOOK' ? (
            <Field
              label="Endpoint URL"
              hint="HTTPS required in production. Private, loopback, link-local, metadata IPs, and URL credentials are blocked."
            >
              <div className="relative">
                <Globe className="pointer-events-none absolute left-3 top-1/2 h-4 w-4 -translate-y-1/2 text-faint" aria-hidden />
                <input
                  aria-label="Endpoint URL"
                  type="url"
                  className={cx(inputClass, 'pl-9 font-mono text-[13px]')}
                  value={endpointUrl}
                  maxLength={2048}
                  onChange={(e) => setEndpointUrl(e.target.value)}
                  placeholder="https://hooks.example.com/pulsepipe"
                />
              </div>
            </Field>
          ) : (
            <div className="rounded-xl border border-hairline/70 bg-deep/60 px-3.5 py-2.5 text-[12.5px] text-muted">
              Simulated destinations run inside PulsePipe without an external endpoint URL or signing secret.
            </div>
          )}

          <label className="flex items-center gap-2.5 rounded-xl border border-hairline/70 bg-deep/50 px-3.5 py-2.5 text-[13.5px] text-ink">
            <input
              type="checkbox"
              checked={enabled}
              onChange={(e) => setEnabled(e.target.checked)}
              className="h-4 w-4 rounded border-hairline accent-signal"
            />
            <span>Destination enabled for outbound event delivery</span>
          </label>

          {/* Optional non-secret custom headers */}
          <div className="rounded-xl border border-hairline/70 bg-deep/50 p-3.5">
            <div className="flex items-center justify-between gap-2">
              <div>
                <div className="text-[13px] font-medium text-ink">Custom metadata headers (optional)</div>
                <p className="text-[11.5px] text-faint">
                  Non-secret metadata only. Never enter passwords, API keys, tokens, Authorization, Cookie, Host, or X-PulsePipe-* headers.
                </p>
              </div>
              <Button
                type="button"
                variant="secondary"
                icon={<Plus className="h-3.5 w-3.5" />}
                onClick={() => setHeaders((prev) => [...prev, { id: Date.now() + prev.length, key: '', value: '' }])}
              >
                Add header
              </Button>
            </div>
            {headers.length > 0 && (
              <div className="mt-3 space-y-2">
                {headers.map((h) => (
                  <div key={h.id} className="flex items-center gap-2">
                    <input
                      aria-label="Header name"
                      placeholder="X-Tenant-Env"
                      className={cx(inputClass, 'font-mono text-[12.5px]')}
                      value={h.key}
                      onChange={(e) => setHeaders((prev) => prev.map((r) => r.id === h.id ? { ...r, key: e.target.value } : r))}
                    />
                    <input
                      aria-label="Header value"
                      placeholder="staging"
                      className={cx(inputClass, 'font-mono text-[12.5px]')}
                      value={h.value}
                      onChange={(e) => setHeaders((prev) => prev.map((r) => r.id === h.id ? { ...r, value: e.target.value } : r))}
                    />
                    <button
                      type="button"
                      aria-label="Remove header"
                      className="rounded-lg p-2 text-muted hover:bg-raised hover:text-bad"
                      onClick={() => setHeaders((prev) => prev.filter((r) => r.id !== h.id))}
                    >
                      <Trash2 className="h-4 w-4" />
                    </button>
                  </div>
                ))}
              </div>
            )}
          </div>
        </div>
      </Modal>

      {/* One-time signing secret reveal modal */}
      <Modal
        open={!!secretModal}
        onClose={attemptCloseSecretModal}
        title={secretModal?.rotated ? `New signing secret for ${secretModal.destinationName}` : `Copy signing secret for ${secretModal?.destinationName ?? ''}`}
        footer={
          confirmDiscardSecret && !secretCopied ? (
            <>
              <Button variant="secondary" onClick={() => setConfirmDiscardSecret(false)}>
                Go back and copy
              </Button>
              <Button variant="danger" onClick={attemptCloseSecretModal}>
                Close without copying
              </Button>
            </>
          ) : (
            <Button variant="primary" onClick={attemptCloseSecretModal}>
              {secretCopied ? 'Done' : 'Close'}
            </Button>
          )
        }
      >
        {secretModal && (
          <div className="space-y-3">
            <div className="flex items-start gap-2.5 rounded-xl border border-warn/35 bg-warn/10 p-3 text-[13px] text-ink">
              <AlertTriangle className="mt-0.5 h-4 w-4 shrink-0 text-warn" aria-hidden />
              <div>
                <p className="font-medium text-warn">{secretModal.warning}</p>
                <p className="mt-1 text-muted">
                  PulsePipe encrypts this key with AES-256-GCM and will never display it again after this dialog closes.
                </p>
              </div>
            </div>

            {secretModal.rotated && (
              <div className="rounded-xl border border-cyan/30 bg-cyan/8 p-3 text-[12.5px] text-muted">
                Dual-signature rotation active: outbound requests include both the new signature and the previous signature until{' '}
                <span className="font-medium text-ink">
                  {secretModal.previousSecretExpiresAt ? fmtDateTime(secretModal.previousSecretExpiresAt) : 'the grace period ends'}
                </span>
                .
              </div>
            )}

            <div className="flex items-center gap-2">
              <code
                data-testid="one-time-signing-secret"
                className="min-w-0 flex-1 break-all rounded-[10px] border border-hairline bg-deep p-3 font-mono text-[12.5px] text-ink"
              >
                {secretModal.signingSecret}
              </code>
              <Button
                variant={secretCopied ? 'secondary' : 'primary'}
                icon={secretCopied ? <Check className="h-4 w-4 text-ok" /> : <Copy className="h-4 w-4" />}
                onClick={async () => {
                  try {
                    await navigator.clipboard?.writeText(secretModal.signingSecret)
                    setSecretCopied(true)
                    setConfirmDiscardSecret(false)
                    toast('ok', 'Signing secret copied to clipboard')
                  } catch {
                    toast('error', 'Clipboard unavailable; copy the secret manually before closing')
                  }
                }}
              >
                {secretCopied ? 'Copied' : 'Copy secret'}
              </Button>
            </div>

            {confirmDiscardSecret && !secretCopied && (
              <div role="alert" className="rounded-xl border border-bad/35 bg-bad/10 p-3 text-[12.5px] text-ink">
                You have not clicked <strong>Copy secret</strong> yet. If you close now, you will need to rotate the secret to generate a new one.
              </div>
            )}
          </div>
        )}
      </Modal>

      {/* Rotate secret confirmation modal */}
      <Modal
        open={!!rotateTarget}
        onClose={() => setRotateTarget(null)}
        title={`Rotate secret for ${rotateTarget?.name ?? ''}`}
        footer={
          <>
            <Button variant="ghost" onClick={() => setRotateTarget(null)}>Cancel</Button>
            <Button
              variant="primary"
              busy={rotateTarget ? busy === `rotate-${rotateTarget.code}` : false}
              icon={<KeyRound className="h-4 w-4" />}
              onClick={confirmRotateSecret}
            >
              Rotate signing secret
            </Button>
          </>
        }
      >
        <div className="space-y-3 text-[13.5px]">
          <p>
            Rotating generates a brand-new HMAC-SHA256 signing secret for <code className="font-mono text-ink">{rotateTarget?.code}</code>.
          </p>
          <p>
            To prevent delivery downtime, the previous secret remains temporarily active during the configured grace period (default 24 hours). Both signatures are sent in <code className="font-mono text-ink">X-PulsePipe-Signature</code> until that window expires, covering pending retries and DLQ replays.
          </p>
          <p className="text-faint">
            The previous plaintext secret is never shown again.
          </p>
        </div>
      </Modal>
    </>
  )
}
