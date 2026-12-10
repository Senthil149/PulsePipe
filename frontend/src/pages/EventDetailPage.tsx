import { motion, useReducedMotion } from 'framer-motion'
import { ArrowLeft, Check, Clock, RotateCcw, X } from 'lucide-react'
import { useState } from 'react'
import { Link, useParams } from 'react-router'
import { api } from '../api/client'
import type { EventDetail, OperationResult } from '../api/types'
import { Button, cx, ErrorState, Field, inputClass, LoadingRows, Modal, PageHeader, Panel, StatusPill } from '../components/ui'
import { useAction } from '../hooks/useAction'
import { useApi } from '../hooks/useApi'
import { useAuth } from '../hooks/AuthContext'
import { fmtDateTime, fmtMs, humanize, relTime } from '../lib/format'

const REPLAYABLE = ['FAILED', 'DEAD_LETTER', 'QUARANTINED']

export function EventDetailPage() {
  const { id } = useParams()
  const res = useApi<EventDetail>(`/events/${id}`, { refreshMs: 4000 })
  const { can } = useAuth()
  const { busy, run } = useAction()
  const [replayOpen, setReplayOpen] = useState(false)
  const [reason, setReason] = useState('')
  const reduce = useReducedMotion()

  if (res.error) return <><Back /><ErrorState error={res.error} onRetry={res.reload} /></>
  if (!res.data) return <><Back /><Panel padded={false}><LoadingRows rows={8} /></Panel></>
  const d = res.data
  const e = d.event
  const canReplay = can('OPERATOR') && REPLAYABLE.includes(e.status)
  const canRetryNow = can('OPERATOR') && e.status === 'RETRY_SCHEDULED'

  const submit = async (path: string, label: string) => {
    const r = await run('replay', () => api.post<OperationResult>(path, { reason: reason.trim() || undefined }).then((x) => x.data), (x) => x.message || label)
    if (r) { setReplayOpen(false); setReason(''); void res.reload() }
  }

  return (
    <>
      <Back />
      <PageHeader
        title={humanize(e.eventType)}
        description={<span className="font-mono text-[13px]">{e.eventId}</span>}
        actions={<>
          <StatusPill value={e.status} />
          {canRetryNow && <Button icon={<RotateCcw className="h-4 w-4" />} busy={busy === 'replay'} onClick={() => submit(`/events/${e.eventId}/retry`, 'Retry queued')}>Retry now</Button>}
          {canReplay && <Button variant="primary" icon={<RotateCcw className="h-4 w-4" />} onClick={() => setReplayOpen(true)}>Replay event</Button>}
        </>}
      />

      <div className="grid gap-5 xl:grid-cols-[minmax(0,1fr)_minmax(0,1.3fr)]">
        <div className="space-y-5">
          <Panel title="Facts">
            <dl className="grid grid-cols-[auto_minmax(0,1fr)] gap-x-6 gap-y-2.5 text-[13.5px]">
              <Fact k="Destination" v={e.destination} />
              <Fact k="Tenant" v={e.tenantId} />
              <Fact k="Source" v={e.source} />
              <Fact k="Priority" v={String(e.priority)} />
              <Fact k="Retries used" v={`${e.retryCount} of ${e.maxRetries}`} />
              <Fact k="Attempts" v={`${e.attemptCount}${e.replayCount ? `, ${e.replayCount} manual replays` : ''}`} />
              <Fact k="Idempotency key" v={d.idempotencyKey ?? '—'} mono />
              <Fact k="Payload hash" v={d.payloadHash.slice(0, 16) + '…'} mono />
              <Fact k="Created" v={fmtDateTime(e.createdAt)} />
              <Fact k="Processed" v={e.processedAt ? fmtDateTime(e.processedAt) : '—'} />
              {e.lastReplayedAt && <Fact k="Last replayed" v={`${fmtDateTime(e.lastReplayedAt)}${e.lastReplayedBy ? ` by ${e.lastReplayedBy}` : ''}`} />}
              {e.nextRetryAt && <Fact k="Next retry" v={`${fmtDateTime(e.nextRetryAt)} (${relTime(e.nextRetryAt)})`} />}
              {d.lockedBy && <Fact k="Held by" v={`${d.lockedBy}, lease ends ${relTime(d.leaseExpiresAt)}`} mono />}
            </dl>
            {e.lastError && (
              <div className="mt-4 rounded-[10px] border border-bad/25 bg-bad/5 p-3">
                <div className="text-[13px] text-ink">{humanize(e.failureCode)} <span className="text-faint">· {humanize(e.failureCategory)}</span></div>
                <p className="mt-1 break-words font-mono text-[12.5px] text-muted">{e.lastError}</p>
              </div>
            )}
          </Panel>
          <Panel title="Payload" aside={<span>Stored as submitted</span>}>
            <pre className="max-h-[420px] overflow-auto rounded-[10px] bg-deep p-4 font-mono text-[12.5px] leading-relaxed text-ink">{JSON.stringify(d.payload, null, 2)}</pre>
          </Panel>
        </div>

        <div className="space-y-5">
          <Panel title="Attempt timeline" aside={<span>{d.attempts.length} recorded</span>}>
            {d.attempts.length === 0 ? <p className="text-[13.5px] text-muted">No worker has picked this event up yet.</p> : (
              <ol className="relative space-y-4 border-l border-hairline pl-6">
                {d.attempts.map((a, i) => (
                  <motion.li key={a.attemptNumber} initial={reduce ? false : { opacity: 0, x: -6 }} animate={{ opacity: 1, x: 0 }} transition={{ delay: reduce ? 0 : i * 0.04 }} className="relative">
                    <span className={cx('absolute -left-[33px] top-0.5 grid h-5 w-5 place-items-center rounded-full ring-4 ring-panel',
                      a.outcome === 'SUCCESS' ? 'bg-ok text-abyss' : a.outcome === 'FAILURE' ? 'bg-bad text-abyss' : 'bg-warn text-abyss')} aria-hidden>
                      {a.outcome === 'SUCCESS' ? <Check className="h-3 w-3" /> : a.outcome === 'FAILURE' ? <X className="h-3 w-3" /> : <Clock className="h-3 w-3" />}
                    </span>
                    <div className="flex flex-wrap items-baseline justify-between gap-2">
                      <span className="text-[14px] text-ink">Attempt {a.attemptNumber} <span className="text-faint">· {humanize(a.attemptType)}</span></span>
                      <span className="text-[12.5px] text-faint">{fmtDateTime(a.startedAt)} · {fmtMs(a.durationMs)}</span>
                    </div>
                    <div className="mt-0.5 font-mono text-[12px] text-faint">{a.workerId}</div>
                    {a.outcome !== 'SUCCESS' && (
                      <div className="mt-1.5 space-y-1 text-[13px]">
                        <div className="text-ink">{humanize(a.failureCode)} <span className="text-faint">({humanize(a.failureCategory)})</span></div>
                        {a.errorMessage && <div className="break-words font-mono text-[12px] text-muted">{a.errorMessage}</div>}
                        {a.classificationReason && <div className="text-muted">Why: {a.classificationReason}</div>}
                        {a.recoveryDecision && <div className="text-muted">Decision: {a.recoveryDecision}</div>}
                      </div>
                    )}
                  </motion.li>
                ))}
              </ol>
            )}
          </Panel>

          <Panel title="Recovery actions for this event" padded={false}>
            {d.recoveryActions.length === 0 ? <p className="p-5 text-[13.5px] text-muted">No playbook or operator has acted on this event.</p> : (
              <ul className="divide-y divide-hairline/60">
                {d.recoveryActions.map((r) => (
                  <li key={r.id} className="px-5 py-3 text-[13.5px]">
                    <div className="flex items-center justify-between gap-3">
                      <span className="text-ink">{humanize(r.actionType)}{r.playbookCode && <span className="text-faint"> · {humanize(r.playbookCode)}</span>}</span>
                      <StatusPill value={r.status} />
                    </div>
                    <div className="mt-0.5 text-[12.5px] text-muted">{r.reason}</div>
                    <div className="text-[12px] text-faint">{r.triggeredBy} · {fmtDateTime(r.createdAt)}</div>
                  </li>
                ))}
              </ul>
            )}
          </Panel>
        </div>
      </div>

      <Modal open={replayOpen} onClose={() => setReplayOpen(false)} title="Replay this event"
        footer={<><Button variant="ghost" onClick={() => setReplayOpen(false)}>Cancel</Button>
          <Button variant="primary" busy={busy === 'replay'} onClick={() => submit(`/dlq/${e.eventId}/replay`, 'Replay queued')}>Replay event</Button></>}>
        <p className="mb-4">The event goes back to the queue with a fresh retry budget. The destination deduplicates by event id, so a replay cannot double-deliver an event that already arrived.
          {e.status === 'QUARANTINED' && <span className="mt-2 block text-warn">This event was quarantined for a permanent error. Unless the payload or destination changed, it will fail again.</span>}</p>
        <Field label="Reason (recorded in the audit log)">
          <input className={inputClass} value={reason} onChange={(ev) => setReason(ev.target.value)} placeholder="e.g. Orders service redeployed with fix" maxLength={500} />
        </Field>
      </Modal>
    </>
  )
}

function Back() {
  return <Link to="/events" className="mb-4 inline-flex items-center gap-1.5 text-[13px] text-muted hover:text-ink"><ArrowLeft className="h-4 w-4" />Event explorer</Link>
}

function Fact({ k, v, mono }: { k: string; v: string; mono?: boolean }) {
  return <><dt className="text-faint">{k}</dt><dd className={cx('min-w-0 break-words text-ink', mono && 'font-mono text-[12.5px]')}>{v}</dd></>
}
