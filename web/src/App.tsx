import { useCallback, useEffect, useState, type ReactNode } from 'react'
import { api, CHANGED, onSignedOut, setCsrf } from './api.ts'
import Ai from './pages/Ai.tsx'
import Backups from './pages/Backups.tsx'
import Chats, { ChatThread } from './pages/Chat.tsx'
import Clients from './pages/Clients.tsx'
import Connect from './pages/Connect.tsx'
import Doctor from './pages/Doctor.tsx'
import Document from './pages/Document.tsx'
import Enroll from './pages/Enroll.tsx'
import Import from './pages/Import.tsx'
import Inbox from './pages/Inbox.tsx'
import Mail from './pages/Mail.tsx'
import Mirrors from './pages/Mirrors.tsx'
import Ocr from './pages/Ocr.tsx'
import Overview from './pages/Overview.tsx'
import Passkeys from './pages/Passkeys.tsx'
import Plans from './pages/Plans.tsx'
import Policies from './pages/Policies.tsx'
import Requests from './pages/Requests.tsx'
import Secrets from './pages/Secrets.tsx'
import Server from './pages/Server.tsx'
import Setup from './pages/Setup.tsx'
import Shared from './pages/Shared.tsx'
import SetupSteps from './pages/SetupSteps.tsx'
import SignIn from './pages/SignIn.tsx'
import Trash from './pages/Trash.tsx'
import Vault from './pages/Vault.tsx'
import type { Session } from './types.ts'
import { Icon, Wordmark, type IconName } from './icons.tsx'
import { PALETTE_KEY } from './format.ts'
import { SearchPalette, type PageLink } from './palette.tsx'
import { match, navigate, useLocation } from './router.ts'
import { ErrorBox, Link, Loading } from './ui.tsx'

type Counts = { inbox: number; plans: number; approvals: number }
/** `/api/counts`: the counts, and where backups go unencrypted. */
type CountsAnswer = Counts & { unencryptedBackups?: string[]; keysLocked?: string | null }

type Group = 'Archive' | 'Gate' | 'Tools'

type Page = {
  path: string
  label?: string
  icon?: IconName
  group?: Group
  /** Which count the navigation shows beside it. */
  count?: keyof Counts
  render: (params: Record<string, string>, ctx: { signOut: () => void }) => ReactNode
}

/** Every page; those with a label are in the navigation, in this order, under their group. */
const PAGES: Page[] = [
  { path: '/', label: 'Overview', icon: 'overview', group: 'Archive', render: () => <Overview /> },
  { path: '/inbox', label: 'Inbox', icon: 'inbox', group: 'Archive', count: 'inbox', render: () => <Inbox /> },
  // What another app shared with chiro on this device (the share target), until the owner adds it.
  { path: '/inbox/shared', render: () => <Shared /> },
  { path: '/vault', label: 'Vault', icon: 'vault', group: 'Archive', render: () => <Vault /> },
  // Search and browse became the Vault; their old addresses lead there.
  { path: '/search', render: () => <Redirect to={`/vault${window.location.search}`} /> },
  { path: '/browse', render: () => <Redirect to={`/vault${window.location.search}`} /> },
  { path: '/documents/:id', render: (p) => <Document key={p.id} id={p.id} /> },
  { path: '/chat', label: 'Chat', icon: 'chat', group: 'Archive', render: () => <Chats /> },
  // One conversation; "new" is one that is made with its first question. Both are the same page, so
  // the first question goes on when the address gets the new conversation's id.
  { path: '/chat/new', render: () => <ChatThread id={null} /> },
  { path: '/chat/:id', render: (p) => <ChatThread id={p.id} /> },
  { path: '/plans', label: 'Plans', icon: 'plans', group: 'Archive', count: 'plans', render: () => <Plans /> },
  {
    path: '/requests',
    label: 'Approvals',
    icon: 'approvals',
    group: 'Archive',
    count: 'approvals',
    render: () => <Requests />,
  },
  { path: '/trash', label: 'Trash', icon: 'trash', group: 'Archive', render: () => <Trash /> },
  { path: '/clients', label: 'Clients', icon: 'clients', group: 'Gate', render: () => <Clients /> },
  // The models chiro calls itself, beside the clients that call chiro.
  { path: '/ai', label: 'AI providers', icon: 'cloud', group: 'Gate', render: () => <Ai /> },
  { path: '/mirrors', label: 'Mirrors', icon: 'mirrors', group: 'Gate', render: () => <Mirrors /> },
  { path: '/policies', label: 'Policies', icon: 'policies', group: 'Gate', render: () => <Policies /> },
  { path: '/secrets', label: 'Known secrets', icon: 'secrets', group: 'Gate', render: () => <Secrets /> },
  { path: '/ocr', label: 'OCR', icon: 'ocr', group: 'Tools', render: () => <Ocr /> },
  { path: '/import', label: 'Import', icon: 'import', group: 'Tools', render: () => <Import /> },
  // Mail accounts chiro reads: what a mail brings waits in the inbox.
  { path: '/mail', label: 'Mail', icon: 'mail', group: 'Tools', render: () => <Mail /> },
  { path: '/backups', label: 'Backups', icon: 'backup', group: 'Tools', render: () => <Backups /> },
  // The vault checked against its format.
  { path: '/doctor', label: 'Doctor', icon: 'doctor', group: 'Tools', render: () => <Doctor /> },
  { path: '/connect', render: () => <Connect /> },
  // The setup's steps after the vault; the Overview's checklist leads here.
  { path: '/setup', render: () => <SetupSteps /> },
  {
    path: '/passkeys',
    label: 'Passkeys',
    icon: 'passkeys',
    group: 'Tools',
    render: (_, ctx) => <Passkeys onSignedOut={ctx.signOut} />,
  },
  // How this instance is configured.
  { path: '/server', label: 'Server', icon: 'settings', group: 'Tools', render: () => <Server /> },
]

const GROUPS: Group[] = ['Archive', 'Gate', 'Tools']

/** The pages the search palette can go to: those in the navigation. */
const PAGE_LINKS: PageLink[] = PAGES.filter((p) => p.label && p.icon).map((p) => ({ label: p.label!, path: p.path, icon: p.icon! }))

/** The phone's tab bar: what the owner does most from a phone; "More" opens the whole navigation. */
const TABS = ['/', '/inbox', '/vault', '/requests']

function isActive(pagePath: string, path: string) {
  return pagePath === '/' ? path === '/' : path === pagePath || path.startsWith(`${pagePath}/`)
}

export default function App() {
  const [session, setSession] = useState<Session | null>(null)
  const [error, setError] = useState<string | null>(null)

  const load = useCallback(() => {
    api.get<Session>('/api/session').then(
      (s) => {
        setCsrf(s.csrf ?? null)
        setError(null)
        setSession(s)
      },
      () => setError('chiro is not reachable.'),
    )
  }, [])

  useEffect(load, [load])
  // A 401 anywhere: ask the server again, which also says how to sign in.
  useEffect(() => onSignedOut(load), [load])

  if (error) return <ErrorBox error={error} onRetry={load} />
  if (!session) return <Loading what="Connecting" />
  // The link from `chiro passkeys enroll` works before anyone is signed in.
  if (window.location.pathname === '/enroll') return <Enroll onSignedIn={load} />
  // A new chiro: the setup code makes the owner's passkey, then the owner makes the vault.
  const setup = session.setup
  // A folder of someone's files: chiro serves no vault and says why, signed in or not.
  if (
    setup?.vault === 'none' ||
    setup?.vault === 'foreign' ||
    (!session.signedIn && setup?.open) ||
    (session.signedIn && setup?.vault === 'blank')
  ) {
    return (
      <Setup
        session={session}
        onChanged={(to) => {
          load()
          if (session.signedIn) navigate(to ?? '/', { replace: true })
        }}
      />
    )
  }
  if (!session.signedIn) return <SignIn session={session} onSignedIn={load} />
  return (
    <Shell
      session={session}
      signOut={() => {
        setCsrf(null)
        load()
        navigate('/')
      }}
    />
  )
}

function Shell({ session, signOut }: { session: Session; signOut: () => void }) {
  const { path } = useLocation()
  const [menu, setMenu] = useState<string | null>(null)
  const [palette, setPalette] = useState(false)
  // The menu closes on its own when the page changes.
  const open = menu === path
  const counts = useCounts(path)

  // ⌘K or Ctrl+K anywhere opens the search palette; "/" outside a field too, or in
  // the Vault its own box. Escape closes the menu.
  useEffect(() => {
    function onKey(event: KeyboardEvent) {
      if ((event.metaKey || event.ctrlKey) && !event.altKey && !event.shiftKey && event.key.toLowerCase() === 'k') {
        event.preventDefault()
        setPalette((open) => !open)
        return
      }
      const target = event.target instanceof Element ? event.target : null
      const typing = target?.closest('input, textarea, select, [contenteditable="true"]')
      if (event.key === '/' && !typing && !event.metaKey && !event.ctrlKey && !event.altKey) {
        event.preventDefault()
        const box = document.getElementById('vault-search') as HTMLInputElement | null
        if (box && box.offsetParent !== null) box.focus()
        else setPalette(true)
      }
      if (event.key === 'Escape') setMenu(null)
    }
    window.addEventListener('keydown', onKey)
    return () => window.removeEventListener('keydown', onKey)
  }, [])

  let content: ReactNode = <NotFound />
  for (const page of PAGES) {
    const params = match(page.path, path)
    if (params) {
      content = page.render(params, { signOut })
      break
    }
  }

  const count = (p: Page) => (p.count && counts && counts[p.count] > 0 ? counts[p.count] : 0)

  return (
    <div className="shell">
      <header className="topbar">
        <Link to="/" className="brand" aria-label="chiro, overview">
          <Wordmark />
        </Link>
        <button type="button" className="icon-button topbar-search" aria-label="Search" aria-haspopup="dialog" onClick={() => setPalette(true)}>
          <Icon name="search" size={22} />
        </button>
      </header>
      <nav id="main-nav" className={`sidebar ${open ? 'open' : ''}`} aria-label="Main">
        <Link to="/" className="brand sidebar-brand" aria-label="chiro, overview">
          <Wordmark />
        </Link>
        <button
          type="button"
          className="sidebar-search"
          aria-haspopup="dialog"
          aria-keyshortcuts="Meta+K Control+K"
          onClick={() => setPalette(true)}
        >
          <Icon name="search" size={16} />
          <span>Search</span>
          <kbd aria-hidden="true">{PALETTE_KEY}</kbd>
        </button>
        {GROUPS.map((group) => (
          <div className="nav-group" key={group}>
            <h2 className="nav-group-title">{group}</h2>
            <ul>
              {PAGES.filter((p) => p.label && p.group === group).map((p) => {
                const active = isActive(p.path, path)
                const n = count(p)
                return (
                  <li key={p.path}>
                    <Link to={p.path} className={active ? 'active' : ''} aria-current={active ? 'page' : undefined}>
                      {p.icon && <Icon name={p.icon} />}
                      <span className="nav-label">{p.label}</span>
                      {n > 0 && (
                        <span className="count" aria-label={`${n} waiting`}>
                          {n}
                        </span>
                      )}
                    </Link>
                  </li>
                )
              })}
            </ul>
          </div>
        ))}
        <Link to="/passkeys" className="sidebar-device" title="This browser's passkey">
          <Icon name="passkeys" size={16} />
          <span>{session.device?.name || 'this browser'}</span>
        </Link>
      </nav>
      {open && <div className="scrim" aria-hidden="true" onClick={() => setMenu(null)} />}
      <main className="content">
        {/* Every page in one container: up to 1400 px, centred on a wider screen. */}
        <div className="frame">
          {counts?.keysLocked && (
            <div className="warning-bar" role="status">
              <span>
                <strong>Keys and passwords set in the web app cannot be read.</strong> {counts.keysLocked}{' '}
                <Link to="/server">Server</Link>
              </span>
            </div>
          )}
          {counts?.unencryptedBackups?.map((target) => <BackupWarning key={target} target={target} />)}
          {content}
        </div>
      </main>
      {palette && <SearchPalette pages={PAGE_LINKS} onClose={() => setPalette(false)} />}
      <nav className="tabbar" aria-label="Shortcuts">
        {TABS.map((to) => {
          const p = PAGES.find((x) => x.path === to)!
          const active = !open && isActive(p.path, path)
          const n = count(p)
          return (
            <Link key={to} to={to} className={active ? 'active' : ''} aria-current={active ? 'page' : undefined}>
              <Icon name={p.icon!} size={22} />
              <span>{p.label}</span>
              {n > 0 && (
                <span className="badge" aria-label={`${n} waiting`}>
                  {n}
                </span>
              )}
            </Link>
          )
        })}
        <button
          className={open ? 'active' : ''}
          aria-expanded={open}
          aria-controls="main-nav"
          onClick={() => setMenu(open ? null : path)}
        >
          <Icon name={open ? 'close' : 'menu'} size={22} />
          <span>More</span>
        </button>
      </nav>
    </div>
  )
}

/** What waits for the owner: asked again on every page change and every minute. */
function useCounts(path: string): CountsAnswer | null {
  const [counts, setCounts] = useState<CountsAnswer | null>(null)
  useEffect(() => {
    let live = true
    const load = () =>
      api.get<CountsAnswer>('/api/counts').then(
        (c) => {
          if (live) setCounts(c)
        },
        () => undefined,
      )
    void load()
    const timer = window.setInterval(() => void load(), 60_000)
    window.addEventListener(CHANGED, load)
    return () => {
      live = false
      window.clearInterval(timer)
      window.removeEventListener(CHANGED, load)
    }
  }, [path])
  return counts
}

/**
 * Backups go off the server without a password: a bar on every page until the owner
 * dismisses it. The dismissal is remembered in this browser for this target; a new target warns again.
 */
function BackupWarning({ target }: { target: string }) {
  const key = `chiro.backup-warning-dismissed:${target}`
  const [dismissed, setDismissed] = useState(() => {
    try {
      return window.localStorage.getItem(key) === '1'
    } catch {
      return false
    }
  })
  if (dismissed) return null
  function dismiss() {
    try {
      window.localStorage.setItem(key, '1')
    } catch {
      // Private windows may refuse; the bar then goes for this page view only.
    }
    setDismissed(true)
  }
  return (
    <div className="warning-bar" role="status">
      <span>
        <strong>Backups leave this server unencrypted.</strong> They go to <code>{target}</code> without a password: anyone with
        access to it can read the whole vault. <Link to="/backups">Backups</Link>
      </span>
      <button type="button" className="ghost small" onClick={dismiss} aria-label="Dismiss the warning">
        Dismiss
      </button>
    </div>
  )
}

function Redirect({ to }: { to: string }) {
  useEffect(() => navigate(to, { replace: true }), [to])
  return null
}

function NotFound() {
  return (
    <>
      <h1>Not here</h1>
      <p>
        chiro has no page at this address. <Link to="/">Back to the overview</Link>.
      </p>
    </>
  )
}
