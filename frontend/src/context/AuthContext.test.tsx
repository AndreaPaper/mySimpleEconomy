import { render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { HttpResponse, http } from 'msw'
import { describe, expect, it, vi } from 'vitest'
import { AuthProvider, useAuth } from './AuthContext'
import { authApi } from '../api/endpoints'
import { server, setupApiMocks } from '../test/server'
import { navigazioniRichieste } from '../test/location'
import { createTestQueryClient, withQueryClient } from '../test/queryClient'

// La sessione. Due cose meritano un test, e nessuna delle due si vede a schermo:
// dove finiscono le credenziali, e il fatto che l'accesso emetta un evento di
// cui questo file non sa nulla — è quello che sveglia la sincronizzazione
// differita e manda in archivio le spese registrate senza rete.
//
// Usa l'impalcatura condivisa (server + setupApiMocks): il reset del fail-fast
// fra un test e l'altro sta lì, non più ricopiato qui.
setupApiMocks()

const profiloVuoto = {
  nickname: null,
  avatarKey: null,
  salaryDay: null,
  savingsEnabled: false,
  savingsPercent: null,
  defaultSalaryAmount: null,
  salaryCategoryId: null,
}

function Spia() {
  const { token, email, savings, login, register, logout } = useAuth()
  return (
    <div>
      <span data-testid="token">{token ?? '-'}</span>
      <span data-testid="email">{email ?? '-'}</span>
      <span data-testid="risparmio">{savings.enabled ? 'attivo' : 'spento'}</span>
      <span data-testid="stipendio">{savings.defaultSalaryAmount ?? '-'}</span>
      {/* Il rifiuto va raccolto qui: nell'app lo fa la pagina di accesso, che
          mostra il messaggio d'errore. Senza, un accesso fallito diventa una
          promessa rifiutata e non gestita, e vitest la segnala come errore
          del file anche quando tutti i test passano. */}
      <button onClick={() => void login('a@b.it', 'password').catch(() => {})}>Accedi</button>
      <button onClick={() => void register('a@b.it', 'password').catch(() => {})}>Registrati</button>
      <button onClick={logout}>Esci</button>
    </div>
  )
}

// AuthProvider svuota la cache all'uscita, quindi ha bisogno di un QueryClient
// sopra di sé. Si restituisce, per poter guardare dentro la cache.
const monta = () => {
  const queryClient = createTestQueryClient()
  const utils = render(withQueryClient(<AuthProvider><Spia /></AuthProvider>, queryClient))
  return { ...utils, queryClient }
}

const rispondiAccesso = () => {
  server.use(
    http.post('*/api/auth/login', () => HttpResponse.json({ token: 'tok-1', email: 'a@b.it' })),
    http.post('*/api/auth/register', () => HttpResponse.json({ token: 'tok-2', email: 'a@b.it' })),
    http.get('*/api/profile', () => HttpResponse.json(profiloVuoto)),
  )
}

describe('accesso', () => {
  it('salva le credenziali in memoria locale e nello stato', async () => {
    rispondiAccesso()
    monta()

    await userEvent.click(screen.getByText('Accedi'))

    await waitFor(() => expect(screen.getByTestId('token')).toHaveTextContent('tok-1'))
    expect(localStorage.getItem('token')).toBe('tok-1')
    expect(localStorage.getItem('email')).toBe('a@b.it')
  })

  /**
   * L'accoppiamento che non si vede leggendo nessuno dei due file: l'accesso
   * emette {@code auth:login-success}, e OfflineSyncContext lo ascolta per
   * mandare in archivio quello che era rimasto in coda. Togliendo questa riga
   * niente si rompe a schermo — le spese registrate senza rete restano solo lì,
   * in attesa di un evento che non arriverà.
   */
  it('emette l evento che sveglia la sincronizzazione differita', async () => {
    rispondiAccesso()
    const ascoltatore = vi.fn()
    window.addEventListener('auth:login-success', ascoltatore)
    monta()

    await userEvent.click(screen.getByText('Accedi'))

    await waitFor(() => expect(ascoltatore).toHaveBeenCalledTimes(1))
    window.removeEventListener('auth:login-success', ascoltatore)
  })

  /**
   * La registrazione invece <em>non</em> lo emette, ed è corretto: un utente
   * appena creato non ha niente in coda. È scritto qui perché la simmetria fra
   * i due metodi invita a "uniformarli", e l'asimmetria è voluta.
   */
  it('la registrazione non emette l evento, perché non c è nulla da sincronizzare', async () => {
    rispondiAccesso()
    const ascoltatore = vi.fn()
    window.addEventListener('auth:login-success', ascoltatore)
    monta()

    await userEvent.click(screen.getByText('Registrati'))

    await waitFor(() => expect(screen.getByTestId('token')).toHaveTextContent('tok-2'))
    expect(ascoltatore).not.toHaveBeenCalled()
    window.removeEventListener('auth:login-success', ascoltatore)
  })

  it('un accesso fallito non salva nulla', async () => {
    server.use(http.post('*/api/auth/login', () => new HttpResponse(null, { status: 401 })))
    monta()

    await userEvent.click(screen.getByText('Accedi'))

    expect(localStorage.getItem('token')).toBeNull()
    expect(screen.getByTestId('token')).toHaveTextContent('-')
  })
})

describe('il profilo', () => {
  it('viene caricato quando c è un token e riempie le impostazioni', async () => {
    localStorage.setItem('token', 'tok-esistente')
    server.use(
      http.get('*/api/profile', () =>
        HttpResponse.json({
          ...profiloVuoto,
          savingsEnabled: true,
          savingsPercent: 20,
          defaultSalaryAmount: 1885.14,
          salaryCategoryId: 'cat-stipendio',
        }),
      ),
    )

    monta()

    await waitFor(() => expect(screen.getByTestId('risparmio')).toHaveTextContent('attivo'))
    expect(screen.getByTestId('stipendio')).toHaveTextContent('1885.14')
  })

  /**
   * Un profilo che non risponde non deve impedire l'uso dell'app: sono dati di
   * contorno, e il token resta valido. Con Render addormentato è la situazione
   * normale del primo caricamento.
   */
  it('un profilo irraggiungibile non butta giù la sessione', async () => {
    localStorage.setItem('token', 'tok-esistente')
    server.use(http.get('*/api/profile', () => HttpResponse.error()))

    monta()

    await waitFor(() => expect(screen.getByTestId('token')).toHaveTextContent('tok-esistente'))
    expect(screen.getByTestId('risparmio')).toHaveTextContent('spento')
  })

  it('senza token non viene nemmeno richiesto', async () => {
    let richieste = 0
    server.use(
      http.get('*/api/profile', () => {
        richieste++
        return HttpResponse.json(profiloVuoto)
      }),
    )

    monta()

    await waitFor(() => expect(screen.getByTestId('token')).toHaveTextContent('-'))
    expect(richieste).toBe(0)
  })
})

describe('uscita', () => {
  /**
   * L'uscita è una navigazione interna, non ricarica la pagina: la cache dei
   * dati sopravviverebbe. Chi entra dopo sullo stesso telefono vedrebbe per un
   * attimo i conti di chi è uscito, prima che le sue richieste arrivino.
   */
  it('svuota la cache dei dati', async () => {
    localStorage.setItem('token', 'tok-esistente')
    server.use(http.get('*/api/profile', () => HttpResponse.json(profiloVuoto)))
    const { queryClient } = monta()
    // Dati di chi sta per uscire, già in cache.
    queryClient.setQueryData(['debts'], [{ id: 'd-1', name: 'Prestito auto' }])
    queryClient.setQueryData(['forecast', 7], { currentBalance: 2148.6 })

    await userEvent.click(screen.getByText('Esci'))

    expect(queryClient.getQueryCache().getAll()).toHaveLength(0)
  })

  // Non basta togliere il token: le impostazioni del profilo restano in memoria
  // e il prossimo utente della stessa postazione vedrebbe lo stipendio altrui.
  it('ripulisce credenziali e impostazioni del profilo', async () => {
    localStorage.setItem('token', 'tok-esistente')
    server.use(
      http.get('*/api/profile', () =>
        HttpResponse.json({ ...profiloVuoto, savingsEnabled: true, defaultSalaryAmount: 1885.14 }),
      ),
    )
    monta()
    await waitFor(() => expect(screen.getByTestId('risparmio')).toHaveTextContent('attivo'))

    await userEvent.click(screen.getByText('Esci'))

    expect(localStorage.getItem('token')).toBeNull()
    expect(localStorage.getItem('email')).toBeNull()
    expect(screen.getByTestId('risparmio')).toHaveTextContent('spento')
    expect(screen.getByTestId('stipendio')).toHaveTextContent('-')
  })
})

describe('rinnovo all avvio', () => {
  /**
   * Il motivo per cui il rinnovo esiste: il token salvato viene scambiato con uno
   * nuovo di durata piena, così la scadenza scorre in avanti a ogni apertura e
   * l'app non chiede più email e password finché la si usa.
   */
  it('scambia il token salvato con uno nuovo', async () => {
    localStorage.setItem('token', 'tok-vecchio')
    let inviato: string | null = null
    server.use(
      http.post('*/api/auth/refresh', ({ request }) => {
        inviato = request.headers.get('Authorization')
        return HttpResponse.json({ token: 'tok-nuovo', email: 'a@b.it' })
      }),
    )

    monta()

    await waitFor(() => expect(screen.getByTestId('token')).toHaveTextContent('tok-nuovo'))
    expect(localStorage.getItem('token')).toBe('tok-nuovo')
    expect(inviato).toBe('Bearer tok-vecchio')
  })

  // Il rinnovo non è un accesso: l'evento sveglia la sincronizzazione differita,
  // che all'avvio parte già da sé (OfflineSyncContext), e non va mandata due volte.
  it('non emette l evento dell accesso', async () => {
    localStorage.setItem('token', 'tok-vecchio')
    server.use(http.post('*/api/auth/refresh', () => HttpResponse.json({ token: 'tok-nuovo', email: 'a@b.it' })))
    const ascoltatore = vi.fn()
    window.addEventListener('auth:login-success', ascoltatore)

    monta()

    await waitFor(() => expect(localStorage.getItem('token')).toBe('tok-nuovo'))
    expect(ascoltatore).not.toHaveBeenCalled()
    window.removeEventListener('auth:login-success', ascoltatore)
  })

  /**
   * Il caso normale del primo caricamento con Render addormentato: il rinnovo non
   * riesce, e il token vecchio, ancora valido, deve restare dov'è. Buttarlo via
   * qui riporterebbe al login proprio il problema che il rinnovo risolve.
   */
  it('se il backend non risponde tiene il token che c era', async () => {
    localStorage.setItem('token', 'tok-vecchio')
    let tentato = false
    server.use(
      http.post('*/api/auth/refresh', () => {
        tentato = true
        return HttpResponse.error()
      }),
    )

    monta()

    await waitFor(() => expect(tentato).toBe(true))
    expect(localStorage.getItem('token')).toBe('tok-vecchio')
    expect(screen.getByTestId('token')).toHaveTextContent('tok-vecchio')
    expect(navigazioniRichieste()).toEqual([])
  })

  // Un token che il backend rifiuta (scaduto, segreto cambiato, account cancellato)
  // non vale più: si torna al login, come per qualunque altro 401 (client.ts).
  it('se il token è rifiutato riporta al login', async () => {
    localStorage.setItem('token', 'tok-scaduto')
    server.use(http.post('*/api/auth/refresh', () => new HttpResponse(null, { status: 401 })))

    monta()

    await waitFor(() => expect(navigazioniRichieste()).toEqual(['http://localhost:3000/login']))
    expect(localStorage.getItem('token')).toBeNull()
  })

  /**
   * Chi esce mentre il rinnovo è in volo deve restare fuori: la risposta arriva
   * dopo l'uscita, e salvarla rimetterebbe dentro con un token nuovo di zecca.
   */
  it('un rinnovo che arriva dopo l uscita non rimette dentro', async () => {
    localStorage.setItem('token', 'tok-vecchio')
    let rispondi!: () => void
    const risposta = new Promise<void>((r) => (rispondi = r))
    let arrivata = false
    server.use(
      http.post('*/api/auth/refresh', async () => {
        arrivata = true
        await risposta
        return HttpResponse.json({ token: 'tok-nuovo', email: 'a@b.it' })
      }),
    )
    const rinnovo = vi.spyOn(authApi, 'refresh')
    monta()
    await waitFor(() => expect(arrivata).toBe(true))

    await userEvent.click(screen.getByText('Esci'))
    rispondi()
    // AuthContext si è agganciato alla stessa promessa prima del test, quindi
    // quando questo await riprende la sua risposta è già stata gestita.
    await rinnovo.mock.results[0].value

    expect(localStorage.getItem('token')).toBeNull()
    expect(screen.getByTestId('token')).toHaveTextContent('-')
    rinnovo.mockRestore()
  })

  it('senza token non viene tentato', async () => {
    let richieste = 0
    server.use(
      http.post('*/api/auth/refresh', () => {
        richieste++
        return HttpResponse.json({ token: 'tok-nuovo', email: 'a@b.it' })
      }),
    )

    monta()

    await waitFor(() => expect(screen.getByTestId('token')).toHaveTextContent('-'))
    expect(richieste).toBe(0)
  })
})
