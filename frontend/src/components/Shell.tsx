import { AnimatePresence, motion, useReducedMotion } from 'framer-motion'
import {
  Activity, BarChart3, Brain, CircuitBoard, FileKey2, Gauge, History, Inbox, LayoutDashboard, ListTree,
  LogOut, Menu, Moon, Settings, ShieldCheck, Siren, Sun, Webhook, Wrench, X,
} from 'lucide-react'
import { Suspense, useEffect, useState, type ReactNode } from 'react'
import { NavLink, Outlet, useLocation } from 'react-router'
import { useAuth } from '../hooks/AuthContext'
import { useLive } from '../hooks/LiveContext'
import { cx } from './ui'
import { Logo } from './Logo'
import { ErrorBoundary } from './ErrorBoundary'

interface Item { to: string; label: string; icon: ReactNode; badge?: (m: ReturnType<typeof useLive>['metrics']) => number | null; role?: 'ADMIN' }
const groups: { label: string; items: Item[] }[] = [
  { label: 'Monitor', items: [
    { to: '/', label: 'Overview', icon: <LayoutDashboard /> },
    { to: '/pipeline', label: 'Live pipeline', icon: <Activity /> },
    { to: '/analytics', label: 'Analytics', icon: <BarChart3 /> },
  ] },
  { label: 'Events', items: [
    { to: '/events', label: 'Event explorer', icon: <ListTree /> },
    { to: '/attempts', label: 'Processing attempts', icon: <History /> },
    { to: '/dlq', label: 'Dead letter queue', icon: <Inbox />, badge: (m) => m ? m.deadLetter + m.failed + m.quarantined : null },
  ] },
  { label: 'Recovery', items: [
    { to: '/recovery', label: 'Recovery center', icon: <Wrench /> },
    { to: '/approvals', label: 'Approvals', icon: <ShieldCheck />, badge: (m) => m?.pendingApprovals ?? null },
    { to: '/circuits', label: 'Circuit breakers', icon: <CircuitBoard /> },
    { to: '/incidents', label: 'Incidents', icon: <Siren />, badge: (m) => m?.openIncidents ?? null },
    { to: '/pulsepilot', label: 'PulsePilot', icon: <Brain /> },
  ] },
  { label: 'Administration', items: [
    { to: '/destinations', label: 'Destinations', icon: <Webhook /> },
    { to: '/api-keys', label: 'API keys', icon: <FileKey2 />, role: 'ADMIN' },
    { to: '/settings', label: 'Settings', icon: <Settings /> },
  ] },
]

function Nav({ onNavigate }: { onNavigate?: () => void }) {
  const { metrics } = useLive()
  const { can } = useAuth()
  return (
    <nav aria-label="Main" className="flex flex-col gap-6">
      {groups.map((g) => (
        <div key={g.label}>
          <div className="mb-1.5 px-3 text-[12px] text-faint">{g.label}</div>
          <ul className="space-y-0.5">
            {g.items.filter((i) => !i.role || can(i.role)).map((i) => {
              const badge = i.badge?.(metrics) ?? 0
              return (
                <li key={i.to}>
                  <NavLink to={i.to} end={i.to === '/'} onClick={onNavigate}
                    className={({ isActive }) => cx(
                      'group relative flex items-center gap-3 rounded-[10px] px-3 py-2 text-[14px] transition-colors',
                      isActive ? 'text-ink' : 'text-muted hover:bg-raised/60 hover:text-ink')}>
                    {({ isActive }) => (
                      <>
                        {isActive && <motion.span layoutId="nav-active" className="absolute inset-0 rounded-[10px] border border-signal/30 bg-signal/10" transition={{ type: 'spring', stiffness: 500, damping: 40 }} />}
                        <span className={cx('relative [&>svg]:h-[17px] [&>svg]:w-[17px]', isActive ? 'text-signal' : 'text-faint group-hover:text-muted')}>{i.icon}</span>
                        <span className="relative flex-1">{i.label}</span>
                        {badge > 0 && <span className="relative rounded-full bg-raised px-1.5 text-[11.5px] tabular text-ink ring-1 ring-hairline">{badge > 999 ? '999+' : badge}</span>}
                      </>
                    )}
                  </NavLink>
                </li>
              )
            })}
          </ul>
        </div>
      ))}
    </nav>
  )
}

function LiveIndicator() {
  const { connected, metrics } = useLive()
  return (
    <div className="flex items-center gap-2 text-[13px] text-muted" title={connected ? 'Receiving live updates from the server' : 'Live updates disconnected; retrying'}>
      <span className="relative flex h-2.5 w-2.5">
        {connected && <span className="absolute inline-flex h-full w-full animate-ping rounded-full bg-ok opacity-50 motion-reduce:hidden" />}
        <span className={cx('relative inline-flex h-2.5 w-2.5 rounded-full', connected ? 'bg-ok' : 'bg-warn')} />
      </span>
      {connected ? 'Live' : 'Reconnecting'}
      {metrics && <span className="hidden text-faint sm:inline">· {metrics.eventsPerMinute.toFixed(1)} events/min</span>}
    </div>
  )
}

export function Shell() {
  const { session, logout } = useAuth()
  const [open, setOpen] = useState(false)
  const [theme, setTheme] = useState<'dark' | 'light'>(() => {
    try {
      const saved = localStorage.getItem('pulsepipe.theme')
      return saved === 'light' ? 'light' : 'dark'
    } catch {
      return 'dark'
    }
  })
  const location = useLocation()
  const reduce = useReducedMotion()
  useEffect(() => setOpen(false), [location.pathname])
  useEffect(() => {
    document.documentElement.dataset.theme = theme
    try {
      localStorage.setItem('pulsepipe.theme', theme)
    } catch {
      // ignore storage failure in restricted environments
    }
  }, [theme])

  return (
    <div className="atmosphere flex min-h-full">
      <aside className="sticky top-0 hidden h-screen w-[248px] shrink-0 flex-col border-r border-hairline/70 bg-deep/60 px-3 py-5 lg:flex">
        <div className="mb-7 px-3"><Logo /></div>
        <div className="flex-1 overflow-y-auto pr-1"><Nav /></div>
        <div className="mt-4 rounded-xl border border-hairline/70 px-3 py-2.5 text-[12px] leading-snug text-faint">
          Configure simulated or real HTTPS webhook destinations under Administration.
        </div>
      </aside>

      <AnimatePresence>
        {open && (
          <motion.div className="fixed inset-0 z-40 bg-abyss/70 lg:hidden" initial={{ opacity: 0 }} animate={{ opacity: 1 }} exit={{ opacity: 0 }} onClick={() => setOpen(false)}>
            <motion.aside className="glass h-full w-[272px] overflow-y-auto border-r border-hairline px-3 py-5" initial={{ x: -280 }} animate={{ x: 0 }} exit={{ x: -280 }} transition={{ type: 'spring', stiffness: 400, damping: 40 }} onClick={(e) => e.stopPropagation()}>
              <div className="mb-6 flex items-center justify-between px-3"><Logo /><button aria-label="Close menu" onClick={() => setOpen(false)} className="text-muted"><X className="h-5 w-5" /></button></div>
              <Nav onNavigate={() => setOpen(false)} />
            </motion.aside>
          </motion.div>
        )}
      </AnimatePresence>

      <div className="flex min-w-0 flex-1 flex-col">
        <header className="glass sticky top-0 z-30 flex h-14 items-center justify-between gap-3 border-b border-hairline/70 px-4 sm:px-6">
          <div className="flex items-center gap-3">
            <button className="rounded-md p-1.5 text-muted hover:text-ink lg:hidden" aria-label="Open menu" onClick={() => setOpen(true)}><Menu className="h-5 w-5" /></button>
            <div className="lg:hidden"><Logo compact /></div>
            <LiveIndicator />
          </div>
          <div className="flex items-center gap-2 sm:gap-3 text-[13.5px]">
            <button
              type="button"
              onClick={() => setTheme((t) => (t === 'dark' ? 'light' : 'dark'))}
              aria-label={theme === 'dark' ? 'Switch to light theme' : 'Switch to dark theme'}
              title={theme === 'dark' ? 'Switch to light theme' : 'Switch to dark theme'}
              className="flex h-8 w-8 items-center justify-center rounded-lg border border-hairline/70 bg-raised/50 text-muted transition-colors hover:border-signal/40 hover:text-ink"
            >
              {theme === 'dark' ? <Sun className="h-4 w-4" /> : <Moon className="h-4 w-4" />}
            </button>
            <span className="hidden items-center gap-2 text-muted sm:flex"><Gauge className="h-4 w-4 text-faint" />{session?.username}<span className="rounded-md bg-raised px-1.5 py-0.5 text-[12px] text-ink ring-1 ring-hairline">{session?.role.toLowerCase()}</span></span>
            <button onClick={logout} className="flex items-center gap-1.5 rounded-lg px-2 py-1.5 text-muted hover:bg-raised hover:text-ink"><LogOut className="h-4 w-4" />Sign out</button>
          </div>
        </header>
        <main className="mx-auto w-full max-w-[1440px] flex-1 px-4 py-7 sm:px-6 lg:px-8">
          <motion.div key={location.pathname} initial={reduce ? false : { opacity: 0, y: 6 }} animate={{ opacity: 1, y: 0 }} transition={{ duration: 0.22, ease: 'easeOut' }}>
            <ErrorBoundary resetKey={location.pathname}><Suspense fallback={<div className="skeleton h-40 rounded-[var(--radius-panel)]" role="status" aria-label="Loading page" />}><Outlet /></Suspense></ErrorBoundary>
          </motion.div>
        </main>
      </div>
    </div>
  )
}
