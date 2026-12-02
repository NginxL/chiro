import { useEffect, useRef, useState, type DragEvent } from 'react'
import { api, CHANGED, message } from '../api.ts'
import { byWhom, bytes, count, relative } from '../format.ts'
import { useFlight, useLoad } from '../hooks.ts'
import { JobView } from './Ocr.tsx'
import { hashFile, hashText } from '../sha256.ts'
import type { CliKey, ImportPreview, ImportStatus, PendingConnect } from '../types.ts'
import { ActionBar, ConfirmButton, Empty, ErrorBox, FormPage, Link, Notice, PageHeader, TierBadge } from '../ui.tsx'

export type Picked = { path: string; file: File }
type Row = { map: string; skip: boolean; tier: string; ocrOff: boolean }

/**
 * An import into a chiro without a vault yet: it makes the vault on start, in this
 * language, from the source's Johnny.Decimal folders or the starter structure.
 */
export type NewVaultOptions = { language: string }

/** Import an existing folder: from this browser, or from a laptop with the client CLI. */
export default function Import() {
  const [picked, setPicked] = useState<Picked[] | null>(null)
  return (
    <FormPage
      header={
        <PageHeader
          title="Import"
          description="Bring an existing folder in; nothing changes until you apply the plans the import proposes."
          more={
            <p>
              Its Johnny.Decimal folders become their places in the vault, the rest goes to the inbox with a suggestion. The
              import proposes one plan per category.
            </p>
          }
        />
      }
    >
      {picked ? (
        <BrowserImport files={picked} onDone={() => setPicked(null)} />
      ) : (
        <>
          <Picker onPicked={setPicked} />
          <ServerFolderSection />
          <Sessions />
          <CliSection />
        </>
      )}
    </FormPage>
  )
}

/** The server's import folder, when it has one: read where it is, nothing uploaded. */
function ServerFolderSection() {
  const folder = useLoad(() => api.get<{ path?: string | null }>('/api/imports/folder'), [])
  const [open, setOpen] = useState(false)
  const path = folder.data?.path
  if (!path) return null
  if (open) return <ServerFolderImport path={path} onDone={() => setOpen(false)} />
  return (
    <section className="panel">
      <h2>From the server’s folder</h2>
      <p>
        The server has a folder for imports, <code>{path}</code>: its files come in from where they are, without an
        upload.
      </p>
      <button type="button" onClick={() => setOpen(true)}>
        Preview its import
      </button>
    </section>
  )
}

/** An import of the server's folder: its session, then the same review as an upload. */
export function ServerFolderImport({
  path,
  onDone,
  newVault,
  onFinished,
}: {
  path: string
  onDone: () => void
  newVault?: NewVaultOptions
  onFinished?: () => void
}) {
  const [session, setSession] = useState<ImportStatus | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [attempt, setAttempt] = useState(0)
  const started = useRef(-1)
  useEffect(() => {
    if (started.current === attempt) return
    started.current = attempt
    api.post<ImportStatus>('/api/imports', { source: 'server' }).then(setSession, (e) => setError(message(e)))
  }, [attempt])
  return (
    <section className="panel">
      <h2>
        The server’s folder <code>{path}</code>
      </h2>
      {error && (
        <>
          <ErrorBox error={error} />
          <ActionBar>
            <button type="button" onClick={onDone}>
              Back
            </button>
            <button
              type="button"
              className="primary"
              onClick={() => {
                setError(null)
                setAttempt((n) => n + 1)
              }}
            >
              Try again
            </button>
          </ActionBar>
        </>
      )}
      {session ? (
        <ImportReview session={session} newVault={newVault} onDone={onDone} onFinished={onFinished} />
      ) : (
        !error && <p className="muted">Reading the folder…</p>
      )}
    </section>
  )
}

export function Picker({ onPicked }: { onPicked: (files: Picked[]) => void }) {
  const input = useRef<HTMLInputElement>(null)
  const [over, setOver] = useState(false)
  const [error, setError] = useState<string | null>(null)

  useEffect(() => {
    // React has no prop for it: a folder picker in Chrome, Safari and Firefox.
    input.current?.setAttribute('webkitdirectory', '')
  }, [])

  async function drop(e: DragEvent) {
    e.preventDefault()
    setOver(false)
    setError(null)
    const entries = Array.from(e.dataTransfer.items)
      .map((i) => i.webkitGetAsEntry())
      .filter((x): x is FileSystemEntry => x !== null)
    try {
      const files: Picked[] = []
      for (const entry of entries) await walk(entry, '', files)
      if (files.length === 0) setError('No files in what you dropped. Drop a folder.')
      else onPicked(files)
    } catch (err) {
      setError(message(err))
    }
  }

  return (
    <section className="panel">
      <h2>From this browser</h2>
      <div
        className={`dropzone ${over ? 'over' : ''}`}
        onDragOver={(e) => {
          e.preventDefault()
          setOver(true)
        }}
        onDragLeave={() => setOver(false)}
        onDrop={(e) => void drop(e)}
      >
        <p>Drop a folder here, or</p>
        <button className="primary" onClick={() => input.current?.click()}>
          Choose a folder…
        </button>
        <input
          ref={input}
          type="file"
          multiple
          hidden
          onChange={(e) => {
            const files = Array.from(e.target.files ?? []).map((file) => ({
              // "Folder/Sub/file.pdf": the chosen folder itself is the root.
              path: file.webkitRelativePath.split('/').slice(1).join('/') || file.name,
              file,
            }))
            if (files.length > 0) onPicked(files)
          }}
        />
        <p className="muted">
          If the upload breaks off, choose the same folder again and it goes on. The files wait on the server until you apply
          the import’s plans.
        </p>
      </div>
      {error && <ErrorBox error={error} />}
    </section>
  )
}

/** A dropped folder's files, with paths below it. */
async function walk(entry: FileSystemEntry, prefix: string, out: Picked[]): Promise<void> {
  if (entry.isFile) {
    const file = await new Promise<File>((resolve, reject) => (entry as FileSystemFileEntry).file(resolve, reject))
    out.push({ path: prefix ? `${prefix}/${entry.name}` : entry.name, file })
    return
  }
  const reader = (entry as FileSystemDirectoryEntry).createReader()
  // A dropped folder is the root; what is inside keeps its path below it.
  const next = prefix === '' && out.length === 0 && entry.fullPath.split('/').length <= 2 ? '' : prefix ? `${prefix}/${entry.name}` : entry.name
  for (;;) {
    const batch = await new Promise<FileSystemEntry[]>((resolve, reject) => reader.readEntries(resolve, reject))
    if (batch.length === 0) break
    for (const child of batch) await walk(child, next, out)
  }
}

export function BrowserImport({
  files,
  onDone,
  newVault,
  onFinished,
}: {
  files: Picked[]
  onDone: () => void
  newVault?: NewVaultOptions
  onFinished?: () => void
}) {
  const [phase, setPhase] = useState<'hashing' | 'uploading' | 'review'>('hashing')
  const [progress, setProgress] = useState({ done: 0, total: 0 })
  const [session, setSession] = useState<ImportStatus | null>(null)
  const [error, setError] = useState<string | null>(null)
  // Try again runs it all once more: the session is found again by the folder's digest, and the
  // upload goes on from what the server has.
  const [attempt, setAttempt] = useState(0)
  const started = useRef(-1)
  // Cancel during a long upload: the loops stop at their next piece.
  const cancelled = useRef(false)
  const visible = files.filter((f) => !f.path.split('/').some((s) => s.startsWith('.')))

  useEffect(() => {
    if (started.current === attempt) return
    started.current = attempt
    void (async () => {
      try {
        // 1. Hash every file, here.
        const total = visible.reduce((n, f) => n + f.file.size, 0)
        setProgress({ done: 0, total })
        let done = 0
        const manifest: { path: string; size: number; sha256: string; file: File }[] = []
        for (const f of visible) {
          if (cancelled.current) return
          const sha256 = await hashFile(f.file, (n) => {
            done += n
            setProgress({ done, total })
          })
          manifest.push({ path: f.path.normalize('NFC'), size: f.file.size, sha256, file: f.file })
        }
        // 2. Its session: the one this folder started before, or a new one.
        const digest = await hashText(
          [...manifest]
            .sort((a, b) => (a.path < b.path ? -1 : a.path > b.path ? 1 : 0))
            .map((m) => `${m.path}\t${m.size}\t${m.sha256}`)
            .join('\n'),
        )
        const open = (await api.get<ImportStatus[]>('/api/imports')).find((s) => s.digest === digest && s.state === 'open')
        const name = files[0]?.file.webkitRelativePath.split('/')[0] || 'Browser import'
        const s = open ?? (await api.post<ImportStatus>('/api/imports', { name }))
        const status = await api.put<ImportStatus>(`/api/imports/${s.id}/manifest`, {
          files: manifest.map(({ path, size, sha256 }) => ({ path, size, sha256 })),
        })
        // 3. Upload what the server lacks, from where it stands.
        setPhase('uploading')
        const byHash = new Map(manifest.map((m) => [m.sha256, m.file]))
        const missing = status.missing
        const upTotal = missing.reduce((n, b) => n + b.size - b.received, 0)
        let sent = 0
        setProgress({ done: 0, total: upTotal })
        for (const blob of missing) {
          const file = byHash.get(blob.sha256)
          if (!file) continue
          let offset = blob.received
          while (offset < blob.size) {
            if (cancelled.current) return
            const piece = file.slice(offset, Math.min(offset + CHUNK, blob.size))
            const answer = await api.put<{ received: number }>(`/api/imports/${s.id}/blobs/${blob.sha256}?offset=${offset}`, piece)
            sent += answer.received - offset
            offset = answer.received
            setProgress({ done: sent, total: upTotal })
          }
        }
        setSession(await api.get<ImportStatus>(`/api/imports/${s.id}`))
        setPhase('review')
      } catch (e) {
        if (!cancelled.current) setError(message(e))
      }
    })()
  }, [files, visible, attempt])

  function cancel() {
    cancelled.current = true
    onDone()
  }

  const pct = progress.total > 0 ? Math.round((100 * progress.done) / progress.total) : 100
  return (
    <section className="panel">
      <h2>
        {count(visible.length, 'file')}, {bytes(visible.reduce((n, f) => n + f.file.size, 0))}
        {files.length > visible.length && <span className="muted"> ({files.length - visible.length} hidden left out)</span>}
      </h2>
      {error && (
        <>
          <ErrorBox error={error} />
          <ActionBar>
            <button type="button" onClick={onDone}>
              Back
            </button>
            <button
              type="button"
              className="primary"
              onClick={() => {
                setError(null)
                setPhase('hashing')
                setAttempt((n) => n + 1)
              }}
            >
              Try again
            </button>
          </ActionBar>
        </>
      )}
      {(phase === 'hashing' || phase === 'uploading') && !error && (
        <>
          <p>{phase === 'hashing' ? 'Hashing the files here…' : 'Uploading what the server lacks…'}</p>
          <div className="progress" role="progressbar" aria-valuenow={pct} aria-valuemin={0} aria-valuemax={100}>
            <span style={{ width: `${pct}%` }} />
          </div>
          <p className="muted">
            {bytes(progress.done)} of {bytes(progress.total)}
          </p>
          <ActionBar
            start={
              <button type="button" onClick={cancel}>
                Cancel
              </button>
            }
          />
        </>
      )}
      {phase === 'review' && session && (
        <ImportReview session={session} newVault={newVault} onDone={onDone} onFinished={onFinished} />
      )}
    </section>
  )
}

/**
 * A staged import's preview, its mapping, the start and the job's progress. With
 * [newVault], the start makes the vault first; [onFinished] then leads on, in place of
 * the link to the plans.
 */
function ImportReview({
  session: first,
  newVault,
  onDone,
  onFinished,
}: {
  session: ImportStatus
  newVault?: NewVaultOptions
  onDone: () => void
  onFinished?: () => void
}) {
  const [phase, setPhase] = useState<'preview' | 'running' | 'done'>('preview')
  const [session, setSession] = useState<ImportStatus>(first)
  const [preview, setPreview] = useState<ImportPreview | null>(null)
  const [rows, setRows] = useState<Record<string, Row>>({})
  const [error, setError] = useState<string | null>(null)
  const [ocr, setOcr] = useState(true)
  const [structure, setStructure] = useState<'' | 'source' | 'starter'>('')
  const language = newVault?.language

  function mapping() {
    const map: Record<string, string> = {}
    const skip: string[] = []
    const folders: Record<string, { tier?: string; ocrOff: boolean; searchMetadata: boolean }> = {}
    for (const [folder, r] of Object.entries(rows)) {
      if (r.skip) skip.push(folder)
      else if (r.map.trim()) map[folder] = r.map.trim()
      if (r.tier || r.ocrOff) folders[folder] = { tier: r.tier || undefined, ocrOff: r.ocrOff, searchMetadata: false }
    }
    // A chiro without a vault: how the start makes it.
    const made = newVault ? { structure: structure || undefined, language } : {}
    return { map, skip, folders, ocr, ...made }
  }

  async function again() {
    setError(null)
    try {
      setPreview(await api.post<ImportPreview>(`/api/imports/${session.id}/preview`, mapping()))
    } catch (e) {
      setError(message(e))
    }
  }

  // The first preview, and again when the new vault's structure or language changes.
  useEffect(() => {
    let current = true
    api.post<ImportPreview>(`/api/imports/${session.id}/preview`, mapping()).then(
      (p) => {
        if (!current) return
        setPreview(p)
        setError(null)
      },
      (e) => current && setError(message(e)),
    )
    return () => {
      current = false
    }
  }, [session.id, structure, language]) // oxlint-disable-line react-hooks/exhaustive-deps -- mapping() reads them

  async function start() {
    setError(null)
    try {
      setSession(await api.post<ImportStatus>(`/api/imports/${session.id}/start`, mapping()))
      setPhase('running')
    } catch (e) {
      setError(message(e))
    }
  }

  useEffect(() => {
    if (phase !== 'running') return
    const timer = window.setInterval(() => {
      api.get<ImportStatus>(`/api/imports/${session.id}`).then((s) => {
        setSession(s)
        if (s.state === 'proposed' || s.state === 'failed') {
          setPhase('done')
          window.dispatchEvent(new Event(CHANGED))
        }
      }, () => undefined)
    }, 2000)
    return () => window.clearInterval(timer)
  }, [phase, session.id])

  const made = preview?.newVault
  return (
    <>
      {error && <ErrorBox error={error} />}
      {phase === 'preview' && !preview && !error && <p className="muted">Previewing…</p>}
      {phase === 'preview' && preview && (
        <PreviewView preview={preview} rows={rows} setRows={setRows}>
          {made && (
            <div className="new-vault">
              {made.categories > 0 ? (
                <label>
                  This chiro has no vault yet: the start makes it
                  <select
                    value={structure || made.from}
                    onChange={(e) => setStructure(e.target.value as 'source' | 'starter')}
                  >
                    <option value="source">
                      from this folder’s Johnny.Decimal folders ({count(made.categories, 'category', 'categories')})
                    </option>
                    <option value="starter">from the starter structure</option>
                  </select>
                </label>
              ) : (
                <p>
                  This chiro has no vault yet: the start makes it from the starter structure, since this folder has no
                  Johnny.Decimal folders.
                </p>
              )}
            </div>
          )}
          <label className="check">
            <input type="checkbox" checked={ocr} onChange={(e) => setOcr(e.target.checked)} /> OCR scans and images while planning
            (seconds per page)
          </label>
          <ActionBar
            start={
              <button type="button" onClick={onDone}>
                Later
              </button>
            }
          >
            <button type="button" onClick={() => void again()}>
              Preview again
            </button>
            {preview.errors.length === 0 && (
              <ConfirmButton
                label={made ? 'Make the vault and import' : 'Start the import'}
                title={`Import ${count(preview.files, 'file')}?`}
                confirm={`Import ${count(preview.files, 'file')}`}
                className="primary"
                onConfirm={() => start()}
              >
                <p>chiro plans each category as the preview shows; nothing moves until you apply the plans.</p>
              </ConfirmButton>
            )}
          </ActionBar>
        </PreviewView>
      )}
      {(phase === 'running' || phase === 'done') && session.job && <JobView job={session.job} />}
      {phase === 'done' && session.state === 'proposed' && (
        <Notice kind="ok">
          <span>
            {session.message}{' '}
            {onFinished ? (
              <button className="link" onClick={onFinished}>
                Review them
              </button>
            ) : (
              <Link to="/plans">Review them</Link>
            )}
            .
          </span>
        </Notice>
      )}
    </>
  )
}

function PreviewView({
  preview,
  rows,
  setRows,
  children,
}: {
  preview: ImportPreview
  rows: Record<string, Row>
  setRows: (rows: Record<string, Row>) => void
  children: React.ReactNode
}) {
  const row = (folder: string): Row => rows[folder] ?? { map: '', skip: false, tier: '', ocrOff: false }
  const set = (folder: string, change: Partial<Row>) => setRows({ ...rows, [folder]: { ...row(folder), ...change } })
  return (
    <>
      {preview.errors.length > 0 && (
        <Notice kind="error">
          {preview.errors.map((e, i) => (
            <div key={i}>{e}</div>
          ))}
        </Notice>
      )}
      <p>
        {count(preview.files, 'file')} to import, {Object.keys(preview.skipped).length} skipped; {preview.inbox} go to the inbox (
        {preview.inboxWithFolder} with a suggested folder).
        {preview.ocr.length > 0 && ` OCR: ${count(preview.ocr.length, 'file')}, ${count(preview.ocrPages, 'page')}.`}
      </p>
      <table className="list compact phone-cards">
        <thead>
          <tr>
            <th>Source folder</th>
            <th>Files</th>
            <th>Goes to</th>
            <th>Map to / skip</th>
            <th>Settings for its vault folder</th>
          </tr>
        </thead>
        <tbody>
          {preview.sources.map((s) => (
            <tr key={s.folder}>
              <td className="break">
                <strong>{s.folder || '(top)'}</strong>
              </td>
              <td data-label="Files">{s.files}</td>
              <td className="break muted" data-label="Goes to">
                {s.target}
              </td>
              <td>
                {s.folder && (
                  <>
                    <input
                      list="import-targets"
                      value={row(s.folder).map}
                      placeholder={s.target === 'inbox' ? 'an ID folder' : ''}
                      onChange={(e) => set(s.folder, { map: e.target.value })}
                      aria-label={`Map ${s.folder} to`}
                    />{' '}
                    <label className="check">
                      <input type="checkbox" checked={row(s.folder).skip} onChange={(e) => set(s.folder, { skip: e.target.checked })} /> skip
                    </label>
                  </>
                )}
              </td>
              <td>
                {s.folder && s.target !== 'inbox' && (
                  <>
                    <select value={row(s.folder).tier} onChange={(e) => set(s.folder, { tier: e.target.value })} aria-label="Tier">
                      <option value="">tier as it is</option>
                      <option value="redacted">at least redacted</option>
                      <option value="ask">at least ask</option>
                      <option value="sealed">sealed</option>
                    </select>{' '}
                    <label className="check">
                      <input type="checkbox" checked={row(s.folder).ocrOff} onChange={(e) => set(s.folder, { ocrOff: e.target.checked })} /> no OCR
                    </label>
                  </>
                )}
              </td>
            </tr>
          ))}
        </tbody>
      </table>
      <datalist id="import-targets">
        {preview.targets.map((t) => (
          <option key={t.folder} value={t.folder} />
        ))}
      </datalist>
      {preview.settings.length > 0 && (
        <Notice kind="info">
          {preview.settings.map((s) => (
            <div key={s.folder}>
              {s.folder}: {s.settings} {s.writes ? `(a start writes ${s.writes} into its note)` : '(set already)'}
            </div>
          ))}
        </Notice>
      )}
      <details>
        <summary>Where the files go ({preview.targets.length} folders)</summary>
        <ul>
          {preview.targets.map((t) => (
            <li key={t.folder}>
              {t.files} → {t.folder} {t.newFolder && <span className="flag">new ID</span>}
            </li>
          ))}
        </ul>
      </details>
      {preview.ocr.length > 0 && (
        <details>
          <summary>
            OCR: {count(preview.ocr.length, 'file')}, {count(preview.ocrPages, 'page')}, longest first
          </summary>
          <ul>
            {preview.ocr.slice(0, 20).map((o) => (
              <li key={o.path}>
                {o.pages} p. · {o.need} · {o.path}
              </li>
            ))}
          </ul>
        </details>
      )}
      {Object.keys(preview.skipped).length > 0 && (
        <details>
          <summary>Skipped ({Object.keys(preview.skipped).length})</summary>
          <ul>
            {Object.entries(preview.skipped).map(([p, why]) => (
              <li key={p}>
                {p}: {why}
              </li>
            ))}
          </ul>
        </details>
      )}
      {preview.warnings.length > 0 && (
        <Notice kind="warn">
          {preview.warnings.slice(0, 10).map((w, i) => (
            <div key={i}>{w}</div>
          ))}
        </Notice>
      )}
      <p className="muted">
        A tier here only tightens a folder (<TierBadge tier="sealed" /> for health or ID papers, say); loosening is the folder
        settings’ job.
      </p>
      {children}
    </>
  )
}

function Sessions() {
  const sessions = useLoad(() => api.get<ImportStatus[]>('/api/imports'), [])
  if (!sessions.data || sessions.data.length === 0) return null
  return (
    <section className="panel">
      <h2>Imports on the server</h2>
      <table className="list compact phone-cards">
        <tbody>
          {sessions.data.map((s) => (
            <tr key={s.id}>
              <td>{s.name}</td>
              <td className="muted">{s.by}</td>
              <td>
                {s.state} · {count(s.files, 'file')} · {bytes(s.received)} of {bytes(s.bytes)}
              </td>
              <td title={s.updated}>{relative(s.updated)}</td>
              <td className="actions">
                {s.state === 'proposed' && <Link to="/plans">plans</Link>}{' '}
                {s.state !== 'running' && (
                  <ConfirmButton
                    label="End"
                    title={`End the import ${s.name}?`}
                    confirm="Delete its files"
                    className="ghost"
                    onConfirm={() => api.del(`/api/imports/${s.id}`).then(sessions.reload, sessions.reload)}
                  >
                    <p>The files it brought to the server are deleted. What is already in the vault stays.</p>
                  </ConfirmButton>
                )}
              </td>
            </tr>
          ))}
        </tbody>
      </table>
    </section>
  )
}

/** The client CLI: the command, the code it shows, and its keys. */
export function CliSection() {
  const keys = useLoad(() => api.get<CliKey[]>('/api/cli/keys'), [])
  const server = window.location.origin
  return (
    <section className="panel">
      <h2>From a laptop</h2>
      <p>On the laptop, with the chiro command line installed:</p>
      <pre>chiro import ~/Documents/Archive --server {server}</pre>
      <p className="muted">
        It shows a code and a link to this field. Once you allow the code, the laptop may import for 12 hours, nothing else.{' '}
        <code>--map</code>, <code>--dry-run</code> and <code>--no-ocr</code> work as on the server.
      </p>
      <ConnectForm onAllowed={keys.reload} />
      {keys.data && keys.data.length > 0 && (
        <table className="list compact phone-cards">
          <tbody>
            {keys.data.map((k) => (
              <tr key={k.id}>
                <td>{k.name}</td>
                <td className="muted">allowed by {byWhom(k.allowedBy)}</td>
                <td>expires {relative(k.expires)}</td>
                <td className="actions">
                  <ConfirmButton
                    label="Revoke"
                    title={`Revoke the key of ${k.name}?`}
                    confirm="Revoke now"
                    className="ghost"
                    onConfirm={() => api.del(`/api/cli/keys/${k.id}`).then(keys.reload, keys.reload)}
                  >
                    <p>The laptop can no longer import; a new code allows it again.</p>
                  </ConfirmButton>
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
    </section>
  )
}

export function ConnectForm({ onAllowed }: { onAllowed?: () => void }) {
  const pending = useLoad(() => api.get<PendingConnect[]>('/api/cli/pending'), [])
  const [code, setCode] = useState('')
  const [done, setDone] = useState<string | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [busy, run] = useFlight()
  return (
    <>
      <form
        className="inline-form"
        onSubmit={(e) => {
          e.preventDefault()
          setError(null)
          void run(async () => {
            try {
              const d = await api.post<{ message?: string }>('/api/cli/allow', { code })
              setDone(d.message ?? 'Allowed.')
              setCode('')
              pending.reload()
              onAllowed?.()
            } catch (err) {
              setError(message(err))
            }
          })
        }}
      >
        <input
          value={code}
          onChange={(e) => setCode(e.target.value.toUpperCase())}
          placeholder="KQ7M-3XHD"
          aria-label="The code the CLI shows"
          autoComplete="off"
          spellCheck={false}
          required
        />
        <button type="submit" disabled={busy}>
          Allow
        </button>
      </form>
      {done && <Notice kind="ok">{done}</Notice>}
      {error && <ErrorBox error={error} />}
      {pending.data && pending.data.length > 0 ? (
        <p className="muted">
          Waiting:{' '}
          {pending.data.map((p) => `“${p.name}” from ${p.from}, ${relative(p.requested)}`).join('; ')}. Type the code its
          terminal shows; a request you did not start, leave alone: it expires in ten minutes.
        </p>
      ) : (
        <Empty icon="import">No CLI waits for a code.</Empty>
      )}
    </>
  )
}

const CHUNK = 8 << 20
