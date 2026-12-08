import { Search } from 'lucide-react'
import { useEffect, useState } from 'react'
import { Link, useSearchParams } from 'react-router'
import type { EventSummary, EventType, Page } from '../api/types'
import { cx, EmptyState, ErrorState, inputClass, LoadingRows, PageHeader, Pagination, Panel, StatusPill, td, th } from '../components/ui'
import { useApi } from '../hooks/useApi'
import { humanize, relTime, shortId } from '../lib/format'
import { statusTone } from '../lib/status'

export const EVENT_STATUSES = ['PENDING', 'PROCESSING', 'RETRY_SCHEDULED', 'PROCESSED', 'FAILED', 'DEAD_LETTER', 'QUARANTINED']

export function useEventTypes() {
  return useApi<EventType[]>('/event-types').data ?? []
}

/** Filter bar shared by the explorer and the DLQ. State lives in the URL so views are linkable. */
export function EventFilters({ statuses, types, destinations }: { statuses: string[]; types: EventType[]; destinations: string[] }) {
  const [params, setParams] = useSearchParams()
  const [search, setSearch] = useState(params.get('search') ?? '')
  useEffect(() => setSearch(params.get('search') ?? ''), [params])
  const set = (k: string, v: string) => {
    const next = new URLSearchParams(params)
    if (v) next.set(k, v); else next.delete(k)
    next.delete('page')
    setParams(next, { replace: true })
  }
  return (
    <div className="flex flex-wrap items-center gap-2 border-b border-hairline/70 px-5 py-3">
      <form className="relative min-w-[240px] flex-1" onSubmit={(e) => { e.preventDefault(); set('search', search.trim()) }}>
        <Search className="pointer-events-none absolute left-3 top-1/2 h-4 w-4 -translate-y-1/2 text-faint" aria-hidden />
        <input aria-label="Search events" className={cx(inputClass, 'pl-9')} placeholder="Event id, idempotency key or error text, then Enter"
          value={search} onChange={(e) => setSearch(e.target.value)} />
      </form>
      <select aria-label="Status" className={cx(inputClass, 'w-auto')} value={params.get('status') ?? ''} onChange={(e) => set('status', e.target.value)}>
        <option value="">{statuses.length === EVENT_STATUSES.length ? 'Any status' : 'All in queue'}</option>
        {statuses.map((s) => <option key={s} value={s}>{statusTone[s]?.label ?? s}</option>)}
      </select>
      <select aria-label="Event type" className={cx(inputClass, 'w-auto')} value={params.get('eventType') ?? ''} onChange={(e) => set('eventType', e.target.value)}>
        <option value="">Any type</option>
        {types.map((t) => <option key={t.code} value={t.code}>{humanize(t.code)}</option>)}
      </select>
      <select aria-label="Destination" className={cx(inputClass, 'w-auto')} value={params.get('destination') ?? ''} onChange={(e) => set('destination', e.target.value)}>
        <option value="">Any destination</option>
        {destinations.map((d) => <option key={d}>{d}</option>)}
      </select>
    </div>
  )
}

export function useFilterParams(defaults: Record<string, string> = {}) {
  const [params, setParams] = useSearchParams()
  const page = Number(params.get('page') ?? 0)
  const query: Record<string, unknown> = { page, size: 25 }
  for (const k of ['status', 'eventType', 'destination', 'search', 'failureCode']) {
    const v = params.get(k) ?? defaults[k]
    if (v) query[k] = v
  }
  const setPage = (p: number) => { const n = new URLSearchParams(params); n.set('page', String(p)); setParams(n) }
  return { query, page, setPage }
}

export function EventsTable({ data, empty, actions }: { data: Page<EventSummary>; empty: React.ReactNode; actions?: (e: EventSummary) => React.ReactNode }) {
  if (data.items.length === 0) return <>{empty}</>
  return (
    <div className="overflow-x-auto">
      <table className="w-full min-w-[860px] text-[13.5px]">
        <thead className="border-b border-hairline/70">
          <tr><th className={th}>Event</th><th className={th}>Type</th><th className={th}>Status</th><th className={th}>Destination</th>
            <th className={cx(th, 'text-right')}>Attempts</th><th className={th}>Last error</th><th className={th}>Updated</th>{actions && <th className={th}><span className="sr-only">Actions</span></th>}</tr>
        </thead>
        <tbody className="divide-y divide-hairline/50">
          {data.items.map((e) => (
            <tr key={e.eventId} className="hover:bg-raised/40">
              <td className={td}><Link to={`/events/${e.eventId}`} className="font-mono text-[13px] text-signal hover:underline">{shortId(e.eventId)}</Link></td>
              <td className={cx(td, 'text-ink')}>{humanize(e.eventType)}</td>
              <td className={td}><StatusPill value={e.status} /></td>
              <td className={cx(td, 'text-muted')}>{e.destination}</td>
              <td className={cx(td, 'tabular text-right text-muted')}>{e.attemptCount}{e.replayCount > 0 && <span className="text-faint"> · {e.replayCount} replays</span>}</td>
              <td className={cx(td, 'max-w-[280px] truncate text-muted')} title={e.lastError ?? ''}>
                {e.failureCode ? <span className="text-ink">{humanize(e.failureCode)}</span> : <span className="text-faint">—</span>}
              </td>
              <td className={cx(td, 'whitespace-nowrap text-faint')} title={e.updatedAt}>{relTime(e.updatedAt)}</td>
              {actions && <td className={cx(td, 'text-right')}>{actions(e)}</td>}
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  )
}

export function EventsPage() {
  const types = useEventTypes()
  const { query, setPage } = useFilterParams()
  const res = useApi<Page<EventSummary>>('/events', { params: query, refreshMs: 10000 })
  const destinations = [...new Set(types.map((t) => t.destination))]

  return (
    <>
      <PageHeader title="Event explorer" description="Every event this tenant scope can see, newest first. Filters stay in the address bar, so any view can be shared." />
      <Panel padded={false}>
        <EventFilters statuses={EVENT_STATUSES} types={types} destinations={destinations} />
        {res.error ? <div className="p-5"><ErrorState error={res.error} onRetry={res.reload} /></div>
          : !res.data ? <LoadingRows /> : (
            <>
              <EventsTable data={res.data} empty={<EmptyState title="No events match">Clear a filter or widen the search.</EmptyState>} />
              <Pagination page={res.data.page} totalPages={res.data.totalPages} total={res.data.totalItems} onPage={setPage} />
            </>
          )}
      </Panel>
    </>
  )
}
