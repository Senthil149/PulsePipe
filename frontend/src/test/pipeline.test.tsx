import { act, render, screen, waitFor } from '@testing-library/react'
import { MemoryRouter } from 'react-router'
import { describe, expect, it, vi } from 'vitest'
import type { PipelineSignal } from '../api/types'

let emit: (s: PipelineSignal) => void = () => {}
vi.mock('../hooks/LiveContext', () => ({
  useLive: () => ({
    connected: true, recent: [],
    metrics: { total: 10, pending: 2, processing: 1, processed: 5, retryScheduled: 1, deadLetter: 1, failed: 0, quarantined: 0 },
    subscribe: (fn: (s: PipelineSignal) => void) => { emit = fn; return () => {} },
  }),
}))
import { PipelineBoard } from '../components/PipelineBoard'

const sig = (stage: string): PipelineSignal => ({ stage, eventId: '11111111-2222-3333-4444-555555555555', eventType: 'ORDER_CREATED', destination: 'orders-service', status: null, detail: null, at: new Date().toISOString(), data: {} })

describe('PipelineBoard', () => {
  it('shows database counts and moves an event between stages as signals arrive', async () => {
    render(<MemoryRouter><PipelineBoard /></MemoryRouter>)
    // DB counts come from metrics, not from the animation
    expect(screen.getByLabelText('0 recent events in Processing')).toBeInTheDocument()

    act(() => emit(sig('PROCESSING')))
    await waitFor(() => expect(screen.getByLabelText('1 recent events in Processing')).toBeInTheDocument())

    act(() => emit(sig('RETRY_SCHEDULED')))
    await waitFor(() => expect(screen.getByLabelText('1 recent events in Retry scheduled')).toBeInTheDocument())
    expect(screen.getByLabelText('0 recent events in Processing')).toBeInTheDocument()

    act(() => emit(sig('RECOVERED')))
    await waitFor(() => expect(screen.getByLabelText('1 recent events in Processed')).toBeInTheDocument())
    expect(screen.getByTitle(/recovered after failure/)).toBeInTheDocument()
  })
})
