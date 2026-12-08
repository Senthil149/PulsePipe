import { render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { describe, expect, it, vi } from 'vitest'
import { Button, EmptyState, ErrorState, Pagination, StatusPill } from '../components/ui'

describe('ui primitives', () => {
  it('shows the server error message and details, with a retry action', async () => {
    const retry = vi.fn()
    render(<ErrorState error={{ status: 422, code: 'VALIDATION_FAILED', message: 'Payload is invalid', details: ['orderId is required'] }} onRetry={retry} />)
    expect(screen.getByRole('alert')).toHaveTextContent('Payload is invalid')
    expect(screen.getByText('orderId is required')).toBeInTheDocument()
    await userEvent.click(screen.getByRole('button', { name: /try again/i }))
    expect(retry).toHaveBeenCalledOnce()
  })

  it('renders empty states with a call to action', () => {
    render(<EmptyState title="Nothing is stuck" action={<button>Go</button>}>No events need replay.</EmptyState>)
    expect(screen.getByText('Nothing is stuck')).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Go' })).toBeInTheDocument()
  })

  it('labels status pills in words, not only colour', () => {
    render(<StatusPill value="RETRY_SCHEDULED" />)
    expect(screen.getByText('Retry scheduled')).toBeInTheDocument()
  })

  it('disables a busy button so actions cannot be double-submitted', async () => {
    const click = vi.fn()
    render(<Button busy onClick={click}>Approve</Button>)
    const btn = screen.getByRole('button', { name: /approve/i })
    expect(btn).toBeDisabled()
    await userEvent.click(btn)
    expect(click).not.toHaveBeenCalled()
  })

  it('pages forward and back within bounds', async () => {
    const onPage = vi.fn()
    render(<Pagination page={0} totalPages={3} total={70} onPage={onPage} />)
    expect(screen.getByRole('button', { name: 'Previous' })).toBeDisabled()
    await userEvent.click(screen.getByRole('button', { name: 'Next' }))
    expect(onPage).toHaveBeenCalledWith(1)
  })
})
