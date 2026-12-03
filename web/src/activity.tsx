import { useState, type ReactNode } from 'react'
import { api, message } from './api.ts'
import { count, formatDate, relative, tierName } from './format.ts'
import { useLoad } from './hooks.ts'
import type { ActivityEntry, ClassifiedDoc, KeptText } from './types.ts'
import { ErrorBox, FolderName, Link, Loading, TierBadge } from './ui.tsx'

/**
 * A client's requests in the audit log, in plain words: grouped by day, one entry per
 * request. For the cloud classifier, what each call sent, the documents it was about, what came
 * back and whether you took it; for a chat, each call to its model among the searches and reads
 * it made. What a request sent, and what came back as the model wrote it,
 * unfold as plain text, checked against the log.
 */
export function Activity({ id }: { id: string }) {
  const activity = useLoad(() => api.get<ActivityEntry[]>(`/api/clients/${id}/activity?limit=40`), [id])
  if (activity.error) return <ErrorBox error={activity.error} />
  if (!activity.data) return <Loading />
  if (activity.data.length === 0) return <p className="muted">No requests in the audit log yet.</p>
  return (
    <details className="activity">
      <summary>
        {activity.data.length === 1 ? 'The last request' : `The last ${activity.data.length} requests`} (audit log)
      </summary>
      {days(activity.data).map(([day, entries]) => (
        <section key={day} className="activity-day">
          <h3 title={relative(entries[0].ts)}>{dayName(entries[0].ts)}</h3>
          <ol>
            {entries.map((e) => (
              <li key={e.request} className="activity-row">
                <time dateTime={e.ts} title={`${formatDate(e.ts)}, ${relative(e.ts)}`}>
                  {clock(e.ts)}
                </time>
                <div className="activity-what">
                  {e.tool === 'classify' ? <Classified e={e} /> : e.tool === 'chat' ? <ModelCall e={e} /> : <Request e={e} />}
                  {e.kept === true && <Kept client={id} request={e.request} part="sent" />}
                  {e.kept === false && <p className="activity-note">What it sent is no longer kept.</p>}
                  {e.replyKept === true && <Kept client={id} request={e.request} part="reply" />}
                  {e.replyKept === false && <p className="activity-note">What came back is no longer kept.</p>}
                </div>
              </li>
            ))}
          </ol>
        </section>
      ))}
    </details>
  )
}

/**
 * A call to a chat's model: the part of the conversation it had not seen yet went out, and an
 * answer or a request for tools came back. What it read is in the requests around it.
 */
function ModelCall({ e }: { e: ActivityEntry }) {
  const used = usage(e)
  return (
    <>
      <p>
        Asked its model{e.model && <> <code>{e.model}</code></>}: sent what was new in the conversation
      </p>
      {e.decision === 'failed' && (
        <p className="activity-outcome bad">
          {e.error === 'stopped' ? 'You stopped it before the answer was complete' : `Failed: ${failure(e.error)}`}
        </p>
      )}
      {e.decision === 'answered' && (
        <p className="activity-outcome">{e.stopReason === 'tool_use' ? 'It asked to search or read' : 'It answered'}</p>
      )}
      {e.decision === 'released' && <p className="activity-outcome">What came back is not in the log.</p>}
      {used && <p className="activity-note">{used}</p>}
    </>
  )
}

/** A cloud classifier call: what went out, what came back per document, and where each is now. */
function Classified({ e }: { e: ActivityEntry }) {
  const nothingSent = e.decision === 'failed' && e.error === 'known secrets unreadable'
  const answered = e.documents?.filter((d) => d.kind).length ?? 0
  const used = usage(e)
  return (
    <>
      <p>{nothingSent ? `Sent nothing about ${count(e.files ?? 0, 'file')}` : sentWhat(e)}</p>
      {e.decision === 'failed' && <p className="activity-outcome bad">Failed: {failure(e.error)}</p>}
      {e.decision === 'answered' && (
        <p className="activity-outcome">
          {e.documents?.length
            ? `Answered for ${answered} of ${count(e.documents.length, 'document')}`
            : `Answered for ${count(answered, 'file')}`}
        </p>
      )}
      {e.decision === 'released' && <p className="activity-outcome">What came back is not in the log.</p>}
      {used && <p className="activity-note">{used}</p>}
      {e.documents && e.documents.length > 0 && (
        <ul className="activity-docs">
          {e.documents.map((d) => (
            <li key={d.id}>
              {d.title ? <Link to={`/documents/${d.id}`}>{d.title}</Link> : <span className="muted">A document no longer in the vault</span>}
              {e.decision === 'answered' && <Suggestion d={d} />}
            </li>
          ))}
        </ul>
      )}
    </>
  )
}

/** "Sent to claude-haiku-5-5: 3 file names, 3 excerpts, 140 folder names and 312 example file names". */
function sentWhat(e: ActivityEntry): string {
  const parts = [count(e.files ?? 0, 'file name')]
  if (e.excerpts !== undefined && e.excerpts !== null) parts.push(e.excerpts === 0 ? 'no excerpts' : count(e.excerpts, 'excerpt'))
  if (e.folders !== undefined && e.folders !== null) parts.push(count(e.folders, 'folder name'))
  if (e.examples) parts.push(count(e.examples, 'example file name'))
  const list = parts.length > 1 ? `${parts.slice(0, -1).join(', ')} and ${parts[parts.length - 1]}` : parts[0]
  return `Sent to ${e.model ?? 'its model'}: ${list}`
}

/** "1204 tokens in, 96 out; stop reason end_turn": what the call used, as the API said it. */
function usage(e: ActivityEntry): ReactNode {
  const tokens =
    e.inputTokens !== undefined && e.inputTokens !== null && e.outputTokens !== undefined && e.outputTokens !== null
      ? `${count(e.inputTokens, 'token')} in, ${e.outputTokens} out`
      : null
  if (!tokens && !e.stopReason) return null
  return (
    <>
      {tokens}
      {tokens && e.stopReason && '; '}
      {e.stopReason && (
        <>
          stop reason <code>{e.stopReason}</code>
        </>
      )}
    </>
  )
}

/** What the model suggested for a document, and whether it lies there now. */
function Suggestion({ d }: { d: ClassifiedDoc }) {
  if (!d.kind) return <span className="activity-note">No usable answer; it kept the rules’ suggestion.</span>
  const where = d.folderName ?? d.code ?? ''
  const target =
    d.kind === 'new' ? (
      <>
        a new ID “{d.newName}” in <FolderName path={where} tab />
      </>
    ) : (
      <>
        <FolderName path={where} tab />
        {d.kind === 'sealed' && ' (sealed: chiro chose the ID inside)'}
      </>
    )
  const now: ReactNode =
    d.taken === true ? (
      <span className="activity-taken">You filed it there.</span>
    ) : d.now === 'filed' && d.folder ? (
      <>
        You filed it in <FolderName path={d.folder} tab />.
      </>
    ) : d.now === 'inbox' ? (
      'It waits in the inbox.'
    ) : d.now === 'trash' ? (
      'It is in the trash.'
    ) : null
  return (
    <span className="activity-note">
      Suggested {target}
      {d.agreed && ', as the rules did'}. {now}
      {fieldsOf(d) && <> {fieldsOf(d)}</>}
    </span>
  )
}

/** “Type invoice, tags steuer/2025, title “Rechnung Oktober 2026”, from “Stadtwerke”. Dropped: tags.” */
function fieldsOf(d: ClassifiedDoc): string | null {
  const parts = [
    d.type && `type ${d.type}`,
    d.tags.length > 0 && `${d.tags.length === 1 ? 'tag' : 'tags'} ${d.tags.join(', ')}`,
    d.answeredTitle && `title “${d.answeredTitle}”`,
    d.correspondent && `from “${d.correspondent}”`,
  ].filter((p): p is string => !!p)
  const said = parts.length > 0 ? `Also ${parts.join(', ')}.` : ''
  // Values outside the lists, or holding a placeholder: the kept reply shows them.
  const dropped = d.dropped.length > 0 ? `Dropped its ${d.dropped.join(', ')}: not what chiro offered or accepts.` : ''
  return [said, dropped].filter(Boolean).join(' ') || null
}

/** A client's request through the gateway, or your decision on one of its approval requests. */
function Request({ e }: { e: ActivityEntry }) {
  const outcome = decisionWords(e)
  return (
    <>
      <p>{what(e)}</p>
      {outcome && <p className={`activity-outcome ${outcome.tone ?? ''}`}>{outcome.words}</p>}
    </>
  )
}

function DocLink({ e }: { e: ActivityEntry }) {
  if (!e.doc) return <>a document</>
  return (
    <>
      <Link to={`/documents/${e.doc}`}>{e.docTitle ?? 'a document no longer in the vault'}</Link>
      {e.tier && (
        <>
          {' '}
          <TierBadge tier={e.tier} compact />
        </>
      )}
    </>
  )
}

/** What the client asked for, in a sentence. Its arguments are its own words: shown as text, shortened. */
function what(e: ActivityEntry): ReactNode {
  const args = e.args ?? {}
  const text = (key: string) => (typeof args[key] === 'string' ? (args[key] as string) : null)
  const results = e.results !== undefined && e.results !== null ? `, ${count(e.results, 'result')}` : ''
  if (e.by === 'user') {
    if (e.decision === 'approved') {
      return (
        <>
          You approved it {e.scope === 'hour' ? 'for an hour' : 'once'}: <DocLink e={e} />
        </>
      )
    }
    return (
      <>
        You denied it: <DocLink e={e} />
      </>
    )
  }
  switch (e.tool) {
    case 'search': {
      const query = text('query')
      const folder = text('folder')
      return (
        <>
          {query ? <>Searched for <Quoted text={query} /></> : 'Searched'}
          {folder && <> in <Quoted text={folder} /></>}
          {results}
        </>
      )
    }
    case 'browse': {
      const folder = text('folder')
      return (
        <>
          {folder ? <>Browsed <Quoted text={folder} /></> : 'Browsed the top level'}
          {results}
        </>
      )
    }
    case 'recent':
      return <>Listed recent documents{results}</>
    case 'get_document':
      return (
        <>
          {RELEASED.includes(e.decision) ? 'Read' : 'Asked to read'} <DocLink e={e} />
          {e.pages && <>, pages {e.pages.replace('-', '–')}</>}
        </>
      )
    case 'get_metadata':
      return (
        <>
          Looked up <DocLink e={e} />
        </>
      )
    case 'reveal': {
      const wanted = Array.isArray(args.placeholders) ? args.placeholders.filter((p) => typeof p === 'string').join(', ') : ''
      return (
        <>
          Asked to see {wanted ? <Quoted text={wanted} /> : 'values'} in clear in <DocLink e={e} />
        </>
      )
    }
    case 'plan_changes':
      return (
        <>
          Proposed changes{e.plan && <> (<Link to="/plans">plan {e.plan.slice(-6)}</Link>)</>}
        </>
      )
    case 'get_plan':
      return <>Checked on a plan it proposed</>
    case 'add_to_inbox': {
      const title = text('title')
      const name = text('name')
      if (e.decision === 'added') {
        return (
          <>
            Added a text to the inbox: <DocLink e={e} />
          </>
        )
      }
      if (title) return <>Asked to add a text to the inbox: <Quoted text={title} /></>
      return <>Asked for a link to send {name ? <Quoted text={name} /> : 'a file'} to the inbox</>
    }
    case 'inbox_upload': {
      const name = text('name')
      if (e.decision === 'added') {
        return (
          <>
            Sent a file to the inbox: <DocLink e={e} />
          </>
        )
      }
      return <>Sent {name ? <Quoted text={name} /> : 'a file'} to an upload link</>
    }
    case 'tools/list':
      return <>Asked which tools chiro has</>
    case 'initialize':
      return <>Connected</>
    default:
      return <code>{e.tool}</code>
  }
}

/** The decisions under which the client got the text it asked for. */
const RELEASED = ['released', 'redacted', 'approved', 'revealed']

/** A client's own words, in quotes and cut at 120 characters; the title holds them whole. */
function Quoted({ text }: { text: string }) {
  const short = text.length > 120 ? `${text.slice(0, 120)}…` : text
  return <q title={text.length > 120 ? text : undefined}>{short}</q>
}

/** The decision in plain words; nothing for a plain answer. */
function decisionWords(e: ActivityEntry): { words: string; tone?: 'bad' | 'wait' } | null {
  if (e.by === 'user') return null
  const tier = e.tier ? tierName(e.tier) : null
  switch (e.decision) {
    case 'released':
      return null
    case 'redacted':
      return { words: 'Answered with personal data replaced' }
    case 'approval_required':
      return { words: `Waited for your approval: ${(e.reasons ?? []).join(', ') || 'its tier asks for it'}`, tone: 'wait' }
    case 'approved':
      return { words: 'Answered after you approved it' }
    case 'revealed':
      return { words: 'Shown in clear after you approved it' }
    case 'denied':
      return { words: 'Denied: you said no', tone: 'bad' }
    case 'proposed':
      return { words: 'It waits in Plans for you' }
    case 'added':
      return { words: 'It waits in the inbox for you to file it' }
    case 'link':
      return { words: 'Given a one-time upload link' }
    case 'refused':
      return { words: `Refused: ${failure(e.error)}`, tone: 'bad' }
    case 'hidden':
      return { words: `Not shown: ${tier ? `${tier} is beyond its limit` : 'beyond its limit'}`, tone: 'bad' }
    case 'failed':
      return { words: `Failed: ${failure(e.error)}`, tone: 'bad' }
    default:
      return { words: e.decision }
  }
}

/** Why a request failed, in plain words; the log's own words for anything else. */
function failure(error?: string | null): string {
  if (!error) return 'no reason recorded'
  // The log says `HTTP 401 (UnauthorizedException)` or `network error (UnknownHostException)`.
  const http = /^HTTP (\d{3})(?: \((\w+)\))?/.exec(error)
  if (http) {
    const status = Number(http[1])
    const code = `HTTP ${status}${http[2] ? `, ${http[2]}` : ''}`
    if (status === 401 || status === 403) return `the API key was not accepted (${code})`
    if (status === 429) return `too many requests at once, the API said (${code})`
    if (status >= 500) return `the API had a problem of its own (${code})`
    return `the API refused it (${code})`
  }
  const network = /^network error \((\w+)\)/.exec(error)
  if (network) return `the API could not be reached (${network[1]})`
  const words: Record<string, string> = {
    'no answer (refused)': 'the model declined to answer',
    'an answer without a list of answers': 'the answer had no suggestions in it',
    'an answer that is not JSON': 'the answer was not the JSON chiro asked for',
    'an answer cut off at the token limit': 'the answer was cut off at its length limit',
    'known secrets unreadable': 'the known-secrets list could not be read, so nothing left',
    'not found': 'no such document',
    'not analysed': 'its personal data was not found yet, so nothing could be redacted',
    'method not served': 'chiro does not serve that request',
    'unknown tool': 'chiro has no such tool',
    'refused by the protocol layer': 'the request was malformed',
    flagged: 'the document is in quarantine',
    'reveal off': 'showing values in clear is off',
    'not redacted': 'nothing in it was replaced',
    'not given': 'those values were never given to it',
    'reveal cap': 'it asked for too many values in clear',
    'no approvals': 'approvals are off',
    'inbox off': 'it may not add to the inbox',
    'daily cap': 'it reached its limit of documents a day',
    'link used': 'the link was used already',
    'link expired': 'the link had expired',
    'client revoked': 'the client was revoked',
    duplicate: 'chiro has this file already',
    type: 'chiro does not take this kind of file',
    'too large': 'the file was too large',
    empty: 'the file was empty',
    name: 'the file name was not usable',
    title: 'the title was empty or too long',
    placeholder: 'the text held placeholders',
    'not taken': 'chiro does not take this file',
    'no address': 'chiro does not know its own address (CHIRO_PUBLIC_URL)',
  }
  return words[error] ?? error
}

/**
 * What a request sent, or what came back from a model chiro called, fetched when you unfold it. Plain
 * text, never markup or Markdown: either may hold anything, a model's reply text injected into it too.
 */
function Kept({ client, request, part }: { client: string; request: string; part: 'sent' | 'reply' }) {
  const [kept, setKept] = useState<KeptText | null>(null)
  const [error, setError] = useState<string | null>(null)
  return (
    <details
      className="activity-sent"
      onToggle={(event) => {
        if (!(event.currentTarget as HTMLDetailsElement).open || kept) return
        api.get<KeptText>(`/api/clients/${client}/activity/${request}/${part}`).then(setKept, (e: unknown) => setError(message(e)))
      }}
    >
      <summary>{part === 'sent' ? 'What exactly was sent' : 'What exactly came back'}</summary>
      {error && <ErrorBox error={error} />}
      {!kept && !error && <Loading />}
      {kept?.check === 'verified' && <p className="activity-taken">Verified: it matches the SHA-256 in the audit log.</p>}
      {kept?.check === 'mismatch' && (
        <p className="activity-outcome bad">Does not match the SHA-256 in the audit log: this is not the text that was logged.</p>
      )}
      {kept?.check === 'gone' && <p className="activity-note">No longer kept.</p>}
      {kept?.text === '' && <p className="activity-note">Empty: there was no text in it.</p>}
      {kept?.text && <pre className="sent-text">{kept.text}</pre>}
    </details>
  )
}

/** The entries by local day, newest first, as they come. */
function days(entries: ActivityEntry[]): [string, ActivityEntry[]][] {
  const out: [string, ActivityEntry[]][] = []
  for (const e of entries) {
    const day = new Date(e.ts).toDateString()
    const last = out[out.length - 1]
    if (last && last[0] === day) last[1].push(e)
    else out.push([day, [e]])
  }
  return out
}

/** "Today", "Yesterday", or the date. */
function dayName(ts: string): string {
  const d = new Date(ts)
  const today = new Date()
  const yesterday = new Date(today)
  yesterday.setDate(today.getDate() - 1)
  if (d.toDateString() === today.toDateString()) return 'Today'
  if (d.toDateString() === yesterday.toDateString()) return 'Yesterday'
  return d.toLocaleDateString(undefined, {
    weekday: 'short',
    day: 'numeric',
    month: 'short',
    year: d.getFullYear() === today.getFullYear() ? undefined : 'numeric',
  })
}

/** The time of day, as the browser writes it. */
function clock(ts: string): string {
  return new Date(ts).toLocaleTimeString(undefined, { hour: '2-digit', minute: '2-digit' })
}
