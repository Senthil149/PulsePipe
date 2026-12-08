import { render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { MemoryRouter, Route, Routes } from 'react-router'
import { beforeEach, describe, expect, it, vi } from 'vitest'

const post = vi.fn()
vi.mock('../api/client', async (orig) => {
  const real = await orig<typeof import('../api/client')>()
  return { ...real, api: { ...real.api, post: (...a: unknown[]) => post(...a) } }
})

import { AuthProvider } from '../hooks/AuthContext'
import { LoginPage } from '../pages/LoginPage'

function renderLogin() {
  return render(
    <MemoryRouter initialEntries={['/login']}>
      <AuthProvider>
        <Routes>
          <Route path="/login" element={<LoginPage />} />
          <Route path="/" element={<p>Signed-in home</p>} />
        </Routes>
      </AuthProvider>
    </MemoryRouter>,
  )
}

describe('login flow', () => {
  beforeEach(() => { post.mockReset(); sessionStorage.clear() })

  it('explains a rejected login without revealing which field was wrong', async () => {
    post.mockRejectedValue({ isAxiosError: true, response: { status: 401, data: { status: 401, code: 'UNAUTHORIZED', message: 'Bad credentials', details: [] } } })
    renderLogin()
    await userEvent.type(screen.getByLabelText('Username'), 'operator')
    await userEvent.type(screen.getByLabelText('Password'), 'wrong')
    await userEvent.click(screen.getByRole('button', { name: /sign in/i }))
    expect(await screen.findByText(/do not match an account/i)).toBeInTheDocument()
    expect(sessionStorage.getItem('pulsepipe.session')).toBeNull()
  })

  it('stores the session and leaves the login page on success', async () => {
    post.mockResolvedValue({ data: { token: 't.k.n', username: 'operator', role: 'OPERATOR', expiresAt: '2099-01-01T00:00:00Z' } })
    renderLogin()
    await userEvent.type(screen.getByLabelText('Username'), ' operator ')
    await userEvent.type(screen.getByLabelText('Password'), 'pw')
    await userEvent.click(screen.getByRole('button', { name: /sign in/i }))
    await waitFor(() => expect(screen.getByText('Signed-in home')).toBeInTheDocument())
    expect(post).toHaveBeenCalledWith('/auth/login', { username: 'operator', password: 'pw' })
    expect(JSON.parse(sessionStorage.getItem('pulsepipe.session')!).role).toBe('OPERATOR')
  })
})
