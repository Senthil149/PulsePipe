import { AlertTriangle, FlaskConical, Globe, Pause, Play, Send, Zap } from 'lucide-react'
import { useMemo, useState } from 'react'
import { Link } from 'react-router'
import { api } from '../api/client'
import type { Destination, SimulatorStatus } from '../api/types'
import { PipelineBoard } from '../components/PipelineBoard'
import { Button, cx, ErrorState, Field, inputClass, PageHeader, Panel, Skeleton, StatusPill } from '../components/ui'
import { useAction } from '../hooks/useAction'
import { useApi } from '../hooks/useApi'
import { useAuth } from '../hooks/AuthContext'
import { useLive } from '../hooks/LiveContext'
import { fmtNumber, fmtTime, humanize, relTime } from '../lib/format'

const modes = ['NETWORK_ERROR', 'TIMEOUT', 'SERVER_ERROR', 'OUTAGE', 'PERMANENT_REJECTION', 'UNKNOWN_ERROR'] as const
const modeHelp: Record<string, string> = {
  NETWORK_ERROR: 'Connection refused — transient, retried with backoff',
  TIMEOUT: 'Destination hangs past the delivery timeout — transient',
  SERVER_ERROR: 'HTTP 503 — transient',
  OUTAGE: 'Every call fails — trips the circuit breaker',
  PERMANENT_REJECTION: 'HTTP 422 — permanent, event is quarantined',
  UNKNOWN_ERROR: 'Unclassified error — limited retries, then dead letter',
}

export function PipelinePage() {
  const { can } = useAuth()
  const sim = useApi<SimulatorStatus>('/simulator', { refreshMs: 5000 })
  const destinations = useApi<Destination[]>('/destinations', { refreshMs: 5000 })
  return (
    <>
      <PageHeader
        title="Live pipeline"
        description="Each dot is a real event. It moves when the backend commits a state change, so what you see is what the database recorded."
      />
      <div className="space-y-5">
        <PipelineBoard />
        <div className="grid gap-5 lg:grid-cols-2">
          {can('OPERATOR') && sim.data?.enabled ? (
            <>
              <GeneratePanel sim={sim.data} onChange={sim.reload} />
              <InjectPanel sim={sim.data} destinations={destinations.data ?? []} onChange={sim.reload} />
            </>
          ) : sim.error ? <div className="lg:col-span-2"><ErrorState error={sim.error} onRetry={sim.reload} /></div> : sim.loading ? (
            <><Skeleton className="h-64" /><Skeleton className="h-64" /></>
          ) : (
            <Panel className="lg:col-span-2" title="Demo controls">
              <p className="text-[13.5px] text-muted">
                {!sim.data?.enabled ? 'The destination simulator is disabled on this instance.' : 'Generating traffic and injecting failures needs the Operator role.'}
              </p>
            </Panel>
          )}
          <div className="lg:col-span-2"><SignalLog /></div>
        </div>
      </div>
    </>
  )
}

function GeneratePanel({ sim, onChange }: { sim: SimulatorStatus; onChange: () => void }) {
  const { busy, run } = useAction()
  const [count, setCount] = useState(25)
  const [invalid, setInvalid] = useState(0)
  const [rate, setRate] = useState(sim.trafficEventsPerSecond || 5)

  return (
    <Panel title="Send demo events" aside={<FlaskConical className="h-4 w-4" aria-hidden />}>
      <p className="mb-4 text-[13px] text-faint">{sim.notice}</p>
      <div className="grid grid-cols-2 gap-3">
        <Field label="How many"><input type="number" min={1} max={2000} className={inputClass} value={count} onChange={(e) => setCount(Number(e.target.value))} /></Field>
        <Field label="Invalid payloads, %"><input type="number" min={0} max={100} className={inputClass} value={invalid} onChange={(e) => setInvalid(Number(e.target.value))} /></Field>
      </div>
      <Button className="mt-3 w-full" variant="primary" icon={<Send className="h-4 w-4" />} busy={busy === 'gen'}
        onClick={() => run('gen', () => api.post('/simulator/generate', { count, invalidPercent: invalid }).then((r) => r.data as { accepted: number; rejected: number }),
          (r) => `Sent ${count}: ${r.accepted} accepted, ${r.rejected} rejected by validation`)}>
        Send {count} events
      </Button>

      <div className="mt-5 border-t border-hairline/70 pt-4">
        <div className="mb-2 flex items-center justify-between text-[13.5px]">
          <span className="text-ink">Continuous traffic</span>
          <span className={sim.trafficEnabled ? 'text-ok' : 'text-faint'}>{sim.trafficEnabled ? `Running at ${sim.trafficEventsPerSecond}/s` : 'Stopped'}</span>
        </div>
        <div className="flex gap-2">
          <input aria-label="Events per second" type="number" min={1} max={200} className={cx(inputClass, 'w-24')} value={rate} onChange={(e) => setRate(Number(e.target.value))} />
          {sim.trafficEnabled ? (
            <Button className="flex-1" icon={<Pause className="h-4 w-4" />} busy={busy === 'traffic'}
              onClick={async () => { await run('traffic', () => api.post('/simulator/traffic', { enabled: false }), () => 'Traffic stopped'); onChange() }}>Stop traffic</Button>
          ) : (
            <Button className="flex-1" icon={<Play className="h-4 w-4" />} busy={busy === 'traffic'}
              onClick={async () => { await run('traffic', () => api.post('/simulator/traffic', { enabled: true, eventsPerSecond: rate }), () => `Traffic started at ${rate}/s`); onChange() }}>Start traffic</Button>
          )}
        </div>
      </div>
    </Panel>
  )
}

function InjectPanel({ sim, destinations, onChange }: { sim: SimulatorStatus; destinations: Destination[]; onChange: () => void }) {
  const { busy, run } = useAction()
  const [dest, setDest] = useState(sim.destinations[0] ?? '')
  const [mode, setMode] = useState<string>('NETWORK_ERROR')
  const [pct, setPct] = useState(100)
  const [secs, setSecs] = useState(60)
  const destByCode = useMemo(() => new Map(destinations.map((d) => [d.code, d])), [destinations])
  const selectedDest = destByCode.get(dest)
  const isWebhook = selectedDest?.mode === 'WEBHOOK'

  return (
    <Panel title="Inject destination failures" aside={selectedDest ? <StatusPill value={selectedDest.mode} /> : <Zap className="h-4 w-4" aria-hidden />}>
      <div className="grid grid-cols-2 gap-3">
        <Field label="Destination">
          <select className={inputClass} value={dest} onChange={(e) => setDest(e.target.value)} aria-label="Destination">
            {sim.destinations.map((d) => {
              const info = destByCode.get(d)
              return (
                <option key={d} value={d}>
                  {d}{info?.mode === 'WEBHOOK' ? ' (Real webhook)' : ''}
                </option>
              )
            })}
          </select>
        </Field>
        <Field label="Failure">
          <select className={inputClass} value={mode} onChange={(e) => setMode(e.target.value)} disabled={isWebhook}>
            {modes.map((m) => <option key={m} value={m}>{humanize(m)}</option>)}
          </select>
        </Field>
        <Field label="Failure rate, %"><input type="number" min={0} max={100} className={inputClass} value={pct} onChange={(e) => setPct(Number(e.target.value))} disabled={isWebhook} /></Field>
        <Field label="For seconds"><input type="number" min={1} max={3600} className={inputClass} value={secs} onChange={(e) => setSecs(Number(e.target.value))} disabled={isWebhook} /></Field>
      </div>
      {isWebhook ? (
        <div role="status" className="mt-3 flex items-start gap-2.5 rounded-xl border border-warn/35 bg-warn/10 p-3 text-[13px]">
          <AlertTriangle className="mt-0.5 h-4 w-4 shrink-0 text-warn" aria-hidden />
          <div className="min-w-0 flex-1 space-y-1">
            <div className="flex flex-wrap items-center gap-2 font-medium text-ink">
              <Globe className="h-3.5 w-3.5 text-cyan" aria-hidden />
              <span>{dest} is a real WEBHOOK destination</span>
            </div>
            <p className="text-muted">
              Simulator failure injection is unavailable for real webhook targets. Faults and status codes come directly from the configured HTTP receiver.{' '}
              <Link className="font-medium text-signal hover:underline" to="/destinations">Manage destination</Link>
            </p>
          </div>
        </div>
      ) : (
        <p className="mt-2 text-[12.5px] text-faint">{modeHelp[mode]}</p>
      )}
      <Button className="mt-3 w-full" variant="danger" icon={<Zap className="h-4 w-4" />} busy={busy === 'inject'} disabled={isWebhook || !dest}
        onClick={async () => {
          if (isWebhook || !dest) return
          await run('inject', () => api.put(`/simulator/injections/${encodeURIComponent(dest)}`, { mode, failureRatePercent: pct, durationSeconds: secs }),
            () => `Injecting ${humanize(mode).toLowerCase()} into ${dest} for ${secs}s`)
          onChange()
        }}>Inject failures</Button>

      <ul className="mt-4 space-y-2">
        {sim.injections.filter((i) => i.mode !== 'NONE').map((i) => (
          <li key={i.destination} className="flex items-center justify-between gap-3 rounded-[10px] border border-bad/25 bg-bad/5 px-3 py-2 text-[13px]">
            <div className="min-w-0">
              <div className="text-ink">{i.destination}: {humanize(i.mode)} at {i.failureRatePercent}%</div>
              <div className="text-[12px] text-faint">{fmtNumber(i.injectedFailures)} injected{i.expiresAt ? ` · ends ${relTime(i.expiresAt)}` : ''}</div>
            </div>
            <Button variant="ghost" busy={busy === `clear-${i.destination}`}
              onClick={async () => { await run(`clear-${i.destination}`, () => api.delete(`/simulator/injections/${encodeURIComponent(i.destination)}`), () => `${i.destination} is healthy again`); onChange() }}>
              Heal
            </Button>
          </li>
        ))}
      </ul>
    </Panel>
  )
}

function SignalLog() {
  const { recent, connected } = useLive()
  return (
    <Panel title="Signal log" aside={<span className={connected ? 'text-ok' : 'text-faint'}>{connected ? `${recent.length} recent` : 'Reconnecting'}</span>} padded={false}>
      <ol className="h-[320px] overflow-y-auto font-mono text-[12px] leading-relaxed" aria-live="off">
        {recent.length === 0 && <li className="px-5 py-4 font-sans text-[13px] text-faint">Signals stream here as soon as anything happens.</li>}
        {recent.slice(0, 120).map((s, i) => (
          <li key={`${s.at}-${i}`} className="flex gap-3 border-b border-hairline/40 px-5 py-1.5">
            <span className="shrink-0 text-faint">{fmtTime(s.at)}</span>
            <span className="shrink-0 text-muted">{s.stage}</span>
            <span className="min-w-0 truncate text-ink">
              {s.eventId ? <Link className="hover:text-signal" to={`/events/${s.eventId}`}>{s.eventId.slice(0, 8)}</Link> : null}
              {s.destination ? <span className="text-faint"> {s.destination}</span> : null}
              {s.detail ? <span className="text-faint"> {s.detail}</span> : null}
            </span>
          </li>
        ))}
      </ol>
    </Panel>
  )
}
