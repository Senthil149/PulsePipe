import { Inbox, Layers, RotateCcw } from 'lucide-react'
import { useState } from 'react'
import { useSearchParams } from 'react-router'
import { api } from '../api/client'
import type { EventSummary, OperationResult, Page } from '../api/types'
import { Button, EmptyState, ErrorState, Field, inputClass, LoadingRows, Modal, PageHeader, Pagination, Panel } from '../components/ui'
import { useAction } from '../hooks/useAction'
import { useApi } from '../hooks/useApi'
import { useAuth } from '../hooks/AuthContext'
import { humanize } from '../lib/format'
import { EventFilters, EventsTable, useEventTypes, useFilterParams } from './EventsPage'

const DLQ = ['DEAD_LETTER', 'FAILED', 'QUARANTINED']

export function DlqPage() {
  const types = useEventTypes()
  const { can } = useAuth()
  const [params] = useSearchParams()
  const { query, setPage } = useFilterParams({ status: DLQ.join(',') })
  const res = useApi<Page<EventSummary>>('/dlq', { params: query, refreshMs: 8000 })
  const { busy, run } = useAction()
  const [bulkOpen, setBulkOpen] = useState(false)
  const [reason, setReason] = useState('')

  const scope = {
    status: params.get('status') || DLQ.join(','),
    eventType: params.get('eventType') || undefined,
    destination: params.get('destination') || undefined,
    failureCode: params.get('failureCode') || undefined,
  }
  const scopeText = [
    params.get('status') ? `${humanize(scope.status).toLowerCase()} events` : 'all dead-letter, failed and quarantined events',
    scope.eventType && humanize(scope.eventType),
    scope.destination && `for ${scope.destination}`,
    scope.failureCode && `with ${humanize(scope.failureCode).toLowerCase()}`,
  ].filter(Boolean).join(', ')

  return (
    <>
      <PageHeader
        title="Dead letter queue"
        description="Events that stopped retrying. Replay one at a time here; replaying many at once always goes through an administrator's approval."
        actions={can('OPERATOR') && <Button icon={<Layers className="h-4 w-4" />} onClick={() => setBulkOpen(true)} disabled={!res.data?.totalItems}>Request bulk replay</Button>}
      />
      <Panel padded={false}>
        <EventFilters statuses={DLQ} types={types} destinations={[...new Set(types.map((t) => t.destination))]} />
        {res.error ? <div className="p-5"><ErrorState error={res.error} onRetry={res.reload} /></div>
          : !res.data ? <LoadingRows /> : (
            <>
              <EventsTable data={res.data}
                empty={<EmptyState icon={<Inbox className="h-5 w-5" />} title="Nothing is stuck">No event in this view needs a replay.</EmptyState>}
                actions={can('OPERATOR') ? (e) => (
                  <Button variant="ghost" icon={<RotateCcw className="h-4 w-4" />} busy={busy === e.eventId}
                    onClick={async () => {
                      const r = await run(e.eventId, () => api.post<OperationResult>(`/dlq/${e.eventId}/replay`, { reason: 'Replayed from the DLQ view' }), () => `Replay queued for ${e.eventId.slice(0, 8)}`)
                      if (r) void res.reload()
                    }}>Replay</Button>
                ) : undefined} />
              <Pagination page={res.data.page} totalPages={res.data.totalPages} total={res.data.totalItems} onPage={setPage} />
            </>
          )}
      </Panel>

      <Modal open={bulkOpen} onClose={() => setBulkOpen(false)} title="Request a bulk replay"
        footer={<><Button variant="ghost" onClick={() => setBulkOpen(false)}>Cancel</Button>
          <Button variant="primary" busy={busy === 'bulk'} disabled={reason.trim().length < 3}
            onClick={async () => {
              const r = await run('bulk', () => api.post<OperationResult>('/dlq/bulk-replay', { ...scope, reason: reason.trim() }).then((x) => x.data),
                (x) => x.message)
              if (r) { setBulkOpen(false); setReason('') }
            }}>Send for approval</Button></>}>
        <p>Scope: <span className="text-ink">{scopeText}</span>. Filter by status first to replay failed or quarantined events instead of dead letters.</p>
        <p className="mt-2">Nothing is replayed yet. The exact set of events is fixed when you send this request, and an administrator other than you has to approve it before it expires.</p>
        <div className="mt-4"><Field label="Reason"><input className={inputClass} value={reason} onChange={(e) => setReason(e.target.value)} maxLength={500} placeholder="e.g. Payments gateway recovered after outage" /></Field></div>
      </Modal>
    </>
  )
}
