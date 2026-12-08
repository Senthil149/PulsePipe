import { motion, useReducedMotion } from 'framer-motion'
import { Brain, Lightbulb, ListChecks, RefreshCw, ShieldCheck, TrendingDown, TrendingUp } from 'lucide-react'
import { useState } from 'react'
import { Link } from 'react-router'
import { api } from '../api/client'
import type { Analysis, OperationResult, Recommendation } from '../api/types'
import { Button, cx, EmptyState, ErrorState, PageHeader, Panel, Skeleton, StatusPill, td, th } from '../components/ui'
import { useAction } from '../hooks/useAction'
import { useApi } from '../hooks/useApi'
import { useAuth } from '../hooks/AuthContext'
import { fmtNumber, fmtTime, humanize, relTime } from '../lib/format'

const windows = [15, 60, 360, 1440]

export function PulsePilotPage() {
  const [win, setWin] = useState(60)
  const res = useApi<Analysis>('/pulsepilot/analysis', { params: { windowMinutes: win }, refreshMs: 30000 })
  const reduce = useReducedMotion()
  const a = res.data

  return (
    <>
      <PageHeader title="PulsePilot"
        description="Reads the recorded attempts, circuits and incidents and explains them. Every fact carries the numbers it was counted from. It recommends; it never acts. Anything it suggests goes through the same approval flow as a person's request."
        actions={<>
          <div role="radiogroup" aria-label="Analysis window" className="flex rounded-[10px] border border-hairline bg-deep p-0.5">
            {windows.map((w) => (
              <button key={w} role="radio" aria-checked={win === w} onClick={() => setWin(w)}
                className={cx('rounded-[8px] px-2.5 py-1 text-[13px]', win === w ? 'bg-raised text-ink' : 'text-muted hover:text-ink')}>
                {w < 60 ? `${w} min` : `${w / 60} h`}
              </button>
            ))}
          </div>
          <Button variant="ghost" icon={<RefreshCw className="h-4 w-4" />} onClick={() => res.reload()}>Re-run</Button>
        </>}
      />
      {res.error ? <ErrorState error={res.error} onRetry={res.reload} /> : !a ? (
        <div className="space-y-5"><Skeleton className="h-32" /><Skeleton className="h-64" /></div>
      ) : (
        <div className="space-y-5">
          <motion.section key={a.generatedAt} initial={reduce ? false : { opacity: 0.4 }} animate={{ opacity: 1 }}
            className="relative overflow-hidden rounded-[var(--radius-panel)] border border-violet/30 bg-panel/80 p-6">
            <div className="pointer-events-none absolute -right-24 -top-24 h-64 w-64 rounded-full bg-violet/10 blur-3xl" aria-hidden />
            <div className="mb-3 flex items-center gap-2 text-[13px] text-muted">
              <Brain className="h-4 w-4 text-violet" aria-hidden />
              Briefing for the last {a.windowMinutes < 60 ? `${a.windowMinutes} minutes` : `${a.windowMinutes / 60} hour${a.windowMinutes === 60 ? '' : 's'}`} · {a.narrativeSource === 'DETERMINISTIC_TEMPLATE' ? 'written by deterministic templates' : `written by ${a.narrativeSource}`} · {fmtTime(a.generatedAt)}
            </div>
            <p className="max-w-[75ch] text-[16px] leading-relaxed text-ink">{a.narrative}</p>
            <p className="mt-3 text-[12.5px] text-faint">{a.disclaimer}</p>
          </motion.section>

          <div className="grid gap-5 xl:grid-cols-2">
            <Panel title="Facts" aside={<ListChecks className="h-4 w-4" aria-hidden />}><FactsList facts={a.facts} /></Panel>
            <Panel title="Suspected causes" aside={<Lightbulb className="h-4 w-4" aria-hidden />}>
              {a.suspectedCauses.length === 0 ? <p className="text-[13.5px] text-muted">No failure pattern in this window points to a cause.</p> : <CausesList causes={a.suspectedCauses} />}
            </Panel>
          </div>

          <Panel title="Recommendations" aside={<span>Approval-gated actions go to the Approvals queue</span>}>
            {a.recommendations.length === 0 ? <p className="text-[13.5px] text-muted">Nothing to recommend. Failures in this window, if any, are being handled by automatic retries.</p>
              : <RecommendationsList recs={a.recommendations} />}
          </Panel>

          <Panel title="Failure patterns" padded={false} aside={<span>{a.patterns.length} distinct</span>}>
            {a.patterns.length === 0 ? <EmptyState title="No failures in this window" /> : (
              <div className="overflow-x-auto">
                <table className="w-full min-w-[900px] text-[13.5px]">
                  <thead className="border-b border-hairline/70"><tr>
                    <th className={th}>Pattern</th><th className={th}>Destination</th><th className={cx(th, 'text-right')}>Occurrences</th>
                    <th className={th}>Trend</th><th className={th}>Outcome of affected events</th><th className={th}>Last seen</th>
                  </tr></thead>
                  <tbody className="divide-y divide-hairline/50">
                    {a.patterns.map((p) => (
                      <tr key={p.fingerprint} className="align-top">
                        <td className={cx(td, 'max-w-[340px]')}>
                          <div className="text-ink">{humanize(p.failureCode)} <span className="text-faint">· {humanize(p.category)}</span></div>
                          <div className="truncate font-mono text-[12px] text-faint" title={p.sampleMessage}>{p.normalizedMessage}</div>
                        </td>
                        <td className={cx(td, 'text-muted')}>{p.destination}</td>
                        <td className={cx(td, 'tabular text-right text-ink')}>{fmtNumber(p.occurrences)}<div className="text-[12px] text-faint">{p.affectedEvents} events</div></td>
                        <td className={cx(td, 'text-muted')}>
                          <span className="inline-flex items-center gap-1">
                            {p.trend === 'RISING' || p.trend.startsWith('SPIKE') ? <TrendingUp className="h-4 w-4 text-bad" /> : p.trend === 'DECLINING' || p.trend === 'SUBSIDED' ? <TrendingDown className="h-4 w-4 text-ok" /> : null}
                            {humanize(p.trend)}
                          </span>
                          <div className="tabular text-[12px] text-faint">{p.recentPerMinute.toFixed(1)}/min vs {p.baselinePerMinute.toFixed(1)}</div>
                        </td>
                        <td className={cx(td, 'text-[12.5px] text-muted')}>
                          {[['recovered', p.outcomes.recovered], ['retrying', p.outcomes.stillRetrying], ['dead-lettered', p.outcomes.deadLettered], ['quarantined', p.outcomes.quarantined], ['failed', p.outcomes.failed]]
                            .filter(([, n]) => Number(n) > 0).map(([k, n]) => `${n} ${k}`).join(', ') || '—'}
                        </td>
                        <td className={cx(td, 'whitespace-nowrap text-faint')}>{relTime(p.lastSeen)}</td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            )}
          </Panel>

          {a.anomalies.length > 0 && (
            <Panel title="Rate anomalies">
              <ul className="space-y-2 text-[13.5px]">
                {a.anomalies.map((x, i) => <li key={i} className="text-muted"><span className="text-ink">{x.subject}</span>: {x.description}</li>)}
              </ul>
            </Panel>
          )}
        </div>
      )}
    </>
  )
}

export function FactsList({ facts }: { facts: Analysis['facts'] }) {
  if (facts.length === 0) return <p className="text-[13.5px] text-muted">No facts recorded.</p>
  return (
    <ul className="space-y-2.5">
      {facts.map((f, i) => (
        <li key={i} className="text-[13.5px]">
          <div className="text-ink">{f.statement}</div>
          <div className="mt-0.5 font-mono text-[11.5px] text-faint">
            {Object.entries(f.evidence).map(([k, v]) => `${k}=${typeof v === 'object' ? JSON.stringify(v) : String(v)}`).join('  ')}
          </div>
        </li>
      ))}
    </ul>
  )
}

export function CausesList({ causes }: { causes: Analysis['suspectedCauses'] }) {
  if (causes.length === 0) return null
  return (
    <ul className="space-y-3">
      {causes.map((c, i) => (
        <li key={i} className="text-[13.5px]">
          <div className="flex items-start justify-between gap-3">
            <span className="text-ink">{c.statement}</span>
            <span className="shrink-0 text-[12px] text-muted">{humanize(c.confidence)} confidence</span>
          </div>
          <ul className="mt-1 list-disc pl-5 text-[12.5px] text-faint">{c.supportingEvidence.map((e) => <li key={e}>{e}</li>)}</ul>
        </li>
      ))}
    </ul>
  )
}

export function RecommendationsList({ recs }: { recs: Recommendation[] }) {
  const { can } = useAuth()
  const { busy, run } = useAction()
  const [requested, setRequested] = useState<Record<string, number>>({})
  if (recs.length === 0) return null

  return (
    <ul className="space-y-3">
      {recs.map((r) => {
        const replay = r.suggestedAction === 'REQUEST_BULK_REPLAY' || r.suggestedAction === 'REQUEST_BULK_REPLAY_AFTER_FIX'
        return (
          <li key={r.id} className="rounded-[12px] border border-hairline bg-deep/60 p-4">
            <div className="flex flex-wrap items-start justify-between gap-3">
              <div className="min-w-0 flex-1">
                <div className="flex flex-wrap items-center gap-2">
                  <StatusPill value={r.priority} label={`${humanize(r.priority)} priority`} />
                  <span className="text-[14px] font-medium text-ink">{r.title}</span>
                </div>
                <p className="mt-1.5 text-[13.5px] text-muted">{r.rationale}</p>
                <div className="mt-1 text-[12px] text-faint">Playbook {humanize(r.playbookCode)}{r.requiresApproval && ' · requires approval'}</div>
              </div>
              {replay && can('OPERATOR') && (
                requested[r.id] ? (
                  <Link to="/approvals" className="inline-flex items-center gap-1.5 text-[13px] text-violet hover:underline"><ShieldCheck className="h-4 w-4" />Approval #{requested[r.id]} filed</Link>
                ) : (
                  <Button busy={busy === r.id} icon={<ShieldCheck className="h-4 w-4" />}
                    onClick={async () => {
                      const res = await run(r.id, () => api.post<OperationResult>('/dlq/bulk-replay', { ...r.actionParameters, reason: `PulsePilot recommendation: ${r.title}` }).then((x) => x.data), (x) => x.message)
                      if (res?.approvalId) setRequested((m) => ({ ...m, [r.id]: res.approvalId! }))
                    }}>
                    Request approval
                  </Button>
                )
              )}
              {r.suggestedAction === 'REVIEW_POLICY' && <Link to="/recovery"><Button variant="ghost">Review policy</Button></Link>}
            </div>
          </li>
        )
      })}
    </ul>
  )
}
