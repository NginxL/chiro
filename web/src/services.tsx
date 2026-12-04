import type { ReactNode } from 'react'
import { HTTPS_GUIDE } from './docs.ts'
import { KEYGEN } from './keys.tsx'
import type { SetupService } from './types.ts'
import { Link } from './ui.tsx'

/** The port this page came on: what a proxy or `tailscale serve` points at, from the server itself. */
function port(): string {
  return window.location.port || (window.location.protocol === 'https:' ? '443' : '80')
}

/**
 * What each service does, and how to turn it on: with the reference compose file a
 * companion is one word in COMPOSE_PROFILES; otherwise, its address. The variables come from the server.
 */
const SERVICES: Record<SetupService['id'], { name: string; does: string; how: ReactNode }> = {
  address: {
    name: 'HTTPS address',
    does: 'Passkeys, your phone and the links in pushes need chiro at an https address with a name.',
    how: (
      <>
        Give chiro an https address with the reverse proxy you have (Caddy, Traefik, nginx), or with Tailscale:{' '}
        <code>tailscale serve --bg --https=8443 http://127.0.0.1:{port()}</code> on the server. Then set{' '}
        <code>CHIRO_PUBLIC_URL</code> to that address. <a href={HTTPS_GUIDE} target="_blank" rel="noopener">
          The install guide
        </a>{' '}
        has the steps.
      </>
    ),
  },
  ocr: {
    name: 'OCR',
    does: 'Scans without a text layer get one, so search finds them.',
    how: (
      <>
        OCRmyPDF and Tesseract come with chiro’s image; <code>CHIRO_OCR=off</code> turns it off.{' '}
        <code>CHIRO_OCR_LANGUAGES</code> sets the languages scans are read in, for example <code>eng</code> or{' '}
        <code>eng+fra</code> (default <code>deu+eng</code>).
      </>
    ),
  },
  pii: {
    name: 'Personal-data detection',
    does:
      'Finds names, addresses and account numbers, so a cloud client gets Redacted documents with them replaced. ' +
      'Without it, cloud clients get Open documents only.',
    how: (
      <>
        With Compose: add <code>pii</code> to <code>COMPOSE_PROFILES</code> in <code>.env</code> (3.5 GB of memory; its
        models download at the first start). Otherwise, run <code>ghcr.io/verbindolai/chiro-pii</code> beside chiro and
        set <code>CHIRO_PII_URL</code>, for example <code>http://chiro-pii:3000</code>.
      </>
    ),
  },
  injection: {
    name: 'Injection classifier',
    does: 'Checks every text a client can read for instructions aimed at the AI.',
    how: <>It comes with personal-data detection: the same service.</>,
  },
  semantic: {
    name: 'Semantic search',
    does: 'Search finds what a document means, not only its words.',
    how: (
      <>
        With Compose: add <code>ollama</code> to <code>COMPOSE_PROFILES</code> in <code>.env</code>. Otherwise, set{' '}
        <code>CHIRO_OLLAMA_URL</code> to an Ollama, for example <code>http://ollama:11434</code>. chiro gets its model
        into it by itself.
      </>
    ),
  },
  secrets: {
    name: 'Master key',
    does:
      'The one secret in chiro’s environment. It keeps the keys and passwords you set in the web app, and your known ' +
      'secrets, encrypted. Keep a copy of it offline: without it, they cannot be read.',
    how: (
      <>
        Beside <code>compose.yaml</code>, run <code>{KEYGEN}</code>, then <code>docker compose up -d</code>. The key
        goes into <code>.env</code> as <code>CHIRO_SECRETS_KEY</code> (or put it in a file and set{' '}
        <code>CHIRO_SECRETS_KEY_FILE</code>). Then set keys and passwords where they are used, and your own names and
        numbers on the <Link to="/secrets">Known secrets</Link> page.
      </>
    ),
  },
  pushes: {
    name: 'Pushes',
    does: 'Approvals reach your phone as they come.',
    how: (
      <>
        Through ntfy. With Compose: add <code>ntfy</code> to <code>COMPOSE_PROFILES</code> and fill in the ntfy lines
        of <code>.env</code>. Otherwise, <code>CHIRO_NTFY_URL</code> names a topic; a server with accounts needs a
        token, set in the setup’s <Link to="/setup?step=phone">phone step</Link>, which shows the rest.
      </>
    ),
  },
  backup: {
    name: 'Backups',
    does: 'restic backs the vault up on a schedule, to a disk you pick, a server elsewhere, or both.',
    how: (
      <>
        Mount a folder on another disk into chiro, then add it as a target in <Link to="/backups">Backups</Link>; for a
        server elsewhere, its account is set there too. The setup’s <Link to="/setup?step=backup">backup step</Link>{' '}
        says more.
      </>
    ),
  },
  classifier: {
    name: 'Cloud classifier',
    does: 'A model reviews where new inbox files belong; your known secrets are replaced first. Opt-in.',
    how: (
      <>
        Set a key for Claude, or add another provider, in <Link to="/ai">AI providers</Link>; then turn it on in{' '}
        <Link to="/clients">Clients</Link>.
      </>
    ),
  },
}

/**
 * How to turn [id] on, for the pages that say so beside their own warning (Clients, Known secrets):
 * the same words as the service list, so there is one how-to per service.
 */
export function ServiceHow({ id }: { id: SetupService['id'] }) {
  return <>{SERVICES[id].how}</>
}

const DOTS: Record<SetupService['state'], string> = { on: 'ok', problem: 'bad', off: 'off' }

/** The services chiro uses, each on, off or with a problem, where it comes from, and how to turn it on. */
export function ServiceList({ services }: { services: SetupService[] }) {
  return (
    <ul className="setup-services">
      {services.map((s) => {
        const about = SERVICES[s.id]
        if (!about) return null
        return (
          <li key={s.id} className={`setup-service service-${s.state}`}>
            <div className="setup-service-head">
              <span className={`dot dot-${DOTS[s.state]}`} aria-hidden="true" />
              <strong>{about.name}</strong>
              <span className="muted">{s.state === 'off' ? 'off' : (s.detail ?? s.state)}</span>
            </div>
            <p className="muted">
              {about.does}
              {s.source && (
                <>
                  {' '}
                  From {s.source.startsWith('the ') ? s.source : <code>{s.source}</code>}.
                </>
              )}
            </p>
            {s.state !== 'on' && (
              <details className="setup-how">
                <summary>How to turn it on</summary>
                <p>{about.how}</p>
                <p className="muted">Variables: {s.variables.map((v, i) => [i > 0 && ', ', <code key={v}>{v}</code>])}</p>
              </details>
            )}
          </li>
        )
      })}
    </ul>
  )
}
