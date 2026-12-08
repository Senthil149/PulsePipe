import { render, screen } from '@testing-library/react'
import { describe, expect, it, vi } from 'vitest'

const get = vi.fn()
vi.mock('../api/client', async (orig) => {
  const real = await orig<typeof import('../api/client')>()
  return { ...real, api: { ...real.api, get: (...a: unknown[]) => get(...a) } }
})
import { useApi } from '../hooks/useApi'

function Probe({ path }: { path: string }) {
  const { data, error, loading } = useApi<{ n: number }>(path, { params: { page: 2 } })
  if (loading) return <p>loading</p>
  if (error) return <p>error: {error.message}</p>
  return <p>value {data?.n}</p>
}

describe('useApi', () => {
  it('shows loading, then data, passing params through', async () => {
    get.mockResolvedValueOnce({ data: { n: 7 } })
    render(<Probe path="/x" />)
    expect(screen.getByText('loading')).toBeInTheDocument()
    expect(await screen.findByText('value 7')).toBeInTheDocument()
    expect(get).toHaveBeenCalledWith('/x', { params: { page: 2 } })
  })

  it('surfaces the API error message', async () => {
    get.mockRejectedValueOnce({ isAxiosError: true, response: { status: 403, data: { status: 403, code: 'FORBIDDEN', message: 'Operator role required', details: [] } } })
    render(<Probe path="/y" />)
    expect(await screen.findByText('error: Operator role required')).toBeInTheDocument()
  })
})
