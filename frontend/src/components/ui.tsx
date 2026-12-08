import { animate, AnimatePresence, motion, useReducedMotion } from 'framer-motion'
import { AlertTriangle, Inbox, Loader2, RefreshCw, X } from 'lucide-react'
import { useEffect, useRef, useState, type ButtonHTMLAttributes, type ReactNode } from 'react'
import type { ApiError } from '../api/types'
import { tone } from '../lib/status'

export function cx(...c: (string | false | null | undefined)[]) { return c.filter(Boolean).join(' ') }

export function PageHeader({ title, description, actions }: { title: string; description?: ReactNode; actions?: ReactNode }) {
  return (
    <header className="mb-6 flex flex-wrap items-end justify-between gap-4">
      <div className="max-w-2xl">
        <h1 className="text-[26px] font-semibold leading-tight tracking-[-0.01em] text-ink">{title}</h1>
        {description && <p className="mt-1.5 text-[14.5px] leading-relaxed text-muted">{description}</p>}
      </div>
      {actions && <div className="flex flex-wrap items-center gap-2">{actions}</div>}
    </header>
  )
}

export function Panel({ title, aside, children, className, padded = true }: {
  title?: ReactNode; aside?: ReactNode; children: ReactNode; className?: string; padded?: boolean
}) {
  return (
    <section className={cx('rounded-[var(--radius-panel)] border border-hairline bg-panel/80', className)}>
      {(title || aside) && (
        <div className="flex items-center justify-between gap-3 border-b border-hairline/70 px-5 py-3.5">
          <h2 className="text-[14.5px] font-medium text-ink">{title}</h2>
          {aside && <div className="flex items-center gap-2 text-[13px] text-muted">{aside}</div>}
        </div>
      )}
      <div className={padded ? 'p-5' : ''}>{children}</div>
    </section>
  )
}

export function StatusPill({ value, label }: { value: string | null | undefined; label?: string }) {
  const t = tone(value)
  return (
    <motion.span
      key={value ?? ''}
      initial={{ opacity: 0.4, scale: 0.94 }}
      animate={{ opacity: 1, scale: 1 }}
      transition={{ duration: 0.25 }}
      className={cx('inline-flex items-center gap-1.5 whitespace-nowrap rounded-full px-2.5 py-0.5 text-[12.5px] font-medium', t.fg, t.bg)}
    >
      <span className={cx('h-1.5 w-1.5 rounded-full', t.dot)} aria-hidden />
      {label ?? t.label}
    </motion.span>
  )
}

type Variant = 'primary' | 'secondary' | 'ghost' | 'danger'
export function Button({ variant = 'secondary', busy, icon, children, className, ...rest }:
  ButtonHTMLAttributes<HTMLButtonElement> & { variant?: Variant; busy?: boolean; icon?: ReactNode }) {
  const styles: Record<Variant, string> = {
    primary: 'bg-signal text-white hover:bg-[#5d99ff] shadow-[0_0_0_1px_rgba(76,141,255,0.5),0_8px_24px_-12px_rgba(76,141,255,0.8)]',
    secondary: 'border border-hairline bg-raised text-ink hover:border-[#2f4166] hover:bg-[#1b2843]',
    ghost: 'text-muted hover:bg-raised hover:text-ink',
    danger: 'border border-bad/40 bg-bad/10 text-bad hover:bg-bad/20',
  }
  return (
    <button
      {...rest}
      disabled={rest.disabled || busy}
      className={cx('inline-flex h-9 items-center justify-center gap-2 whitespace-nowrap rounded-[10px] px-3.5 text-[13.5px] font-medium transition-colors disabled:cursor-not-allowed disabled:opacity-50', styles[variant], className)}
    >
      {busy ? <Loader2 className="h-4 w-4 animate-spin" aria-hidden /> : icon}
      {children}
    </button>
  )
}

/** Animated number that counts from its previous value when real data changes. */
export function CountUp({ value, format = (n) => Math.round(n).toLocaleString('en-US') }: { value: number | null; format?: (n: number) => string }) {
  const reduce = useReducedMotion()
  const [display, setDisplay] = useState<number | null>(value)
  const prev = useRef<number | null>(value)
  useEffect(() => {
    if (value === null) { setDisplay(null); return }
    const from = prev.current ?? 0
    prev.current = value
    if (reduce || from === value) { setDisplay(value); return }
    const controls = animate(from, value, { duration: 0.7, ease: [0.22, 1, 0.36, 1], onUpdate: setDisplay })
    return () => controls.stop()
  }, [value, reduce])
  return <span className="tabular">{display === null ? '—' : format(display)}</span>
}

export function Metric({ label, value, format, hint, accent }: {
  label: string; value: number | null; format?: (n: number) => string; hint?: ReactNode; accent?: string
}) {
  return (
    <div className="min-w-0">
      <div className="text-[13px] text-muted">{label}</div>
      <div className={cx('mt-1 text-[28px] font-semibold leading-none tracking-[-0.02em]', accent ?? 'text-ink')}>
        <CountUp value={value} format={format} />
      </div>
      {hint && <div className="mt-1.5 text-[12.5px] text-faint">{hint}</div>}
    </div>
  )
}

export function Skeleton({ className }: { className?: string }) {
  return <div className={cx('skeleton rounded-md', className)} aria-hidden />
}

export function LoadingRows({ rows = 6 }: { rows?: number }) {
  return (
    <div className="space-y-2.5 p-5" role="status" aria-label="Loading">
      {Array.from({ length: rows }).map((_, i) => <Skeleton key={i} className="h-9 w-full" />)}
    </div>
  )
}

export function EmptyState({ icon, title, children, action }: { icon?: ReactNode; title: string; children?: ReactNode; action?: ReactNode }) {
  return (
    <div className="flex flex-col items-center justify-center px-6 py-14 text-center">
      <div className="mb-4 grid h-12 w-12 place-items-center rounded-2xl border border-hairline bg-deep text-faint">
        {icon ?? <Inbox className="h-5 w-5" />}
      </div>
      <p className="text-[15px] font-medium text-ink">{title}</p>
      {children && <p className="mt-1.5 max-w-md text-[13.5px] leading-relaxed text-muted">{children}</p>}
      {action && <div className="mt-5">{action}</div>}
    </div>
  )
}

export function ErrorState({ error, onRetry }: { error: ApiError; onRetry?: () => void }) {
  return (
    <div role="alert" className="flex items-start gap-3 rounded-xl border border-bad/30 bg-bad/8 p-4">
      <AlertTriangle className="mt-0.5 h-5 w-5 shrink-0 text-bad" aria-hidden />
      <div className="min-w-0 flex-1">
        <p className="text-[14px] font-medium text-ink">{error.message}</p>
        {error.details.length > 0 && (
          <ul className="mt-1 list-disc pl-5 text-[13px] text-muted">{error.details.map((d) => <li key={d}>{d}</li>)}</ul>
        )}
      </div>
      {onRetry && <Button variant="ghost" onClick={onRetry} icon={<RefreshCw className="h-4 w-4" />}>Try again</Button>}
    </div>
  )
}

export function Field({ label, hint, children }: { label: string; hint?: string; children: ReactNode }) {
  return (
    <label className="block">
      <span className="mb-1.5 block text-[13px] text-muted">{label}</span>
      {children}
      {hint && <span className="mt-1 block text-[12px] text-faint">{hint}</span>}
    </label>
  )
}

export const inputClass = 'h-9 w-full rounded-[10px] border border-hairline bg-deep px-3 text-[14px] text-ink placeholder:text-faint focus:border-signal focus:outline-none'

export function Modal({ open, onClose, title, children, footer }: { open: boolean; onClose: () => void; title: string; children: ReactNode; footer?: ReactNode }) {
  useEffect(() => {
    if (!open) return
    const onKey = (e: KeyboardEvent) => { if (e.key === 'Escape') onClose() }
    window.addEventListener('keydown', onKey)
    return () => window.removeEventListener('keydown', onKey)
  }, [open, onClose])
  return (
    <AnimatePresence>
      {open && (
        <motion.div className="fixed inset-0 z-50 grid place-items-center bg-abyss/70 p-4" initial={{ opacity: 0 }} animate={{ opacity: 1 }} exit={{ opacity: 0 }} onClick={onClose}>
          <motion.div
            role="dialog" aria-modal="true" aria-label={title}
            className="glass w-full max-w-lg rounded-[var(--radius-shell)] border border-hairline shadow-2xl"
            initial={{ y: 16, opacity: 0 }} animate={{ y: 0, opacity: 1 }} exit={{ y: 8, opacity: 0 }}
            transition={{ type: 'spring', stiffness: 380, damping: 32 }}
            onClick={(e) => e.stopPropagation()}
          >
            <div className="flex items-center justify-between border-b border-hairline px-5 py-4">
              <h2 className="text-[16px] font-semibold">{title}</h2>
              <button onClick={onClose} className="rounded-md p-1 text-muted hover:text-ink" aria-label="Close"><X className="h-4 w-4" /></button>
            </div>
            <div className="px-5 py-4 text-[14px] text-muted">{children}</div>
            {footer && <div className="flex justify-end gap-2 border-t border-hairline px-5 py-3.5">{footer}</div>}
          </motion.div>
        </motion.div>
      )}
    </AnimatePresence>
  )
}

export function Pagination({ page, totalPages, onPage, total }: { page: number; totalPages: number; total: number; onPage: (p: number) => void }) {
  if (totalPages <= 1) return <div className="px-5 py-3 text-[12.5px] text-faint">{total.toLocaleString()} total</div>
  return (
    <div className="flex items-center justify-between border-t border-hairline/70 px-5 py-3 text-[13px] text-muted">
      <span>{total.toLocaleString()} total · page {page + 1} of {totalPages}</span>
      <div className="flex gap-2">
        <Button variant="ghost" disabled={page === 0} onClick={() => onPage(page - 1)}>Previous</Button>
        <Button variant="ghost" disabled={page + 1 >= totalPages} onClick={() => onPage(page + 1)}>Next</Button>
      </div>
    </div>
  )
}

export const th = 'px-5 py-2.5 text-left text-[12.5px] font-medium text-faint'
export const td = 'px-5 py-3 align-middle'
