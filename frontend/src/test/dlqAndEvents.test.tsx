import { render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { MemoryRouter, Route, Routes } from 'react-router'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import type { EventDetail, EventSummary, Page } from '../api/types'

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

import { ToastProvider } from '../components/Toast'
import { AuthProvider } from '../hooks/AuthContext'
import { AttemptsPage } from '../pages/AttemptsPage'
import { DlqPage } from '../pages/DlqPage'
import { EventDetailPage } from '../pages/EventDetailPage'

const sampleEvent: EventSummary = {
  eventId: 'aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee',
  tenantId: 'default',
  eventType: 'USER_REGISTERED',
  status: 'DEAD_LETTER',
  destination: 'notifications-service',
  priority: 3,
  retryCount: 3,
  maxRetries: 3,
  attemptCount: 4,
  replayCount: 1,
  failureCategory: 'TRANSIENT',
  failureCode: 'SERVER_ERROR',
  lastError: 'HTTP 500 Internal Server Error',
  source: 'API',
  createdAt: '2026-12-10T10:00:00Z',
  updatedAt: '2026-12-10T10:05:00Z',
  processedAt: null,
  nextRetryAt: null,
  lastReplayedAt: '2026-12-10T10:04:00Z',
  lastReplayedBy: 'operator',
}

function wrap(ui: React.ReactNode, initialEntry = '/') {
  sessionStorage.setItem(
    'pulsepipe.session',
    JSON.stringify({ token: 't', username: 'operator', role: 'OPERATOR', expiresAt: '2099-01-01T00:00:00Z' }),
  )
  return render(
    <MemoryRouter initialEntries={[initialEntry]}>
      <AuthProvider>
        <ToastProvider>{ui}</ToastProvider>
      </AuthProvider>
    </MemoryRouter>,
  )
}

describe('DLQ, Events, and Attempts pages', () => {
  beforeEach(() => {
    get.mockReset()
    post.mockReset()
    sessionStorage.clear()
  })

  it('triggers single replay and requests bulk replay with active filters from DlqPage', async () => {
    const user = userEvent.setup({ delay: null })
    const dlqPage: Page<EventSummary> = { items: [sampleEvent], page: 0, size: 25, totalItems: 1, totalPages: 1 }
    get.mockImplementation((url: string) => {
      if (url === '/event-types') {
        return Promise.resolve({ data: [{ code: 'USER_REGISTERED', description: 'demo', destination: 'notifications-service', requiredFields: [], maxRetries: 3, defaultPriority: 3, enabled: true }] })
      }
      return Promise.resolve({ data: dlqPage })
    })
    post.mockResolvedValue({ data: { message: 'Replay queued', recoveryActionId: 10, approvalId: null, affectedCount: 1 } })

    wrap(<DlqPage />, '/dlq?destination=notifications-service&failureCode=SERVER_ERROR')

    expect(await screen.findByText('aaaaaaaa')).toBeInTheDocument()
    await user.click(screen.getByRole('button', { name: 'Replay' }))
    await waitFor(() => expect(post).toHaveBeenCalledWith('/dlq/aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee/replay', { reason: 'Replayed from the DLQ view' }))

    await user.click(screen.getByRole('button', { name: /Request bulk replay/i }))
    await user.type(screen.getByLabelText('Reason'), 'Gateway back online')
    await user.click(screen.getByRole('button', { name: 'Send for approval' }))
    await waitFor(() =>
      expect(post).toHaveBeenCalledWith('/dlq/bulk-replay', {
        status: 'DEAD_LETTER,FAILED,QUARANTINED',
        eventType: undefined,
        destination: 'notifications-service',
        failureCode: 'SERVER_ERROR',
        reason: 'Gateway back online',
      }),
    )
  })

  it('displays replay timestamp, attempt timeline, and recovery actions on EventDetailPage', async () => {
    const detail: EventDetail = {
      event: sampleEvent,
      payload: { userId: 'u-1', email: 'a@b.test' },
      idempotencyKey: 'key-1',
      payloadHash: '0123456789abcdef0123456789abcdef',
      processingStartedAt: null,
      lockedBy: null,
      leaseExpiresAt: null,
      attempts: [
        {
          attemptNumber: 1,
          attemptType: 'INITIAL',
          workerId: 'worker-1',
          startedAt: '2026-12-10T10:00:01Z',
          finishedAt: '2026-12-10T10:00:02Z',
          durationMs: 1000,
          outcome: 'FAILURE',
          failureCategory: 'TRANSIENT',
          failureCode: 'SERVER_ERROR',
          errorMessage: 'HTTP 500',
          classificationReason: '5xx is transient',
          recoveryDecision: 'Retry scheduled',
        },
      ],
      recoveryActions: [
        {
          id: 9,
          playbookCode: 'DLQ_BULK_REPLAY',
          actionType: 'BULK_REPLAY',
          mode: 'APPROVAL',
          status: 'COMPLETED',
          scopeKey: null,
          destination: 'notifications-service',
          parameters: {},
          reason: 'Recovered after outage',
          result: 'Requeued 1 event(s)',
          affectedCount: 1,
          triggeredBy: 'operator',
          createdAt: '2026-12-10T10:04:00Z',
          executedAt: '2026-12-10T10:04:05Z',
          incidentId: null,
        },
      ],
    }
    get.mockResolvedValue({ data: detail })

    wrap(
      <Routes>
        <Route path="/events/:id" element={<EventDetailPage />} />
      </Routes>,
      '/events/aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee',
    )

    expect(await screen.findByText('Last replayed')).toBeInTheDocument()
    expect(screen.getByText(/by operator/i)).toBeInTheDocument()
    expect(screen.getByText('Attempt 1')).toBeInTheDocument()
    expect(screen.getByText(/Recovered after outage/)).toBeInTheDocument()
  })

  it('renders recent attempts with classification and decision on AttemptsPage', async () => {
    get.mockResolvedValue({
      data: [
        {
          eventId: sampleEvent.eventId,
          eventType: 'USER_REGISTERED',
          destination: 'notifications-service',
          attempt: {
            attemptNumber: 2,
            attemptType: 'AUTO_RETRY',
            workerId: 'worker-2',
            startedAt: '2026-12-10T10:01:00Z',
            finishedAt: '2026-12-10T10:01:01Z',
            durationMs: 42,
            outcome: 'FAILURE',
            failureCategory: 'TRANSIENT',
            failureCode: 'SERVER_ERROR',
            errorMessage: 'HTTP 500',
            classificationReason: 'server-side error',
            recoveryDecision: 'NETWORK_TIMEOUT: retry 2/3',
          },
        },
      ],
    })

    wrap(<AttemptsPage />, '/attempts')

    expect(await screen.findByText('1 attempts, 1 failed')).toBeInTheDocument()
    expect(screen.getByText('#2')).toBeInTheDocument()
    expect(screen.getByText('Server error')).toBeInTheDocument()
    expect(screen.getByText('NETWORK_TIMEOUT: retry 2/3')).toBeInTheDocument()
  })
})
