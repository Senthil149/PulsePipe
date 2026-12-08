import { LogOut } from 'lucide-react'
import { useState } from 'react'
import type { AuditEntry, EventType, Page } from '../api/types'
import { Button, cx, EmptyState, ErrorState, LoadingRows, PageHeader, Pagination, Panel, Skeleton, td, th } from '../components/ui'
import { useApi } from '../hooks/useApi'
import { useAuth } from '../hooks/AuthContext'
import { fmtDateTime, humanize } from '../lib/format'

type Settings = Record<'worker' | 'retry' | 'circuit' | 'approval' | 'ingestion' | 'simulator', Record<string, unknown>>

export function SettingsPage() {
  const { session, logout, can } = useAuth()
  const settings = useApi<Settings>('/settings')
  const types = useApi<EventType[]>('/event-types')

  return (
    <>
      <PageHeader title="Settings"
        description="The configuration this instance is running with. It is set through environment variables at deploy time; secrets are never shown here." />
      <div className="space-y-5">
        <Panel title="Your session">
          <div className="flex flex-wrap items-center justify-between gap-4 text-[13.5px]">
            <div>
              <div className="text-ink">{session?.username} <span className="text-muted">· {humanize(session?.role)}</span></div>
              <div className="text-faint">Token expires {fmtDateTime(session?.expiresAt)}. Viewers read; operators replay and request; admins approve and manage keys.</div>
            </div>
            <Button icon={<LogOut className="h-4 w-4" />} onClick={logout}>Sign out</Button>
          </div>
        </Panel>

        {settings.error ? <ErrorState error={settings.error} onRetry={settings.reload} /> : !settings.data ? <Skeleton className="h-48" /> : (
          <div className="grid gap-5 md:grid-cols-2 xl:grid-cols-3">
            {(Object.keys(settings.data) as (keyof Settings)[]).map((group) => (
              <Panel key={group} title={humanize(group)}>
                <dl className="grid grid-cols-[minmax(0,1fr)_auto] gap-x-4 gap-y-1.5 text-[13px]">
                  {Object.entries(settings.data![group]).sort(([a], [b]) => a.localeCompare(b)).map(([k, v]) => (
                    <div key={k} className="contents">
                      <dt className="text-muted">{k.replace(/([A-Z])/g, ' $1').toLowerCase()}</dt>
                      <dd className="tabular text-right font-mono text-[12.5px] text-ink">{String(v)}</dd>
                    </div>
                  ))}
                </dl>
              </Panel>
            ))}
          </div>
        )}

        <Panel title="Event types" padded={false}>
          {types.error ? <div className="p-5"><ErrorState error={types.error} onRetry={types.reload} /></div> : !types.data ? <LoadingRows rows={4} /> : (
            <div className="overflow-x-auto">
              <table className="w-full min-w-[760px] text-[13.5px]">
                <thead className="border-b border-hairline/70"><tr>
                  <th className={th}>Type</th><th className={th}>Destination</th><th className={th}>Required fields</th><th className={cx(th, 'text-right')}>Max retries</th><th className={cx(th, 'text-right')}>Priority</th>
                </tr></thead>
                <tbody className="divide-y divide-hairline/50">
                  {types.data.map((t) => (
                    <tr key={t.code} className={cx('align-top', !t.enabled && 'opacity-50')}>
                      <td className={td}><div className="text-ink">{humanize(t.code)}</div><div className="text-[12px] text-faint">{t.description}</div></td>
                      <td className={cx(td, 'text-muted')}>{t.destination}</td>
                      <td className={cx(td, 'font-mono text-[12px] text-muted')}>{t.requiredFields.join(', ')}</td>
                      <td className={cx(td, 'tabular text-right text-muted')}>{t.maxRetries}</td>
                      <td className={cx(td, 'tabular text-right text-muted')}>{t.defaultPriority}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
        </Panel>

        {can('OPERATOR') && <AuditLog />}
      </div>
    </>
  )
}

function AuditLog() {
  const [page, setPage] = useState(0)
  const res = useApi<Page<AuditEntry>>('/audit', { params: { page, size: 25 }, refreshMs: 15000 })
  return (
    <Panel title="Audit log" aside={<span>Every login, replay, approval and override</span>} padded={false}>
      {res.error ? <div className="p-5"><ErrorState error={res.error} onRetry={res.reload} /></div> : !res.data ? <LoadingRows /> :
        res.data.items.length === 0 ? <EmptyState title="No audited actions yet" /> : (
          <>
            <div className="overflow-x-auto">
              <table className="w-full min-w-[820px] text-[13.5px]">
                <thead className="border-b border-hairline/70"><tr>
                  <th className={th}>When</th><th className={th}>Actor</th><th className={th}>Action</th><th className={th}>Subject</th><th className={th}>Details</th>
                </tr></thead>
                <tbody className="divide-y divide-hairline/50">
                  {res.data.items.map((a) => (
                    <tr key={a.id} className="align-top">
                      <td className={cx(td, 'whitespace-nowrap text-faint')}>{fmtDateTime(a.createdAt)}</td>
                      <td className={cx(td, 'text-ink')}>{a.actor}</td>
                      <td className={cx(td, 'text-muted')}>{humanize(a.action)}</td>
                      <td className={cx(td, 'font-mono text-[12px] text-muted')}>{a.entityType}{a.entityId ? ` ${a.entityId.length > 12 ? a.entityId.slice(0, 8) : a.entityId}` : ''}</td>
                      <td className={cx(td, 'max-w-[360px] truncate font-mono text-[12px] text-faint')} title={JSON.stringify(a.details)}>{JSON.stringify(a.details)}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
            <Pagination page={res.data.page} totalPages={res.data.totalPages} total={res.data.totalItems} onPage={setPage} />
          </>
        )}
    </Panel>
  )
}
