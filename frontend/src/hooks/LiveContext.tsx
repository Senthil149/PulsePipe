import { createContext, useContext, useEffect, useRef, useState, type ReactNode } from 'react'
import { loadSession } from '../api/client'
import type { Overview, PipelineSignal } from '../api/types'

type Listener = (s: PipelineSignal) => void
interface LiveValue {
  connected: boolean
  metrics: Overview | null
  recent: PipelineSignal[]
  subscribe: (fn: Listener) => () => void
}

const LiveContext = createContext<LiveValue | null>(null)

/**
 * One SSE connection for the whole app. Uses fetch (not EventSource) so the JWT travels in the
 * Authorization header instead of the URL. Reconnects with backoff.
 */
export function LiveProvider({ children }: { children: ReactNode }) {
  const [connected, setConnected] = useState(false)
  const [metrics, setMetrics] = useState<Overview | null>(null)
  const [recent, setRecent] = useState<PipelineSignal[]>([])
  const listeners = useRef(new Set<Listener>())

  useEffect(() => {
    let stopped = false
    let controller: AbortController | null = null
    let attempt = 0

    const dispatch = (name: string, data: string) => {
      try {
        const parsed = JSON.parse(data)
        if (name === 'metrics') setMetrics(parsed as Overview)
        else if (name === 'pipeline') {
          const s = parsed as PipelineSignal
          setRecent((prev) => [s, ...prev].slice(0, 200))
          listeners.current.forEach((fn) => fn(s))
        }
      } catch { /* ignore malformed frames */ }
    }

    const run = async () => {
      while (!stopped) {
        const session = loadSession()
        if (!session) return
        controller = new AbortController()
        try {
          const res = await fetch(`${import.meta.env.VITE_API_BASE ?? '/api/v1'}/stream`, {
            headers: { Authorization: `Bearer ${session.token}`, Accept: 'text/event-stream' },
            signal: controller.signal,
          })
          if (!res.ok || !res.body) throw new Error(`stream ${res.status}`)
          setConnected(true)
          attempt = 0
          const reader = res.body.getReader()
          const decoder = new TextDecoder()
          let buffer = ''
          for (;;) {
            const { value, done } = await reader.read()
            if (done) break
            buffer += decoder.decode(value, { stream: true })
            let idx
            while ((idx = buffer.indexOf('\n\n')) >= 0) {
              const frame = buffer.slice(0, idx)
              buffer = buffer.slice(idx + 2)
              let name = 'message'
              const data: string[] = []
              for (const line of frame.split('\n')) {
                if (line.startsWith('event:')) name = line.slice(6).trim()
                else if (line.startsWith('data:')) data.push(line.slice(5).replace(/^ /, ''))
              }
              if (data.length) dispatch(name, data.join('\n'))
            }
          }
        } catch { /* network error or abort */ }
        setConnected(false)
        if (stopped) return
        attempt++
        await new Promise((r) => setTimeout(r, Math.min(15000, 1000 * 2 ** Math.min(attempt, 4))))
      }
    }
    void run()
    return () => { stopped = true; controller?.abort() }
  }, [])

  const value: LiveValue = {
    connected, metrics, recent,
    subscribe: (fn) => { listeners.current.add(fn); return () => { listeners.current.delete(fn) } },
  }
  return <LiveContext.Provider value={value}>{children}</LiveContext.Provider>
}

export function useLive() {
  const ctx = useContext(LiveContext)
  if (!ctx) throw new Error('useLive outside LiveProvider')
  return ctx
}
