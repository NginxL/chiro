import { useEffect, useRef, useState } from 'react'
import { api, message, query } from '../api.ts'
import { askAbout } from '../ask.ts'
import { Markdown } from '../markdown.tsx'
import { NotAnAttackPanel, PlanCard, WhyFlagged } from '../planview.tsx'
import { SuggestInput, TagInput } from '../combobox.tsx'
import { FolderPicker } from '../folderpicker.tsx'
import type { DocDetail, Done, FolderNode, Json, PlanView, PreviewAnswer, TextAnswer, Vocabulary } from '../types.ts'
import { byWhom, bytes, clearable, folderName, formatDate, isQuarantined, relative, RELEASE, tierName, typeName } from '../format.ts'
import { useLoad, useMedia } from '../hooks.ts'
import { ActionBar, ErrorBox, Flags, FolderPath, Link, Loading, Menu, Notice, PageHeader, QuarantineBadge, TierBadge } from '../ui.tsx'
import { QuarantineBanner } from '../quarantine.tsx'
import { Icon } from '../icons.tsx'
import { navigate } from '../router.ts'
import { PdfView } from '../pdfview.tsx'
import { Flight } from '../flight.ts'

type Tab = 'view' | 'text' | 'client' | 'history'

export default function Document({ id }: { id: string }) {
  const detail = useLoad(() => api.get<DocDetail>(`/api/documents/${id}`), [id])
  const [tab, setTab] = useState<Tab>('view')
  const [editing, setEditing] = useState<'meta' | 'notes' | null>(null)
  const wide = useMedia('(min-width: 761px)')
  const [plan, setPlan] = useState<PlanView | null>(null)
  const [done, setDone] = useState<string | null>(null)
  const [error, setError] = useState<string | null>(null)
  /** "Not an attack" asked, and waiting for your answer. */
  const [clearing, setClearing] = useState(false)
  const [clearingBusy, setClearingBusy] = useState(false)
  /** A plan asked for and not answered yet: every button that asks for one waits (two trash buttons made two plans). */
  const [busy, setBusy] = useState(false)
  const [flight] = useState(() => new Flight(setBusy))
  /** How many plans this page was given: each one, the same plan given again too, is brought into view. */
  const [shown, setShown] = useState(0)
  /** The page showed another plan before this one; that one still waits under Plans. */
  const [earlier, setEarlier] = useState(false)
  const planBox = useRef<HTMLDivElement>(null)

  useEffect(() => {
    const box = planBox.current
    if (shown === 0 || !box) return
    const still = window.matchMedia('(prefers-reduced-motion: reduce)').matches
    box.scrollIntoView({ behavior: still ? 'auto' : 'smooth', block: 'nearest' })
    box.focus({ preventScroll: true })
  }, [shown])

  // The server gives back the plan that already waits when the same change is asked again.
  function propose(path: string, body: unknown = {}) {
    void flight.run(async () => {
      setError(null)
      setDone(null)
      try {
        const next = await api.post<PlanView>(path, body)
        setEarlier(plan !== null && plan.id !== next.id)
        setPlan(next)
        setShown((n) => n + 1)
        setEditing(null)
      } catch (e) {
        setError(message(e))
      }
    })
  }

  // Your decision that the document is no attack; the flags it can clear come out and stay out.
  async function notAnAttack() {
    setError(null)
    setDone(null)
    setClearingBusy(true)
    try {
      const answer = await api.post<Done>(`/api/documents/${id}/not-an-attack`, {})
      setDone(answer.message ?? 'Cleared.')
      setClearing(false)
      detail.reload()
    } catch (e) {
      setError(message(e))
    } finally {
      setClearingBusy(false)
    }
  }

  if (detail.error) return <ErrorBox error={detail.error} onRetry={detail.reload} />
  if (!detail.data) return <Loading />
  const d = detail.data
  const file = `/api/documents/${id}/file`
  // A new conversation with this document attached: the chat reads it through the gate, or not at
  // all. Only a filed document can be attached: no chat sees the inbox or the trash.
  const filed = d.doc.zone === 'vault' ? d.doc.id : null
  const askable = filed !== null
  const ask = () => {
    if (!filed) return
    askAbout({ kind: 'document', target: filed, title: d.doc.title })
    navigate('/chat/new')
  }

  return (
    <>
      {d.doc.zone === 'vault' && d.doc.folder && (
        <nav className="crumbs" aria-label="Where it is filed">
          <Link to="/vault">Vault</Link>
          <Icon name="chevronRight" size={14} />
          <FolderPath path={d.doc.folder} />
        </nav>
      )}
      <PageHeader title={d.doc.title}>
        {d.doc.zone !== 'trash' && d.doc.id && (
          <>
            <button onClick={() => setEditing(editing === 'meta' ? null : 'meta')} aria-expanded={editing === 'meta'}>
              <Icon name="edit" size={16} />
              Edit
            </button>
            <button onClick={() => setEditing(editing === 'notes' ? null : 'notes')} aria-expanded={editing === 'notes'}>
              <Icon name="note" size={16} />
              Notes
            </button>
          </>
        )}
        {askable && wide && (
          <button onClick={ask}>
            <Icon name="chat" size={16} />
            Ask in chat
          </button>
        )}
        {d.doc.zone === 'trash' && (
          <button disabled={busy} onClick={() => propose(`/api/documents/${id}/restore`)}>
            <Icon name="undo" size={16} />
            Restore…
          </button>
        )}
        <Menu
          label={
            <>
              More
              <Icon name="chevronDown" size={16} />
            </>
          }
        >
          {askable && !wide && (
            // On a phone the row of buttons is full: it is the first thing under More.
            <button type="button" className="menu-item" onClick={ask}>
              <Icon name="chat" size={16} />
              Ask in chat
            </button>
          )}
          <a className="menu-item" href={file} target="_blank" rel="noopener">
            <Icon name="external" size={16} />
            Open file
          </a>
          <a className="menu-item" href={`${file}?download=1`}>
            <Icon name="download" size={16} />
            Download
          </a>
          {d.doc.zone !== 'trash' && d.doc.id && (
            <button type="button" className="menu-item danger" disabled={busy} onClick={() => propose(`/api/documents/${id}/trash`)}>
              <Icon name="trash" size={16} />
              Move to trash…
            </button>
          )}
        </Menu>
      </PageHeader>
      {error && <ErrorBox error={error} />}
      {done && <Notice kind="ok">{done}</Notice>}
      {plan && (
        <div ref={planBox} className="plan-shown" tabIndex={-1} aria-label="The plan to review">
          {earlier && (
            <Notice>
              The plan shown here before still waits under <Link to="/plans">Plans</Link>.
            </Notice>
          )}
          <PlanCard
            plan={plan}
            onDone={(outcome, msg) => {
              setPlan(null)
              setEarlier(false)
              setDone(outcome === 'applied' ? (msg ?? 'Applied.') : 'Plan rejected; nothing changed.')
              detail.reload()
            }}
          />
        </div>
      )}
      {editing === 'meta' && (
        <EditForm detail={d} busy={busy} onPropose={(body) => propose(`/api/documents/${id}/edit`, body)} onCancel={() => setEditing(null)} />
      )}
      {editing === 'notes' && (
        <NotesForm detail={d} busy={busy} onPropose={(body) => propose(`/api/documents/${id}/notes`, { body })} onCancel={() => setEditing(null)} />
      )}
      <div className="doc-headline">
        <TierBadge tier={d.doc.tier} />
        <QuarantineBadge flags={d.doc.flags} />
        {d.doc.held && (
          <span className="flag" title="It cannot be trashed by a client, and no purge deletes it.">
            on hold
          </span>
        )}
        {d.doc.zone !== 'vault' && <span className="flag">{d.doc.zone}</span>}
        <span className="muted">
          {[d.doc.date && formatDate(d.doc.date), d.doc.correspondent, d.doc.type && typeName(d.doc.type)].filter(Boolean).join(' · ')}
        </span>
      </div>
      <QuarantineBanner
        flags={d.doc.flags}
        zone={d.doc.zone}
        pdf={d.pdf}
        injection={d.injection}
        actions={
          d.doc.zone !== 'trash' &&
          d.doc.id && (
            <>
              {clearable(d.doc.flags).length > 0 && (
                <button type="button" aria-expanded={clearing} onClick={() => setClearing(!clearing)}>
                  Not an attack…
                </button>
              )}
              <button type="button" disabled={busy} onClick={() => propose(`/api/documents/${id}/trash`)}>
                Move to trash…
              </button>
              {clearing && clearable(d.doc.flags).length > 0 && (
                <NotAnAttackPanel files={1} others={d.doc.flags} busy={clearingBusy} onConfirm={() => void notAnAttack()} onCancel={() => setClearing(false)} />
              )}
            </>
          )
        }
      />
      {/* Not in quarantine yet: chiro's plan to put it there waits for you. */}
      {!isQuarantined(d.doc) && d.injection && (
        <section className="flag-why" aria-label="Why chiro proposes quarantine">
          <p>
            <Icon name="quarantine" size={16} /> chiro proposes to put it in quarantine; the plan waits in{' '}
            <Link to="/plans">Plans</Link>.
          </p>
          <WhyFlagged why={d.injection} />
        </section>
      )}
      <div className="document">
        <section className="document-main">
          <div className="tabs" role="tablist">
            {(
              [
                ['view', 'Document'],
                ['text', 'Text'],
                ['client', 'What a client sees'],
                ['history', 'History'],
              ] as [Tab, string][]
            ).map(([key, label]) => (
              <button
                key={key}
                role="tab"
                aria-selected={tab === key}
                className={tab === key ? 'tab active' : 'tab'}
                onClick={() => setTab(key)}
              >
                {label}
              </button>
            ))}
          </div>
          {tab === 'view' && <Viewer detail={d} file={file} id={id} />}
          {tab === 'text' && <TextView id={id} />}
          {tab === 'client' && <ClientView id={id} />}
          {tab === 'history' && <History detail={d} />}
        </section>
        <aside className="document-side">
          <Facts detail={d} />
          {d.doc.kind === 'file' && hasNotes(d.body) && (
            <section className="panel">
              <Markdown source={d.body!} />
            </section>
          )}
        </aside>
      </div>
    </>
  )
}

function Viewer({ detail, file, id }: { detail: DocDetail; file: string; id: string }) {
  const [broken, setBroken] = useState(false)
  switch (detail.media) {
    case 'pdf':
      return <PdfView id={id} title={detail.doc.fileName} />
    case 'image':
      return broken ? (
        <Notice>
          The browser cannot show this image ({detail.doc.fileName}). <a href={`${file}?download=1`}>Download it</a>.
        </Notice>
      ) : (
        <div className="image-frame">
          <img src={file} alt={detail.doc.title} onError={() => setBroken(true)} />
        </div>
      )
    case 'markdown':
      return <div className="panel">{detail.body ? <Markdown source={detail.body} /> : <p className="muted">Empty.</p>}</div>
    case 'text':
      return <TextView id={id} />
    default:
      return (
        <Notice>
          chiro does not show {detail.doc.fileName} in the browser. <a href={`${file}?download=1`}>Download it</a>.
        </Notice>
      )
  }
}

function TextView({ id }: { id: string }) {
  const [pages, setPages] = useState<string | undefined>()
  const text = useLoad(() => api.get<TextAnswer>(`/api/documents/${id}/text${query({ pages })}`), [id, pages])
  if (text.error) return <ErrorBox error={text.error} onRetry={text.reload} />
  if (!text.data) return <Loading />
  const t = text.data
  return (
    <div className="panel">
      {t.pageCount ? (
        <p className="muted">
          Pages {t.firstPage}–{t.lastPage} of {t.pageCount}
          {t.nextPages && (
            <>
              {' · '}
              <button className="link" onClick={() => setPages(t.nextPages ?? undefined)}>
                pages {t.nextPages}
              </button>
            </>
          )}
          {pages && (
            <>
              {' · '}
              <button className="link" onClick={() => setPages(undefined)}>
                from the start
              </button>
            </>
          )}
        </p>
      ) : null}
      {t.text.trim() ? <pre className="extracted">{t.text}</pre> : <p className="muted">No text: a scan without OCR, or an image.</p>}
      {t.truncated && !t.nextPages && <p className="muted">The text goes on; chiro shows about 40 000 characters at a time.</p>}
    </div>
  )
}

function ClientView({ id }: { id: string }) {
  const [trust, setTrust] = useState<'cloud' | 'local'>('cloud')
  const preview = useLoad(() => api.get<PreviewAnswer>(`/api/documents/${id}/preview${query({ trust })}`), [id, trust])
  return (
    <div className="panel">
      <div className="segmented" role="radiogroup" aria-label="Client">
        {(['cloud', 'local'] as const).map((t) => (
          <button key={t} role="radio" aria-checked={trust === t} className={trust === t ? 'active' : ''} onClick={() => setTrust(t)}>
            {t === 'cloud' ? 'Cloud client' : 'Local client'}
          </button>
        ))}
      </div>
      {preview.error && <ErrorBox error={preview.error} onRetry={preview.reload} />}
      {!preview.data && !preview.error && <Loading />}
      {preview.data && <PreviewBody p={preview.data} />}
    </div>
  )
}

function PreviewBody({ p }: { p: PreviewAnswer }) {
  const kind = p.state === 'ready' ? 'info' : p.state === 'never' ? 'ok' : 'warn'
  return (
    <>
      <p className="muted">
        Tier <TierBadge tier={p.tier} />: a {p.trust} client gets{' '}
        {RELEASE[p.release] ? RELEASE[p.release].words.toLowerCase() : <code>{p.release}</code>}
        {p.flags.length > 0 && (
          <>
            ; flags <Flags flags={p.flags} />
          </>
        )}
        .
      </p>
      <Notice kind={kind}>{p.note}</Notice>
      {p.state === 'ready' || p.title ? (
        <dl className="facts">
          <dt>Title</dt>
          <dd>{p.title ?? <span className="muted">withheld</span>}</dd>
          <dt>Correspondent</dt>
          <dd>{p.correspondent ?? <span className="muted">—</span>}</dd>
          <dt>File name</dt>
          <dd>{p.fileName ?? <span className="muted">withheld</span>}</dd>
          {p.tags.length > 0 && (
            <>
              <dt>Tags</dt>
              <dd>{p.tags.join(', ')}</dd>
            </>
          )}
        </dl>
      ) : null}
      {p.text !== null && p.text !== undefined && (
        <>
          {p.pages && <p className="muted">Pages {p.pages}</p>}
          <pre className="extracted redacted-text">{highlight(p.text)}</pre>
          {p.truncated && <p className="muted">A client gets the rest in further calls.</p>}
        </>
      )}
    </>
  )
}

/** Marks the placeholders (<PERSON_1>, <IBAN_2>) so you see at a glance what was replaced. */
function highlight(text: string) {
  const parts = text.split(/(<[A-Z_]+_\d+>)/g)
  return parts.map((part, i) =>
    /^<[A-Z_]+_\d+>$/.test(part) ? (
      <mark key={i} className="placeholder">
        {part}
      </mark>
    ) : (
      part
    ),
  )
}

function History({ detail }: { detail: DocDetail }) {
  if (detail.history.length === 0) return <p className="muted panel">No changes recorded for this document yet.</p>
  return (
    <ol className="history panel">
      {detail.history.map((h, i) => (
        <li key={i}>
          <span className="history-type">{h.type.replace('document.', '')}</span>{' '}
          <span className="muted" title={h.ts}>
            {relative(h.ts)}
          </span>{' '}
          by {byWhom(h.by)}
          {h.from && h.to && (
            <div className="move">
              {h.from} → {h.to}
            </div>
          )}
          {h.plan && (
            <div className="muted">
              plan <code>{h.plan.slice(-6)}</code>
            </div>
          )}
        </li>
      ))}
    </ol>
  )
}

const SHOWN = new Set(['title', 'date', 'correspondent', 'type', 'tags', 'tier', 'flags', 'id', 'file', 'chiro', 'sha256'])

function Facts({ detail }: { detail: DocDetail }) {
  const d = detail.doc
  const t = detail.tier
  const known = Object.entries(detail.meta).filter(([k]) => k in FACTS)
  const technical = Object.entries(detail.meta).filter(([k]) => !SHOWN.has(k) && !(k in FACTS) && !k.startsWith('suggested_'))
  const setBy = t ? Object.entries(t.setBy) : []
  return (
    <section className="surface facts-panel">
      <h2 className="visually-hidden">Details</h2>
      <dl className="facts">
        <dt>Folder</dt>
        <dd>
          {d.zone === 'vault' ? <FolderPath path={d.folder} /> : d.folder}
        </dd>
        {d.tags.length > 0 && (
          <>
            <dt>Tags</dt>
            <dd>
              {d.tags.map((tag) => (
                <Link key={tag} className="tag" to={`/vault${query({ tag })}`}>
                  {tag}
                </Link>
              ))}
            </dd>
          </>
        )}
        {t && (
          <>
            <dt>Tier</dt>
            <dd>
              <TierBadge tier={t.effective} />
              <ul className="why">
                <li>
                  From its folder: {tierName(t.folderTier)}
                  {setBy.length > 0
                    ? `, set by ${setBy.map(([f]) => folderName(f)).join(', ')}`
                    : ', the vault’s default'}
                </li>
                {t.rules.length > 0 && (
                  <li>
                    {t.rules.length === 1 ? 'Rule' : 'Rules'} {t.rules.join(', ')}: at least {tierName(t.ruleTier ?? '—')}
                  </li>
                )}
                {t.ownTier && <li>Its own: {tierName(t.ownTier)}</li>}
                {d.flags.includes('injection_suspect') && <li>In quarantine: at least Ask</li>}
                {t.held && <li>On hold: no purge deletes it</li>}
              </ul>
            </dd>
          </>
        )}
        {known.map(([k, v]) => (
          <MetaRow key={k} label={FACTS[k][0]} text={FACTS[k][1](v)} />
        ))}
        <dt>File</dt>
        <dd className="break">
          {d.fileName} {detail.size ? <span className="muted">({bytes(detail.size)})</span> : null}
        </dd>
      </dl>
      <details className="technical">
        <summary>Technical details</summary>
        <dl className="facts">
          {technical.map(([k, v]) => (
            <MetaRow key={k} label={k.replace(/_/g, ' ')} text={plain(v)} />
          ))}
          <dt>Id</dt>
          <dd>
            <code className="break">{d.id}</code>
          </dd>
        </dl>
      </details>
    </section>
  )
}

/** The notes file's keys that have a name in the app, each with how its value reads. */
const FACTS: Record<string, [string, (value: Json) => string]> = {
  date_source: ['Date from', (v) => (v === 'document' ? 'the document itself' : v === 'received' ? 'the day it came in' : plain(v))],
  added: ['Added', (v) => formatDate(plain(v))],
  filed: ['Filed', (v) => formatDate(plain(v))],
  source: ['Came in by', (v) => sourceName(plain(v))],
  // The mail's own words, which nobody checked.
  mail_from: ['The mail says it is from', plain],
  mail_subject: ['The mail’s subject', plain],
  imported_from: ['Imported from', plain],
  pages: ['Pages', plain],
  lang: ['Language', (v) => (Array.isArray(v) ? v : [v]).map((l) => languageName(plain(l))).join(', ')],
  ocr: ['OCR', (v) => (v === true ? 'text added by chiro' : v === false ? 'no text found' : plain(v))],
  signed: ['Signed', (v) => (v === true ? 'yes, digitally' : 'no')],
  hold: ['On hold', (v) => (v === true ? 'yes' : `until ${formatDate(plain(v))}`)],
}

function sourceName(source: string): string {
  const [kind, name] = source.split(/:(.*)/s)
  const kinds: Record<string, string> = {
    scanner: 'the scanner',
    upload: 'upload',
    import: 'import',
    external: 'a file put into the folder',
    cli: 'the command line',
    mirror: 'the mirror',
    client: 'the client',
    mail: 'the mail account',
  }
  return name ? `${kinds[kind] ?? kind} ${name}` : (kinds[kind] ?? source)
}

function languageName(code: string): string {
  try {
    return new Intl.DisplayNames(['en'], { type: 'language' }).of(code) ?? code
  } catch {
    return code
  }
}

function plain(value: Json): string {
  return value === null
    ? '—'
    : Array.isArray(value)
      ? value.map((v) => (typeof v === 'object' ? JSON.stringify(v) : String(v))).join(', ')
      : typeof value === 'object'
        ? JSON.stringify(value)
        : typeof value === 'boolean'
          ? value
            ? 'yes'
            : 'no'
          : String(value)
}

/** Whether a notes file's body says more than its empty `## Notes` heading and the embed. */
function hasNotes(body?: string | null): boolean {
  if (!body) return false
  return body
    .split('\n')
    .map((l) => l.trim())
    .some((l) => l !== '' && !l.startsWith('#') && !l.startsWith('![['))
}

function MetaRow({ label, text }: { label: string; text: string }) {
  return (
    <>
      <dt>{label}</dt>
      <dd className="break">{text}</dd>
    </>
  )
}

function EditForm({
  detail,
  busy,
  onPropose,
  onCancel,
}: {
  detail: DocDetail
  busy: boolean
  onPropose: (body: Record<string, unknown>) => void
  onCancel: () => void
}) {
  const d = detail.doc
  const [title, setTitle] = useState(d.title)
  const [date, setDate] = useState(d.date ?? '')
  const [correspondent, setCorrespondent] = useState(d.correspondent ?? '')
  const [type, setType] = useState(d.type ?? '')
  const [tags, setTags] = useState<string[]>(d.tags)
  const [tier, setTier] = useState(typeof detail.meta.tier === 'string' ? detail.meta.tier : '')
  const [folder, setFolder] = useState(d.folder)
  const [name, setName] = useState(d.fileName)
  const tree = useLoad(() => api.get<FolderNode>('/api/tree'), [])
  const vocabulary = useLoad(() => api.get<Vocabulary>('/api/vocabulary'), [])
  return (
    <form
      className="panel"
      onSubmit={(e) => {
        e.preventDefault()
        onPropose({
          title,
          date,
          correspondent,
          type,
          tags,
          tier,
          folder: folder === d.folder ? null : folder,
          name: name === d.fileName ? null : name,
        })
      }}
    >
      <div className="form-grid">
        <label className="wide">
          Title
          <input value={title} onChange={(e) => setTitle(e.target.value)} required />
        </label>
        <label>
          Date
          <input type="date" value={date} onChange={(e) => setDate(e.target.value)} />
        </label>
        <div className="field">
          <label htmlFor="edit-correspondent">Correspondent</label>
          <SuggestInput
            id="edit-correspondent"
            value={correspondent}
            onChange={setCorrespondent}
            terms={vocabulary.data?.correspondents ?? []}
          />
        </div>
        <div className="field">
          <label htmlFor="edit-type">Type</label>
          <SuggestInput id="edit-type" value={type} onChange={setType} terms={vocabulary.data?.types ?? []} />
        </div>
        <div className="field wide">
          <label htmlFor="edit-tags">Tags</label>
          <TagInput id="edit-tags" tags={tags} onChange={setTags} terms={vocabulary.data?.tags ?? []} />
        </div>
        <label>
          Its own tier
          <select value={tier} onChange={(e) => setTier(e.target.value)}>
            <option value="">None: its folder’s{detail.tier ? ` (${tierName(detail.tier.folderTier)})` : ''}</option>
            {['open', 'redacted', 'ask', 'sealed'].map((id) => (
              <option key={id} value={id}>
                {tierName(id)}
              </option>
            ))}
          </select>
        </label>
        <div className="field wide">
          <label htmlFor="edit-folder">Folder</label>
          {d.zone === 'vault' ? (
            <FolderPicker id="edit-folder" value={folder} onChange={setFolder} tree={tree.data ?? null} />
          ) : (
            <input id="edit-folder" value={folder} onChange={(e) => setFolder(e.target.value)} />
          )}
        </div>
        <label className="wide">
          File name
          <input value={name} onChange={(e) => setName(e.target.value)} />
        </label>
        <p className="muted wide">
          A document’s own tier can only be stricter than its folder’s. Nothing changes until you apply the plan.
        </p>
      </div>
      {/* Outside the grid: a grid item sticks only inside its own row. */}
      <ActionBar sticky>
        <button type="button" onClick={onCancel}>
          Cancel
        </button>
        <button className="primary" type="submit" disabled={busy}>
          Show the plan
        </button>
      </ActionBar>
    </form>
  )
}

function NotesForm({
  detail,
  busy,
  onPropose,
  onCancel,
}: {
  detail: DocDetail
  busy: boolean
  onPropose: (body: string) => void
  onCancel: () => void
}) {
  const initial = detail.doc.kind === 'markdown' ? (detail.body ?? '') : notesSection(detail.body ?? '')
  const [body, setBody] = useState(initial)
  return (
    <form
      className="panel"
      onSubmit={(e) => {
        e.preventDefault()
        onPropose(body)
      }}
    >
      <label>
        {detail.doc.kind === 'markdown' ? 'The note (Markdown)' : 'Your notes (the “## Notes” section, Markdown)'}
        <textarea rows={12} value={body} onChange={(e) => setBody(e.target.value)} />
      </label>
      <ActionBar sticky>
        <button type="button" onClick={onCancel}>
          Cancel
        </button>
        <button className="primary" type="submit" disabled={busy || body === initial}>
          Show the plan
        </button>
      </ActionBar>
    </form>
  )
}

/** The `## Notes` section of a notes file's body: what `edit_note` replaces. */
function notesSection(body: string): string {
  const lines = body.split('\n')
  const start = lines.findIndex((l) => l.trim() === '## Notes')
  if (start < 0) return ''
  let end = lines.length
  for (let i = start + 1; i < lines.length; i++) {
    if (lines[i].startsWith('## ')) {
      end = i
      break
    }
  }
  return lines
    .slice(start + 1, end)
    .join('\n')
    .trim()
}
