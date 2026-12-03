import { useEffect, useRef, useState } from 'react'
import { api, CHANGED, message } from '../api.ts'
import { relative } from '../format.ts'
import { useLoad } from '../hooks.ts'
import type { ApprovalView } from '../types.ts'
import { ActionBar, Empty, ErrorBox, Link, Loading, Notice, PageHeader, TierBadge } from '../ui.tsx'

/** Clients' requests for documents that wait for you: exactly what would leave, and your decision. */
export default function Requests() {
  const requests = useLoad(() => api.get<ApprovalView[]>('/api/approvals'), [])
  const [notice, setNotice] = useState<string | null>(null)
  const pending = requests.data?.filter((r) => r.status === 'pending') ?? []
  const decided = requests.data?.filter((r) => r.status !== 'pending') ?? []

  // Requests come while the page is open: ask again every 15 seconds while it is on screen, and
  // whenever something changed. A new count tells the navigation's badge, so the two agree.
  const reload = useRef(requests.reload)
  useEffect(() => {
    reload.current = requests.reload
  })
  useEffect(() => {
    const again = () => {
      if (document.visibilityState === 'visible') reload.current()
    }
    const timer = window.setInterval(again, 15_000)
    window.addEventListener(CHANGED, again)
    document.addEventListener('visibilitychange', again)
    return () => {
      window.clearInterval(timer)
      window.removeEventListener(CHANGED, again)
      document.removeEventListener('visibilitychange', again)
    }
  }, [])
  const waiting = requests.data ? pending.length : null
  const told = useRef<number | null>(null)
  useEffect(() => {
    if (waiting === null) return
    if (told.current !== null && told.current !== waiting) window.dispatchEvent(new Event(CHANGED))
    told.current = waiting
  }, [waiting])

  return (
    <>
      <PageHeader
        title="Approvals"
        description="A client asked for something that waits for you; you see exactly what it would get."
        moreLabel="Why things wait"
        more={
          <p>
            An Ask document, one in quarantine, or one past its hourly limit (Policies); or a request to see single redacted
            values in clear. Once you approve, the client gets it when it asks again.
          </p>
        }
      />
      {notice && <Notice kind="ok">{notice}</Notice>}
      {requests.error && <ErrorBox error={requests.error} onRetry={requests.reload} />}
      {!requests.data && !requests.error && <Loading />}
      {requests.data && pending.length === 0 && <Empty icon="approvals">Nothing waits for you.</Empty>}
      {pending.map((r) => (
        <Request
          key={r.id}
          r={r}
          onDecided={(msg) => {
            setNotice(msg)
            requests.reload()
          }}
        />
      ))}
      {decided.length > 0 && (
        <section className="panel">
          <h2>Decided in the last hour</h2>
          <table className="list phone-cards">
            <tbody>
              {decided.map((r) => (
                <tr key={r.id}>
                  <td>{r.clientName}</td>
                  <td>
                    {r.kind === 'reveal' && 'Values in clear from '}
                    <Link to={`/documents/${r.doc}`}>{r.docTitle ?? r.doc}</Link>
                  </td>
                  <td>
                    {r.status}
                    {r.scope ? ` (${r.scope})` : ''}
                  </td>
                  <td className="muted" title={r.decided ?? ''}>
                    {relative(r.decided)}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </section>
      )}
    </>
  )
}

function Request({ r, onDecided }: { r: ApprovalView; onDecided: (message: string) => void }) {
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)

  async function decide(action: 'once' | 'hour' | 'deny') {
    setBusy(true)
    setError(null)
    try {
      const done = await api.post<{ message?: string }>(`/api/approvals/${r.id}`, { action })
      onDecided(done.message ?? 'Decided.')
    } catch (e) {
      setError(message(e))
    } finally {
      setBusy(false)
    }
  }

  if (r.kind === 'reveal') return <Reveal r={r} busy={busy} error={error} decide={decide} />

  return (
    <article className="surface request">
      <header className="request-head">
        <h2>
          {r.clientName} asks for <Link to={`/documents/${r.doc}`}>{r.docTitle ?? r.doc}</Link>
        </h2>
        <span className="request-when">
          <TierBadge tier={r.tier} /> · expires {relative(r.expires)}
        </span>
      </header>
      <p className="muted small">
        {relative(r.created)} · {r.pages ? `pages ${r.pages} · ` : ''}waits because: {r.reasons.join('; ')}
      </p>
      <Payload text={r.payload ?? '(no text)'} label={`Exactly what it would get${r.redacted ? ', redacted' : ''}`} />
      {error && <ErrorBox error={error} />}
      {/* On a phone the three stand as full-width rows, the approval on top (index.css). */}
      <div className="request-actions">
        <ActionBar
          start={
            <button type="button" disabled={busy} onClick={() => void decide('deny')}>
              Deny
            </button>
          }
        >
          {!r.flagged && r.hourAllowed !== false && (
            <button type="button" disabled={busy} onClick={() => void decide('hour')}>
              Approve this client for an hour
            </button>
          )}
          <button type="button" className="primary" disabled={busy} onClick={() => void decide('once')}>
            Approve this request
          </button>
        </ActionBar>
      </div>
    </article>
  )
}

/**
 * A request to see redacted values in clear: which values, labelled as clear text to the
 * client, approved once only; there is no hour for these.
 */
function Reveal({
  r,
  busy,
  error,
  decide,
}: {
  r: ApprovalView
  busy: boolean
  error: string | null
  decide: (action: 'once' | 'deny') => Promise<void>
}) {
  const to = r.trust === 'local' ? 'a local client' : 'a cloud client'
  return (
    <article className="surface request reveal">
      <header className="request-head">
        <h2>
          {r.clientName} asks to see values in clear from <Link to={`/documents/${r.doc}`}>{r.docTitle ?? r.doc}</Link>
        </h2>
        <span className="request-when">
          <TierBadge tier={r.tier} /> · expires {relative(r.expires)}
        </span>
      </header>
      <p className="muted small">
        {relative(r.created)} · {(r.placeholders ?? []).join(', ')}
      </p>
      <Notice kind="warn">
        <strong>Clear text to {to}.</strong> Not redacted: exactly these values would leave, for one answer.
      </Notice>
      <pre className="extracted">{r.payload ?? '(no values)'}</pre>
      {error && <ErrorBox error={error} />}
      <ActionBar
        start={
          <button type="button" disabled={busy} onClick={() => void decide('deny')}>
            Deny
          </button>
        }
      >
        <button type="button" className="primary" disabled={busy} onClick={() => void decide('once')}>
          Show these values, once
        </button>
      </ActionBar>
    </article>
  )
}

/** What a client would get: the first lines, the rest one press away. */
export function Payload({ text, label }: { text: string; label: string }) {
  const [all, setAll] = useState(false)
  const lines = text.split('\n')
  const long = lines.length > 8
  return (
    <figure className="payload">
      <figcaption className="muted small">{label}:</figcaption>
      <pre className="extracted">{all || !long ? text : lines.slice(0, 8).join('\n')}</pre>
      {long && (
        <button type="button" className="link small-link handle" onClick={() => setAll(!all)} aria-expanded={all}>
          {all ? 'Show less' : `Show all ${lines.length} lines`}
        </button>
      )}
    </figure>
  )
}
