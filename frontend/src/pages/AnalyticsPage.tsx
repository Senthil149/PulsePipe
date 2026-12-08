import { useState } from 'react'
import { Bar, BarChart, CartesianGrid, Line, LineChart, ResponsiveContainer, Tooltip, XAxis, YAxis } from 'recharts'
import type { Breakdown, BreakdownRow, TimeBucket } from '../api/types'
import { axisProps, chartInk, ChartTooltip, Legend, series, SrTable } from '../components/charts'
import { cx, EmptyState, ErrorState, PageHeader, Panel, Skeleton, td, th } from '../components/ui'
import { useApi } from '../hooks/useApi'
import { fmtMs, fmtNumber, fmtPct, humanize } from '../lib/format'

const ranges = [
  { hours: 1, label: 'Last hour', bucket: 60 },
  { hours: 6, label: '6 hours', bucket: 300 },
  { hours: 24, label: '24 hours', bucket: 900 },
]

// Outcome segments are states, so they wear the reserved status colours (with a legend), not series colours.
const outcomeSegments: { key: keyof BreakdownRow; label: string; color: string }[] = [
  { key: 'processed', label: 'Processed', color: '#34D399' },
  { key: 'pending', label: 'In flight', color: '#4C8DFF' },
  { key: 'failed', label: 'Failed', color: '#F5B84A' },
  { key: 'deadLetter', label: 'Dead letter', color: '#F26D7D' },
  { key: 'quarantined', label: 'Quarantined', color: '#C084FC' },
]

export function AnalyticsPage() {
  const [range, setRange] = useState(ranges[0])
  const tp = useApi<TimeBucket[]>('/analytics/throughput', { params: { minutes: range.hours * 60, bucketSeconds: range.bucket }, refreshMs: 30000 })
  const bd = useApi<Breakdown>('/analytics/breakdown', { params: { hours: range.hours }, refreshMs: 30000 })

  return (
    <>
      <PageHeader title="Analytics" description="Aggregates computed by PostgreSQL over events created in the selected window."
        actions={
          <div role="radiogroup" aria-label="Time range" className="flex rounded-[10px] border border-hairline bg-deep p-0.5">
            {ranges.map((r) => (
              <button key={r.hours} role="radio" aria-checked={range.hours === r.hours} onClick={() => setRange(r)}
                className={cx('rounded-[8px] px-3 py-1 text-[13px]', range.hours === r.hours ? 'bg-raised text-ink' : 'text-muted hover:text-ink')}>{r.label}</button>
            ))}
          </div>
        } />
      {bd.error ? <ErrorState error={bd.error} onRetry={bd.reload} /> : (
        <div className="space-y-5">
          <LatencyStrip bd={bd.data} />
          <ThroughputChart data={tp.data} bucket={range.bucket} />
          <div className="grid gap-5 xl:grid-cols-2">
            <OutcomeByType rows={bd.data?.byEventType ?? null} />
            <FailureCodes codes={bd.data?.failureCodes ?? null} />
          </div>
          <div className="grid gap-5 xl:grid-cols-[minmax(0,1.4fr)_minmax(0,1fr)]">
            <DestinationTable rows={bd.data?.byDestination ?? null} />
            <AttemptTypes rows={bd.data?.attemptsByType ?? null} />
          </div>
        </div>
      )}
    </>
  )
}

function LatencyStrip({ bd }: { bd: Breakdown | null }) {
  const p = bd?.latencyPercentilesMs
  return (
    <Panel title="Delivery time of successful attempts" aside={<span>One destination call, measured by the worker; queueing and retry waits excluded</span>}>
      {!p ? <Skeleton className="h-14" /> : (
        <div className="grid grid-cols-2 gap-6 sm:grid-cols-4">
          {['p50', 'p90', 'p95', 'p99'].map((k) => (
            <div key={k}><div className="text-[13px] text-muted">{k}</div><div className="tabular mt-1 text-[24px] font-semibold text-ink">{fmtMs(p[k])}</div></div>
          ))}
        </div>
      )}
    </Panel>
  )
}

function ThroughputChart({ data, bucket }: { data: TimeBucket[] | null; bucket: number }) {
  const rows = (data ?? []).map((b) => ({ ...b, t: new Date(b.bucket).getTime() }))
  const any = rows.some((r) => r.ingested || r.processed || r.failedAttempts || r.retries)
  const per = bucket === 60 ? 'minute' : `${bucket / 60} minutes`
  return (
    <Panel title={`Events per ${per}`} aside={<Legend items={[
      { color: series.s1, label: 'Ingested' }, { color: series.s3, label: 'Processed' }, { color: series.s2, label: 'Failed attempts' },
    ]} />}>
      {!data ? <Skeleton className="h-72" /> : !any ? <EmptyState title="No traffic in this window" /> : (
        <div className="h-72">
          <ResponsiveContainer>
            <LineChart data={rows} margin={{ top: 8, right: 8, bottom: 0, left: -12 }}>
              <CartesianGrid stroke={chartInk.grid} vertical={false} />
              <XAxis dataKey="t" type="number" scale="time" domain={['dataMin', 'dataMax']} {...axisProps} minTickGap={48}
                tickFormatter={(t: number) => new Date(t).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' })} />
              <YAxis {...axisProps} allowDecimals={false} width={44} />
              <Tooltip cursor={{ stroke: chartInk.axis, strokeDasharray: '3 3' }} content={<ChartTooltip labelFormat={(l) => new Date(Number(l)).toLocaleString()} />} />
              {([['ingested', 'Ingested', series.s1], ['processed', 'Processed', series.s3], ['failedAttempts', 'Failed attempts', series.s2]] as const).map(([k, n, c]) => (
                <Line key={k} type="monotone" dataKey={k} name={n} stroke={c} strokeWidth={2} dot={false} activeDot={{ r: 4, stroke: chartInk.surface, strokeWidth: 2 }} isAnimationActive={false} />
              ))}
            </LineChart>
          </ResponsiveContainer>
          <SrTable caption="Throughput" columns={['Bucket start', 'Ingested', 'Processed', 'Failed attempts', 'Retries']}
            rows={rows.map((r) => [new Date(r.t).toLocaleString(), r.ingested, r.processed, r.failedAttempts, r.retries])} />
        </div>
      )}
    </Panel>
  )
}

function OutcomeByType({ rows }: { rows: BreakdownRow[] | null }) {
  const data = (rows ?? []).map((r) => ({ ...r, name: humanize(r.key) }))
  return (
    <Panel title="Outcome by event type">
      <div className="mb-3"><Legend items={outcomeSegments.map((s) => ({ color: s.color, label: s.label }))} /></div>
      {!rows ? <Skeleton className="h-72" /> : data.length === 0 ? <EmptyState title="No events in this window" /> : (
        <div style={{ height: Math.max(180, data.length * 44 + 30) }}>
          <ResponsiveContainer>
            <BarChart data={data} layout="vertical" margin={{ top: 0, right: 12, bottom: 0, left: 0 }} barCategoryGap={10}>
              <CartesianGrid stroke={chartInk.grid} horizontal={false} />
              <XAxis type="number" {...axisProps} allowDecimals={false} />
              <YAxis type="category" dataKey="name" {...axisProps} width={150} />
              <Tooltip cursor={{ fill: 'rgba(76,141,255,0.06)' }} content={<ChartTooltip />} />
              {outcomeSegments.map((s, i) => (
                <Bar key={s.key} dataKey={s.key} name={s.label} stackId="o" fill={s.color} stroke={chartInk.surface} strokeWidth={2}
                  radius={i === outcomeSegments.length - 1 ? [0, 4, 4, 0] : 0} isAnimationActive={false} />
              ))}
            </BarChart>
          </ResponsiveContainer>
          <SrTable caption="Outcome by event type" columns={['Event type', 'Total', ...outcomeSegments.map((s) => s.label)]}
            rows={data.map((r) => [r.name, r.total, ...outcomeSegments.map((s) => Number(r[s.key] ?? 0))])} />
        </div>
      )}
    </Panel>
  )
}

function FailureCodes({ codes }: { codes: Breakdown['failureCodes'] | null }) {
  const data = (codes ?? []).slice(0, 8).map((c) => ({ ...c, name: humanize(c.code) }))
  return (
    <Panel title="Failed attempts by failure code">
      {!codes ? <Skeleton className="h-72" /> : data.length === 0 ? <EmptyState title="No failed attempts">Every attempt in this window succeeded.</EmptyState> : (
        <div style={{ height: Math.max(180, data.length * 40 + 30) }}>
          <ResponsiveContainer>
            <BarChart data={data} layout="vertical" margin={{ top: 0, right: 40, bottom: 0, left: 0 }} barCategoryGap={10}>
              <XAxis type="number" hide />
              <YAxis type="category" dataKey="name" {...axisProps} width={170} />
              <Tooltip cursor={{ fill: 'rgba(76,141,255,0.06)' }} content={<ChartTooltip />} />
              <Bar dataKey="count" name="Failed attempts" fill={series.s1} radius={[0, 4, 4, 0]} isAnimationActive={false}
                label={{ position: 'right', fill: chartInk.text, fontSize: 12 }} />
            </BarChart>
          </ResponsiveContainer>
          <SrTable caption="Failure codes" columns={['Code', 'Category', 'Count']} rows={data.map((c) => [c.name, c.category, c.count])} />
        </div>
      )}
    </Panel>
  )
}

function DestinationTable({ rows }: { rows: BreakdownRow[] | null }) {
  return (
    <Panel title="By destination" padded={false}>
      {!rows ? <div className="p-5"><Skeleton className="h-40" /></div> : rows.length === 0 ? <EmptyState title="No events in this window" /> : (
        <div className="overflow-x-auto">
          <table className="w-full min-w-[620px] text-[13.5px]">
            <thead className="border-b border-hairline/70"><tr>
              <th className={th}>Destination</th><th className={cx(th, 'text-right')}>Events</th><th className={cx(th, 'text-right')}>Processed</th>
              <th className={cx(th, 'text-right')}>Dead letter</th><th className={cx(th, 'text-right')}>Quarantined</th><th className={cx(th, 'text-right')}>Avg latency</th>
            </tr></thead>
            <tbody className="tabular divide-y divide-hairline/50">
              {rows.map((r) => (
                <tr key={r.key}>
                  <td className={cx(td, 'text-ink')}>{r.key}</td>
                  <td className={cx(td, 'text-right text-muted')}>{fmtNumber(r.total)}</td>
                  <td className={cx(td, 'text-right text-muted')}>{fmtNumber(r.processed)} <span className="text-faint">{fmtPct(r.total ? r.processed / r.total : null)}</span></td>
                  <td className={cx(td, 'text-right', r.deadLetter ? 'text-bad' : 'text-muted')}>{fmtNumber(r.deadLetter)}</td>
                  <td className={cx(td, 'text-right', r.quarantined ? 'text-quarantine' : 'text-muted')}>{fmtNumber(r.quarantined)}</td>
                  <td className={cx(td, 'text-right text-muted')}>{fmtMs(r.avgLatencyMs)}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </Panel>
  )
}

function AttemptTypes({ rows }: { rows: Breakdown['attemptsByType'] | null }) {
  return (
    <Panel title="Attempts by kind" padded={false}>
      {!rows ? <div className="p-5"><Skeleton className="h-40" /></div> : rows.length === 0 ? <EmptyState title="No attempts in this window" /> : (
        <table className="w-full text-[13.5px]">
          <thead className="border-b border-hairline/70"><tr>
            <th className={th}>Kind</th><th className={cx(th, 'text-right')}>Total</th><th className={cx(th, 'text-right')}>Succeeded</th>
          </tr></thead>
          <tbody className="tabular divide-y divide-hairline/50">
            {rows.map((r) => (
              <tr key={r.attemptType}>
                <td className={cx(td, 'text-ink')}>{humanize(r.attemptType)}</td>
                <td className={cx(td, 'text-right text-muted')}>{fmtNumber(r.total)}</td>
                <td className={cx(td, 'text-right text-muted')}>{fmtNumber(r.success)} <span className="text-faint">{fmtPct(r.total ? r.success / r.total : null)}</span></td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
    </Panel>
  )
}
