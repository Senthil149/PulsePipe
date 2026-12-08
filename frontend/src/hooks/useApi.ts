import { useCallback, useEffect, useRef, useState } from 'react'
import { api, toApiError } from '../api/client'
import type { ApiError } from '../api/types'

export interface ApiState<T> { data: T | null; error: ApiError | null; loading: boolean; reload: () => Promise<void> }

/** GET helper with loading/error state. `refreshMs` polls; `deps` refetch on change. */
export function useApi<T>(path: string | null, opts: { refreshMs?: number; params?: Record<string, unknown> } = {}): ApiState<T> {
  const [data, setData] = useState<T | null>(null)
  const [error, setError] = useState<ApiError | null>(null)
  const [loading, setLoading] = useState<boolean>(path !== null)
  const paramsKey = JSON.stringify(opts.params ?? {})
  const alive = useRef(true)

  const load = useCallback(async () => {
    if (!path) return
    try {
      const r = await api.get<T>(path, { params: JSON.parse(paramsKey) })
      if (alive.current) { setData(r.data); setError(null) }
    } catch (e) {
      if (alive.current) setError(toApiError(e))
    } finally {
      if (alive.current) setLoading(false)
    }
  }, [path, paramsKey])

  useEffect(() => {
    alive.current = true
    setLoading(true)
    void load()
    if (!opts.refreshMs) return () => { alive.current = false }
    const t = setInterval(() => { if (document.visibilityState === 'visible') void load() }, opts.refreshMs)
    return () => { alive.current = false; clearInterval(t) }
  }, [load, opts.refreshMs])

  return { data, error, loading, reload: load }
}
