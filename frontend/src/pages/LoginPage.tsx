import { motion } from 'framer-motion'
import { useState, type FormEvent } from 'react'
import { Navigate } from 'react-router'
import { toApiError } from '../api/client'
import { Logo } from '../components/Logo'
import { Button, Field, inputClass } from '../components/ui'
import { useAuth } from '../hooks/AuthContext'

const stages = ['Ingested', 'Validated', 'Queued', 'Processing', 'Processed']

export function LoginPage() {
  const { session, login } = useAuth()
  const [username, setUsername] = useState('')
  const [password, setPassword] = useState('')
  const [error, setError] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)
  if (session) return <Navigate to="/" replace />

  const submit = async (e: FormEvent) => {
    e.preventDefault()
    setBusy(true)
    setError(null)
    try {
      await login(username.trim(), password)
    } catch (err) {
      const apiErr = toApiError(err)
      setError(apiErr.status === 401 ? 'That username and password do not match an account.' : apiErr.message)
    } finally {
      setBusy(false)
    }
  }

  return (
    <div className="atmosphere grid min-h-full lg:grid-cols-[minmax(0,1.1fr)_minmax(0,1fr)]">
      <div className="relative hidden flex-col justify-between overflow-hidden border-r border-hairline/70 p-12 lg:flex">
        <Logo />
        <div className="max-w-lg">
          <h1 className="text-[40px] font-semibold leading-[1.08] tracking-[-0.025em]">Every event delivered, or explained.</h1>
          <p className="mt-4 max-w-md text-[15.5px] leading-relaxed text-muted">
            PulsePipe ingests events, processes them asynchronously, and recovers from failures on its own when it is safe to.
            When it is not, it asks a person.
          </p>
          <ol className="mt-10 flex items-center gap-0" aria-label="Pipeline stages">
            {stages.map((s, i) => (
              <li key={s} className="flex items-center">
                <motion.span initial={{ opacity: 0, y: 4 }} animate={{ opacity: 1, y: 0 }} transition={{ delay: 0.15 + i * 0.08 }}
                  className="rounded-full border border-hairline bg-panel px-3 py-1 text-[12.5px] text-muted">{s}</motion.span>
                {i < stages.length - 1 && <span className="mx-1 h-px w-5 bg-gradient-to-r from-hairline to-signal/60" aria-hidden />}
              </li>
            ))}
          </ol>
        </div>
        <p className="text-[12.5px] text-faint">Destinations in this build are simulated demonstration integrations.</p>
      </div>

      <div className="flex items-center justify-center p-6">
        <motion.form onSubmit={submit} initial={{ opacity: 0, y: 10 }} animate={{ opacity: 1, y: 0 }} transition={{ duration: 0.35 }}
          className="w-full max-w-sm space-y-5" aria-label="Sign in">
          <div className="lg:hidden"><Logo /></div>
          <div>
            <h2 className="text-[22px] font-semibold">Sign in</h2>
            <p className="mt-1 text-[14px] text-muted">Use the account your administrator created for you.</p>
          </div>
          <Field label="Username">
            <input className={inputClass} autoComplete="username" value={username} onChange={(e) => setUsername(e.target.value)} required autoFocus />
          </Field>
          <Field label="Password">
            <input className={inputClass} type="password" autoComplete="current-password" value={password} onChange={(e) => setPassword(e.target.value)} required />
          </Field>
          {error && <p role="alert" className="rounded-lg border border-bad/30 bg-bad/10 px-3 py-2 text-[13.5px] text-bad">{error}</p>}
          <Button variant="primary" type="submit" busy={busy} className="h-10 w-full">Sign in</Button>
        </motion.form>
      </div>
    </div>
  )
}
