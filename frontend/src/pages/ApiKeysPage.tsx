import { Copy, KeyRound, Plus, Trash2 } from 'lucide-react'
import { useState } from 'react'
import { api } from '../api/client'
import type { ApiKey } from '../api/types'
import { Button, cx, EmptyState, ErrorState, Field, inputClass, LoadingRows, Modal, PageHeader, Panel, td, th } from '../components/ui'
import { useToast } from '../components/Toast'
import { useAction } from '../hooks/useAction'
import { useApi } from '../hooks/useApi'
import { fmtDateTime, relTime } from '../lib/format'

interface Created { key: ApiKey; plaintextKey: string; warning: string }

export function ApiKeysPage() {
  const res = useApi<ApiKey[]>('/api-keys')
  const { busy, run } = useAction()
  const toast = useToast()
  const [creating, setCreating] = useState(false)
  const [name, setName] = useState('')
  const [tenant, setTenant] = useState('')
  const [created, setCreated] = useState<Created | null>(null)
  const [revoking, setRevoking] = useState<ApiKey | null>(null)
  const tenantOk = /^[a-z0-9][a-z0-9-]*$/.test(tenant)

  return (
    <>
      <PageHeader title="API keys"
        description="Producers send events with an X-API-Key header. Each key can only ingest and read events for its own tenant. Only a hash is stored, so a key is shown once, when you create it."
        actions={<Button variant="primary" icon={<Plus className="h-4 w-4" />} onClick={() => setCreating(true)}>Create key</Button>} />
      <Panel padded={false}>
        {res.error ? <div className="p-5"><ErrorState error={res.error} onRetry={res.reload} /></div> : !res.data ? <LoadingRows rows={3} /> :
          res.data.length === 0 ? <EmptyState icon={<KeyRound className="h-5 w-5" />} title="No API keys yet"
            action={<Button variant="primary" onClick={() => setCreating(true)}>Create the first key</Button>}>Create a key for each producer, so you can revoke one without affecting the others.</EmptyState> : (
            <div className="overflow-x-auto">
              <table className="w-full min-w-[760px] text-[13.5px]">
                <thead className="border-b border-hairline/70"><tr>
                  <th className={th}>Name</th><th className={th}>Key</th><th className={th}>Tenant</th><th className={th}>Created</th><th className={th}>Last used</th><th className={th}><span className="sr-only">Actions</span></th>
                </tr></thead>
                <tbody className="divide-y divide-hairline/50">
                  {res.data.map((k) => (
                    <tr key={k.id} className={cx(k.revokedAt && 'opacity-50')}>
                      <td className={cx(td, 'text-ink')}>{k.name}</td>
                      <td className={cx(td, 'font-mono text-[12.5px] text-muted')}>pp_{k.keyPrefix}_••••</td>
                      <td className={cx(td, 'text-muted')}>{k.tenantId}</td>
                      <td className={cx(td, 'text-muted')}>{fmtDateTime(k.createdAt)}<div className="text-[12px] text-faint">{k.createdBy}</div></td>
                      <td className={cx(td, 'text-muted')}>{k.lastUsedAt ? relTime(k.lastUsedAt) : 'Never'}</td>
                      <td className={cx(td, 'text-right')}>
                        {k.revokedAt ? <span className="text-[12.5px] text-faint">Revoked {relTime(k.revokedAt)}</span>
                          : <Button variant="ghost" icon={<Trash2 className="h-4 w-4" />} onClick={() => setRevoking(k)}>Revoke</Button>}
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
      </Panel>

      <Modal open={creating} onClose={() => setCreating(false)} title="Create API key"
        footer={<><Button variant="ghost" onClick={() => setCreating(false)}>Cancel</Button>
          <Button variant="primary" busy={busy === 'create'} disabled={!name.trim() || !tenantOk}
            onClick={async () => {
              const r = await run('create', () => api.post<Created>('/api-keys', { name: name.trim(), tenantId: tenant }).then((x) => x.data))
              if (r) { setCreating(false); setName(''); setTenant(''); setCreated(r); void res.reload() }
            }}>Create key</Button></>}>
        <div className="space-y-3">
          <Field label="Name" hint="Who uses it, e.g. checkout-service"><input className={inputClass} value={name} onChange={(e) => setName(e.target.value)} maxLength={100} /></Field>
          <Field label="Tenant" hint="Lowercase letters, digits and hyphens"><input className={inputClass} value={tenant} onChange={(e) => setTenant(e.target.value.toLowerCase())} maxLength={64} /></Field>
        </div>
      </Modal>

      <Modal open={!!created} onClose={() => setCreated(null)} title="Copy your key now"
        footer={<Button variant="primary" onClick={() => setCreated(null)}>I have stored it</Button>}>
        <p className="mb-3 text-warn">{created?.warning}</p>
        <div className="flex items-center gap-2">
          <code className="min-w-0 flex-1 break-all rounded-[10px] bg-deep p-3 font-mono text-[12.5px] text-ink">{created?.plaintextKey}</code>
          <Button aria-label="Copy key" icon={<Copy className="h-4 w-4" />}
            onClick={async () => { await navigator.clipboard?.writeText(created?.plaintextKey ?? ''); toast('ok', 'Key copied') }} />
        </div>
      </Modal>

      <Modal open={!!revoking} onClose={() => setRevoking(null)} title={`Revoke ${revoking?.name ?? ''}`}
        footer={<><Button variant="ghost" onClick={() => setRevoking(null)}>Cancel</Button>
          <Button variant="danger" busy={busy === 'revoke'} onClick={async () => {
            if (!revoking) return
            const r = await run('revoke', () => api.delete(`/api-keys/${revoking.id}`), () => `${revoking.name} revoked`)
            if (r) { setRevoking(null); void res.reload() }
          }}>Revoke key</Button></>}>
        Requests with this key are refused from now on. This cannot be undone; create a new key instead.
      </Modal>
    </>
  )
}
