import { render, screen, waitFor } from '@testing-library/react'
import { HttpResponse, http } from 'msw'
import { describe, expect, it, vi } from 'vitest'
import { AuthProvider, useAuth } from './AuthContext'
import { server, setupApiMocks } from '../test/server'
import { withQueryClient } from '../test/queryClient'

// L'app Android senza server: nessun accesso, un token fisso. Il rinnovo del
// token all'avvio non ha nulla da rinnovare e non deve partire, né toccare il
// token che tiene in piedi le rotte protette.
vi.mock('../local/mode', () => ({ isLocalMode: true }))

setupApiMocks()

function Spia() {
  const { token } = useAuth()
  return <span data-testid="token">{token ?? '-'}</span>
}

describe('modalità locale', () => {
  it('non tenta il rinnovo del token e tiene quello fisso', async () => {
    // Un token rimasto in memoria (per esempio da una build web aperta prima
    // sulla stessa origine): anche con questo il rinnovo non deve partire.
    localStorage.setItem('token', 'tok-residuo')
    let rinnovi = 0
    let profili = 0
    server.use(
      http.post('*/api/auth/refresh', () => {
        rinnovi++
        return HttpResponse.json({ token: 'tok-nuovo', email: 'a@b.it' })
      }),
      http.get('*/api/profile', () => {
        profili++
        return new HttpResponse(null, { status: 500 })
      }),
    )

    render(withQueryClient(<AuthProvider><Spia /></AuthProvider>))

    // Il profilo invece si carica anche in locale: aspettarlo dice che gli
    // effetti del montaggio sono partiti, e il rinnovo non era fra loro.
    await waitFor(() => expect(profili).toBe(1))
    expect(rinnovi).toBe(0)
    expect(screen.getByTestId('token')).toHaveTextContent('locale')
  })
})
