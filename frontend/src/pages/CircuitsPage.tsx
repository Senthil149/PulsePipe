import { motion, useReducedMotion } from 'framer-motion'
import { Power } from 'lucide-react'
import { useEffect, useState } from 'react'
import { api } from '../api/client'
import type { Circuit } from '../api/types'
import { Button, cx, ErrorState, PageHeader, Panel, Skeleton, StatusPill } from '../components/ui'
import { useAction } from '../hooks/useAction'
import { useApi } from '../hooks/useApi'
import { useAuth } from '../hooks/AuthContext'
import { useLive } from '../hooks/LiveContext'
import { fmtDateTime, relTime } from '../lib/format'

const states: Circuit['state'][] = ['CLOSED', 'OPEN', 'HALF_OPEN']
const stateCopy: Record<Circuit['state'], string> = {
  CLOSED: 'Deliveries flow normally',
  OPEN: 'Deliveries paused, events wait in place',
  HALF_OPEN: 'Letting a few probe deliveries through',
}

export function CircuitsPage() {
  const res = useApi<Circuit[]>('/circuits', { refreshMs: 2000 })
  const { subscribe } = useLive()
  // refetch immediately when the backend reports a transition
  useEffect(() => subscribe((s) => { if (s.stage === 'CIRCUIT') void res.reload() }), [subscribe, res.reload])

  return (
    <>
      <PageHeader title="Circuit breakers"
        description="One breaker per destination, stored in PostgreSQL so every worker sees the same state. A rolling failure-rate window opens it once minimum samples are reached; after the cool-off, probe deliveries decide whether it closes." />
      {res.error ? <ErrorState error={res.error} onRetry={res.reload} /> : !res.data ? (
        <div className="grid gap-5 lg:grid-cols-2">{Array.from({ length: 4 }).map((_, i) => <Skeleton key={i} className="h-56" />)}</div>
      ) : (
        <div className="grid gap-5 lg:grid-cols-2">
          {[...res.data].sort((a, b) => Number(a.state === 'CLOSED') - Number(b.state === 'CLOSED') || a.destination.localeCompare(b.destination)).map((c) => <CircuitCard key={c.destination} c={c} onChange={res.reload} />)}
        </div>
      )}
    </>
  )
}

function CircuitCard({ c, onChange }: { c: Circuit; onChange: () => void }) {
  const { can } = useAuth()
  const { busy, run } = useAction()
  const reduce = useReducedMotion()
  const [now, setNow] = useState(Date.now())
  useEffect(() => { const t = setInterval(() => setNow(Date.now()), 500); return () => clearInterval(t) }, [])
  const remaining = c.state === 'OPEN' && c.retryAt ? Math.max(0, new Date(c.retryAt).getTime() - now) : null
  const rate = c.failureRatePercent ?? 0
  const threshold = Math.max(1, c.failureRateThresholdPercent ?? 50)
  const failPct = Math.min(1, rate / threshold)
  const minMet = (c.windowCalls ?? 0) >= (c.minimumCalls ?? 1)

  return (
    <Panel title={c.destination} aside={<StatusPill value={c.state} />}>
      {/* the three states as a track; the marker slides to the current one */}
      <div className="relative mb-5 grid grid-cols-3 rounded-[10px] border border-hairline bg-deep p-1 text-center text-[12.5px]" role="img" aria-label={`State ${c.state}`}>
        {states.map((s) => (
          <div key={s} className={cx('relative z-10 py-1.5', s === c.state ? 'text-ink' : 'text-faint')}>{s === 'HALF_OPEN' ? 'Half-open' : s === 'OPEN' ? 'Open' : 'Closed'}</div>
        ))}
        <motion.div className={cx('absolute inset-y-1 w-[calc((100%-0.5rem)/3)] rounded-[8px]',
          c.state === 'CLOSED' ? 'bg-ok/18' : c.state === 'OPEN' ? 'bg-bad/20' : 'bg-warn/18')}
          initial={false} animate={{ left: `calc(0.25rem + ${states.indexOf(c.state)} * (100% - 0.5rem) / 3)` }}
          transition={reduce ? { duration: 0 } : { type: 'spring', stiffness: 260, damping: 28 }} />
      </div>
      <p className="mb-4 text-[13.5px] text-muted">{stateCopy[c.state]}{c.lastTransitionReason ? `. ${c.lastTransitionReason}` : ''}</p>

      <dl className="grid grid-cols-2 gap-x-6 gap-y-3 text-[13px]">
        <div>
          <dt className="text-faint">Failure rate</dt>
          <dd className="tabular mt-0.5 text-ink">{rate.toFixed(1)}% <span className="text-faint">/ {threshold}% threshold</span></dd>
          <div className="mt-1.5 h-1 rounded-full bg-deep"><div className={cx('h-full rounded-full transition-[width]', minMet && failPct >= 1 ? 'bg-bad' : failPct > 0.6 ? 'bg-warn' : 'bg-ok')} style={{ width: `${failPct * 100}%` }} /></div>
        </div>
        <div>
          <dt className="text-faint">{c.state === 'OPEN' ? 'Probing in' : c.state === 'HALF_OPEN' ? 'Probes' : 'Times opened'}</dt>
          <dd className="tabular mt-0.5 text-ink">
            {c.state === 'OPEN' ? (remaining === null ? '—' : `${(remaining / 1000).toFixed(1)} s`)
              : c.state === 'HALF_OPEN' ? `${c.halfOpenSuccesses} succeeded, ${c.halfOpenInFlight} in flight` : c.openCount}
          </dd>
        </div>
        <div>
          <dt className="text-faint">Rolling window</dt>
          <dd className="tabular mt-0.5 text-ink">{c.windowFailures ?? 0} failed / {c.windowCalls ?? 0} sampled <span className="text-faint">(min {c.minimumCalls ?? 15} of {c.windowSize ?? 20})</span></dd>
        </div>
        <div><dt className="text-faint">Events waiting</dt><dd className="tabular mt-0.5 text-ink">{c.waitingEvents}</dd></div>
        <div><dt className="text-faint">Last change</dt><dd className="mt-0.5 text-ink" title={fmtDateTime(c.lastTransitionAt)}>{relTime(c.lastTransitionAt)}</dd></div>
      </dl>

      {can('ADMIN') && c.state !== 'CLOSED' && (
        <div className="mt-5 flex items-center justify-between gap-3 border-t border-hairline/70 pt-4">
          <p className="text-[12.5px] text-faint">Closing by hand skips the probes and is audited. Use it when you know the destination is back.</p>
          <Button icon={<Power className="h-4 w-4" />} busy={busy === 'close'}
            onClick={async () => { await run('close', () => api.post(`/circuits/${encodeURIComponent(c.destination)}/close`), () => `${c.destination} circuit closed`); onChange() }}>
            Force close
          </Button>
        </div>
      )}
    </Panel>
  )
}
