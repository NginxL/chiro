import { useState } from 'react'
import { api, message } from '../api.ts'
import { bytes, count, formatDate, relative } from '../format.ts'
import { useFlight, useLoad } from '../hooks.ts'
import type { Done, MirrorInfo, MirrorsView, WaitingChange } from '../types.ts'
import { Icon } from '../icons.tsx'
import { ActionBar, ConfirmButton, Empty, ErrorBox, Link, Loading, Notice, PageHeader, TierBadge } from '../ui.tsx'

/** Mirrors: folders a sync tool carries away, one way, up to each one's tier. */
export default function Mirrors() {
  const mirrors = useLoad(() => api.get<MirrorsView>('/api/mirrors'), [])
  const [note, setNote] = useState<string | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [adding, setAdding] = useState(false)
  // The mirror chiro works on after your answer: its buttons stay off until the page has loaded again.
  const [answered, setAnswered] = useState<{ name: string; seen?: MirrorsView } | null>(null)
  const data = mirrors.data
  const working = answered && answered.seen === data ? answered.name : null

  /** Sends your answer for mirror [name]; chiro acts on it in the background, so the page looks again a little later. */
  async function send(name: string, path: string, body: unknown) {
    setError(null)
    setAnswered({ name, seen: data })
    try {
      const done = await api.post<Done>(`/api/mirrors/${encodeURIComponent(name)}/${path}`, body)
      setNote(done.message ?? 'Done.')
      window.setTimeout(mirrors.reload, 6000)
    } catch (e) {
      setAnswered(null)
      setError(message(e))
    }
  }

  return (
    <>
      <PageHeader
        title="Mirrors"
        description="Folders a sync tool such as Syncthing or rclone carries to your devices, each with the documents up to its tier."
        more={
          <p>
            chiro fills each with the filed documents up to its tier, each with its notes file, and keeps it in step. Nothing a
            device does changes the vault by itself: with write-back on, a device’s edits, moves and deletes come back as plans
            for you to review.
          </p>
        }
      >
        {data && !adding && (
          <button type="button" className="primary" onClick={() => setAdding(true)}>
            <Icon name="plus" size={16} />
            Add a mirror
          </button>
        )}
      </PageHeader>
      {error && <ErrorBox error={error} />}
      {note && <Notice kind="ok">{note}</Notice>}
      {mirrors.error && <ErrorBox error={mirrors.error} onRetry={mirrors.reload} />}
      {!data && !mirrors.error && <Loading />}
      {data && !data.available && (
        <Notice kind="warn">
          This chiro has no place for mirrors: mount its data folder at <code>/data</code>, or set{' '}
          <code>CHIRO_MIRRORS</code> to a folder outside the vault.
        </Notice>
      )}
      {data && data.problems.length > 0 && (
        <Notice kind="warn">
          <strong>mirrors.yaml:</strong>
          <ul className="mirror-problems">
            {data.problems.map((p) => (
              <li key={p}>{p}</li>
            ))}
          </ul>
        </Notice>
      )}
      {data && data.mirrors.length === 0 && !adding && <Empty icon="mirrors">No mirrors yet.</Empty>}
      {data && adding && (
        <section className="mirror-new" aria-labelledby="mirror-new-title">
          <h2 id="mirror-new-title">A new mirror</h2>
          <MirrorEditor
            view={data}
            onDone={() => {
              setAdding(false)
              mirrors.reload()
            }}
            onCancel={() => setAdding(false)}
          />
        </section>
      )}
      {data && (
        <div className="mirrors">
          {data.mirrors.map((m) => (
            <MirrorSection
              key={m.name}
              m={m}
              view={data}
              available={data.available}
              working={working === m.name}
              onResume={() => send(m.name, 'resume', {})}
              onAnswer={(plans) => send(m.name, 'device', { plans })}
              onChanged={mirrors.reload}
            />
          ))}
          <TextEditor view={data} onSaved={mirrors.reload} />
        </div>
      )}
    </>
  )
}

function stateOf(m: MirrorInfo, available: boolean): string {
  if (m.revoked) return `retired ${formatDate(m.revoked)}`
  if (!m.active) return 'inactive: chiro leaves its folder as it is'
  if (!available) return 'not kept'
  if (m.pause) return 'paused'
  if (m.error) return 'failed'
  return m.lastSync ? `in step, ${relative(m.lastSync)}` : 'not filled yet'
}

function MirrorSection({
  m,
  view,
  available,
  working,
  onResume,
  onAnswer,
  onChanged,
}: {
  m: MirrorInfo
  view: MirrorsView
  available: boolean
  /** chiro works on your last answer for it. */
  working: boolean
  onResume: () => Promise<void>
  onAnswer: (plans: boolean) => Promise<void>
  onChanged: () => void
}) {
  const [editing, setEditing] = useState(false)
  return (
    <section aria-labelledby={`mirror-${m.name}`}>
      <div className="section-head">
        <h2 id={`mirror-${m.name}`}>{m.name}</h2>
        <span className="muted">{stateOf(m, available)}</span>
        {!m.revoked && !editing && (
          <button type="button" className="ghost" onClick={() => setEditing(true)}>
            Change
          </button>
        )}
      </div>
      {editing && (
        <MirrorEditor
          view={view}
          initial={m}
          onDone={() => {
            setEditing(false)
            onChanged()
          }}
          onCancel={() => setEditing(false)}
        />
      )}
      {m.pause?.reason === 'deletes' && (
        <>
          <Notice kind="warn">
            <strong>
              {count(m.pause.count, 'file')} would go from this mirror at once; chiro waits for your word.
            </strong>{' '}
            Its devices would lose them too. If the vault looks right, let them go; if not (a missing disk, a wrong limit),
            fix that first.
            {m.pause.sample.length > 0 && (
              <ul className="mirror-sample">
                {m.pause.sample.map((p) => (
                  <li key={p}>{p}</li>
                ))}
                {m.pause.count > m.pause.sample.length && <li className="muted">and {m.pause.count - m.pause.sample.length} more</li>}
              </ul>
            )}
          </Notice>
          <ActionBar>
            <ConfirmButton
              label="Remove them from the mirror"
              title={`Remove ${count(m.pause.count, 'file')} from ${m.name}?`}
              confirm={`Remove ${m.pause.count}`}
              disabled={working}
              onConfirm={onResume}
            >
              <p>Its devices lose them too at their next sync. The vault keeps them.</p>
            </ConfirmButton>
          </ActionBar>
        </>
      )}
      {m.pause?.reason === 'vanished' && (
        <>
          <Notice kind="warn">
            <strong>The mirror’s folder is gone</strong> since {formatDate(m.pause.since)}. chiro fills it again only when you
            say so: a share that is not mounted would get the files in its stead.
          </Notice>
          <ActionBar>
            <ConfirmButton label="Fill it again" title={`Fill ${m.name} again?`} confirm="Fill it" className="primary" disabled={working} onConfirm={onResume}>
              <p>chiro writes its documents into the folder as it is now. Is the share mounted?</p>
            </ConfirmButton>
          </ActionBar>
        </>
      )}
      {m.devicePause && (
        <>
          <Notice kind="warn">
            <strong>{count(m.devicePause.count, 'file')} changed on a device at once; chiro makes no plans until you say so.</strong>{' '}
            The files stay as the device left them. If it was you, make a plan of each; if not (a tool that rewrote every
            note), put the vault’s version back: the device’s go to <code>Changed/</code>.
            {m.devicePause.sample.length > 0 && (
              <ul className="mirror-sample">
                {m.devicePause.sample.map((p) => (
                  <li key={p}>{p}</li>
                ))}
                {m.devicePause.count > m.devicePause.sample.length && (
                  <li className="muted">and {m.devicePause.count - m.devicePause.sample.length} more</li>
                )}
              </ul>
            )}
          </Notice>
          <ActionBar>
            <ConfirmButton
              label="Put the vault’s back"
              title="Put the vault’s version back?"
              confirm="Put it back"
              disabled={working}
              onConfirm={() => onAnswer(false)}
            >
              <p>
                The device’s files go to <code>Changed/</code>; the mirror gets the vault’s again.
              </p>
            </ConfirmButton>
            <ConfirmButton
              label="Make plans of them"
              title={`Make ${count(m.devicePause.count, 'plan')}?`}
              confirm={`Make ${count(m.devicePause.count, 'plan')}`}
              className="primary"
              disabled={working}
              onConfirm={() => onAnswer(true)}
            >
              <p>Each change waits in Plans for you to apply or reject.</p>
            </ConfirmButton>
          </ActionBar>
        </>
      )}
      {working && <p className="muted" role="status">chiro is at it; this page shows the result in a few seconds.</p>}
      {m.error && <Notice kind="error">{m.error}</Notice>}
      <div className="surface facts-panel">
        <dl className="facts">
          <dt>Tiers</dt>
          <dd>
            up to <TierBadge tier={m.tierLimit} />
          </dd>
          <dt>Areas</dt>
          <dd>{m.areas ? m.areas.join(', ') : 'all'}</dd>
          <dt>Holds</dt>
          <dd>
            {count(m.documents, 'document')}, {bytes(m.bytes)}
            {m.files !== m.documents && m.active && !m.revoked && <span className="muted"> · {m.files} in the folder now</span>}
          </dd>
          <dt>Folder</dt>
          <dd>
            <code>{m.folder}</code>
            {m.syncTool && <span className="muted"> · carried by {m.syncTool}</span>}
          </dd>
          {m.active && !m.revoked && (
            <>
              <dt>Inbox</dt>
              <dd>
                Files a device puts into <code>Inbox/</code> come into chiro’s inbox.
                {m.inboxTaken > 0 && (
                  <span className="muted">
                    {' '}
                    {count(m.inboxTaken, 'file')} since chiro started
                    {m.inboxLast && (
                      <>
                        , the last <span title={formatDate(m.inboxLast)}>{relative(m.inboxLast)}</span>
                      </>
                    )}
                    .
                  </span>
                )}
                {m.inboxKnown > 0 && <span className="muted"> {count(m.inboxKnown, 'file')} chiro had already.</span>}
                {m.inboxWaiting > 0 && <span className="muted"> {count(m.inboxWaiting, 'file')} still arriving.</span>}
                {m.inboxLeft.length > 0 && (
                  <ul className="mirror-sample">
                    {m.inboxLeft.map((l) => (
                      <li key={l.path}>
                        {l.path} — stays there: {l.reason}
                      </li>
                    ))}
                  </ul>
                )}
              </dd>
            </>
          )}
          {m.writeBack && m.active && !m.revoked && <WriteBack m={m} />}
          {(m.edited > 0 || m.changed > 0) && (
            <>
              <dt>Changed</dt>
              <dd>
                chiro put the vault’s version back
                {m.edited > 0 && (
                  <>
                    {' '}
                    of {count(m.edited, 'file')} a device changed; the device’s went to <code>Inbox/</code>, from where it came
                    into chiro’s inbox
                  </>
                )}
                {m.edited > 0 && m.changed > 0 && ', and'}
                {m.changed > 0 && (
                  <>
                    {' '}
                    of {count(m.changed, 'note')} a device changed; the device’s wait in <code>Changed/</code>
                  </>
                )}
                .
              </dd>
            </>
          )}
          {m.conflicts > 0 && (
            <>
              <dt>Conflict copies</dt>
              <dd>
                {count(m.conflicts, 'conflict copy', 'conflict copies')} a sync tool made of chiro’s files, when two devices
                changed one at once.{' '}
                {m.writeBack
                  ? 'Each waits as a plan; rejected, it goes to Changed/.'
                  : 'chiro leaves them and never takes one in; with write-back on, they would become plans.'}
              </dd>
            </>
          )}
          {m.foreign > 0 && (
            <>
              <dt>Not chiro’s</dt>
              <dd>
                {count(m.foreign, 'file')} chiro did not put there; it leaves them. New files belong in <code>Inbox/</code>.
              </dd>
            </>
          )}
        </dl>
      </div>
    </section>
  )
}

/** What a mirror that writes back has waiting: plans to review, and what chiro did not take. */
function WriteBack({ m }: { m: MirrorInfo }) {
  const planned = m.waiting.filter((w) => w.plan)
  return (
    <>
      <dt>Write-back</dt>
      <dd>
        A device’s edits to notes and Markdown, its moves and its deletes come back as plans.
        {planned.length > 0 ? (
          <>
            {' '}
            <Link to="/plans">
              {count(planned.length, 'change')} {planned.length === 1 ? 'waits' : 'wait'} for your review
            </Link>
            ; the device keeps its version meanwhile.
            <ul className="mirror-sample">
              {planned.map((w) => (
                <li key={w.path}>
                  <WaitingLine w={w} />
                </li>
              ))}
            </ul>
          </>
        ) : (
          <span className="muted"> Nothing waits.</span>
        )}
        {m.refused.length > 0 && (
          <>
            <div className="muted">Not taken back:</div>
            <ul className="mirror-sample">
              {m.refused.map((r) => (
                <li key={r.path + r.at}>
                  {r.path} — {r.reason} <span className="muted">· {relative(r.at)}</span>
                </li>
              ))}
            </ul>
          </>
        )}
      </dd>
    </>
  )
}

/** One change that waits: what the device did, and when. */
function WaitingLine({ w }: { w: WaitingChange }) {
  const when = <span className="muted">· {relative(w.since)}</span>
  if (w.kind === 'move') {
    return (
      <>
        {w.path} → {w.to} {when}
      </>
    )
  }
  if (w.kind === 'conflict') {
    return (
      <>
        {w.path} <span className="muted">a sync tool’s conflict copy of</span> {w.to?.split('/').pop()} {when}
      </>
    )
  }
  if (w.kind === 'delete') {
    return (
      <>
        {w.path} <span className="muted">deleted</span> {when}
      </>
    )
  }
  return (
    <>
      {w.path} <span className="muted">edited</span> {when}
    </>
  )
}

/**
 * A mirror's settings as a form: its tier, its areas, whether chiro keeps it, the tool
 * that carries it (a note only). A mirror that would get more asks again; retiring keeps its entry.
 */
function MirrorEditor({
  view,
  initial,
  onDone,
  onCancel,
}: {
  view: MirrorsView
  initial?: MirrorInfo
  onDone: () => void
  onCancel: () => void
}) {
  const [name, setName] = useState(initial?.name ?? '')
  const [tier, setTier] = useState(initial?.tierLimit ?? view.tiers[0]?.id ?? '')
  const [all, setAll] = useState(initial ? initial.areas == null : true)
  const [areas, setAreas] = useState<string[]>(initial?.areas ?? [])
  const [active, setActive] = useState(initial?.active ?? true)
  const [tool, setTool] = useState(initial?.syncTool ?? '')
  const [writeBack, setWriteBack] = useState(initial?.writeBack ?? false)
  const [more, setMore] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const [busy, run] = useFlight()

  async function save(confirm: boolean) {
    setError(null)
    const body = { name, tierLimit: tier, areas: all ? null : areas, active, syncTool: tool.trim() || null, writeBack, confirm }
    await run(async () => {
      try {
        if (initial) await api.put(`/api/mirrors/entries/${encodeURIComponent(initial.name)}`, body)
        else await api.post('/api/mirrors/entries', body)
        onDone()
      } catch (e) {
        const said = message(e)
        setMore(said.includes('confirm'))
        setError(said)
      }
    })
  }

  async function retire() {
    if (!initial) return
    setError(null)
    try {
      await api.post(`/api/mirrors/entries/${encodeURIComponent(initial.name)}/retire`, {})
      onDone()
    } catch (e) {
      setError(message(e))
    }
  }

  return (
    <div className="surface mirror-editor">
      {!initial && (
        <div className="setting-field">
          <label htmlFor="mirror-name">Name</label>
          <input
            id="mirror-name"
            value={name}
            placeholder="laptop"
            spellCheck={false}
            onChange={(e) => setName(e.target.value.toLowerCase())}
          />
          <p className="setting-help">Also its folder’s name; small letters, digits and dashes. A name is never used twice.</p>
        </div>
      )}
      <div className="setting-field">
        <label htmlFor={`mirror-tier-${initial?.name ?? 'new'}`}>Up to</label>
        <select id={`mirror-tier-${initial?.name ?? 'new'}`} value={tier} onChange={(e) => setTier(e.target.value)}>
          {view.tiers.map((t) => (
            <option key={t.id} value={t.id}>
              {t.name}
            </option>
          ))}
        </select>
        <p className="setting-help">The most open tier first; the least trusted device it reaches decides.</p>
      </div>
      <fieldset className="settings-group">
        <legend>Areas</legend>
        <label className="check">
          <input type="radio" checked={all} onChange={() => setAll(true)} /> All areas
        </label>
        <label className="check">
          <input type="radio" checked={!all} onChange={() => setAll(false)} /> Only these
        </label>
        {!all && (
          <ul className="mirror-areas">
            {view.areas.map((a) => (
              <li key={a.number}>
                <label className="check">
                  <input
                    type="checkbox"
                    checked={areas.includes(a.number)}
                    onChange={(e) =>
                      setAreas(e.target.checked ? [...areas, a.number] : areas.filter((x) => x !== a.number))
                    }
                  />
                  {a.folder}
                </label>
              </li>
            ))}
          </ul>
        )}
      </fieldset>
      <label className="check">
        <input type="checkbox" checked={active} onChange={(e) => setActive(e.target.checked)} /> chiro keeps its folder in step
      </label>
      <label className="check">
        <input type="checkbox" checked={writeBack} onChange={(e) => setWriteBack(e.target.checked)} /> A device’s edits come
        back as plans (write-back)
      </label>
      <p className="muted small-print">
        Edits to notes files and Markdown documents, moves, renames and deletes become plans for you to review; nothing
        changes the vault by itself. The sync tool must carry changes back: in Syncthing, the mirror’s folder is Send &amp;
        Receive.
      </p>
      <div className="setting-field">
        <label htmlFor={`mirror-tool-${initial?.name ?? 'new'}`}>Carried by</label>
        <input
          id={`mirror-tool-${initial?.name ?? 'new'}`}
          value={tool}
          placeholder="Syncthing"
          onChange={(e) => setTool(e.target.value)}
        />
        <p className="setting-help">A note for you; the tool runs outside chiro.</p>
      </div>
      {error && <ErrorBox error={error} />}
      <ActionBar
        sticky
        start={
          initial && (
            <ConfirmButton label="Retire" title={`Retire ${initial.name}?`} confirm="Retire it" onConfirm={() => retire()}>
              <p>Retiring keeps its entry, so the logs still name it, and leaves its folder as it is; chiro no longer fills it.</p>
            </ConfirmButton>
          )
        }
      >
        <button type="button" onClick={onCancel}>
          Cancel
        </button>
        {more ? (
          <ConfirmButton label="Save anyway" title="Let the mirror carry more?" confirm="Save anyway" className="primary" onConfirm={() => save(true)}>
            <p>Its devices get documents they did not have before.</p>
          </ConfirmButton>
        ) : (
          <button
            type="button"
            className="primary"
            disabled={busy || !tier || (!initial && !name) || (!all && areas.length === 0)}
            onClick={() => void save(false)}
          >
            {initial ? 'Save' : 'Add the mirror'}
          </button>
        )}
      </ActionBar>
    </div>
  )
}

function TextEditor({ view, onSaved }: { view: MirrorsView; onSaved: () => void }) {
  const [open, setOpen] = useState(false)
  const [text, setText] = useState(view.text ?? EXAMPLE)
  const [error, setError] = useState<string | null>(null)
  const [more, setMore] = useState(false)
  const [busy, run] = useFlight()

  async function save(confirm: boolean) {
    setError(null)
    await run(async () => {
      try {
        await api.put<MirrorsView>('/api/mirrors', { text, expected: view.sha256, confirm })
        setMore(false)
        onSaved()
      } catch (e) {
        const said = message(e)
        if (said.includes('confirm')) setMore(true)
        setError(said)
      }
    })
  }

  return (
    <section>
      <h2>
        <button type="button" className="link handle" onClick={() => setOpen(!open)} aria-expanded={open}>
          {open ? '▾' : '▸'} Edit mirrors.yaml as text
        </button>
      </h2>
      {open && (
        <>
          <p className="muted">
            One entry per folder, however many devices its sync tool reaches: its limit must fit the least trusted of them.
            A name is the folder’s and never comes back; retire a mirror with <code>revoked:</code> rather than deleting it.
            A mirror that gets more asks you to confirm.
          </p>
          <textarea rows={18} spellCheck={false} aria-label="mirrors.yaml" value={text} onChange={(e) => setText(e.target.value)} />
          {error && <ErrorBox error={error} />}
          <ActionBar>
            <button type="button" onClick={() => setText(view.text ?? EXAMPLE)}>
              Discard changes
            </button>
            {more ? (
              <ConfirmButton label="Save anyway" title="Let a mirror carry more?" confirm="Save anyway" className="primary" onConfirm={() => save(true)}>
                <p>A mirror’s devices get documents they did not have before.</p>
              </ConfirmButton>
            ) : (
              <button type="button" className="primary" disabled={busy || text === (view.text ?? '')} onClick={() => void save(false)}>
                Save
              </button>
            )}
          </ActionBar>
        </>
      )}
    </section>
  )
}

const EXAMPLE = `chiro: 0
mirrors:
  - name: laptop
    tier_limit: open
    areas: all
    active: true
    sync_tool: syncthing
    created: ${new Date().toISOString().slice(0, 19)}Z
`
