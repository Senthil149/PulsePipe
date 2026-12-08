import { createContext, useCallback, useContext, useEffect, useMemo, useState, type ReactNode } from 'react'
import { api, loadSession, saveSession, setUnauthorizedHandler, type Session } from '../api/client'

interface AuthValue {
  session: Session | null
  login: (username: string, password: string) => Promise<void>
  logout: () => void
  can: (role: 'ADMIN' | 'OPERATOR' | 'VIEWER') => boolean
}

const AuthContext = createContext<AuthValue | null>(null)
const rank = { VIEWER: 1, OPERATOR: 2, ADMIN: 3 } as const

export function AuthProvider({ children }: { children: ReactNode }) {
  const [session, setSession] = useState<Session | null>(() => loadSession())

  const logout = useCallback(() => { saveSession(null); setSession(null) }, [])
  useEffect(() => { setUnauthorizedHandler(logout) }, [logout])

  const login = useCallback(async (username: string, password: string) => {
    const r = await api.post<Session>('/auth/login', { username, password })
    saveSession(r.data)
    setSession(r.data)
  }, [])

  const can = useCallback((role: keyof typeof rank) => !!session && rank[session.role] >= rank[role], [session])
  const value = useMemo(() => ({ session, login, logout, can }), [session, login, logout, can])
  return <AuthContext.Provider value={value}>{children}</AuthContext.Provider>
}

export function useAuth() {
  const ctx = useContext(AuthContext)
  if (!ctx) throw new Error('useAuth outside AuthProvider')
  return ctx
}
