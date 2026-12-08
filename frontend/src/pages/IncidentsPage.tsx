import { Brain, CheckCircle2, Eye, Siren } from 'lucide-react'
import { useState } from 'react'
import { api } from '../api/client'
import type { Incident, IncidentBriefing, Page } from '../api/types'
import { Button, cx, EmptyState, ErrorState, Field, inputClass, LoadingRows, Modal, PageHeader, Pagination, Panel, Skeleton, StatusPill } from '../components/ui'
import { useAction } from '../hooks/useAction'
import { useApi } from '../hooks/useApi'
import { useAuth } from '../hooks/AuthContext'
import { fmtDateTime, humanize, relTime } from '../lib/format'
import { CausesList, FactsList, RecommendationsList } from './PulsePilotPage'

const tabs = [{ key: 'ACTIVE', label: 'Active' }, { key: 'RESOLVED', label: 'Resolved' }, { key: 'ALL', label: 'All' }]

export function IncidentsPage() {
  const [status, setStatus] = useState('ACTIVE')
  const [page, setPage] = useState(0)
  const res = useApi<Page<Incident>>('/incidents', { params: { status, page, size: 25 }, refreshMs: 6000 })
  const [selected, setSelected] = useState<number | null>(null)

  return (
    <>
      <PageHeader title="Incidents"
        description="Opened automatically when a failure pattern repeats or a circuit opens. Repeats of the same pattern add to one incident instead of creating new ones." />
      <div className="grid gap-5 xl:grid-cols-[minmax(0,1fr)_minmax(0,1.1fr)]">
        <Panel padded={false} title={
          <div role="tablist" className="flex gap-1">
            {tabs.map((t) => (
              <button key={t.key} role="tab" aria-selected={status === t.key} onClick={() => { setStatus(t.key); setPage(0) }}
                className={cx('rounded-[8px] px-3 py-1 text-[13px]', status === t.key ? 'bg-raised text-ink' : 'text-muted hover:text-ink')}>{t.label}</button>
            ))}
          </div>
        }>
          {res.error ? <div className="p-5"><ErrorState error={res.error} onRetry={res.reload} /></div> : !res.data ? <LoadingRows /> :
            res.data.items.length === 0 ? <EmptyState icon={<Siren className="h-5 w-5" />} title={status === 'ACTIVE' ? 'No active incidents' : 'No incidents'}>
              {status === 'ACTIVE' ? 'All destinations are behaving within their failure thresholds.' : 'Nothing has been recorded in this view.'}</EmptyState> : (
              <>
                <ul className="divide-y divide-hairline/60">
                  {res.data.items.map((i) => (
                    <li key={i.id}>
                      <button onClick={() => setSelected(i.id)} aria-current={selected === i.id}
                        className={cx('block w-full px-5 py-3.5 text-left hover:bg-raised/40', selected === i.id && 'bg-raised/60')}>
                        <div className="flex items-start justify-between gap-3">
                          <span className="text-[14px] text-ink">{i.title}</span>
                          <StatusPill value={i.status} />
                        </div>
                        <div className="mt-1 flex flex-wrap items-center gap-x-3 gap-y-1 text-[12.5px] text-faint">
                          <StatusPill value={i.severity} />
                          <span>{i.occurrences} occurrences</span>
                          <span>last {relTime(i.lastSeenAt)}</span>
                        </div>
                      </button>
                    </li>
                  ))}
                </ul>
                <Pagination page={res.data.page} totalPages={res.data.totalPages} total={res.data.totalItems} onPage={setPage} />
              </>
            )}
        </Panel>
        {selected ? <IncidentDetail id={selected} onChange={res.reload} /> : (
          <Panel><EmptyState icon={<Brain className="h-5 w-5" />} title="Select an incident">PulsePilot briefs you on it from the recorded attempts: what happened, what probably caused it, and what the playbooks allow.</EmptyState></Panel>
        )}
      </div>
    </>
  )
}

function IncidentDetail({ id, onChange }: { id: number; onChange: () => void }) {
  const inc = useApi<Incident>(`/incidents/${id}`, { refreshMs: 6000 })
  const brief = useApi<IncidentBriefing>(`/pulsepilot/incidents/${id}`)
  const { can } = useAuth()
  const { busy, run } = useAction()
  const [resolving, setResolving] = useState(false)
  const [note, setNote] = useState('')

  if (inc.error) return <ErrorState error={inc.error} onRetry={inc.reload} />
  if (!inc.data) return <Skeleton className="h-96" />
  const i = inc.data
  const done = () => { void inc.reload(); onChange() }

  return (
    <div className="space-y-5">
      <Panel title={i.title} aside={<StatusPill value={i.status} />}>
        <p className="text-[13.5px] text-muted">{i.summary}</p>
        <dl className="mt-4 grid grid-cols-2 gap-x-6 gap-y-2 text-[13px]">
          <dt className="text-faint">Destination</dt><dd className="text-ink">{i.destination ?? '—'}</dd>
          <dt className="text-faint">Failure</dt><dd className="text-ink">{humanize(i.failureCode)}</dd>
          <dt className="text-faint">First seen</dt><dd className="text-ink">{fmtDateTime(i.firstSeenAt)}</dd>
          <dt className="text-faint">Last seen</dt><dd className="text-ink">{fmtDateTime(i.lastSeenAt)}</dd>
          {i.acknowledgedBy && <><dt className="text-faint">Acknowledged by</dt><dd className="text-ink">{i.acknowledgedBy}</dd></>}
          {i.resolutionNote && <><dt className="text-faint">Resolution</dt><dd className="text-ink">{i.resolutionNote}</dd></>}
        </dl>
        {can('OPERATOR') && i.status !== 'RESOLVED' && (
          <div className="mt-5 flex gap-2 border-t border-hairline/70 pt-4">
            {i.status === 'OPEN' && <Button icon={<Eye className="h-4 w-4" />} busy={busy === 'ack'}
              onClick={async () => { await run('ack', () => api.post(`/incidents/${id}/acknowledge`), () => 'Acknowledged'); done() }}>Acknowledge</Button>}
            <Button variant="primary" icon={<CheckCircle2 className="h-4 w-4" />} onClick={() => setResolving(true)}>Resolve</Button>
          </div>
        )}
      </Panel>

      <Panel title="PulsePilot briefing" aside={<span>Rule-based, from recorded data</span>}>
        {brief.error ? <ErrorState error={brief.error} onRetry={brief.reload} /> : !brief.data ? <Skeleton className="h-40" /> : (
          <div className="space-y-5">
            <p className="text-[14px] leading-relaxed text-ink">{brief.data.narrative}</p>
            <FactsList facts={brief.data.facts} />
            <CausesList causes={brief.data.suspectedCauses} />
            <RecommendationsList recs={brief.data.recommendations} />
          </div>
        )}
      </Panel>

      <Modal open={resolving} onClose={() => setResolving(false)} title="Resolve incident"
        footer={<><Button variant="ghost" onClick={() => setResolving(false)}>Cancel</Button>
          <Button variant="primary" busy={busy === 'resolve'} onClick={async () => {
            const r = await run('resolve', () => api.post(`/incidents/${id}/resolve`, { note: note.trim() || undefined }), () => 'Incident resolved')
            if (r) { setResolving(false); setNote(''); done() }
          }}>Resolve incident</Button></>}>
        <p className="mb-3">If the pattern happens again, a new incident opens.</p>
        <Field label="Resolution note"><input className={inputClass} value={note} onChange={(e) => setNote(e.target.value)} maxLength={500} /></Field>
      </Modal>
    </div>
  )
}
