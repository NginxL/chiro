import { useState } from 'react'
import { api, message } from '../api.ts'
import { formatDate, relative } from '../format.ts'
import { DeviceLink } from '../devicelink.tsx'
import { useFlight, useLoad } from '../hooks.ts'
import type { Done, PasskeyInfo, SessionView } from '../types.ts'
import { ConfirmButton, ErrorBox, FormPage, Loading, Notice, PageHeader } from '../ui.tsx'
import { createPasskey, passkeyError } from '../webauthn.ts'

type Options = { ceremony: string; publicKey: Record<string, unknown> }

/** The owner's passkeys and signed-in sessions. */
export default function Passkeys({ onSignedOut }: { onSignedOut: () => void }) {
  const passkeys = useLoad(() => api.get<PasskeyInfo[]>('/api/passkeys'), [])
  const sessions = useLoad(() => api.get<SessionView[]>('/api/sessions'), [])
  const [name, setName] = useState('')
  const [notice, setNotice] = useState<string | null>(null)
  const [error, setError] = useState<string | null>(null)
  // One passkey prompt at a time: a second press would start a second ceremony.
  const [adding, run] = useFlight()

  async function add() {
    setError(null)
    setNotice(null)
    await run(async () => {
      try {
        const options = await api.post<Options>('/api/passkeys/register/options')
        const credential = await createPasskey(options.publicKey)
        const done = await api.post<Done>('/api/passkeys/register', { ceremony: options.ceremony, credential, name })
        setNotice(done.message ?? 'Added.')
        setName('')
        passkeys.reload()
      } catch (e) {
        setError(e instanceof DOMException ? passkeyError(e) : message(e))
      }
    })
  }

  async function remove(p: PasskeyInfo) {
    setError(null)
    try {
      const done = await api.del<Done>(`/api/passkeys/${p.id}`)
      setNotice(done.message ?? 'Removed.')
      passkeys.reload()
      sessions.reload()
    } catch (e) {
      setError(message(e))
    }
  }

  async function end(s: SessionView) {
    setError(null)
    try {
      await api.del<Done>(`/api/sessions/${s.id}`)
      if (s.current) onSignedOut()
      else sessions.reload()
    } catch (e) {
      setError(message(e))
    }
  }

  async function signOut() {
    try {
      await api.post<Done>('/api/session/sign-out')
    } finally {
      onSignedOut()
    }
  }

  return (
    <FormPage
      header={
        <PageHeader
          title="Passkeys"
          description="The owner signs in with a passkey; a session lasts at most 14 days, and ends after 3 days without use."
        >
          <ConfirmButton label="Sign out" title="Sign this browser out?" confirm="Sign out" danger={false} onConfirm={() => signOut()}>
            <p>You sign in again with your passkey.</p>
          </ConfirmButton>
        </PageHeader>
      }
    >
      {notice && <Notice kind="ok">{notice}</Notice>}
      {error && <ErrorBox error={error} />}
      <section className="panel">
        <h2>Passkeys</h2>
        {passkeys.error && <ErrorBox error={passkeys.error} onRetry={passkeys.reload} />}
        {!passkeys.data && !passkeys.error && <Loading />}
        {passkeys.data && (
          <table className="list compact phone-cards">
            <tbody>
              {passkeys.data.map((p) => (
                <tr key={p.id}>
                  <td>
                    <span title={`Credential ${p.id}`}>{p.name}</span> {p.current && <span className="flag">used for this sign-in</span>}{' '}
                    {p.synced && <span className="flag" title="The authenticator syncs it between your devices">synced</span>}
                  </td>
                  <td title={p.created}>added {formatDate(p.created)}</td>
                  <td>{p.lastUsed ? `used ${relative(p.lastUsed)}` : 'not used yet'}</td>
                  <td className="actions">
                    {passkeys.data!.length > 1 && (
                      <ConfirmButton
                        label="Remove"
                        title={`Remove the passkey ${p.name}?`}
                        confirm="Remove it"
                        className="ghost"
                        onConfirm={() => remove(p)}
                      >
                        <p>It can no longer sign in, and the browsers signed in with it are signed out.</p>
                      </ConfirmButton>
                    )}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        )}
        <form
          className="inline-form"
          onSubmit={(e) => {
            e.preventDefault()
            void add()
          }}
        >
          <input value={name} onChange={(e) => setName(e.target.value)} placeholder="Name, e.g. Phone" maxLength={60} required aria-label="Name of the new passkey" />
          <button className="primary" type="submit" disabled={adding}>
            Add a passkey on this device
          </button>
        </form>
        <h3>Another device</h3>
        <p className="muted">
          A passkey that syncs (iCloud Keychain, Google Password Manager) is there already: open this chiro on it and sign in.
          Otherwise make a one-time link here and open it on the device.
        </p>
        <DeviceLink label="Make a link for another device" />
        <p className="muted">
          Lost every passkey? On the server, <code>chiro passkeys enroll /vault</code> makes a link for a new one; lost one,
          remove it here.
        </p>
      </section>
      <section className="panel">
        <h2>Signed-in sessions</h2>
        {sessions.error && <ErrorBox error={sessions.error} onRetry={sessions.reload} />}
        {sessions.data && (
          <table className="list compact phone-cards">
            <tbody>
              {sessions.data.map((s) => (
                <tr key={s.id}>
                  <td>
                    {s.current ? 'This browser' : s.agent || 'A browser'}
                    <div className="muted">with {s.passkey}</div>
                  </td>
                  <td title={s.created}>signed in {relative(s.created)}</td>
                  <td title={s.lastUsed}>last used {relative(s.lastUsed)}</td>
                  <td className="actions">
                    {/* This browser signs out with the button at the top. */}
                    {!s.current && (
                      <ConfirmButton
                        label="Sign out"
                        title={`Sign ${s.agent || 'that browser'} out?`}
                        confirm="Sign it out"
                        className="ghost"
                        onConfirm={() => end(s)}
                      >
                        <p>It signs in again only with a passkey.</p>
                      </ConfirmButton>
                    )}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        )}
      </section>
    </FormPage>
  )
}
