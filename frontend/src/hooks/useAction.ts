import { useCallback, useState } from 'react'
import { toApiError } from '../api/client'
import { useToast } from '../components/Toast'

/** Wraps a mutating call: tracks busy state, toasts success or the server's error message. */
export function useAction() {
  const toast = useToast()
  const [busy, setBusy] = useState<string | null>(null)
  const run = useCallback(async <T,>(key: string, fn: () => Promise<T>, success?: (r: T) => string): Promise<T | null> => {
    setBusy(key)
    try {
      const r = await fn()
      if (success) toast('ok', success(r))
      return r
    } catch (e) {
      const err = toApiError(e)
      toast('error', err.details.length ? `${err.message} ${err.details.join('; ')}` : err.message)
      return null
    } finally {
      setBusy(null)
    }
  }, [toast])
  return { busy, run }
}
