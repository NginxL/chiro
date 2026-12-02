import { useEffect, useRef, useState, type ReactNode } from 'react'
import { api, ApiError, message } from '../api.ts'
import { useLoad } from '../hooks.ts'
import { Wordmark } from '../icons.tsx'
import { useLocation } from '../router.ts'
import type { Session } from '../types.ts'
import { Loading, Notice, TierBadge } from '../ui.tsx'
import { createPasskey, passkeyError, passkeysAvailable } from '../webauthn.ts'
import { BrowserImport, ConnectForm, Picker, ServerFolderImport, type Picked } from './Import.tsx'
import { SETUP_STEPS } from '../setup.ts'
import { HttpsHelp } from '../https.tsx'

type Options = { ceremony: string; publicKey: Record<string, unknown> }

type SchemeFolder = { folder: string; tier?: string | null; about?: string | null }
type Structure = { language: string; areas: { folder: string; tier?: string | null; categories: SchemeFolder[] }[] }
type SetupView = { vault: 'blank' | 'ready'; structures: Structure[] }


/**
 * First setup: what a new chiro shows until it has an owner and a vault. Before the
 * owner's passkey, only the setup code from the server's log opens anything; after it, the owner's
 * session does, as everywhere in the app.
 */
export default function Setup({ session, onChanged }: { session: Session; onChanged: (to?: string) => void }) {
  // A link followed from here (an import's "plans to review", say) leaves the setup for the app.
  const { path, query } = useLocation()
  const search = query.toString()
  const here = search ? `${path}?${search}` : path
  const shown = useRef(here)
  const signedIn = session.signedIn
  useEffect(() => {
    if (!signedIn || here === shown.current) return
    shown.current = here
    onChanged(here)
  }, [here, signedIn, onChanged])

  if (session.setup?.vault === 'none') {
    return (
      <Frame>
        <NoVault />
      </Frame>
    )
  }
  if (session.setup?.vault === 'foreign') {
    return (
      <Frame>
        <NotAVault />
      </Frame>
    )
  }
  if (!session.signedIn) {
    return (
      <Frame step={0}>
        <OwnerPasskey session={session} onSignedIn={onChanged} />
      </Frame>
    )
  }
  return (
    <Frame step={1}>
      <VaultStep onMade={onChanged} />
    </Frame>
  )
}

function Frame({ step, children }: { step?: number; children: ReactNode }) {
  return (
    <main className="sign-in setup">
      <h1>
        <Wordmark />
      </h1>
      {step !== undefined && (
        <ol className="setup-steps" aria-label="Setup">
          {SETUP_STEPS.map(({ title }, i) => (
            <li
              key={title}
              className={i < step ? 'done' : i === step ? 'current' : ''}
              aria-current={i === step ? 'step' : undefined}
            >
              {i + 1}. {title}
            </li>
          ))}
        </ol>
      )}
      {children}
    </main>
  )
}

function NoVault() {
  return (
    <>
      <p className="lead">chiro has no vault folder.</p>
      <p>
        Set <code>CHIRO_VAULT</code> to the folder chiro keeps your documents in, and start chiro again. In Docker,
        mount a folder at <code>/vault</code>: chiro’s image sets the variable to it.
      </p>
    </>
  )
}

/** A vault folder that holds files but no vault: chiro writes nothing there. */
function NotAVault() {
  return (
    <>
      <p className="lead">This folder holds files but is no chiro vault.</p>
      <p>
        chiro writes nothing into it and serves no vault. Point chiro at an empty folder, or import this one with{' '}
        <code>chiro import</code>, which only reads it. In Docker: mount an empty folder at <code>/vault</code>, and
        this one read-only at <code>/import</code>, where the setup imports it from. Then start chiro again.
      </p>
      <p className="muted">chiro’s log names the folder and what it found in it.</p>
    </>
  )
}

/** The code from the link in the server's log: `/setup#code=…`. Browsers never send what follows `#`. */
function codeFromAddress(): string {
  const hash = window.location.hash.replace(/^#/, '')
  return new URLSearchParams(hash).get('code') ?? ''
}

/** A name for the passkey, from what the browser says it runs on. */
function deviceName(): string {
  const ua = navigator.userAgent
  if (/iPhone/.test(ua)) return 'iPhone'
  if (/iPad/.test(ua)) return 'iPad'
  if (/Android/.test(ua)) return 'Android phone'
  if (/Mac OS X/.test(ua)) return 'Mac'
  if (/Windows/.test(ua)) return 'Windows PC'
  if (/Linux/.test(ua)) return 'Linux PC'
  return 'Passkey'
}

type Check = { state: 'checking' } | { state: 'valid' } | { state: 'refused'; error: string }

function OwnerPasskey({ session, onSignedIn }: { session: Session; onSignedIn: () => void }) {
  // Read, then taken out of the address bar: the code should not stay in the history. A newer link
  // opened in this tab changes only the part after `#`, which loads no page: read it then too.
  const [code, setCode] = useState(codeFromAddress)
  // Bumped for every link opened, so the same link opened again is checked again.
  const [opened, setOpened] = useState(0)
  const [check, setCheck] = useState<Check>({ state: 'checking' })
  const [name, setName] = useState(deviceName)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)

  useEffect(() => {
    function take() {
      const fresh = codeFromAddress()
      if (window.location.hash) window.history.replaceState(null, '', window.location.pathname)
      if (fresh) {
        setCheck({ state: 'checking' })
        setCode(fresh)
        setOpened((n) => n + 1)
      }
    }
    take()
    window.addEventListener('hashchange', take)
    return () => window.removeEventListener('hashchange', take)
  }, [])
  useEffect(() => {
    if (!code) return
    let current = true
    api.post('/api/setup/check', { code }).then(
      () => current && setCheck({ state: 'valid' }),
      (e) => current && setCheck({ state: 'refused', error: message(e) }),
    )
    return () => {
      current = false
    }
  }, [code, opened])

  // At an address where passkeys cannot work, the setup link cannot either: the way to one comes first.
  if (!code) return session.passkeys?.ready === false ? <HttpsHelp reason={session.passkeys.message} setup /> : <WhereTheLinkIs />
  if (check.state === 'checking') return <Loading what="Checking the setup link" />
  if (check.state === 'refused') {
    return (
      <>
        <Notice kind="error">{check.error}</Notice>
        <WhereTheLinkIs />
      </>
    )
  }

  const state = session.passkeys
  const elsewhere = state?.origin && state.origin !== window.location.origin ? state.origin : null
  if (elsewhere) {
    const link = `${elsewhere}/setup#code=${encodeURIComponent(code)}`
    return (
      <>
        <p className="lead">Set chiro up at its own address.</p>
        <p>
          Your passkey belongs to the address chiro has in <code>CHIRO_PUBLIC_URL</code>, <code>{elsewhere}</code>,
          not to this one.
        </p>
        <p>
          <a className="button primary" href={link}>
            Continue there
          </a>
        </p>
      </>
    )
  }
  if (!state?.ready) return <HttpsHelp reason={state?.message} setup />
  const browserProblem = passkeysAvailable()
  if (browserProblem) {
    if (!window.isSecureContext) return <HttpsHelp setup />
    return <Notice kind="error">{browserProblem}</Notice>
  }

  async function create() {
    setBusy(true)
    setError(null)
    try {
      const options = await api.post<Options>('/api/passkeys/enroll/options', { code })
      const credential = await createPasskey(options.publicKey)
      await api.post('/api/passkeys/enroll', { ceremony: options.ceremony, code, credential, name: name.trim() })
      onSignedIn()
    } catch (e) {
      setError(e instanceof DOMException ? passkeyError(e) : message(e))
    } finally {
      setBusy(false)
    }
  }

  return (
    <>
      <p className="lead">Create your passkey: it makes you this chiro’s owner.</p>
      <p>
        Your device creates it with Face ID, a fingerprint, Windows Hello or a security key; chiro keeps only its public
        key. Once it exists, the setup link stops working.
      </p>
      <form
        className="setup-form"
        onSubmit={(event) => {
          event.preventDefault()
          void create()
        }}
      >
        <div className="field">
          <label htmlFor="passkey-name">Name of this passkey</label>
          <input id="passkey-name" value={name} maxLength={60} onChange={(e) => setName(e.target.value)} />
        </div>
        <p>
          <button className="primary" type="submit" disabled={busy || !name.trim()}>
            Create a passkey
          </button>
        </p>
      </form>
      {error && <Notice kind="error">{error}</Notice>}
      <p className="muted">
        A passkey that syncs (iCloud Keychain, Google Password Manager) is on your other devices too. Others can be
        added later, on the Passkeys page.
      </p>
    </>
  )
}

function WhereTheLinkIs() {
  return (
    <>
      <p className="lead">This chiro is not set up yet.</p>
      <p>To set it up, open the link from the server’s log. It holds a one-time setup code:</p>
      <ul>
        <li>
          In Docker: <code>docker logs chiro</code> (or your container’s name) shows a line that starts with{' '}
          <code>Setup:</code>.
        </li>
        <li>
          With Compose: <code>docker compose logs chiro</code>, beside its <code>compose.yaml</code>.
        </li>
      </ul>
      <p className="muted">
        The link works until the owner’s passkey exists. Every start of chiro makes a new one, so take the newest.
      </p>
    </>
  )
}

function VaultStep({ onMade }: { onMade: (to?: string) => void }) {
  const [view, setView] = useState<SetupView | null>(null)
  const [loadError, setLoadError] = useState<string | null>(null)
  const [structure, setStructure] = useState<'starter' | 'system' | 'import'>('starter')
  const [language, setLanguage] = useState(navigator.language.toLowerCase().startsWith('de') ? 'de' : 'en')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)

  useEffect(() => {
    api.get<SetupView>('/api/setup').then(setView, (e) => setLoadError(message(e)))
  }, [])

  async function make() {
    setBusy(true)
    setError(null)
    try {
      await api.post('/api/setup/vault', { structure, language })
      onMade('/setup?step=policies')
    } catch (e) {
      // Made meanwhile (in a shell, or another browser): the app takes it from here.
      if (e instanceof ApiError && e.status === 409) onMade()
      else setError(message(e))
    } finally {
      setBusy(false)
    }
  }

  if (loadError) return <Notice kind="error">{loadError}</Notice>
  if (!view) return <Loading />
  const preview = view.structures.find((s) => s.language === language) ?? view.structures[0]

  return (
    <>
      <p className="lead">Your passkey is ready. Now the vault.</p>
      <p>
        chiro keeps your documents as plain files, in Johnny.Decimal folders: areas such as <code>10-19</code>,
        categories such as <code>11</code>, and IDs such as <code>11.01</code>. Choose how to start; you can rename, add
        and remove folders later.
      </p>
      <fieldset className="setup-choices">
        <legend className="visually-hidden">Start with</legend>
        <label className="choice">
          <input
            type="radio"
            name="structure"
            checked={structure === 'starter'}
            onChange={() => setStructure('starter')}
          />
          <span>
            <strong>The starter structure</strong>
            <span className="muted">
              Ten areas for personal paperwork: finance, work, health, home and more. Folders for sensitive papers start
              at a stricter tier.
            </span>
          </span>
        </label>
        <label className="choice">
          <input
            type="radio"
            name="structure"
            checked={structure === 'system'}
            onChange={() => setStructure('system')}
          />
          <span>
            <strong>Only the System area</strong>
            <span className="muted">chiro’s settings and the inbox. You make the areas yourself, in the Vault.</span>
          </span>
        </label>
        <label className="choice">
          <input
            type="radio"
            name="structure"
            checked={structure === 'import'}
            onChange={() => setStructure('import')}
          />
          <span>
            <strong>A folder you already have</strong>
            <span className="muted">
              Its Johnny.Decimal folders become the vault’s, and the rest goes to the inbox with a suggestion.
              Nothing is filed until you apply the plans the import proposes.
            </span>
          </span>
        </label>
      </fieldset>
      <div className="field setup-language">
        <label htmlFor="vault-language">Folder names in</label>
        <select id="vault-language" value={language} onChange={(e) => setLanguage(e.target.value)}>
          <option value="de">Deutsch</option>
          <option value="en">English</option>
        </select>
      </div>
      {structure === 'import' && <ImportStart language={language} onMade={onMade} />}
      {structure === 'starter' && preview && (
        <details className="setup-preview">
          <summary>Show the folders</summary>
          <ul className="setup-tree">
            {preview.areas.map((area) => (
              <li key={area.folder}>
                <span className="setup-folder">
                  {area.folder} <TierBadge tier={area.tier} compact />
                </span>
                <ul>
                  {area.categories.map((c) => (
                    <li key={c.folder}>
                      <span className="setup-folder">
                        {c.folder} <TierBadge tier={c.tier} compact />
                      </span>
                    </li>
                  ))}
                </ul>
              </li>
            ))}
          </ul>
        </details>
      )}
      {structure !== 'import' && (
        <>
          <p className="muted">
            A folder without its own tier starts at Redacted: a cloud AI client sees its documents with personal data
            replaced. Policies changes that.
          </p>
          <p>
            <button className="primary" disabled={busy} onClick={() => void make()}>
              Create the vault
            </button>
          </p>
        </>
      )}
      {error && <Notice kind="error">{error}</Notice>}
    </>
  )
}

/**
 * A new vault from an import: from this browser, the server's import folder or a laptop.
 * The preview runs on a scratch vault; the start makes the vault, then imports into it.
 */
function ImportStart({ language, onMade }: { language: string; onMade: (to?: string) => void }) {
  const folder = useLoad(() => api.get<{ path?: string | null }>('/api/imports/folder'), [])
  const [picked, setPicked] = useState<Picked[] | null>(null)
  const [server, setServer] = useState(false)
  const path = folder.data?.path
  const newVault = { language }
  const finished = () => onMade('/plans')

  if (picked) {
    return <BrowserImport files={picked} newVault={newVault} onDone={() => setPicked(null)} onFinished={finished} />
  }
  if (server && path) {
    return <ServerFolderImport path={path} newVault={newVault} onDone={() => setServer(false)} onFinished={finished} />
  }
  return (
    <>
      <Picker onPicked={setPicked} />
      {path && (
        <section className="panel">
          <h2>From the server’s folder</h2>
          <p>
            The server has a folder for imports, <code>{path}</code>: its files come in from where they are, without an
            upload.
          </p>
          <button className="primary" onClick={() => setServer(true)}>
            Preview its import
          </button>
        </section>
      )}
      <LaptopImport onMade={onMade} />
    </>
  )
}

/** The client CLI: its command, the code it shows, and on once it has made the vault. */
function LaptopImport({ onMade }: { onMade: (to?: string) => void }) {
  const made = useRef(onMade)
  useEffect(() => {
    made.current = onMade
  }, [onMade])
  // The laptop's import makes the vault when it starts: then the app takes over.
  useEffect(() => {
    const timer = window.setInterval(() => {
      api.get<Session>('/api/session').then(
        (s) => {
          if (s.setup?.vault === 'ready') made.current('/import')
        },
        () => undefined,
      )
    }, 3000)
    return () => window.clearInterval(timer)
  }, [])
  return (
    <section className="panel">
      <h2>From a laptop</h2>
      <p>On the laptop, with the chiro command line installed:</p>
      <pre>chiro import ~/Documents/Archive --server {window.location.origin}</pre>
      <p className="muted">
        It shows a code: type it here, and that laptop may import for 12 hours, nothing else. Once it starts the import,
        this page goes on by itself.
      </p>
      <ConnectForm />
    </section>
  )
}
