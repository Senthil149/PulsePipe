import { LayoutGroup, motion, useReducedMotion } from 'framer-motion'
import { useEffect, useRef, useState } from 'react'
import { useNavigate } from 'react-router'
import type { Overview, PipelineSignal } from '../api/types'
import { useLive } from '../hooks/LiveContext'
import { cx } from './ui'

type Stage = 'INGESTED' | 'VALIDATED' | 'QUEUED' | 'PROCESSING' | 'PROCESSED' | 'RETRY_SCHEDULED' | 'DEAD_LETTER' | 'QUARANTINED'
interface Tracked { id: string; type: string; stage: Stage; recovered: boolean; at: number }

const happy: { key: Stage; label: string; note: string }[] = [
  { key: 'INGESTED', label: 'Ingested', note: 'Accepted by the API' },
  { key: 'VALIDATED', label: 'Validated', note: 'Schema and size checks' },
  { key: 'QUEUED', label: 'Queued', note: 'Stored, waiting for a worker' },
  { key: 'PROCESSING', label: 'Processing', note: 'Delivering to destination' },
  { key: 'PROCESSED', label: 'Processed', note: 'Delivered successfully' },
]
const failure: { key: Stage; label: string; note: string; col: string }[] = [
  { key: 'RETRY_SCHEDULED', label: 'Retry scheduled', note: 'Transient failure, backing off', col: 'lg:col-start-3' },
  { key: 'DEAD_LETTER', label: 'Dead letter', note: 'Retries exhausted or unknown error', col: 'lg:col-start-4' },
  { key: 'QUARANTINED', label: 'Quarantined', note: 'Permanent failure, never retried', col: 'lg:col-start-5' },
]

const TERMINAL: Stage[] = ['PROCESSED', 'DEAD_LETTER', 'QUARANTINED']
const MAX_DOTS = 18

function mapStage(s: PipelineSignal): Stage | null {
  switch (s.stage) {
    case 'INGESTED': return 'INGESTED'
    case 'REPLAY_QUEUED': return 'QUEUED'
    case 'PROCESSING': return 'PROCESSING'
    case 'PROCESSED': case 'RECOVERED': return 'PROCESSED'
    case 'RETRY_SCHEDULED': return 'RETRY_SCHEDULED'
    case 'DEAD_LETTER': case 'FAILED': return 'DEAD_LETTER'
    case 'QUARANTINED': return 'QUARANTINED'
    default: return null
  }
}

function dbCount(stage: Stage, m: Overview | null): number | null {
  if (!m) return null
  switch (stage) {
    case 'INGESTED': case 'VALIDATED': return m.total
    case 'QUEUED': return m.pending
    case 'PROCESSING': return m.processing
    case 'PROCESSED': return m.processed
    case 'RETRY_SCHEDULED': return m.retryScheduled
    case 'DEAD_LETTER': return m.deadLetter + m.failed
    case 'QUARANTINED': return m.quarantined
  }
}

const dotTone: Record<Stage, string> = {
  INGESTED: 'bg-signal', VALIDATED: 'bg-signal', QUEUED: 'bg-signal', PROCESSING: 'bg-cyan', PROCESSED: 'bg-ok',
  RETRY_SCHEDULED: 'bg-warn', DEAD_LETTER: 'bg-bad', QUARANTINED: 'bg-quarantine',
}

/**
 * Visualises real pipeline signals from the server. A dot is an actual event; it moves only when the
 * backend reports a state change for it. Ingested → validated → queued happen synchronously inside the
 * ingest transaction, so those three hops are replayed quickly in order.
 */
export function PipelineBoard() {
  const { subscribe, metrics } = useLive()
  const reduce = useReducedMotion()
  const [tracked, setTracked] = useState<Map<string, Tracked>>(new Map())
  const queue = useRef<PipelineSignal[]>([])
  const navigate = useNavigate()

  useEffect(() => subscribe((s) => { if (s.eventId) queue.current.push(s) }), [subscribe])

  useEffect(() => {
    const timers: number[] = []
    const advance = (id: string, from: Stage, to: Stage) =>
      setTracked((prev) => {
        const t = prev.get(id)
        if (!t || t.stage !== from) return prev
        const next = new Map(prev)
        next.set(id, { ...t, stage: to, at: Date.now() })
        return next
      })

    const flush = setInterval(() => {
      const now = Date.now()
      const batch = queue.current.splice(0, queue.current.length)
      setTracked((prev) => {
        const next = new Map(prev)
        for (const s of batch) {
          const stage = mapStage(s)
          if (!stage || !s.eventId) continue
          const existing = next.get(s.eventId)
          next.set(s.eventId, {
            id: s.eventId, type: s.eventType ?? existing?.type ?? '', stage, at: now,
            recovered: s.stage === 'RECOVERED' || !!existing?.recovered,
          })
          if (stage === 'INGESTED' && !reduce) {
            const id = s.eventId
            timers.push(window.setTimeout(() => advance(id, 'INGESTED', 'VALIDATED'), 160))
            timers.push(window.setTimeout(() => advance(id, 'VALIDATED', 'QUEUED'), 320))
          } else if (stage === 'INGESTED') {
            next.set(s.eventId, { ...next.get(s.eventId)!, stage: 'QUEUED' })
          }
        }
        // Drop settled events after a few seconds and cap memory.
        for (const [id, t] of next) {
          if (TERMINAL.includes(t.stage) && now - t.at > 4500) next.delete(id)
        }
        if (next.size > 400) {
          const sorted = [...next.values()].sort((a, b) => a.at - b.at)
          sorted.slice(0, next.size - 400).forEach((t) => next.delete(t.id))
        }
        return batch.length || next.size !== prev.size ? next : prev
      })
    }, 120)
    return () => { clearInterval(flush); timers.forEach(clearTimeout) }
  }, [reduce])

  const byStage = (stage: Stage) => [...tracked.values()].filter((t) => t.stage === stage).sort((a, b) => b.at - a.at)

  const node = (stage: Stage, label: string, note: string, variant: 'happy' | 'failure') => {
    const items = byStage(stage)
    const count = dbCount(stage, metrics)
    return (
      <div className={cx('relative flex min-h-[148px] flex-col rounded-[var(--radius-panel)] border p-4',
        variant === 'happy' ? 'border-hairline bg-panel/80' : 'border-dashed border-hairline bg-deep/70')}>
        <div className="flex items-baseline justify-between gap-2">
          <h3 className="text-[14px] font-medium text-ink">{label}</h3>
          <span className="tabular text-[13px] text-muted" title="Events in this state in the database (Ingested and Validated show all stored events)">{count === null ? '—' : count.toLocaleString()}</span>
        </div>
        <p className="mt-0.5 text-[12px] text-faint">{note}</p>
        <div className="mt-3 flex flex-1 flex-wrap content-start gap-1.5" aria-label={`${items.length} recent events in ${label}`}>
          {items.slice(0, MAX_DOTS).map((t) => (
            <motion.button
              key={t.id} layoutId={reduce ? undefined : `dot-${t.id}`}
              initial={reduce ? false : { scale: 0.3, opacity: 0 }} animate={{ scale: 1, opacity: 1 }}
              transition={{ type: 'spring', stiffness: 420, damping: 34 }}
              onClick={() => navigate(`/events/${t.id}`)}
              title={`${t.type} ${t.id.slice(0, 8)}${t.recovered ? ' (recovered after failure)' : ''}`}
              className={cx('h-3 w-3 rounded-full', dotTone[t.stage], t.recovered && 'ring-2 ring-cyan ring-offset-2 ring-offset-panel')}
            />
          ))}
          {items.length > MAX_DOTS && <span className="text-[12px] text-faint">+{items.length - MAX_DOTS}</span>}
        </div>
      </div>
    )
  }

  return (
    <LayoutGroup>
      <div className="space-y-3">
        <div className="grid grid-cols-1 gap-3 sm:grid-cols-2 lg:grid-cols-5">
          {happy.map((s) => <div key={s.key}>{node(s.key, s.label, s.note, 'happy')}</div>)}
        </div>
        <div className="hidden grid-cols-5 lg:grid" aria-hidden>
          <div className="col-start-4 flex justify-center"><span className="h-5 w-px bg-gradient-to-b from-hairline to-bad/50" /></div>
        </div>
        <div className="grid grid-cols-1 gap-3 sm:grid-cols-2 lg:grid-cols-5">
          {failure.map((s) => <div key={s.key} className={s.col}>{node(s.key, s.label, s.note, 'failure')}</div>)}
        </div>
      </div>
    </LayoutGroup>
  )
}
