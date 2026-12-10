import { render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { MemoryRouter } from 'react-router'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import type { Circuit } from '../api/types'

const get = vi.fn()
const post = vi.fn()
vi.mock('../api/client', async (orig) => {
  const real = await orig<typeof import('../api/client')>()
  return {
    ...real,
    api: {
      ...real.api,
      get: (...a: unknown[]) => get(...a),
      post: (...a: unknown[]) => post(...a),
    },
  }
})
vi.mock('../hooks/LiveContext', () => ({
  useLive: () => ({
    connected: true,
    metrics: null,
    recent: [],
    subscribe: () => () => {},
  }),
}))

import { ToastProvider } from '../components/Toast'
import { AuthProvider } from '../hooks/AuthContext'
import { CircuitsPage } from '../pages/CircuitsPage'

const baseCircuit: Circuit = {
  destination: 'orders-service',
  state: 'CLOSED',
  consecutiveFailures: 2,
  halfOpenSuccesses: 0,
  halfOpenInFlight: 0,
  openedAt: null,
  lastFailureAt: null,
  lastTransitionAt: '2026-12-10T10:00:00Z',
  lastTransitionReason: null,
  openCount: 1,
  retryAt: null,
  failureThreshold: 5,
  openDurationSeconds: 20,
  waitingEvents: 0,
  windowSize: 20,
  minimumCalls: 15,
  failureRateThresholdPercent: 50,
  windowCalls: 16,
  windowFailures: 4,
  failureRatePercent: 25.0,
}

function renderCircuits(role: 'ADMIN' | 'VIEWER' = 'ADMIN') {
  sessionStorage.setItem(
    'pulsepipe.session',
    JSON.stringify({ token: 't', username: role.toLowerCase(), role, expiresAt: '2099-01-01T00:00:00Z' }),
  )
  return render(
    <MemoryRouter>
      <AuthProvider>
        <ToastProvider>
          <CircuitsPage />
        </ToastProvider>
      </AuthProvider>
    </MemoryRouter>,
  )
}

describe('CircuitsPage', () => {
  beforeEach(() => {
    get.mockReset()
    post.mockReset()
    sessionStorage.clear()
  })

  it('displays rolling failure-rate metrics for CLOSED circuits', async () => {
    get.mockResolvedValue({ data: [baseCircuit] })
    renderCircuits('VIEWER')

    expect(await screen.findByText('orders-service')).toBeInTheDocument()
    expect(screen.getByLabelText('State CLOSED')).toBeInTheDocument()
    expect(screen.getAllByText('Closed').length).toBeGreaterThanOrEqual(2)
    expect(screen.getByText(/25\.0%/)).toBeInTheDocument()
    expect(screen.getByText(/50% threshold/)).toBeInTheDocument()
    expect(screen.getByText(/4 failed \/ 16 sampled/)).toBeInTheDocument()
    expect(screen.getByText(/min 15 of 20/)).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: /Force close/i })).not.toBeInTheDocument()
  })

  it('displays OPEN recovery countdown and triggers ADMIN force-close', async () => {
    const futureRetry = new Date(Date.now() + 12_000).toISOString()
    get.mockResolvedValue({
      data: [{
        ...baseCircuit,
        destination: 'payments-gateway',
        state: 'OPEN',
        openedAt: new Date().toISOString(),
        retryAt: futureRetry,
        waitingEvents: 7,
        failureRatePercent: 0,
        windowCalls: 0,
        windowFailures: 0,
      }],
    })
    post.mockResolvedValue({ data: [] })

    renderCircuits('ADMIN')

    expect(await screen.findByText('payments-gateway')).toBeInTheDocument()
    expect(screen.getByLabelText('State OPEN')).toBeInTheDocument()
    expect(screen.getAllByText('Open').length).toBeGreaterThanOrEqual(2)
    expect(screen.getByText('Probing in')).toBeInTheDocument()
    expect(screen.getByText(/\d+\.\d s/)).toBeInTheDocument()

    await userEvent.click(screen.getByRole('button', { name: /Force close/i }))
    await waitFor(() => expect(post).toHaveBeenCalledWith('/circuits/payments-gateway/close'))
  })

  it('displays HALF_OPEN probe progress and allows ADMIN force-close', async () => {
    get.mockResolvedValue({
      data: [{
        ...baseCircuit,
        destination: 'inventory-service',
        state: 'HALF_OPEN',
        halfOpenSuccesses: 1,
        halfOpenInFlight: 1,
      }],
    })

    renderCircuits('ADMIN')

    expect(await screen.findByText('inventory-service')).toBeInTheDocument()
    expect(screen.getByLabelText('State HALF_OPEN')).toBeInTheDocument()
    expect(screen.getAllByText('Half-open').length).toBeGreaterThanOrEqual(2)
    expect(screen.getByText('1 succeeded, 1 in flight')).toBeInTheDocument()
    expect(screen.getByRole('button', { name: /Force close/i })).toBeInTheDocument()
  })
})
