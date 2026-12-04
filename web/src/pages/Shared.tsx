import { useEffect, useRef, useState } from 'react'
import { ApiError, api, message } from '../api.ts'
import { bytes, count, relative } from '../format.ts'
import { useLoad } from '../hooks.ts'
import { Icon } from '../icons.tsx'
import { navigate, useLocation } from '../router.ts'
import { SHARE_PATH, forget, sharedFiles, uploadName, type SharedFile } from '../shared.ts'
import { ActionBar, ConfirmButton, Empty, ErrorBox, FolderName, Link, Loading, Notice, PageHeader } from '../ui.tsx'

/** `POST /api/inbox/upload`'s answer: the file in the inbox and chiro's suggestion for it. */
type Captured = { id?: string | null; name: string; folder?: string | null; notes?: string[]; message: string }

/** What became of one shared file: in the inbox, or why not, and whether it still waits here. */
type Outcome = { key: string; name: string; captured?: Captured; error?: string; waits?: boolean }

/**
 * The statuses with which chiro refuses a file itself (a name or type it does not take, empty, too
 * large, one it has already): sending it again changes nothing, so it does not wait here any longer.
 */
const REFUSED = [400, 409, 413, 415, 422]

/**
 * The files another app shared with chiro on this device. They wait in this browser until the owner
 * adds them to the inbox or discards them: a page anywhere could post files to the share address, so
 * nothing goes into the inbox without the owner's tap here.
 */
export default function Shared() {
  const { query } = useLocation()
  const files = useLoad(() => sharedFiles(), [])
  const [busy, setBusy] = useState<string | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [outcomes, setOutcomes] = useState<Outcome[]>([])
  const waiting = files.data ?? []
  const failed = query.get('failed') === '1'
  // The share reached the server before this browser's service worker was there: nothing was kept.
  const missed = query.get('missed') === '1'
  const refused = Number(query.get('refused') ?? 0) || 0

  async function add(list: SharedFile[]) {
    setError(null)
    navigate(SHARE_PATH, { replace: true })
    const done: Outcome[] = []
    for (const [i, f] of list.entries()) {
      const name = uploadName(f.name, f.type)
      setBusy(`${i + 1}/${list.length}: ${name}`)
      try {
        const captured = await api.post<Captured>(`/api/inbox/upload?name=${encodeURIComponent(name)}`, f.file)
        done.push({ key: f.id, name, captured })
        await forget([f.id])
      } catch (e) {
        // Signed out meanwhile: the sign-in takes the page's place, and the rest waits for it.
        if (e instanceof ApiError && e.status === 401) break
        const final = e instanceof ApiError && REFUSED.includes(e.status)
        done.push({ key: f.id, name, error: message(e), waits: !final })
        if (final) await forget([f.id]).catch(() => undefined)
      }
    }
    setOutcomes((before) => [...done, ...before])
    setBusy(null)
    files.reload()
  }

  async function discard(ids: string[]) {
    setError(null)
    try {
      await forget(ids)
    } catch (e) {
      setError(message(e))
    }
    files.reload()
  }

  return (
    <>
      <PageHeader
        title="Shared with chiro"
        description="Files another app shared with chiro wait in this browser until you add them to the inbox or discard them."
      />
      {failed && (
        <ErrorBox error="This browser could not keep the shared files. Share them again, or add them with Add files on the Inbox page." />
      )}
      {missed && (
        <ErrorBox error="The share came before chiro was ready for it in this browser, and nothing was kept. Share the files again: chiro takes them now." />
      )}
      {refused > 0 && (
        <Notice kind="warn">
          {count(refused, 'shared file was', 'shared files were')} not kept: empty, larger than 200 MB, or past the 50 that may
          wait here.
        </Notice>
      )}
      {error && <ErrorBox error={error} />}
      {files.error && <ErrorBox error={files.error} onRetry={files.reload} />}
      {outcomes.length > 0 && <Outcomes outcomes={outcomes} />}
      {!files.data && !files.error && <Loading />}
      {files.data && waiting.length === 0 && outcomes.length === 0 && (
        <Empty icon="inbox" action={<Link to="/inbox">Open the inbox</Link>}>
          Nothing waits here. Share a scan, a PDF or a photo from another app and pick chiro: it waits here for you to add it.
        </Empty>
      )}
      {waiting.length > 0 && (
        <section className="panel" aria-labelledby="shared-waiting">
          <h2 id="shared-waiting">Waiting in this browser ({waiting.length})</h2>
          <ul className="shared-list">
            {waiting.map((f) => (
              <li key={f.id} className="shared-item">
                <Thumb file={f} />
                <span className="shared-text">
                  <span className="doc-title">{f.name || 'Shared file'}</span>
                  <span className="doc-meta">
                    {bytes(f.size)} · shared {relative(new Date(f.added).toISOString())}
                  </span>
                </span>
                <button
                  type="button"
                  className="ghost icon-only"
                  aria-label={`Remove ${f.name || 'the shared file'}`}
                  title="Remove"
                  disabled={busy !== null}
                  onClick={() => void discard([f.id])}
                >
                  <Icon name="close" size={18} />
                </button>
              </li>
            ))}
          </ul>
          <ActionBar
            start={
              <ConfirmButton
                label="Discard all…"
                confirm="Discard"
                disabled={busy !== null}
                title={`Discard ${count(waiting.length, 'shared file')}?`}
                onConfirm={() => discard(waiting.map((f) => f.id))}
              >
                They go from this browser. The app you shared them from still has them.
              </ConfirmButton>
            }
          >
            <button type="button" className="primary" aria-busy={busy !== null} disabled={busy !== null} onClick={() => void add(waiting)}>
              {busy ? `Adding ${busy}` : 'Add to the inbox'}
            </button>
          </ActionBar>
        </section>
      )}
      {outcomes.length > 0 && waiting.length === 0 && (
        <ActionBar>
          <Link to="/inbox" className="button primary">
            Open the inbox
          </Link>
        </ActionBar>
      )}
    </>
  )
}

/** What came into the inbox, with chiro's suggestion, and what did not, with why. */
function Outcomes({ outcomes }: { outcomes: Outcome[] }) {
  const inbox = outcomes.filter((o) => o.captured).length
  return (
    <section className="panel" aria-labelledby="shared-added">
      <h2 id="shared-added">{inbox > 0 ? `Added to the inbox (${inbox})` : 'Not added'}</h2>
      <ul className="shared-list">
        {outcomes.map((o, i) => (
          <li key={`${o.key}-${i}`} className="shared-item">
            <span className={`shared-mark ${o.captured ? 'ok' : 'bad'}`}>
              <Icon name={o.captured ? 'check' : 'alert'} size={18} />
            </span>
            <span className="shared-text">
              <span className="doc-title">{o.captured?.name ?? o.name}</span>
              {o.captured ? (
                <span className="doc-meta">
                  {o.captured.folder ? (
                    <>
                      chiro suggests <FolderName path={o.captured.folder} tab />
                    </>
                  ) : (
                    'No suggested folder: pick one in the inbox.'
                  )}
                </span>
              ) : (
                <span className="doc-meta shared-error">
                  {o.error}
                  {o.waits ? ' It still waits here.' : ''}
                </span>
              )}
              {o.captured?.notes?.map((note) => (
                <span key={note} className="doc-meta">
                  {note}
                </span>
              ))}
            </span>
            {o.captured?.id && (
              <Link to={`/inbox?item=${encodeURIComponent(o.captured.id)}`} className="button small">
                Open
              </Link>
            )}
          </li>
        ))}
      </ul>
    </section>
  )
}

/** A picture of a shared image, from this browser's copy; the file's kind for a PDF or a picture it cannot draw. */
function Thumb({ file }: { file: SharedFile }) {
  const image = file.type.startsWith('image/')
  const [broken, setBroken] = useState(false)
  const img = useRef<HTMLImageElement>(null)
  // The picture's address lives as long as the picture: made here, given up when it goes.
  useEffect(() => {
    const element = img.current
    if (!element) return
    const url = URL.createObjectURL(file.file)
    element.src = url
    return () => {
      element.removeAttribute('src')
      URL.revokeObjectURL(url)
    }
  }, [file])
  return (
    <span className="thumb shared-thumb" aria-hidden="true">
      {image && !broken ? (
        <img ref={img} alt="" onError={() => setBroken(true)} />
      ) : (
        <Icon name={image ? 'image' : file.type === 'application/pdf' ? 'file' : 'fileText'} size={22} />
      )}
    </span>
  )
}
