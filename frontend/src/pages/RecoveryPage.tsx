import { Pencil, ShieldCheck, Zap } from 'lucide-react'
import { useState } from 'react'
import { Link } from 'react-router'
import { api } from '../api/client'
import type { OperationResult, Page, Playbook, RecoveryAction } from '../api/types'
import { Button, cx, EmptyState, ErrorState, Field, inputClass, LoadingRows, Modal, PageHeader, Pagination, Panel, StatusPill, td, th } from '../components/ui'
import { useAction } from '../hooks/useAction'
import { useApi } from '../hooks/useApi'
import { useAuth } from '../hooks/AuthContext'
import { fmtDateTime, humanize, relTime, shortId } from '../lib/format'

function fmtWindow(sec: number) { return sec % 3600 === 0 ? `${sec / 3600} h` : sec % 60 === 0 ? `${sec / 60} min` : `${sec} s` }

export function RecoveryPage() {
  const { can } = useAuth()
  const playbooks = useApi<Playbook[]>('/recovery/playbooks', { refreshMs: 15000 })
  const [actionsPage, setActionsPage] = useState(0)
  const [filter, setFilter] = useState('')
  const actions = useApi<Page<RecoveryAction>>('/recovery/actions', { params: { page: actionsPage, size: 25, playbook: filter || undefined }, refreshMs: 8000 })
  const [editing, setEditing] = useState<Playbook | null>(null)

  return (
    <>
      <PageHeader title="Recovery center"
        description="Playbooks are fixed rules, not models. Automatic ones run inside their rate limits and cooldowns; the rest wait for an administrator. Changing a playbook is itself an approval." />

      <Panel title="Playbooks" padded={false} className="mb-5">
        {playbooks.error ? <div className="p-5"><ErrorState error={playbooks.error} onRetry={playbooks.reload} /></div> : !playbooks.data ? <LoadingRows /> : (
          <div className="overflow-x-auto">
            <table className="w-full min-w-[980px] text-[13.5px]">
              <thead className="border-b border-hairline/70"><tr>
                <th className={th}>Playbook</th><th className={th}>When it applies</th><th className={th}>Action</th><th className={th}>Mode</th>
                <th className={th}>Guardrails</th><th className={th}>Used in window</th>{can('OPERATOR') && <th className={th}><span className="sr-only">Change</span></th>}
              </tr></thead>
              <tbody className="divide-y divide-hairline/50">
                {playbooks.data.map((p) => {
                  const pct = p.maxExecutions ? p.executionsInWindow / p.maxExecutions : 0
                  return (
                    <tr key={p.code} className={cx('align-top', !p.enabled && 'opacity-55')}>
                      <td className={td}>
                        <button className="text-left text-ink hover:text-signal" onClick={() => setFilter(filter === p.code ? '' : p.code)}>{p.name}</button>
                        <div className="font-mono text-[12px] text-faint">{p.code}{!p.enabled && ' · disabled'}</div>
                      </td>
                      <td className={cx(td, 'max-w-[300px] text-muted')}>{p.triggerCondition}<div className="text-[12px] text-faint">{p.eligibilityRule}</div></td>
                      <td className={cx(td, 'max-w-[220px] text-muted')}>{p.action}</td>
                      <td className={td}>
                        <span className={cx('inline-flex items-center gap-1.5 text-[12.5px]', p.mode === 'AUTOMATIC' ? 'text-cyan' : 'text-violet')}>
                          {p.mode === 'AUTOMATIC' ? <Zap className="h-3.5 w-3.5" /> : <ShieldCheck className="h-3.5 w-3.5" />}{p.mode === 'AUTOMATIC' ? 'Automatic' : 'Needs approval'}
                        </span>
                      </td>
                      <td className={cx(td, 'whitespace-nowrap text-[12.5px] text-muted')}>{p.maxExecutions} per {fmtWindow(p.executionWindowSeconds)}<div className="text-faint">cooldown {fmtWindow(p.cooldownSeconds)}</div></td>
                      <td className={cx(td, 'w-36')}>
                        <div className="tabular text-[12.5px] text-muted">{p.executionsInWindow} of {p.maxExecutions}</div>
                        <div className="mt-1 h-1 rounded-full bg-deep"><div className={cx('h-full rounded-full', pct >= 1 ? 'bg-bad' : pct > 0.7 ? 'bg-warn' : 'bg-signal')} style={{ width: `${Math.min(100, pct * 100)}%` }} /></div>
                      </td>
                      {can('OPERATOR') && <td className={cx(td, 'text-right')}><Button variant="ghost" icon={<Pencil className="h-4 w-4" />} onClick={() => setEditing(p)}>Change</Button></td>}
                    </tr>
                  )
                })}
              </tbody>
            </table>
          </div>
        )}
      </Panel>

      <Panel title={filter ? `Actions taken by ${humanize(filter)}` : 'Recovery actions'} aside={filter && <button className="hover:text-ink" onClick={() => setFilter('')}>Show all</button>} padded={false}>
        {actions.error ? <div className="p-5"><ErrorState error={actions.error} onRetry={actions.reload} /></div> : !actions.data ? <LoadingRows /> :
          actions.data.items.length === 0 ? <EmptyState title="No recovery actions yet">Actions are recorded each time a playbook or operator changes the course of an event.</EmptyState> : (
            <>
              <div className="overflow-x-auto">
                <table className="w-full min-w-[900px] text-[13.5px]">
                  <thead className="border-b border-hairline/70"><tr>
                    <th className={th}>When</th><th className={th}>Action</th><th className={th}>Status</th><th className={th}>Scope</th><th className={th}>Reason and result</th><th className={th}>By</th>
                  </tr></thead>
                  <tbody className="divide-y divide-hairline/50">
                    {actions.data.items.map((a) => (
                      <tr key={a.id} className="align-top">
                        <td className={cx(td, 'whitespace-nowrap text-faint')} title={fmtDateTime(a.createdAt)}>{relTime(a.createdAt)}</td>
                        <td className={td}><div className="text-ink">{humanize(a.actionType)}</div><div className="text-[12px] text-faint">{a.playbookCode ? humanize(a.playbookCode) : 'Manual'} · {humanize(a.mode)}</div></td>
                        <td className={td}><StatusPill value={a.status} /></td>
                        <td className={cx(td, 'text-muted')}>
                          {a.scopeKey && /^[0-9a-f-]{36}$/.test(a.scopeKey) ? <Link className="font-mono text-signal hover:underline" to={`/events/${a.scopeKey}`}>{shortId(a.scopeKey)}</Link> : (a.destination ?? a.scopeKey ?? '—')}
                          {a.affectedCount > 0 && <div className="text-[12px] text-faint">{a.affectedCount} events</div>}
                        </td>
                        <td className={cx(td, 'max-w-[380px] text-muted')}>{a.reason}{a.result && <div className="text-[12px] text-faint">{a.result}</div>}</td>
                        <td className={cx(td, 'text-muted')}>{a.triggeredBy}</td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
              <Pagination page={actions.data.page} totalPages={actions.data.totalPages} total={actions.data.totalItems} onPage={setActionsPage} />
            </>
          )}
      </Panel>

      {editing && <ChangeModal playbook={editing} onClose={() => setEditing(null)} />}
    </>
  )
}

function ChangeModal({ playbook, onClose }: { playbook: Playbook; onClose: () => void }) {
  const { busy, run } = useAction()
  const [enabled, setEnabled] = useState(playbook.enabled)
  const [max, setMax] = useState(playbook.maxExecutions)
  const [cooldown, setCooldown] = useState(playbook.cooldownSeconds)
  const [win, setWin] = useState(playbook.executionWindowSeconds)
  const [reason, setReason] = useState('')
  const changed = enabled !== playbook.enabled || max !== playbook.maxExecutions || cooldown !== playbook.cooldownSeconds || win !== playbook.executionWindowSeconds

  return (
    <Modal open onClose={onClose} title={`Change ${playbook.name}`}
      footer={<><Button variant="ghost" onClick={onClose}>Cancel</Button>
        <Button variant="primary" busy={busy === 'save'} disabled={!changed || reason.trim().length < 3}
          onClick={async () => {
            const r = await run('save', () => api.put<OperationResult>(`/recovery/playbooks/${playbook.code}`, {
              enabled: enabled !== playbook.enabled ? enabled : undefined,
              maxExecutions: max !== playbook.maxExecutions ? max : undefined,
              cooldownSeconds: cooldown !== playbook.cooldownSeconds ? cooldown : undefined,
              executionWindowSeconds: win !== playbook.executionWindowSeconds ? win : undefined,
              reason: reason.trim(),
            }).then((x) => x.data), (x) => x.message)
            if (r) onClose()
          }}>Send for approval</Button></>}>
      <p className="mb-4">Policy changes never apply directly. This files a request that a different administrator must approve.</p>
      <label className="mb-3 flex items-center gap-2.5 text-ink">
        <input type="checkbox" checked={enabled} onChange={(e) => setEnabled(e.target.checked)} className="h-4 w-4 accent-[#4C8DFF]" /> Playbook enabled
      </label>
      <div className="grid grid-cols-3 gap-3">
        <Field label="Max runs"><input type="number" min={1} className={inputClass} value={max} onChange={(e) => setMax(Number(e.target.value))} /></Field>
        <Field label="Window, s"><input type="number" min={60} className={inputClass} value={win} onChange={(e) => setWin(Number(e.target.value))} /></Field>
        <Field label="Cooldown, s"><input type="number" min={0} className={inputClass} value={cooldown} onChange={(e) => setCooldown(Number(e.target.value))} /></Field>
      </div>
      <div className="mt-3"><Field label="Reason"><input className={inputClass} value={reason} onChange={(e) => setReason(e.target.value)} maxLength={500} /></Field></div>
    </Modal>
  )
}
