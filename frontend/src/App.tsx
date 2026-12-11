import { lazy } from 'react'
import { Navigate, Route, Routes } from 'react-router'
import { Shell } from './components/Shell'
import { useAuth } from './hooks/AuthContext'
import { LiveProvider } from './hooks/LiveContext'
import { LoginPage } from './pages/LoginPage'

const AnalyticsPage = lazy(() => import('./pages/AnalyticsPage').then((m) => ({ default: m.AnalyticsPage })))
const ApiKeysPage = lazy(() => import('./pages/ApiKeysPage').then((m) => ({ default: m.ApiKeysPage })))
const ApprovalsPage = lazy(() => import('./pages/ApprovalsPage').then((m) => ({ default: m.ApprovalsPage })))
const AttemptsPage = lazy(() => import('./pages/AttemptsPage').then((m) => ({ default: m.AttemptsPage })))
const CircuitsPage = lazy(() => import('./pages/CircuitsPage').then((m) => ({ default: m.CircuitsPage })))
const DestinationsPage = lazy(() => import('./pages/DestinationsPage').then((m) => ({ default: m.DestinationsPage })))
const DlqPage = lazy(() => import('./pages/DlqPage').then((m) => ({ default: m.DlqPage })))
const EventDetailPage = lazy(() => import('./pages/EventDetailPage').then((m) => ({ default: m.EventDetailPage })))
const EventsPage = lazy(() => import('./pages/EventsPage').then((m) => ({ default: m.EventsPage })))
const IncidentsPage = lazy(() => import('./pages/IncidentsPage').then((m) => ({ default: m.IncidentsPage })))
const OverviewPage = lazy(() => import('./pages/OverviewPage').then((m) => ({ default: m.OverviewPage })))
const PipelinePage = lazy(() => import('./pages/PipelinePage').then((m) => ({ default: m.PipelinePage })))
const PulsePilotPage = lazy(() => import('./pages/PulsePilotPage').then((m) => ({ default: m.PulsePilotPage })))
const RecoveryPage = lazy(() => import('./pages/RecoveryPage').then((m) => ({ default: m.RecoveryPage })))
const SettingsPage = lazy(() => import('./pages/SettingsPage').then((m) => ({ default: m.SettingsPage })))

function Protected() {
  const { session } = useAuth()
  if (!session) return <Navigate to="/login" replace />
  // keyed by user so switching accounts drops the old stream
  return <LiveProvider key={session.username}><Shell /></LiveProvider>
}

export function App() {
  const { can } = useAuth()
  return (
    <Routes>
      <Route path="/login" element={<LoginPage />} />
      <Route element={<Protected />}>
        <Route index element={<OverviewPage />} />
        <Route path="pipeline" element={<PipelinePage />} />
        <Route path="analytics" element={<AnalyticsPage />} />
        <Route path="events" element={<EventsPage />} />
        <Route path="events/:id" element={<EventDetailPage />} />
        <Route path="attempts" element={<AttemptsPage />} />
        <Route path="dlq" element={<DlqPage />} />
        <Route path="recovery" element={<RecoveryPage />} />
        <Route path="approvals" element={<ApprovalsPage />} />
        <Route path="circuits" element={<CircuitsPage />} />
        <Route path="incidents" element={<IncidentsPage />} />
        <Route path="pulsepilot" element={<PulsePilotPage />} />
        <Route path="destinations" element={<DestinationsPage />} />
        <Route path="api-keys" element={can('ADMIN') ? <ApiKeysPage /> : <Navigate to="/" replace />} />
        <Route path="settings" element={<SettingsPage />} />
        <Route path="*" element={<Navigate to="/" replace />} />
      </Route>
    </Routes>
  )
}
