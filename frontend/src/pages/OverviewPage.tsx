import { motion, useReducedMotion } from 'framer-motion'
import { Activity, CircuitBoard, Cpu, Sparkles } from 'lucide-react'
import { Link } from 'react-router'
import { CartesianGrid, Line, LineChart, ResponsiveContainer, Tooltip, XAxis, YAxis } from 'recharts'
import type { Overview, TimeBucket } from '../api/types'
import { axisProps, chartInk, ChartTooltip, Legend, series, SrTable } from '../components/charts'
import { Button, cx, EmptyState, ErrorState, Metric, PageHeader, Panel, Skeleton, StatusPill } from '../components/ui'
import { useApi } from '../hooks/useApi'
import { useLive } from '../hooks/LiveContext'
import { fmtMs, fmtNumber, fmtPct, fmtTime, humanize, relTime } from '../lib/format'
import { tone } from '../lib/status'

const distribution = ['PROCESSED', 'PENDING', 'PROCESSING', 'RETRY_SCHEDULED', 'FAILED', 'DEAD_LETTER', 'QUARANTINED'] as const

export function OverviewPage() {
  const live = useLive()
  const polled = useApi<Overview>('/analytics/overview', { refreshMs: live.connected ? 0 : 10000 })
  const m = live.metrics ?? polled.data
  const throughput = useApi<TimeBucket[]>('/analytics/throughput', { params: { minutes: 60, bucketSeconds: 60 }, refreshMs: 15000 })

  if (!m && polled.error) return <><PageHeader title="Overview" /><ErrorState error={polled.error} onRetry={polled.reload} /></>

  return (
    <>
      <PageHeader
        title="Overview"
        description="Every figure on this page is read from the database or the live stream — nothing is sampled or estimated."
        actions={m && <span className="text-[12.5px] text-faint">Updated {fmtTime(m.generatedAt)}</span>}
      />

      {m && m.total === 0 ? (
        <Panel>
          <EmptyState icon={<Activity className="h-5 w-5" />} title="No events yet"
            action={<Link to="/pipeline"><Button variant="primary">Open the live pipeline</Button></Link>}>
            Send events to <code className="font-mono text-ink">POST /api/v1/events</code> with an API key, or generate demo traffic from the live pipeline page.
          </EmptyState>
        </Panel>
      ) : (
        <div className="space-y-5">
          <Panel>
            {m ? (
              <div className="grid grid-cols-2 gap-x-6 gap-y-6 md:grid-cols-3 xl:grid-cols-6">
                <Metric label="Events stored" value={m.total} hint={`${fmtNumber(m.eventsPerMinute, 1)} per min, last 5 min`} />
                <Metric label="Success rate" value={m.successRate} format={(n) => `${n.toFixed(1)}%`}
                  hint="Processed ÷ finished" accent={m.successRate !== null && m.successRate < 90 ? 'text-warn' : undefined} />
                <Metric label="Recovered by retry" value={m.recoverySuccessRate}
                  format={(n) => `${n.toFixed(1)}%`} hint="of events that failed at least once" />
                <Metric label="Average end-to-end" value={m.avgLatencyMs} format={fmtMs} hint={`p95 ${fmtMs(m.p95LatencyMs)}, includes retry waits`} />
                <Metric label="Retries, last hour" value={m.retriesLastHour} hint={`${fmtNumber(m.attemptsLastHour)} attempts in total`} />
                <Metric label="Needs attention" value={m.deadLetter + m.failed + m.quarantined}
                  accent={m.deadLetter + m.failed + m.quarantined > 0 ? 'text-bad' : undefined}
                  hint={<Link className="hover:text-ink" to="/dlq">{m.openIncidents} open incidents, {m.pendingApprovals} approvals</Link>} />
              </div>
            ) : <div className="grid grid-cols-6 gap-6">{Array.from({ length: 6 }).map((_, i) => <Skeleton key={i} className="h-16" />)}</div>}
          </Panel>

          <div className="grid gap-5 xl:grid-cols-[minmax(0,1.6fr)_minmax(0,1fr)]">
            <ThroughputPanel data={throughput.data} loading={throughput.loading} />
            <DistributionPanel m={m} />
          </div>

          <div className="grid gap-5 lg:grid-cols-2 xl:grid-cols-3">
            <CircuitsPanel m={m} />
            <WorkersPanel m={m} />
            <ActivityPanel />
          </div>
        </div>
      )}
    </>
  )
}

function ThroughputPanel({ data, loading }: { data: TimeBucket[] | null; loading: boolean }) {
  const rows = (data ?? []).map((b) => ({ ...b, t: new Date(b.bucket).getTime() }))
  const hasData = rows.some((r) => r.ingested || r.processed || r.failedAttempts)
  return (
    <Panel title="Throughput, last 60 minutes" aside={<Legend items={[
      { color: series.s1, label: 'Ingested' }, { color: series.s3, label: 'Processed' }, { color: series.s2, label: 'Failed attempts' },
    ]} />}>
      {loading && !data ? <Skeleton className="h-64" /> : !hasData ? (
        <EmptyState title="Quiet hour">No events were ingested or processed in the last 60 minutes.</EmptyState>
      ) : (
        <div className="h-64" aria-label="Events per minute over the last hour">
          <ResponsiveContainer>
            <LineChart data={rows} margin={{ top: 8, right: 8, bottom: 0, left: -12 }}>
              <CartesianGrid stroke={chartInk.grid} vertical={false} />
              <XAxis dataKey="t" type="number" scale="time" domain={['dataMin', 'dataMax']} {...axisProps}
                tickFormatter={(t: number) => new Date(t).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' })} minTickGap={40} />
              <YAxis {...axisProps} allowDecimals={false} width={44} />
              <Tooltip cursor={{ stroke: chartInk.axis, strokeDasharray: '3 3' }}
                content={<ChartTooltip labelFormat={(l) => new Date(Number(l)).toLocaleTimeString()} />} />
              <Line type="monotone" dataKey="ingested" name="Ingested" stroke={series.s1} strokeWidth={2} dot={false} activeDot={{ r: 4, stroke: chartInk.surface, strokeWidth: 2 }} isAnimationActive={false} />
              <Line type="monotone" dataKey="processed" name="Processed" stroke={series.s3} strokeWidth={2} dot={false} activeDot={{ r: 4, stroke: chartInk.surface, strokeWidth: 2 }} isAnimationActive={false} />
              <Line type="monotone" dataKey="failedAttempts" name="Failed attempts" stroke={series.s2} strokeWidth={2} dot={false} activeDot={{ r: 4, stroke: chartInk.surface, strokeWidth: 2 }} isAnimationActive={false} />
            </LineChart>
          </ResponsiveContainer>
          <SrTable caption="Throughput per minute" columns={['Minute', 'Ingested', 'Processed', 'Failed attempts']}
            rows={rows.map((r) => [fmtTime(r.bucket), r.ingested, r.processed, r.failedAttempts])} />
        </div>
      )}
    </Panel>
  )
}

function DistributionPanel({ m }: { m: Overview | null }) {
  const reduce = useReducedMotion()
  const max = m ? Math.max(1, ...distribution.map((s) => m.byStatus[s] ?? 0)) : 1
  return (
    <Panel title="Where events are now">
      {!m ? <Skeleton className="h-64" /> : (
        <ul className="space-y-3">
          {distribution.map((s) => {
            const v = m.byStatus[s] ?? 0
            const t = tone(s)
            return (
              <li key={s}>
                <Link to={`/events?status=${s}`} className="group block rounded-md focus-visible:outline-offset-4">
                  <div className="mb-1 flex items-baseline justify-between text-[13px]">
                    <span className="inline-flex items-center gap-2 text-muted group-hover:text-ink">
                      <span className={cx('h-2 w-2 rounded-full', t.dot)} aria-hidden />{t.label}
                    </span>
                    <span className="tabular text-ink">{fmtNumber(v)} <span className="text-faint">{fmtPct(m.total ? v / m.total : null)}</span></span>
                  </div>
                  <div className="h-1.5 rounded-full bg-deep">
                    <motion.div className={cx('h-full rounded-full', t.dot)} initial={false}
                      animate={{ width: `${v === 0 ? 0 : Math.max(1.5, (v / max) * 100)}%` }}
                      transition={reduce ? { duration: 0 } : { type: 'spring', stiffness: 120, damping: 22 }} />
                  </div>
                </Link>
              </li>
            )
          })}
        </ul>
      )}
    </Panel>
  )
}

function CircuitsPanel({ m }: { m: Overview | null }) {
  return (
    <Panel title="Destinations" aside={<Link to="/circuits" className="hover:text-ink">Circuit breakers</Link>} padded={false}>
      {!m ? <div className="p-5"><Skeleton className="h-40" /></div> : (
        <ul className="divide-y divide-hairline/60">
          {m.circuits.map((c) => (
            <li key={c.destination} className="flex items-center justify-between gap-3 px-5 py-3">
              <div className="min-w-0">
                <div className="flex items-center gap-2 text-[14px] text-ink"><CircuitBoard className="h-4 w-4 text-faint" aria-hidden />{c.destination}</div>
                <div className="mt-0.5 text-[12.5px] text-faint">
                  {c.state === 'CLOSED'
                    ? `${(c.failureRatePercent ?? 0).toFixed(1)}% failure rate · ${c.windowCalls ?? 0}/${c.windowSize ?? 20} sampled`
                    : `${c.waitingEvents} events waiting · opened ${relTime(c.openedAt)}`}
                </div>
              </div>
              <StatusPill value={c.state} />
            </li>
          ))}
        </ul>
      )}
    </Panel>
  )
}

function WorkersPanel({ m }: { m: Overview | null }) {
  return (
    <Panel title="Workers on this instance" padded={false}>
      {!m ? <div className="p-5"><Skeleton className="h-40" /></div> : m.workers.length === 0 ? (
        <EmptyState icon={<Cpu className="h-5 w-5" />} title="No workers running">Workers are disabled by configuration on this instance.</EmptyState>
      ) : (
        <ul className="divide-y divide-hairline/60">
          {m.workers.map((w) => (
            <li key={w.id} className="flex items-center justify-between gap-3 px-5 py-3">
              <div className="min-w-0">
                <div className="truncate font-mono text-[13px] text-ink">{w.id}</div>
                <div className="mt-0.5 text-[12.5px] text-faint">{fmtNumber(w.processed)} done, {fmtNumber(w.failed)} failed · beat {relTime(w.lastHeartbeat)}</div>
              </div>
              <span className={cx('inline-flex items-center gap-1.5 text-[12.5px]', w.healthy ? 'text-ok' : 'text-bad')}>
                <span className={cx('h-1.5 w-1.5 rounded-full', w.healthy ? 'bg-ok' : 'bg-bad', w.currentEventId && 'animate-pulse')} aria-hidden />
                {w.healthy ? (w.currentEventId ? 'Busy' : 'Idle') : 'Stalled'}
              </span>
            </li>
          ))}
        </ul>
      )}
    </Panel>
  )
}

function ActivityPanel() {
  const { recent, connected } = useLive()
  const notable = recent.filter((s) => s.stage !== 'INGESTED' && s.stage !== 'PROCESSING').slice(0, 8)
  return (
    <Panel title="Recent activity" aside={<span className={connected ? 'text-ok' : 'text-faint'}>{connected ? 'Live' : 'Reconnecting'}</span>} padded={false}>
      {notable.length === 0 ? (
        <EmptyState icon={<Sparkles className="h-5 w-5" />} title="Waiting for activity">State changes appear here as they happen.</EmptyState>
      ) : (
        <ul className="divide-y divide-hairline/60">
          {notable.map((s, i) => (
            <li key={`${s.eventId}-${s.stage}-${s.at}-${i}`} className="px-5 py-2.5 text-[13px]">
              <div className="flex items-center justify-between gap-3">
                <span className="text-ink">{humanize(s.stage)}</span>
                <span className="text-faint">{fmtTime(s.at)}</span>
              </div>
              <div className="truncate text-[12.5px] text-faint">
                {s.eventId ? <Link to={`/events/${s.eventId}`} className="font-mono hover:text-ink">{s.eventId.slice(0, 8)}</Link> : null}
                {s.destination ? ` → ${s.destination}` : ''}{s.detail ? ` · ${s.detail}` : ''}
              </div>
            </li>
          ))}
        </ul>
      )}
    </Panel>
  )
}
