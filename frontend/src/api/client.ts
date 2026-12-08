import axios, { AxiosError } from 'axios'
import type { ApiError } from './types'

const TOKEN_KEY = 'pulsepipe.session'

export interface Session { token: string; username: string; role: 'ADMIN' | 'OPERATOR' | 'VIEWER'; expiresAt: string }

export function loadSession(): Session | null {
  try {
    const raw = sessionStorage.getItem(TOKEN_KEY)
    if (!raw) return null
    const s = JSON.parse(raw) as Session
    return new Date(s.expiresAt).getTime() > Date.now() ? s : null
  } catch {
    return null
  }
}
export function saveSession(s: Session | null) {
  if (s) sessionStorage.setItem(TOKEN_KEY, JSON.stringify(s))
  else sessionStorage.removeItem(TOKEN_KEY)
}

export const api = axios.create({ baseURL: import.meta.env.VITE_API_BASE ?? '/api/v1', timeout: 20000 })

api.interceptors.request.use((config) => {
  const s = loadSession()
  if (s) config.headers.Authorization = `Bearer ${s.token}`
  return config
})

let onUnauthorized: (() => void) | null = null
export function setUnauthorizedHandler(fn: () => void) { onUnauthorized = fn }

api.interceptors.response.use(
  (r) => r,
  (error: AxiosError) => {
    if (error.response?.status === 401 && !error.config?.url?.includes('/auth/login')) onUnauthorized?.()
    return Promise.reject(error)
  },
)

export function toApiError(e: unknown): ApiError {
  const ax = e as AxiosError<Partial<ApiError>>
  if (ax?.response?.data && typeof ax.response.data === 'object') {
    const d = ax.response.data
    return { status: ax.response.status, code: d.code ?? 'ERROR', message: d.message ?? 'Request failed', details: d.details ?? [] }
  }
  if (ax?.request) return { status: 0, code: 'NETWORK', message: 'The PulsePipe API is unreachable. Check that the backend is running.', details: [] }
  return { status: 0, code: 'ERROR', message: String((e as Error)?.message ?? e), details: [] }
}
