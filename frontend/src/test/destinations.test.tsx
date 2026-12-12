import { render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { MemoryRouter } from 'react-router'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import type { Destination, SimulatorStatus } from '../api/types'

const get = vi.fn()
const post = vi.fn()
const put = vi.fn()

vi.mock('../api/client', async (orig) => {
  const real = await orig<typeof import('../api/client')>()
  return {
    ...real,
    api: {
      ...real.api,
      get: (...a: unknown[]) => get(...a),
      post: (...a: unknown[]) => post(...a),
      put: (...a: unknown[]) => put(...a),
      delete: vi.fn(),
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
import { DestinationsPage } from '../pages/DestinationsPage'
import { PipelinePage } from '../pages/PipelinePage'

const webhookDest: Destination = {
  code: 'billing-webhook',
  name: 'Billing Webhook',
  mode: 'WEBHOOK',
  endpointUrl: 'https://hooks.example.com/billing',
  timeoutMs: 4000,
  customHeaders: { 'X-Tenant-Env': 'staging' },
  enabled: true,
  hasSecret: true,
  secretPrefix: 'whsec_live99',
  hasPreviousSecret: false,
  previousSecretExpiresAt: null,
  createdAt: '2026-12-10T10:00:00Z',
  updatedAt: '2026-12-10T10:05:00Z',
  updatedBy: 'admin',
}

const simulatedDest: Destination = {
  code: 'payments-gateway',
  name: 'Payments Gateway',
  mode: 'SIMULATED',
  endpointUrl: null,
  timeoutMs: 5000,
  customHeaders: {},
  enabled: false,
  hasSecret: false,
  secretPrefix: null,
  hasPreviousSecret: false,
  previousSecretExpiresAt: null,
  createdAt: '2026-12-10T09:00:00Z',
  updatedAt: '2026-12-10T09:30:00Z',
  updatedBy: 'system',
}

function loginAs(role: 'ADMIN' | 'OPERATOR' | 'VIEWER') {
  sessionStorage.setItem(
    'pulsepipe.session',
    JSON.stringify({ token: 'tok', username: role.toLowerCase(), role, expiresAt: '2099-01-01T00:00:00Z' }),
  )
}

function renderDestinations(role: 'ADMIN' | 'OPERATOR' | 'VIEWER' = 'ADMIN') {
  loginAs(role)
  return render(
    <MemoryRouter>
      <AuthProvider>
        <ToastProvider>
          <DestinationsPage />
        </ToastProvider>
      </AuthProvider>
    </MemoryRouter>,
  )
}

describe('DestinationsPage', () => {
  beforeEach(() => {
    get.mockReset()
    post.mockReset()
    put.mockReset()
    sessionStorage.clear()
    localStorage.clear()
    Object.defineProperty(navigator, 'clipboard', {
      configurable: true,
      writable: true,
      value: {
        writeText: vi.fn().mockResolvedValue(undefined),
      },
    })
  })

  it('renders loading skeletons then destination list with SIMULATED/WEBHOOK badges and masked secret prefix', async () => {
    let resolveList!: (val: { data: Destination[] }) => void
    get.mockImplementationOnce(() => new Promise((r) => { resolveList = r }))

    const { container } = renderDestinations('ADMIN')
    expect(container.querySelectorAll('.skeleton').length).toBeGreaterThan(0)

    resolveList({ data: [webhookDest, simulatedDest] })

    await waitFor(() => expect(screen.getByText('Billing Webhook')).toBeInTheDocument())
    expect(screen.getByText('Payments Gateway')).toBeInTheDocument()
    const cards = screen.getAllByRole('article')
    expect(within(cards[0]).getByText('Webhook')).toBeInTheDocument()
    expect(within(cards[1]).getByText('Simulated')).toBeInTheDocument()
    expect(screen.getByText('whsec_live99••••')).toBeInTheDocument()
    expect(screen.getByText('https://hooks.example.com/billing')).toBeInTheDocument()
    expect(screen.getByText('Simulated in-process target')).toBeInTheDocument()
  })

  it('shows error state with retry action when API fails', async () => {
    get.mockRejectedValueOnce({ response: { status: 500, data: { code: 'ERR', message: 'Database unavailable', details: [] } } })
    renderDestinations('VIEWER')

    await waitFor(() => expect(screen.getByRole('alert')).toHaveTextContent('Database unavailable'))
    get.mockResolvedValueOnce({ data: [webhookDest] })
    await userEvent.click(screen.getByRole('button', { name: /try again/i }))
    await waitFor(() => expect(screen.getByText('Billing Webhook')).toBeInTheDocument())
  })

  it('filters destinations by search query, mode, and enabled status', async () => {
    const user = userEvent.setup({ delay: null })
    get.mockResolvedValue({ data: [webhookDest, simulatedDest] })
    renderDestinations('VIEWER')

    await waitFor(() => expect(screen.getByText('Billing Webhook')).toBeInTheDocument())
    expect(screen.getByText('Payments Gateway')).toBeInTheDocument()

    await user.selectOptions(screen.getByLabelText('Filter by mode'), 'WEBHOOK')
    expect(screen.getByText('Billing Webhook')).toBeInTheDocument()
    expect(screen.queryByText('Payments Gateway')).not.toBeInTheDocument()

    await user.selectOptions(screen.getByLabelText('Filter by mode'), 'ALL')
    await user.selectOptions(screen.getByLabelText('Filter by status'), 'DISABLED')
    expect(screen.queryByText('Billing Webhook')).not.toBeInTheDocument()
    expect(screen.getByText('Payments Gateway')).toBeInTheDocument()

    await user.selectOptions(screen.getByLabelText('Filter by status'), 'ALL')
    await user.type(screen.getByLabelText('Search destinations'), 'hooks.example.com')
    expect(screen.getByText('Billing Webhook')).toBeInTheDocument()
    expect(screen.queryByText('Payments Gateway')).not.toBeInTheDocument()

    await user.type(screen.getByLabelText('Search destinations'), '-nomatch')
    expect(screen.getByText('No destinations match your filters')).toBeInTheDocument()
    await user.click(screen.getByRole('button', { name: 'Reset filters' }))
    expect(screen.getByText('Billing Webhook')).toBeInTheDocument()
    expect(screen.getByText('Payments Gateway')).toBeInTheDocument()
  })

  it('enforces read-only UI for VIEWER and OPERATOR roles', async () => {
    for (const role of ['VIEWER', 'OPERATOR'] as const) {
      get.mockResolvedValue({ data: [webhookDest] })
      const { unmount } = renderDestinations(role)
      await waitFor(() => expect(screen.getByText('Billing Webhook')).toBeInTheDocument())
      expect(screen.getByText(/Read-only view/i)).toBeInTheDocument()
      expect(screen.queryByRole('button', { name: /add destination/i })).not.toBeInTheDocument()
      expect(screen.queryByRole('button', { name: /^edit$/i })).not.toBeInTheDocument()
      expect(screen.queryByRole('button', { name: /rotate secret/i })).not.toBeInTheDocument()
      expect(screen.queryByRole('button', { name: /test webhook/i })).not.toBeInTheDocument()
      unmount()
      sessionStorage.clear()
    }
  })

  it('validates create form, prevents restricted headers, reveals secret once with copy & discard guard, and never leaks secret to storage', async () => {
    const user = userEvent.setup({ delay: null })
    const writeTextSpy = vi.spyOn(navigator.clipboard, 'writeText').mockResolvedValue(undefined)
    get.mockResolvedValue({ data: [] })
    const secret = 'whsec_test_plaintext_secret_987654321'
    post.mockResolvedValueOnce({
      data: {
        destination: { ...webhookDest, secretPrefix: 'whsec_test_p' },
        signingSecret: secret,
        warning: 'Store this signing secret now; it will not be shown again.',
      },
    })

    renderDestinations('ADMIN')
    await waitFor(() => expect(screen.getByText('No destinations configured')).toBeInTheDocument())

    await user.click(screen.getByRole('button', { name: /add destination/i }))
    const dialog = screen.getByRole('dialog', { name: 'Add destination' })

    // Invalid submission (missing URL & restricted custom header Authorization)
    await user.type(within(dialog).getByLabelText('Destination name'), 'Billing Webhook')
    await user.type(within(dialog).getByLabelText('Destination code'), 'billing-webhook')
    await user.click(within(dialog).getByRole('button', { name: /add header/i }))
    await user.type(within(dialog).getByLabelText('Header name'), 'Authorization')
    await user.type(within(dialog).getByLabelText('Header value'), 'Bearer leak')
    await user.click(within(dialog).getByRole('button', { name: 'Create destination' }))

    expect(within(dialog).getByRole('alert')).toHaveTextContent('WEBHOOK destinations require an HTTPS endpoint URL.')
    expect(within(dialog).getByRole('alert')).toHaveTextContent('Header "Authorization" is restricted')
    expect(post).not.toHaveBeenCalled()

    // Fix inputs & use safe metadata header
    await user.type(within(dialog).getByLabelText('Endpoint URL'), 'https://hooks.example.com/billing')
    await user.clear(within(dialog).getByLabelText('Header name'))
    await user.type(within(dialog).getByLabelText('Header name'), 'X-Tenant-Env')
    await user.clear(within(dialog).getByLabelText('Header value'))
    await user.type(within(dialog).getByLabelText('Header value'), 'staging')

    get.mockResolvedValue({ data: [{ ...webhookDest, secretPrefix: 'whsec_test_p' }] })
    await user.click(within(dialog).getByRole('button', { name: 'Create destination' }))

    await waitFor(() => expect(post).toHaveBeenCalledWith('/destinations', {
      code: 'billing-webhook',
      name: 'Billing Webhook',
      mode: 'WEBHOOK',
      endpointUrl: 'https://hooks.example.com/billing',
      timeoutMs: 5000,
      customHeaders: { 'X-Tenant-Env': 'staging' },
      enabled: true,
    }))

    // One-time secret modal appears
    const secretDialog = await screen.findByRole('dialog', { name: /copy signing secret/i })
    expect(within(secretDialog).getByTestId('one-time-signing-secret')).toHaveTextContent(secret)

    // Attempting to close before copying requires explicit confirmation
    await user.click(within(secretDialog).getAllByRole('button', { name: 'Close' })[1])
    expect(within(secretDialog).getByText(/you have not clicked/i)).toBeInTheDocument()
    expect(within(secretDialog).getByRole('button', { name: 'Close without copying' })).toBeInTheDocument()

    // Copy secret then close cleanly
    await user.click(within(secretDialog).getByRole('button', { name: /copy secret/i }))
    expect(writeTextSpy).toHaveBeenCalledWith(secret)
    await user.click(within(secretDialog).getByRole('button', { name: 'Done' }))

    await waitFor(() => expect(screen.queryByTestId('one-time-signing-secret')).not.toBeInTheDocument())
    expect(JSON.stringify(localStorage)).not.toContain(secret)
    expect(JSON.stringify(sessionStorage)).not.toContain(secret)
  })

  it('supports editing a destination, rotating its signing secret, and testing webhook connectivity', async () => {
    const user = userEvent.setup({ delay: null })
    get.mockResolvedValue({ data: [webhookDest] })
    put.mockResolvedValueOnce({
      data: {
        destination: { ...webhookDest, name: 'Billing Hook Updated', timeoutMs: 3500 },
        signingSecret: null,
        warning: null,
      },
    })
    post.mockImplementation((path: string) => {
      if (path.endsWith('/rotate-secret')) {
        return Promise.resolve({
          data: {
            destination: {
              ...webhookDest,
              secretPrefix: 'whsec_rot456',
              hasPreviousSecret: true,
              previousSecretExpiresAt: '2026-12-12T10:00:00Z',
            },
            signingSecret: 'whsec_rot456_new_secret_value',
            previousSecretExpiresAt: '2026-12-12T10:00:00Z',
            warning: 'Store this signing secret now; it will not be shown again.',
          },
        })
      }
      if (path.endsWith('/test')) {
        return Promise.resolve({
          data: {
            destination: 'billing-webhook',
            reachable: true,
            statusCode: 202,
            durationMs: 42,
            detail: 'HTTP 202 from billing-webhook: accepted',
          },
        })
      }
      return Promise.reject(new Error(`Unexpected POST ${path}`))
    })

    renderDestinations('ADMIN')
    await waitFor(() => expect(screen.getByText('Billing Webhook')).toBeInTheDocument())

    // Edit destination
    await user.click(screen.getByRole('button', { name: /^edit$/i }))
    const editDialog = screen.getByRole('dialog', { name: /edit billing webhook/i })
    expect(within(editDialog).getByLabelText('Destination code')).toBeDisabled()
    await user.clear(within(editDialog).getByLabelText('Destination name'))
    await user.type(within(editDialog).getByLabelText('Destination name'), 'Billing Hook Updated')
    await user.clear(within(editDialog).getByLabelText('Timeout (ms)'))
    await user.type(within(editDialog).getByLabelText('Timeout (ms)'), '3500')
    await user.click(within(editDialog).getByRole('button', { name: 'Save changes' }))

    await waitFor(() => expect(put).toHaveBeenCalledWith('/destinations/billing-webhook', expect.objectContaining({
      name: 'Billing Hook Updated',
      timeoutMs: 3500,
    })))

    // Test webhook
    await user.click(screen.getByRole('button', { name: /test webhook/i }))
    await waitFor(() => expect(screen.getByText('Reachable')).toBeInTheDocument())
    expect(screen.getByText(/HTTP 202 · 42 ms/)).toBeInTheDocument()
    expect(screen.getByText(/PULSEPIPE_TEST/)).toBeInTheDocument()

    // Rotate secret confirmation + one-time reveal
    await user.click(screen.getByRole('button', { name: /rotate secret/i }))
    const rotateConfirm = screen.getByRole('dialog', { name: /rotate secret for/i })
    expect(within(rotateConfirm).getByText(/previous secret remains temporarily active/i)).toBeInTheDocument()
    await user.click(within(rotateConfirm).getByRole('button', { name: /rotate signing secret/i }))

    const revealDialog = await screen.findByRole('dialog', { name: /new signing secret/i })
    expect(within(revealDialog).getByTestId('one-time-signing-secret')).toHaveTextContent('whsec_rot456_new_secret_value')
    expect(within(revealDialog).getByText(/Dual-signature rotation active/i)).toBeInTheDocument()
  })
})

describe('PipelinePage webhook protection', () => {
  beforeEach(() => {
    get.mockReset()
    post.mockReset()
    put.mockReset()
    sessionStorage.clear()
  })

  it('disables simulator failure injection for WEBHOOK destinations and preserves controls for SIMULATED ones', async () => {
    loginAs('OPERATOR')
    const simStatus: SimulatorStatus = {
      enabled: true,
      trafficEnabled: false,
      trafficEventsPerSecond: 5,
      injections: [],
      destinations: ['billing-webhook', 'payments-gateway'],
      deliveredByDestination: {},
      notice: 'Demo events go through ingestion.',
    }
    get.mockImplementation((path: string) => {
      if (path === '/simulator') return Promise.resolve({ data: simStatus })
      if (path === '/destinations') return Promise.resolve({ data: [webhookDest, simulatedDest] })
      return Promise.resolve({ data: [] })
    })

    render(
      <MemoryRouter>
        <AuthProvider>
          <ToastProvider>
            <PipelinePage />
          </ToastProvider>
        </AuthProvider>
      </MemoryRouter>,
    )

    // Initially selected billing-webhook (WEBHOOK)
    await waitFor(() => expect(screen.getByText(/billing-webhook is a real WEBHOOK destination/i)).toBeInTheDocument())
    expect(screen.getByText(/Simulator failure injection is unavailable for real webhook targets/i)).toBeInTheDocument()
    expect(screen.getByRole('button', { name: /inject failures/i })).toBeDisabled()
    expect(put).not.toHaveBeenCalled()

    // Switch to payments-gateway (SIMULATED)
    await userEvent.selectOptions(screen.getByLabelText('Destination'), 'payments-gateway')
    expect(screen.queryByText(/is a real WEBHOOK destination/i)).not.toBeInTheDocument()
    const injectBtn = screen.getByRole('button', { name: /inject failures/i })
    expect(injectBtn).toBeEnabled()
    put.mockResolvedValueOnce({ data: {} })
    await userEvent.click(injectBtn)
    await waitFor(() => expect(put).toHaveBeenCalledWith(
      '/simulator/injections/payments-gateway',
      expect.objectContaining({ mode: 'NETWORK_ERROR' }),
    ))
  })
})
