import { createContext, useContext, useMemo, useState } from 'react'
import { api, ApiError, message } from '../api.ts'
import { count } from '../format.ts'
import { useFlight, useLoad } from '../hooks.ts'
import { Icon } from '../icons.tsx'
import { qrCode, qrPath } from '../qr.ts'
import { newDraft, saveDraft } from '../backupDraft.ts'
import { ClientConfigs } from '../clientconfig.tsx'
import { KeyField } from '../keys.tsx'
import { ServiceList } from '../services.tsx'
import { SETUP_STEPS } from '../setup.ts'
import { navigate, useLocation } from '../router.ts'
import type { ClientView, EnrollLink, PoliciesAnswer, ServerView, SetupService, SetupState, SetupStep } from '../types.ts'
import { ActionBar, ConfirmDialog, Copy, ErrorBox, Link, Loading, Notice, PageHeader, TierBadge } from '../ui.tsx'


/**
 * The setup's steps after the vault: policies, services, the phone and an AI client.
 * Each can wait; the Overview keeps the list until every step is done or the owner hides it.
 */
export default function SetupSteps() {
  const { query } = useLocation()
  const setup = useLoad(() => api.get<SetupState>('/api/setup'), [])
  const steps = setup.data?.steps
  const firstOpen = steps?.find((s) => !s.done)?.id ?? 'client'
  const current = (SETUP_STEPS.find((s) => s.id === query.get('step'))?.id ?? firstOpen) as SetupStep['id']
  const index = SETUP_STEPS.findIndex((s) => s.id === current)

  function next() {
    const after = SETUP_STEPS.slice(index + 1).find((s) => !steps?.find((x) => x.id === s.id)?.done)
    if (after) navigate(`/setup?step=${after.id}`)
    else navigate('/')
  }

  const [marking, run] = useFlight()
  const [markError, setMarkError] = useState<string | null>(null)

  async function mark(done = true) {
    setMarkError(null)
    await run(async () => {
      try {
        await api.post(`/api/setup/steps/${current}`, { done })
        setup.reload()
        next()
      } catch (e) {
        setMarkError(message(e))
      }
    })
  }

  return (
    <>
      <PageHeader title="Setup" description="The steps to a chiro that works for you; each can wait, and the Overview keeps the list." />
      {setup.error && <ErrorBox error={setup.error} onRetry={setup.reload} />}
      {!steps && !setup.error && <Loading />}
      {steps && (
        <div className="setup-layout">
          <ol className="setup-nav" aria-label="Setup steps">
            {SETUP_STEPS.map((s, i) => {
              const step = steps.find((x) => x.id === s.id)
              return (
                <li key={s.id}>
                  <Link
                    to={`/setup?step=${s.id}`}
                    className={`${s.id === current ? 'current' : ''} ${step?.done ? 'done' : ''}`}
                    aria-current={s.id === current ? 'step' : undefined}
                  >
                    <span className="setup-mark" aria-hidden="true">
                      {step?.done ? <Icon name="check" size={14} /> : i + 1}
                    </span>
                    {s.title}
                    {step?.done && <span className="visually-hidden"> (done)</span>}
                  </Link>
                </li>
              )
            })}
          </ol>
          <section className="setup-body" aria-labelledby="setup-step-title">
            <h2 id="setup-step-title">
              {index + 1}. {SETUP_STEPS[index].title}
            </h2>
            {markError && <ErrorBox error={markError} />}
            <Marking value={marking}>
            {current === 'passkey' && <PasskeyStep step={steps[0]} onNext={next} />}
            {current === 'vault' && <VaultDone onNext={next} />}
            {current === 'policies' && <PoliciesStep onDone={() => void mark()} onSkip={next} />}
            {current === 'services' && <ServicesStep onDone={() => void mark()} onSkip={next} />}
            {current === 'phone' && (
              <PhoneStep step={steps.find((s) => s.id === 'phone')} onDone={() => void mark()} onSkip={next} />
            )}
            {current === 'client' && <ClientStep onDone={() => void mark()} onSkip={next} />}
            {current === 'backup' && (
              <BackupStep step={steps.find((s) => s.id === 'backup')} onDone={() => void mark()} onSkip={next} />
            )}
            </Marking>
          </section>
        </div>
      )}
    </>
  )
}

/** Whether the step's "Done" is on its way to the server: its button stays off meanwhile. */
const Marking = createContext(false)

function Actions({ done, onDone, onSkip }: { done: string; onDone: () => void; onSkip?: () => void }) {
  const marking = useContext(Marking)
  return (
    <ActionBar>
      {onSkip && (
        <button type="button" onClick={onSkip}>
          Later
        </button>
      )}
      <button type="button" className="primary" disabled={marking} onClick={onDone}>
        {done}
      </button>
    </ActionBar>
  )
}

function PasskeyStep({ step, onNext }: { step: SetupStep; onNext: () => void }) {
  return (
    <>
      <p>
        Your passkey{step.detail ? ` “${step.detail}”` : ''} makes you this chiro’s owner. Passkeys on more devices come in
        step 5, or on the <Link to="/passkeys">Passkeys</Link> page.
      </p>
      <Actions done="Next" onDone={onNext} />
    </>
  )
}

function VaultDone({ onNext }: { onNext: () => void }) {
  return (
    <>
      <p>
        Your vault is ready. Documents you already have come in through <Link to="/import">Import</Link>; what an import
        proposes waits in <Link to="/plans">Plans</Link>.
      </p>
      <Actions done="Next" onDone={onNext} />
    </>
  )
}

const ACCESS: Record<string, string> = {
  full: 'reads it',
  redacted: 'reads it with personal data replaced',
  approve: 'reads it once you approve',
  approve_redacted: 'reads it with personal data replaced, once you approve',
  deny: 'never sees it',
}

function PoliciesStep({ onDone, onSkip }: { onDone: () => void; onSkip: () => void }) {
  const policies = useLoad(() => api.get<PoliciesAnswer>('/api/policies'), [])
  const [error, setError] = useState<string | null>(null)
  const [looser, setLooser] = useState<string | null>(null)
  const p = policies.data

  async function setDefault(tier: string) {
    if (!p) return
    setError(null)
    try {
      await api.put('/api/policies/settings', { sha256: p.sha256, defaultTier: tier, confirm: false })
      policies.reload()
    } catch (e) {
      // Looser for documents already filed: say so, and let the owner confirm.
      if (e instanceof ApiError && e.status === 409 && /confirm/.test(e.message)) setLooser(tier)
      else setError(message(e))
    }
  }

  /** For the dialog: the looser default, confirmed; null when done, else what went wrong. */
  async function loosen(tier: string): Promise<string | null> {
    if (!p) return null
    try {
      await api.put('/api/policies/settings', { sha256: p.sha256, defaultTier: tier, confirm: true })
      policies.reload()
      return null
    } catch (e) {
      return message(e)
    }
  }

  if (policies.error) return <ErrorBox error={policies.error} onRetry={policies.reload} />
  if (!p) return <Loading />
  const tierName = (id: string) => p.tiers.find((t) => t.id === id)?.name ?? id
  const reveal = p.tiers.filter((t) => t.reveal)
  return (
    <>
      <p>
        Every document has a tier, from its folder or the rules below. It decides what an AI client gets of it. chiro
        itself, and you, always see everything.
      </p>
      <table className="list phone-cards setup-tiers">
        <thead>
          <tr>
            <th>Tier</th>
            <th>Local clients get</th>
            <th>Cloud clients get</th>
          </tr>
        </thead>
        <tbody>
          {p.tiers.map((t) => (
            <tr key={t.id}>
              <td>
                <span className="setup-tier">
                  <TierBadge tier={t.id} compact /> <strong>{t.name}</strong>
                </span>
              </td>
              <td data-label="Local clients get">{ACCESS[t.local] ?? t.local}</td>
              <td data-label="Cloud clients get">{ACCESS[t.cloud] ?? t.cloud}</td>
            </tr>
          ))}
        </tbody>
      </table>
      <div className="field setup-default">
        <label htmlFor="default-tier">A folder without its own tier is</label>
        <select id="default-tier" value={p.settings.defaultTier} onChange={(e) => void setDefault(e.target.value)}>
          {p.tiers.map((t) => (
            <option key={t.id} value={t.id}>
              {t.name}
            </option>
          ))}
        </select>
      </div>
      {looser && (
        // A looser default gives clients more of what is filed: asked in a dialog, as every such change.
        <ConfirmDialog
          title="Loosen the default tier?"
          confirm={`Make it ${tierName(looser)}`}
          danger={false}
          onConfirm={() => loosen(looser)}
          onClose={() => setLooser(null)}
        >
          <p>Filed documents without a tier of their own become {tierName(looser)}, so clients get more of them.</p>
        </ConfirmDialog>
      )}
      {error && <ErrorBox error={error} />}
      {p.rules.length > 0 && (
        <>
          <h3>Rules</h3>
          <ul className="setup-rules">
            {p.rules.map((r) => (
              <li key={r.name}>
                <strong>{r.name}</strong>: {r.match}
                {r.tier && (
                  <>
                    {' '}
                    → <TierBadge tier={r.tier} compact /> {p.tiers.find((t) => t.id === r.tier)?.name ?? r.tier}
                  </>
                )}
                {r.holdYears ? `, kept for ${count(r.holdYears, 'year')}` : ''}
              </li>
            ))}
          </ul>
        </>
      )}
      <p className="muted">
        {reveal.length === 0
          ? 'No tier lets a client ask to see a replaced value in clear.'
          : `At ${reveal.map((t) => t.name).join(', ')} a client may ask to see a replaced value in clear, ` +
            'once you approve.'}{' '}
        <Link to="/policies">All policies</Link> and the folders’ own tiers can change any time.
      </p>
      <Actions done="These fit" onDone={onDone} onSkip={onSkip} />
    </>
  )
}

function ServicesStep({ onDone, onSkip }: { onDone: () => void; onSkip: () => void }) {
  const services = useLoad(() => api.get<SetupService[]>('/api/setup/services'), [])
  if (services.error) return <ErrorBox error={services.error} onRetry={services.reload} />
  if (!services.data) return <Loading />
  return (
    <>
      <p>
        chiro works without any of these and does more with each. Start with the master key: it is the one secret in
        chiro’s environment, and with it every other key and password is set in the web app, where it is used. The
        services come from chiro’s environment: set them in <code>.env</code> beside its <code>compose.yaml</code>, then
        run <code>docker compose up -d</code>. The <Link to="/server">Server</Link> page shows them later too.
      </p>
      <ServiceList services={services.data} />
      <p>
        <button onClick={services.reload}>Check again</button>
      </p>
      <Actions done="Done" onDone={onDone} onSkip={onSkip} />
    </>
  )
}

/** Backups: done with the first snapshot; the Backups page's wizard sets them up. */
function BackupStep({ step, onDone, onSkip }: { step?: SetupStep; onDone: () => void; onSkip: () => void }) {
  function wizard() {
    saveDraft(newDraft())
    navigate('/backups')
  }
  return (
    <>
      <p>
        Until a backup runs, the vault exists on this server only. chiro backs it up with restic, every night unless you say
        otherwise, to a disk, to cloud storage or to a server elsewhere, or to several.
      </p>
      <p>
        A disk first needs mounting into chiro’s container: a folder on another disk than the vault’s, as a line under{' '}
        <code>volumes</code> in <code>compose.override.yaml</code>, then <code>docker compose up -d</code>. A container sees
        only what is mounted into it. Cloud storage (Backblaze B2, S3, Google Drive, pCloud…) needs only its variables; the wizard names them.
      </p>
      {step?.detail && <p className="muted">Now: {step.detail}.</p>}
      {step?.done ? (
        <Actions done="Done" onDone={onDone} onSkip={onSkip} />
      ) : (
        <ActionBar>
          <button type="button" onClick={onSkip}>
            Later
          </button>
          <button type="button" onClick={onDone}>
            I back up another way
          </button>
          <button type="button" className="primary" onClick={wizard}>
            Set up backups
          </button>
        </ActionBar>
      )}
    </>
  )
}

/** The token chiro sends pushes with, to an ntfy server with accounts. */
const NTFY_TOKEN = 'CHIRO_NTFY_TOKEN'

function PhoneStep({ step, onDone, onSkip }: { step?: SetupStep; onDone: () => void; onSkip: () => void }) {
  const services = useLoad(() => api.get<SetupService[]>('/api/setup/services'), [])
  const pushes = services.data?.find((s) => s.id === 'pushes')?.state === 'on'
  const [name, setName] = useState('Phone')
  const [link, setLink] = useState<EnrollLink | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [pushed, setPushed] = useState<string | null>(null)
  const [pushError, setPushError] = useState<string | null>(null)
  const [busy, run] = useFlight()
  // The token for an ntfy with accounts, set here; the ntfy companion's stays in .env, which it shares with ntfy.
  const server = useLoad(() => api.get<ServerView>('/api/server'), [])
  const [tokenSaid, setTokenSaid] = useState<string | null>(null)
  // The list holds only the keys that are set: an unset token is just its name.
  const token = server.data && (server.data.keys.secrets.find((k) => k.name === NTFY_TOKEN) ?? { name: NTFY_TOKEN })
  const companion = !!server.data && 'ntfy' in server.data.companions
  // A topic nobody can guess, made here: on ntfy.sh, whoever knows a topic's name can read it.
  const topic = useMemo(() => {
    const bytes = crypto.getRandomValues(new Uint8Array(15))
    return 'chiro-' + Array.from(bytes, (b) => 'abcdefghijkmnpqrstuvwxyz23456789'[b % 32]).join('')
  }, [])

  async function makeLink() {
    setError(null)
    await run(async () => {
      try {
        setLink(await api.post<EnrollLink>('/api/passkeys/link', { name }))
      } catch (e) {
        setError(message(e))
      }
    })
  }

  async function testPush() {
    setPushed(null)
    setPushError(null)
    await run(async () => {
      try {
        setPushed((await api.post<{ message?: string }>('/api/setup/test-push')).message ?? 'Sent.')
      } catch (e) {
        setPushError(message(e))
      }
    })
  }

  return (
    <>
      <p>
        Approvals come to you when a client wants a document that waits for you. On the phone you decide them where you
        are. {step?.detail && <span className="muted">Now: {step.detail}.</span>}
      </p>
      <h3>Sign in on the phone</h3>
      <p>
        A passkey that syncs (iCloud Keychain, Google Password Manager) is on your phone already: open{' '}
        <code>{window.location.origin}</code> there and sign in. Otherwise make a one-time link here and open it on the
        phone; it makes a passkey there. The phone needs to reach this address (with your VPN on, if chiro is only
        reachable through one).
      </p>
      {link ? (
        <div className="setup-link">
          <QrCode text={link.link} />
          <div>
            <p>
              Scan it with the phone’s camera. It makes the passkey “{link.name}” once, within {link.minutes} minutes.
            </p>
            <p className="break">
              <code>{link.link}</code> <Copy text={link.link} />
            </p>
            <button type="button" onClick={() => setLink(null)}>
              Make another
            </button>
          </div>
        </div>
      ) : (
        <form
          className="inline-form"
          onSubmit={(e) => {
            e.preventDefault()
            void makeLink()
          }}
        >
          <input
            value={name}
            onChange={(e) => setName(e.target.value)}
            maxLength={60}
            aria-label="Name of the phone's passkey"
          />
          <button type="submit" disabled={busy}>
            Make a link for the phone
          </button>
        </form>
      )}
      {error && <ErrorBox error={error} />}

      <h3>Pushes</h3>
      {services.data && pushes ? (
        <>
          <p>Pushes are set up. Send one to see that it arrives:</p>
          <p>
            <button type="button" disabled={busy} onClick={() => void testPush()}>
              Send a test push
            </button>
          </p>
          {pushed && <Notice kind="ok">{pushed}</Notice>}
          {pushError && <ErrorBox error={pushError} />}
        </>
      ) : (
        <ol className="setup-how-list">
          <li>Install the ntfy app on the phone (Android or iOS).</li>
          <li>
            Pick a topic. On the public server <code>ntfy.sh</code>, whoever knows its name can read it, so take one nobody
            can guess, such as <code>{topic}</code>. A push names the client that waits and why, never a document. Your own
            ntfy server keeps even that at home.
          </li>
          <li>
            Set <code>CHIRO_NTFY_URL=https://ntfy.sh/{topic}</code> in chiro’s environment, then restart chiro. A server
            with accounts also needs a token: set it below.
          </li>
          <li>Subscribe to the topic in the app, then come back here and send a test push.</li>
        </ol>
      )}
      {server.data && token && !companion && (
        <div className="setup-token">
          <KeyField
            secret={token}
            store={server.data.keys.store}
            label="ntfy token"
            help="Only for an ntfy server with accounts: a token that may write to the topic. ntfy.sh needs none."
            onChanged={(said) => {
              setTokenSaid(said)
              server.reload()
              services.reload()
            }}
          />
          {server.data.keys.store.state !== 'ready' && !token.source && (
            <p className="muted small">To set it here, chiro needs its master key: the services step says how.</p>
          )}
          {tokenSaid && (
            <p className="muted small" role="status">
              {tokenSaid}
            </p>
          )}
        </div>
      )}
      <Actions done="Done" onDone={onDone} onSkip={onSkip} />
    </>
  )
}

/** A QR code, dark on light whatever the theme, so every camera reads it. */
function QrCode({ text }: { text: string }) {
  const modules = useMemo(() => qrCode(text), [text])
  const size = modules.length + 8
  return (
    <svg
      className="qr"
      viewBox={`0 0 ${size} ${size}`}
      role="img"
      aria-label="QR code of the link"
      shapeRendering="crispEdges"
    >
      <rect width={size} height={size} fill="#fff" />
      <path d={qrPath(modules)} fill="#000" />
    </svg>
  )
}

type Made = { client: ClientView; token: string }

function ClientStep({ onDone, onSkip }: { onDone: () => void; onSkip: () => void }) {
  const [name, setName] = useState('Claude Desktop')
  const [trust, setTrust] = useState<'cloud' | 'local'>('cloud')
  const [made, setMade] = useState<Made | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)

  async function create() {
    setBusy(true)
    setError(null)
    try {
      setMade(await api.post<Made>('/api/clients', { name, trust }))
    } catch (e) {
      setError(message(e))
    } finally {
      setBusy(false)
    }
  }

  if (made) {
    return (
      <>
        <Notice kind="ok">
          <span>
            “{made.client.name}” is a client now. Its token is in the lines below and nowhere else: chiro keeps only its hash.
            Leave this step and it is gone; if it got out, revoke the client in <Link to="/clients">Clients</Link>.
          </span>
        </Notice>
        <ClientConfigs token={made.token} />
        <Actions done="Done" onDone={onDone} />
      </>
    )
  }
  return (
    <>
      <p>
        An AI client reads your vault through chiro’s gate, with a token of its own: Claude Desktop, Claude Code or any
        client that speaks MCP. It only reads; changes it proposes wait for you as plans, once you allow it in Clients.
      </p>
      <form
        className="setup-client"
        onSubmit={(e) => {
          e.preventDefault()
          void create()
        }}
      >
        <div className="field">
          <label htmlFor="client-name">Name</label>
          <input id="client-name" value={name} maxLength={80} onChange={(e) => setName(e.target.value)} required />
        </div>
        <fieldset className="setup-choices">
          <legend>Where its model runs</legend>
          <label className="choice">
            <input type="radio" name="trust" checked={trust === 'cloud'} onChange={() => setTrust('cloud')} />
            <span>
              <strong>Cloud client</strong>
              <span className="muted">Its model runs at a provider: Claude Desktop, Claude Code. What it reads goes there.</span>
            </span>
          </label>
          <label className="choice">
            <input type="radio" name="trust" checked={trust === 'local'} onChange={() => setTrust('local')} />
            <span>
              <strong>Local client</strong>
              <span className="muted">Its model runs on your own hardware; nothing it reads leaves.</span>
            </span>
          </label>
        </fieldset>
        <p className="muted">
          A new client sees Open documents only. Raise its limit in <Link to="/clients">Clients</Link> once it works.
        </p>
        <ActionBar>
          <button type="button" onClick={onSkip}>
            Later
          </button>
          <button className="primary" type="submit" disabled={busy || !name.trim()}>
            Add the client
          </button>
        </ActionBar>
      </form>
      {error && <ErrorBox error={error} />}
    </>
  )
}

/** The token, once, inside configs to copy: Claude Desktop, Claude Code, any other client. */
