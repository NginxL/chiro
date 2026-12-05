import { useState } from 'react'
import { api, message } from '../api.ts'
import { count } from '../format.ts'
import { useLoad } from '../hooks.ts'
import { HttpsHelp } from '../https.tsx'
import { Wordmark } from '../icons.tsx'
import type { Session } from '../types.ts'
import { countShared } from '../shared.ts'
import { passkeyError, passkeysAvailable, getPasskey } from '../webauthn.ts'

type Options = { ceremony: string; publicKey: Record<string, unknown> }

/** What a browser that is not signed in sees: the passkey sign-in, or why it is not possible. Nothing of the vault. */
export default function SignIn({ session, onSignedIn }: { session: Session; onSignedIn: () => void }) {
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const state = session.passkeys
  const browserProblem = passkeysAvailable()
  const elsewhere = state?.origin && state.origin !== window.location.origin ? state.origin : null
  // Files another app shared with chiro wait in this browser for the sign-in; they are its own, not the vault's.
  const shared = useLoad(() => countShared(), []).data ?? 0

  async function signIn() {
    setBusy(true)
    setError(null)
    try {
      const options = await api.post<Options>('/api/passkeys/login/options')
      const credential = await getPasskey(options.publicKey)
      await api.post('/api/passkeys/login', { ceremony: options.ceremony, credential })
      onSignedIn()
    } catch (e) {
      setError(e instanceof DOMException ? passkeyError(e) : message(e))
    } finally {
      setBusy(false)
    }
  }

  return (
    <main className="sign-in">
      <h1>
        <Wordmark />
      </h1>
      {elsewhere ? (
        <p className="lead">
          Sign in at chiro’s own address: <a href={elsewhere}>{elsewhere}</a>. Passkeys belong to that address.
        </p>
      ) : !state?.ready ? (
        <HttpsHelp reason={state?.message} />
      ) : browserProblem && !window.isSecureContext ? (
        <HttpsHelp />
      ) : browserProblem ? (
        <p className="lead">{browserProblem}</p>
      ) : !state.enrolled ? (
        <>
          <p className="lead">No passkey has been created yet.</p>
          <p>The first one comes from the server. In the folder of <code>compose.yaml</code>, run:</p>
          <pre>docker compose exec chiro chiro passkeys enroll /vault --name "Laptop"</pre>
          <p>
            (with <code>docker run</code>: <code>docker exec -it NAME chiro chiro passkeys enroll /vault --name "Laptop"</code>)
            and open the link it prints in this browser within ten minutes.
          </p>
        </>
      ) : (
        <>
          <p className="lead">This chiro’s owner signs in with a passkey.</p>
          {shared > 0 && (
            <p>
              {count(shared, 'shared file waits', 'shared files wait')} in this browser: after the sign-in you add{' '}
              {shared === 1 ? 'it' : 'them'} to the inbox.
            </p>
          )}
          <p>
            <button className="primary" disabled={busy} onClick={() => void signIn()}>
              Sign in with a passkey
            </button>
          </p>
          {error && <p className="notice error">{error}</p>}
          <p className="muted">
            Lost every passkey? On the server, <code>chiro passkeys enroll /vault</code> makes a link for a new one.
          </p>
        </>
      )}
    </main>
  )
}
