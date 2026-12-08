import { Link } from 'react-router'
import type { Attempt } from '../api/types'
import { cx, EmptyState, ErrorState, LoadingRows, PageHeader, Panel, StatusPill, td, th } from '../components/ui'
import { useApi } from '../hooks/useApi'
import { fmtMs, fmtTime, humanize, shortId } from '../lib/format'

interface Row { eventId: string | null; eventType: string | null; destination: string | null; attempt: Attempt }

export function AttemptsPage() {
  const res = useApi<Row[]>('/attempts', { params: { limit: 200 }, refreshMs: 5000 })
  const rows = res.data ?? []
  const failures = rows.filter((r) => r.attempt.outcome !== 'SUCCESS').length
  return (
    <>
      <PageHeader title="Processing attempts"
        description="The 200 most recent delivery attempts across all workers, with how each failure was classified and what the engine decided next." />
      <Panel padded={false} title={res.data ? `${rows.length} attempts, ${failures} failed` : 'Loading'} aside={<span>Refreshes every 5 s</span>}>
        {res.error ? <div className="p-5"><ErrorState error={res.error} onRetry={res.reload} /></div>
          : !res.data ? <LoadingRows /> : rows.length === 0 ? <EmptyState title="No attempts yet">Workers record an attempt each time they deliver an event.</EmptyState> : (
            <div className="overflow-x-auto">
              <table className="w-full min-w-[980px] text-[13.5px]">
                <thead className="border-b border-hairline/70"><tr>
                  <th className={th}>Time</th><th className={th}>Event</th><th className={th}>Destination</th><th className={th}>Attempt</th>
                  <th className={th}>Outcome</th><th className={cx(th, 'text-right')}>Duration</th><th className={th}>Classification</th><th className={th}>Decision</th>
                </tr></thead>
                <tbody className="divide-y divide-hairline/50">
                  {rows.map((r) => (
                    <tr key={`${r.eventId}-${r.attempt.attemptNumber}`} className="hover:bg-raised/40">
                      <td className={cx(td, 'whitespace-nowrap text-faint')}>{fmtTime(r.attempt.startedAt)}</td>
                      <td className={td}>{r.eventId ? <Link className="font-mono text-[13px] text-signal hover:underline" to={`/events/${r.eventId}`}>{shortId(r.eventId)}</Link> : '—'}
                        <div className="text-[12px] text-faint">{humanize(r.eventType)}</div></td>
                      <td className={cx(td, 'text-muted')}>{r.destination}</td>
                      <td className={cx(td, 'text-muted')}>#{r.attempt.attemptNumber} <span className="text-faint">{humanize(r.attempt.attemptType)}</span></td>
                      <td className={td}><StatusPill value={r.attempt.outcome} /></td>
                      <td className={cx(td, 'tabular text-right text-muted')}>{fmtMs(r.attempt.durationMs)}</td>
                      <td className={cx(td, 'max-w-[260px]')}>
                        {r.attempt.failureCode ? <><div className="text-ink">{humanize(r.attempt.failureCode)}</div><div className="truncate text-[12px] text-faint" title={r.attempt.classificationReason ?? ''}>{r.attempt.classificationReason}</div></> : <span className="text-faint">—</span>}
                      </td>
                      <td className={cx(td, 'max-w-[260px] truncate text-muted')} title={r.attempt.recoveryDecision ?? ''}>{r.attempt.recoveryDecision ?? '—'}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
      </Panel>
    </>
  )
}
