import { useRef, useState } from 'react'
import { api, message } from '../api.ts'
import { bytes, clearable, count, fileKind, folderName, isQuarantined, tierName } from '../format.ts'
import { useLoad, useMedia } from '../hooks.ts'
import { NotAnAttackChecklist, NotAnAttackPanel, PlanCard } from '../planview.tsx'
import { SuggestInput, TagInput } from '../combobox.tsx'
import { FolderPicker, type FolderHint } from '../folderpicker.tsx'
import { QuarantineBanner } from '../quarantine.tsx'
import { navigate, useLocation } from '../router.ts'
import type { DocDetail, Done, FileAnswer, FolderNode, InboxAnswer, InboxDoc, PlanView, Suggestion, Vocabulary } from '../types.ts'
import { ActionBar, ConfirmButton, Empty, ErrorBox, FolderName, Link, Loading, Menu, Notice, PageHeader, QuarantineBadge } from '../ui.tsx'
import { Icon } from '../icons.tsx'
import { PdfView } from '../pdfview.tsx'
import { findNode } from '../vault.ts'
import { SHARE_PATH, countShared } from '../shared.ts'

/** The inbox: chiro's suggestion for each new document; file one, or accept them all. */
export default function Inbox() {
  const inbox = useLoad(() => api.get<InboxAnswer>('/api/inbox'), [])
  // The forms' suggestions: the folders and what filed documents say.
  const tree = useLoad(() => api.get<FolderNode>('/api/tree'), [])
  const vocabulary = useLoad(() => api.get<Vocabulary>('/api/vocabulary'), [])
  // The document a link opened (`?item=`, from the page of shared files too), until another is picked.
  const [selected, setSelected] = useState<string | null>(() => new URLSearchParams(window.location.search).get('item'))
  // Files shared from another app that still wait in this browser for the owner to add them.
  const shared = useLoad(() => countShared(), [])
  const [review, setReview] = useState<PlanView | null>(null)
  const [notice, setNotice] = useState<string | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)
  /** The document just moved to the trash from here, for its undo. */
  const [trashed, setTrashed] = useState<{ id: string; name: string } | null>(null)

  // Quarantine first among what to look at: `?show=quarantine` lists only those.
  const { query: params } = useLocation()
  const onlyQuarantine = params.get('show') === 'quarantine'
  // Who brought them: `?from=client:<id>`, `mirror:<name>`, or `you` for the owner's own.
  const from = params.get('from')
  const all = inbox.data?.documents ?? []
  const quarantined = all.filter((d) => isQuarantined(d.doc)).length
  const origins = originsOf(all)
  const docs = all.filter(
    (d) => (!onlyQuarantine || quarantined === 0 || isQuarantined(d.doc)) && (!from || origins.length === 0 || originOf(d) === from),
  )
  const current = docs.find((d) => d.doc.id === selected) ?? docs.find((d) => d.adopted) ?? null
  // On a phone the list and the open document take turns. The address names the open one, so
  // Back (the gesture too) returns to the list; on a wide screen they stand side by side.
  const narrow = useMedia('(max-width: 900px)')
  // On a phone the header keeps two buttons beside the title; the rest go into More.
  const phone = useMedia('(max-width: 640px)')
  const listUrl = inboxUrl(onlyQuarantine, from)
  const itemUrl = (id: string) => inboxUrl(onlyQuarantine, from, id)
  const opened = params.get('item')
  const shown = narrow ? (opened ? (docs.find((d) => d.doc.id === opened) ?? null) : null) : current
  const single = narrow && shown !== null

  /** Opens [id], or the list for null; on a phone it is a step Back undoes. */
  function pick(id: string | null, replace = false) {
    if (!narrow) setSelected(id)
    else navigate(id ? itemUrl(id) : listUrl, { replace: replace || !id })
  }

  /** After filing or trashing on a phone: the next document waiting, else the list. */
  function next(done: InboxDoc) {
    if (!narrow) return setSelected(null)
    const i = docs.indexOf(done)
    const after = [...docs.slice(i + 1), ...docs.slice(0, Math.max(i, 0))].find((d) => d.adopted && d.doc.id)
    pick(after?.doc.id ?? null, true)
  }
  const withFolder = all.filter((d) => d.suggestion?.folder).length
  // Flagged so that "Not an attack" clears it, to answer for several at once.
  const suspects = all.filter((d) => d.doc.id && clearable(d.doc.flags).length > 0)
  const [clearing, setClearing] = useState(false)

  async function notAnAttackAll(ids: string[]) {
    setBusy(true)
    setError(null)
    try {
      const done = await api.post<Done>('/api/not-an-attack', { docs: ids })
      setNotice(done.message ?? 'Cleared.')
      setClearing(false)
    } catch (e) {
      setError(message(e))
    } finally {
      setBusy(false)
      inbox.reload()
    }
  }

  /**
   * A scan nobody wants: to the trash, as the document page does it (a plan by `user`), applied at
   * once when chiro sees no risk in it; a held document's plan is shown first. The trash keeps it
   * until its retention ends, and Undo here brings it back.
   */
  async function trash(item: InboxDoc) {
    const id = item.doc.id
    if (!id) return
    setBusy(true)
    setError(null)
    setNotice(null)
    try {
      const plan = await api.post<PlanView>(`/api/documents/${id}/trash`)
      if (plan.risks.length > 0) {
        setReview(plan)
        return
      }
      await api.post(`/api/plans/${plan.id}/apply`)
      setTrashed({ id, name: item.doc.fileName })
      next(item)
      inbox.reload()
    } catch (e) {
      setError(message(e))
    } finally {
      setBusy(false)
    }
  }

  async function undoTrash() {
    if (!trashed) return
    setBusy(true)
    setError(null)
    try {
      const plan = await api.post<PlanView>(`/api/documents/${trashed.id}/restore`)
      await api.post(`/api/plans/${plan.id}/apply`)
      setNotice(`${trashed.name} is back in the inbox.`)
      pick(trashed.id, true)
      setTrashed(null)
      inbox.reload()
    } catch (e) {
      setError(message(e))
    } finally {
      setBusy(false)
    }
  }

  // Your decision that it is no attack; the flags it can clear come out and stay out.
  async function notAnAttack(item: InboxDoc) {
    setBusy(true)
    setError(null)
    try {
      const done = await api.post<Done>(`/api/documents/${item.doc.id}/not-an-attack`, {})
      setNotice(done.message ?? 'Cleared.')
      inbox.reload()
    } catch (e) {
      setError(message(e))
    } finally {
      setBusy(false)
    }
  }

  async function acceptAll() {
    setBusy(true)
    setError(null)
    try {
      const { plan } = await api.post<{ plan?: PlanView | null }>('/api/inbox/accept-all')
      if (plan) setReview(plan)
      else setNotice('No document has a suggested folder; file them one by one.')
    } catch (e) {
      // The server names each document whose filing it refused.
      setError(`Nothing was filed. ${message(e)}`)
    } finally {
      setBusy(false)
    }
  }

  async function intake() {
    setBusy(true)
    setError(null)
    try {
      const done = await api.post<{ message?: string }>('/api/inbox/intake')
      setNotice(done.message ?? 'Done.')
      inbox.reload()
    } catch (e) {
      setError(message(e))
    } finally {
      setBusy(false)
    }
  }

  return (
    <>
      {single && (
        <nav className="inbox-back" aria-label="Inbox">
          <button type="button" className="link" onClick={() => (window.history.length > 1 ? window.history.back() : pick(null))}>
            <Icon name="chevronLeft" size={18} />
            Inbox ({docs.length})
          </button>
          <span className="muted">
            {docs.indexOf(shown) + 1} of {docs.length}
          </span>
        </nav>
      )}
      <PageHeader
        title={`Inbox${all.length ? ` (${all.length})` : ''}`}
        description="New files wait here until you file them; chiro suggests where each belongs."
        hidden={single}
      >
        <Capture
          onDone={(msg, id) => {
            setNotice(msg)
            if (id) pick(id)
            inbox.reload()
          }}
          onError={setError}
        />
        {phone ? (
          <Menu title="More for the inbox" className="ghost icon-only" label={<Icon name="more" size={20} />}>
            {docs.some((d) => !d.adopted) && (
              <button type="button" className="menu-item" disabled={busy} onClick={() => void intake()}>
                Read new files now
              </button>
            )}
            <button type="button" className="menu-item" disabled={busy || withFolder === 0} onClick={() => void acceptAll()}>
              Accept all suggestions{withFolder ? ` (${withFolder})` : ''}…
            </button>
          </Menu>
        ) : (
          <>
            {docs.some((d) => !d.adopted) && (
              <button type="button" disabled={busy} onClick={() => void intake()}>
                <Icon name="history" size={16} />
                Read new files now
              </button>
            )}
            <button type="button" disabled={busy || withFolder === 0} onClick={() => void acceptAll()}>
              <Icon name="check" size={16} />
              Accept all suggestions
              {withFolder ? ` (${withFolder})` : ''}…
            </button>
          </>
        )}
      </PageHeader>
      {error && <ErrorBox error={error} />}
      {notice && <Notice kind="ok">{notice}</Notice>}
      {!single && (shared.data ?? 0) > 0 && (
        <Notice>
          <span>
            {count(shared.data!, 'shared file waits', 'shared files wait')} in this browser.{' '}
            <Link to={SHARE_PATH}>{shared.data === 1 ? 'Add it to the inbox' : 'Add them to the inbox'}</Link>
          </span>
        </Notice>
      )}
      {trashed && (
        <Notice kind="ok">
          <span className="undo-line">
            <Icon name="trash" size={16} />
            Moved {trashed.name} to the trash.
            <button type="button" className="small" disabled={busy} onClick={() => void undoTrash()}>
              Undo
            </button>
          </span>
        </Notice>
      )}
      {review && (
        <PlanCard
          plan={review}
          compact
          onDone={(outcome, msg) => {
            setReview(null)
            setNotice(outcome === 'applied' ? (msg ?? 'Applied.') : 'Plan rejected; nothing changed.')
            inbox.reload()
          }}
        />
      )}
      {clearing && suspects.length > 0 && (
        <NotAnAttackChecklist
          files={suspects.map((d) => ({
            key: d.doc.id!,
            title: d.suggestion?.title ?? d.doc.title,
            detail: d.doc.fileName,
            others: d.doc.flags,
          }))}
          busy={busy}
          onConfirm={(ids) => void notAnAttackAll(ids)}
          onCancel={() => setClearing(false)}
        />
      )}
      {inbox.error && <ErrorBox error={inbox.error} onRetry={inbox.reload} />}
      {!inbox.data && !inbox.error && <Loading />}
      {inbox.data && docs.length === 0 && (
        <Empty icon="inbox">The inbox is empty. New files in the inbox share, a mirror’s inbox or an import land here.</Empty>
      )}
      {docs.length > 0 && (
        <div className="inbox">
          <div className="inbox-side" hidden={single}>
            {quarantined > 0 && (
              <div className="segmented inbox-filter" role="group" aria-label="Show">
                <button className={onlyQuarantine ? '' : 'active'} aria-pressed={!onlyQuarantine} onClick={() => navigate(inboxUrl(false, from), { replace: true })}>
                  All <span className="chip-count">{all.length}</span>
                </button>
                <button
                  className={`quarantine-filter${onlyQuarantine ? ' active' : ''}`}
                  aria-pressed={onlyQuarantine}
                  onClick={() => navigate(inboxUrl(true, from), { replace: true })}
                >
                  <Icon name="quarantine" size={14} />
                  Quarantine <span className="chip-count">{quarantined}</span>
                </button>
              </div>
            )}
            {origins.length > 0 && (
              <label className="inbox-from">
                From
                <select value={from ?? ''} onChange={(e) => navigate(inboxUrl(onlyQuarantine, e.target.value || null), { replace: true })}>
                  <option value="">Everyone ({all.length})</option>
                  {origins.map((o) => (
                    <option key={o.key} value={o.key}>
                      {o.name} ({o.count})
                    </option>
                  ))}
                </select>
              </label>
            )}
            {suspects.length > 1 && (
              <button type="button" className="inbox-naa" aria-expanded={clearing} disabled={busy} onClick={() => setClearing(!clearing)}>
                Not an attack… ({suspects.length} flagged)
              </button>
            )}
            <ul className="inbox-list" aria-label="Documents in the inbox">
              {docs.map((d) => (
                <li key={d.doc.id ?? d.doc.path}>
                  <button
                    className={`inbox-item ${shown?.doc.id === d.doc.id && d.doc.id ? 'selected' : ''}${isQuarantined(d.doc) ? ' quarantined' : ''}`}
                    disabled={!d.adopted}
                    onClick={() => pick(d.doc.id)}
                  >
                    <Icon name={fileKind(d.doc).icon} className="inbox-kind" />
                    <span className="inbox-text">
                      <span className="doc-title">{d.suggestion?.title ?? d.doc.title}</span>
                      <span className="doc-meta">{d.doc.fileName}</span>
                      {d.addedBy && <span className="doc-meta inbox-origin">added by {d.addedBy}</span>}
                      {isQuarantined(d.doc) ? (
                        <span className="doc-meta">
                          <QuarantineBadge flags={d.doc.flags} />
                        </span>
                      ) : (
                        <span className="doc-meta inbox-folder">
                          {!d.adopted ? (
                            'new: chiro reads it in a moment'
                          ) : d.suggestion?.folder ? (
                            <FolderName path={d.suggestion.folder} tab />
                          ) : (
                            'no suggested folder'
                          )}
                        </span>
                      )}
                    </span>
                  </button>
                </li>
              ))}
            </ul>
          </div>
          {shown && (
            <FileForm
              key={shown.doc.id}
              item={shown}
              folders={inbox.data?.folders ?? []}
              categories={inbox.data?.categories ?? []}
              tiers={inbox.data?.tiers ?? []}
              tree={tree.data ?? null}
              vocabulary={vocabulary.data ?? null}
              busy={busy}
              onTrash={() => void trash(shown)}
              onNotAnAttack={() => void notAnAttack(shown)}
              onFiled={(msg) => {
                setTrashed(null)
                setNotice(msg)
                next(shown)
                inbox.reload()
                tree.reload()
                vocabulary.reload()
              }}
              onReview={setReview}
            />
          )}
        </div>
      )}
    </>
  )
}

/** The inbox's address with its filters and the open document. */
function inboxUrl(quarantine: boolean, from: string | null, item?: string): string {
  const q = new URLSearchParams()
  if (quarantine) q.set('show', 'quarantine')
  if (from) q.set('from', from)
  if (item) q.set('item', item)
  const query = q.toString()
  return query ? `/inbox?${query}` : '/inbox'
}

/** Who brought a document in, as the filter names it: its client's or mirror's source, or `you`. */
function originOf(d: InboxDoc): string {
  return d.addedBy && d.source ? d.source : 'you'
}

/** The filter's choices: each client and mirror with documents waiting, then yours; none when all are yours. */
function originsOf(docs: InboxDoc[]): { key: string; name: string; count: number }[] {
  const byKey = new Map<string, { key: string; name: string; count: number }>()
  for (const d of docs) {
    const key = originOf(d)
    const entry = byKey.get(key) ?? { key, name: key === 'you' ? 'You' : (d.addedBy ?? key), count: 0 }
    entry.count++
    byKey.set(key, entry)
  }
  const others = [...byKey.values()].filter((o) => o.key !== 'you').sort((a, b) => a.name.localeCompare(b.name))
  if (others.length === 0) return []
  const yours = byKey.get('you')
  return yours ? [...others, yours] : others
}

function FileForm({
  item,
  folders,
  categories,
  tiers,
  tree,
  vocabulary,
  busy: pageBusy,
  onTrash,
  onNotAnAttack,
  onFiled,
  onReview,
}: {
  item: InboxDoc
  folders: string[]
  categories: string[]
  tiers: string[]
  tree: FolderNode | null
  vocabulary: Vocabulary | null
  busy: boolean
  onTrash: () => void
  onNotAnAttack: () => void
  onFiled: (message: string) => void
  onReview: (plan: PlanView) => void
}) {
  const s = item.suggestion
  const [folder, setFolder] = useState(s?.folder ?? '')
  const [title, setTitle] = useState(s?.title ?? item.doc.title)
  const [date, setDate] = useState(() => s?.date ?? item.doc.date ?? new Date().toISOString().slice(0, 10))
  const [correspondent, setCorrespondent] = useState(s?.correspondent ?? '')
  const [type, setType] = useState(s?.type ?? '')
  const [tags, setTags] = useState<string[]>(s?.tags ?? [])
  const [tier, setTier] = useState('')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  /** "Not an attack" asked, and waiting for your answer. */
  const [clearing, setClearing] = useState(false)
  const id = item.doc.id!
  // What the checks found, for the quarantine banner: only a flagged document asks.
  const flagged = isQuarantined(item.doc)
  // Loaded again when its flags change: after "Not an attack" a file with JavaScript stays in quarantine, without the why.
  const detail = useLoad(
    () => (flagged ? api.get<DocDetail>(`/api/documents/${id}`) : Promise.resolve(null)),
    [id, flagged, item.doc.flags.join(' ')],
  )
  const isNew = folder.trim() !== '' && !folders.includes(folder.trim().replace(/\/+$/, ''))
  // Folders to offer before anything is typed: chiro's suggestion, the correspondent's usual one.
  const usual = vocabulary?.correspondents.find((t) => t.value === correspondent.trim())?.folder
  const hints: FolderHint[] = [
    ...(s?.folder ? [{ path: s.folder, why: s.by ? `suggested by ${s.by}` : 'suggested' }] : []),
    ...(usual ? [{ path: usual, why: `usual for ${correspondent.trim()}` }] : []),
  ]
  const category = folder.split('/').slice(0, 2).join('/')
  const area = folder.split('/')[0]
  // A new category comes with a new ID in an area there is; the server checks the numbers.
  const newCategory = isNew && !categories.includes(category)
  const badCategory = newCategory && (!tree?.children.some((a) => a.path === area) || folder.split('/').length !== 3)
  // What the new folder gets without a tier of its own, and whether a folder above sets it: then a
  // tier here can only be stricter, as in the folder settings.
  const above = tree ? [findNode(tree, area), findNode(tree, category)] : []
  const inherited = above[1]?.tier ?? above[0]?.tier ?? null
  const setAbove = above.some((n) => n?.ownTier)
  const noEffect = (t: string) => setAbove && inherited !== null && tiers.indexOf(t) < tiers.indexOf(inherited)

  async function file() {
    setBusy(true)
    setError(null)
    try {
      const answer = await api.post<FileAnswer>(`/api/inbox/${id}/file`, {
        folder: folder.trim(),
        title: title.trim(),
        date,
        correspondent: correspondent.trim() || null,
        type: type.trim() || null,
        tags,
        folderTier: isNew && tier ? tier : null,
      })
      if (answer.applied) onFiled(answer.message ?? `Filed ${title}.`)
      else onReview(answer.plan)
    } catch (e) {
      setError(message(e))
    } finally {
      setBusy(false)
    }
  }

  return (
    <section className="file-form">
      <QuarantineBanner
        flags={item.doc.flags}
        zone="inbox"
        pdf={detail.data?.pdf}
        injection={detail.data?.injection}
        actions={
          <>
            {clearable(item.doc.flags).length > 0 && (
              <button type="button" disabled={busy || pageBusy} aria-expanded={clearing} onClick={() => setClearing(!clearing)}>
                Not an attack…
              </button>
            )}
            <ConfirmButton label="Move to trash" title="Move it to the trash?" confirm="Move to trash" danger={false} disabled={busy || pageBusy} onConfirm={onTrash}>
              <p>It stays in the trash until its days run out; you can restore it until then.</p>
            </ConfirmButton>
            {clearing && clearable(item.doc.flags).length > 0 && (
              <NotAnAttackPanel
                files={1}
                others={item.doc.flags}
                busy={busy || pageBusy}
                onConfirm={onNotAnAttack}
                onCancel={() => setClearing(false)}
              />
            )}
          </>
        }
      />
      <div className="file-preview">
        {item.doc.fileName.toLowerCase().endsWith('.pdf') ? (
          <PdfView id={id} title={item.doc.fileName} small />
        ) : /\.(png|jpe?g|gif|webp)$/i.test(item.doc.fileName) ? (
          <div className="image-frame">
            <img src={`/api/documents/${id}/file`} alt={item.doc.fileName} />
          </div>
        ) : (
          <Notice>
            <Link to={`/documents/${id}`}>Open {item.doc.fileName}</Link>
          </Notice>
        )}
        <p className="muted">
          {item.doc.fileName} {item.size ? `· ${bytes(item.size)}` : ''} {item.pages ? `· ${item.pages} page${item.pages === 1 ? '' : 's'}` : ''}
          {item.ocr === true && ' · OCR text added'}
          {s?.by && ` · suggested by ${s.by}`} · <Link to={`/documents/${id}`}>details</Link>
        </p>
      </div>
      <form
        className="file-form-body"
        onSubmit={(e) => {
          e.preventDefault()
          void file()
        }}
      >
        <div className="form-grid">
          <div className="field wide">
            <label htmlFor="file-folder">Folder</label>
            <FolderPicker id="file-folder" value={folder} onChange={setFolder} tree={tree} hints={hints} required newCategories />
            {isNew && newCategory && !badCategory && (
              <p className="setting-help">
                {`Makes the category ${folderName(category)} too, in ${folderName(area)}.`}
              </p>
            )}
            {isNew && !badCategory && (
              <div className="new-folder-tier">
                <label htmlFor="file-new-tier">Tier of the new folder</label>
                <select id="file-new-tier" value={tier} onChange={(e) => setTier(e.target.value)}>
                  <option value="">{inherited ? `Inherited: ${tierName(inherited)}` : 'Inherited'}</option>
                  {tiers.map((t) => (
                    <option key={t} value={t} disabled={noEffect(t)}>
                      {tierName(t)}
                      {noEffect(t) && ' (no effect here)'}
                    </option>
                  ))}
                </select>
                {setAbove && (
                  <span className="setting-help">
                    {`${folderName(newCategory ? area : category)} gives it ${tierName(inherited ?? '')}; a tier here can only be stricter.`}
                  </span>
                )}
              </div>
            )}
          </div>
          {isNew && badCategory && (
            <div className="wide">
              <Notice kind="warn">
                “{area}” is not an area of the vault. A new folder goes in an existing area: “AREA/CATEGORY/NN.NN
                Name”, its category new or not.
              </Notice>
            </div>
          )}
          <div className="field wide">
            <label htmlFor="file-title">Title</label>
            <input id="file-title" value={title} onChange={(e) => setTitle(e.target.value)} required />
            <FieldSource s={s} field="title" value={title} onUse={setTitle} />
          </div>
          <label>
            Date
            <input type="date" value={date} onChange={(e) => setDate(e.target.value)} required />
          </label>
          <div className="field">
            <label htmlFor="file-correspondent">Correspondent</label>
            <SuggestInput
              id="file-correspondent"
              value={correspondent}
              onChange={setCorrespondent}
              terms={vocabulary?.correspondents ?? []}
              hint={(t) => t.folder && <span className="term-hint">{t.folder.split('/').pop()}</span>}
            />
            <FieldSource s={s} field="correspondent" value={correspondent} onUse={setCorrespondent} />
          </div>
          <div className="field">
            <label htmlFor="file-type">Type</label>
            <SuggestInput id="file-type" value={type} onChange={setType} terms={vocabulary?.types ?? []} placeholder="invoice" />
            <FieldSource s={s} field="type" value={type} onUse={setType} />
          </div>
          <div className="field wide">
            <label htmlFor="file-tags">Tags</label>
            <TagInput id="file-tags" tags={tags} onChange={setTags} terms={vocabulary?.tags ?? []} placeholder="finance/bank" />
            {s?.classifier && s.classifier.tags.length > 0 && (
              <p className="field-source">
                {`The classifier added ${s.classifier.tags.join(', ')}${s.tags.length > s.classifier.tags.length ? '; the others are the rules’' : ''}.`}
              </p>
            )}
          </div>
          {error && (
            <div className="wide">
              <ErrorBox error={error} />
            </div>
          )}
          <p className="muted wide">
            Moves it to the folder as “{date} {correspondent ? `${correspondent} - ` : ''}
            {title}”. Undo it under <Link to="/plans?tab=applied">Plans, Applied</Link>.
          </p>
        </div>
        {/* Outside the grid: a grid item sticks only inside its own row. */}
        <ActionBar
          sticky
          start={
            <ConfirmButton label="Move to trash" title="Move it to the trash?" confirm="Move to trash" danger={false} disabled={busy || pageBusy} onConfirm={onTrash}>
              <p>It stays in the trash until its days run out; you can restore it until then.</p>
            </ConfirmButton>
          }
        >
          <button className="primary" type="submit" aria-busy={busy} disabled={busy || badCategory || folder.trim() === ''}>
            {busy ? 'Filing…' : 'File it'}
          </button>
        </ActionBar>
      </form>
    </section>
  )
}

/**
 * Capture: a photo from the phone's camera, or files from
 * this device, into the inbox, where chiro suggests a place as for a scan.
 */
function Capture({ onDone, onError }: { onDone: (message: string, id?: string | null) => void; onError: (e: string | null) => void }) {
  const camera = useRef<HTMLInputElement>(null)
  const files = useRef<HTMLInputElement>(null)
  const [busy, setBusy] = useState<string | null>(null)

  async function upload(list: FileList | null) {
    if (!list || list.length === 0) return
    onError(null)
    const done: string[] = []
    let last: string | null | undefined
    for (const [i, file] of Array.from(list).entries()) {
      setBusy(`${i + 1}/${list.length}: ${file.name}`)
      try {
        const answer = await api.post<{ id?: string | null; message: string }>(
          `/api/inbox/upload?name=${encodeURIComponent(file.name || 'photo.jpg')}`,
          file,
        )
        done.push(answer.message)
        last = answer.id
      } catch (e) {
        onError(`${file.name}: ${message(e)}`)
      }
    }
    setBusy(null)
    if (camera.current) camera.current.value = ''
    if (files.current) files.current.value = ''
    if (done.length > 0) onDone(done.join(' '), last)
  }

  return (
    <>
      <button onClick={() => camera.current?.click()} disabled={busy !== null}>
        <Icon name="camera" size={16} />
        <span className="wide-only">Take a photo</span>
        <span className="narrow-only">Photo</span>
      </button>
      <button onClick={() => files.current?.click()} disabled={busy !== null}>
        <Icon name="plus" size={16} />
        {busy ? `Uploading ${busy}` : 'Add files'}
      </button>
      <input ref={camera} type="file" accept="image/*" capture="environment" hidden onChange={(e) => void upload(e.target.files)} />
      <input
        ref={files}
        type="file"
        multiple
        accept="application/pdf,image/*,.txt,.md"
        hidden
        onChange={(e) => void upload(e.target.files)}
      />
    </>
  )
}

/**
 * Where a suggested field came from, once the cloud classifier answered it: “From the classifier;
 * the rules said contract”, or the rules’ value kept beside the classifier’s, with a button that
 * takes the other one. Nothing for a suggestion the rules made alone.
 */
function FieldSource({
  s,
  field,
  value,
  onUse,
}: {
  s?: Suggestion | null
  field: 'type' | 'title' | 'correspondent'
  value: string
  onUse: (value: string) => void
}) {
  const said = s?.classifier?.[field]
  if (!s || !said) return null
  const use = (other: string) =>
    value.trim() !== other && (
      <>
        {' '}
        <button type="button" className="link" onClick={() => onUse(other)}>
          Use “{other}”
        </button>
      </>
    )
  if (s[field] === said) {
    const rules = s.rules?.[field]
    return (
      <p className="field-source">
        From the classifier{rules ? `; the rules said “${rules}”.` : '.'}
        {rules && use(rules)}
      </p>
    )
  }
  return (
    <p className="field-source">
      {field === 'type'
        ? `The rules’: the classifier’s “${said}” would get a looser tier or a shorter hold from your policies.`
        : `The rules’; the classifier said “${said}”.`}
      {use(said)}
    </p>
  )
}
