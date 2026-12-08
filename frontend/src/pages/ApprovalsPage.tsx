import { AnimatePresence, motion } from 'framer-motion'
import { Check, Clock, ShieldCheck, X } from 'lucide-react'
import { useState } from 'react'
import { api } from '../api/client'
import type { Approval, Page } from '../api/types'
import { Button, cx, EmptyState, ErrorState, Field, inputClass, LoadingRows, Modal, PageHeader, Pagination, Panel, StatusPill, td, th } from '../components/ui'
import { useAction } from '../hooks/useAction'
import { useApi } from '../hooks/useApi'
import { useAuth } from '../hooks/AuthContext'
import { fmtDateTime, humanize, relTime } from '../lib/format'

export function ApprovalsPage() {
  const { session, can } = useAuth()
  const pending = useApi<Approval[]>('/approvals/pending', { refreshMs: 5000 })
  const [page, setPage] = useState(0)
  const history = useApi<Page<Approval>>('/approvals', { params: { page, size: 20 }, refreshMs: 15000 })
  const { busy, run } = useAction()
  const [rejecting, setRejecting] = useState<Approval | null>(null)
  const [comment, setComment] = useState('')

  const refresh = () => { void pending.reload(); void history.reload() }

  return (
    <>
      <PageHeader title="Approvals"
        description="Bulk replays and policy changes wait here. An administrator who did not make the request approves it, and the action runs only then. Requests expire if nobody decides." />

      <Panel title="Waiting for a decision" className="mb-5" padded={false}>
        {pending.error ? <div className="p-5"><ErrorState error={pending.error} onRetry={pending.reload} /></div> : !pending.data ? <LoadingRows rows={2} /> :
          pending.data.length === 0 ? <EmptyState icon={<ShieldCheck className="h-5 w-5" />} title="Nothing to approve">New requests from operators and PulsePilot recommendations appear here.</EmptyState> : (
            <ul className="divide-y divide-hairline/60">
              <AnimatePresence initial={false}>
                {pending.data.map((a) => {
                  const own = a.requestedBy === session?.username
                  return (
                    <motion.li key={a.id} layout initial={{ opacity: 0 }} animate={{ opacity: 1 }} exit={{ opacity: 0, height: 0 }} className="grid gap-4 px-5 py-4 lg:grid-cols-[minmax(0,1fr)_auto]">
                      <div className="min-w-0">
                        <div className="flex flex-wrap items-center gap-2">
                          <span className="text-[15px] font-medium text-ink">{humanize(a.action.actionType)}</span>
                          {a.action.affectedCount > 0 && <span className="text-[13px] text-muted">{a.action.affectedCount} events</span>}
                          {a.action.destination && <span className="text-[13px] text-muted">· {a.action.destination}</span>}
                        </div>
                        <p className="mt-1 text-[13.5px] text-muted">{a.action.reason}</p>
                        <details className="mt-2 text-[12.5px] text-faint">
                          <summary className="cursor-pointer hover:text-muted">Exact parameters</summary>
                          <pre className="mt-2 max-h-48 overflow-auto rounded-[10px] bg-deep p-3 font-mono text-[12px] text-muted">{JSON.stringify(a.action.parameters, null, 2)}</pre>
                        </details>
                        <div className="mt-2 flex flex-wrap gap-x-4 text-[12.5px] text-faint">
                          <span>Requested by {a.requestedBy} {relTime(a.requestedAt)}</span>
                          <span className="inline-flex items-center gap-1"><Clock className="h-3.5 w-3.5" />Expires {relTime(a.expiresAt)}</span>
                        </div>
                      </div>
                      {can('ADMIN') && (
                        <div className="flex items-start gap-2">
                          <Button variant="danger" icon={<X className="h-4 w-4" />} onClick={() => setRejecting(a)}>Reject</Button>
                          <Button variant="primary" icon={<Check className="h-4 w-4" />} busy={busy === `ap-${a.id}`} disabled={own}
                            title={own ? 'You requested this, so another administrator must approve it' : undefined}
                            onClick={async () => {
                              const r = await run(`ap-${a.id}`, () => api.post<Approval>(`/approvals/${a.id}/approve`, {}).then((x) => x.data),
                                (x) => `Approved. ${x.action.result ?? ''}`.trim())
                              if (r) refresh()
                            }}>Approve and run</Button>
                        </div>
                      )}
                      {own && can('ADMIN') && <p className="text-[12.5px] text-warn lg:col-span-2">You made this request, so another administrator has to approve it.</p>}
                    </motion.li>
                  )
                })}
              </AnimatePresence>
            </ul>
          )}
      </Panel>

      <Panel title="Decision history" padded={false}>
        {history.error ? <div className="p-5"><ErrorState error={history.error} onRetry={history.reload} /></div> : !history.data ? <LoadingRows /> :
          history.data.items.length === 0 ? <EmptyState title="No decisions yet" /> : (
            <>
              <div className="overflow-x-auto">
                <table className="w-full min-w-[860px] text-[13.5px]">
                  <thead className="border-b border-hairline/70"><tr>
                    <th className={th}>Requested</th><th className={th}>Action</th><th className={th}>Decision</th><th className={th}>Requested by</th><th className={th}>Decided by</th><th className={th}>Comment or result</th>
                  </tr></thead>
                  <tbody className="divide-y divide-hairline/50">
                    {history.data.items.map((a) => (
                      <tr key={a.id} className="align-top">
                        <td className={cx(td, 'whitespace-nowrap text-faint')}>{fmtDateTime(a.requestedAt)}</td>
                        <td className={cx(td, 'text-ink')}>{humanize(a.action.actionType)}{a.action.affectedCount > 0 && <span className="text-faint"> · {a.action.affectedCount}</span>}</td>
                        <td className={td}><StatusPill value={a.decision} /></td>
                        <td className={cx(td, 'text-muted')}>{a.requestedBy}</td>
                        <td className={cx(td, 'text-muted')}>{a.decidedBy ?? '—'}</td>
                        <td className={cx(td, 'max-w-[320px] text-muted')}>{a.comment ?? a.action.result ?? '—'}</td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
              <Pagination page={history.data.page} totalPages={history.data.totalPages} total={history.data.totalItems} onPage={setPage} />
            </>
          )}
      </Panel>

      <Modal open={!!rejecting} onClose={() => setRejecting(null)} title="Reject request"
        footer={<><Button variant="ghost" onClick={() => setRejecting(null)}>Cancel</Button>
          <Button variant="danger" busy={busy === 'reject'} disabled={comment.trim().length < 3}
            onClick={async () => {
              if (!rejecting) return
              const r = await run('reject', () => api.post(`/approvals/${rejecting.id}/reject`, { comment: comment.trim() }), () => 'Request rejected')
              if (r) { setRejecting(null); setComment(''); refresh() }
            }}>Reject request</Button></>}>
        <p className="mb-3">The requester sees your comment. Nothing runs.</p>
        <Field label="Why"><input className={inputClass} value={comment} onChange={(e) => setComment(e.target.value)} maxLength={500} /></Field>
      </Modal>
    </>
  )
}
