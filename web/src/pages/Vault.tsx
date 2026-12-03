import { useEffect, useRef, useState, type ReactNode } from 'react'
import { api, message, query } from '../api.ts'
import { askAbout } from '../ask.ts'
import { FacetStrip } from '../facets.tsx'
import { Flight } from '../flight.ts'
import { NewFolderForm, RenameFolderForm } from '../folderforms.tsx'
import { FolderSettingsForm } from '../folders.tsx'
import { FolderSheet, FolderTree } from '../foldertree.tsx'
import { FOLDER_PROCESSING, areaOf, count, splitFolderName } from '../format.ts'
import { useLoad, useMedia, useRemembered } from '../hooks.ts'
import { Icon } from '../icons.tsx'
import { PlanCard } from '../planview.tsx'
import { navigate, useLocation } from '../router.ts'
import { DocTiles } from '../thumbs.tsx'
import type { DocSummary, FolderNode, PlanView, SearchAnswer } from '../types.ts'
import { AreaTab, DocListHead, DocRow, Empty, ErrorBox, FolderName, Link, Loading, Menu, Notice, TierBadge } from '../ui.tsx'
import {
  ancestors,
  byFolder,
  childLevel,
  FILTERS,
  filtered,
  findNode,
  idGaps,
  jdLevel,
  LEVEL_NAMES,
  newestFirst,
  parentOf,
  readParams,
  sortOf,
  vaultUrl,
  type Filter,
  type Sort,
  type VaultParams,
} from '../vault.ts'

/** How the Vault shows folders and documents: rows, or tiles with each document's first page. */
type View = 'list' | 'tiles'
const VIEWS: readonly View[] = ['list', 'tiles']

/**
 * Search and folders in one view. The open folder scopes the search; the search shows
 * in the tree where its hits lie. Without a query a folder lists everything below it.
 */
export default function Vault() {
  const { query: search } = useLocation()
  const p = readParams(search)
  const searching = p.q.trim() !== '' || filtered(p)
  const [sheet, setSheet] = useState(false)
  // On a phone the facets wait behind a button; the list comes first.
  const narrow = useMedia('(max-width: 900px)')
  const [facetsOpen, setFacetsOpen] = useState(false)
  const [view, setView] = useRemembered<View>('chiro.vault.view', 'list', VIEWS)

  const tree = useLoad(() => api.get<FolderNode>('/api/tree'), [])
  const listKey = [p.q.trim(), p.folder, ...FILTERS.map((f) => p[f])]
  const result = useLoad(
    () =>
      api.get<SearchAnswer>(
        `/api/search${query({ q: p.q.trim(), folder: p.folder, tier: p.tier, type: p.type, tag: p.tag, from: p.from, to: p.to, quarantine: p.quarantine, facets: 'true', limit: 100 })}`,
      ),
    listKey,
  )
  const atRoot = p.folder === '' && !searching
  const recent = useLoad(() => (atRoot ? api.get<DocSummary[]>('/api/recent?limit=10') : Promise.resolve(null)), [atRoot])

  const node = tree.data ? findNode(tree.data, p.folder) : null
  const facets = result.data?.facets ?? null
  // The last answer stays while the next one loads.
  const current = result.data
  const hits = searching && facets ? facets.folders : null
  const scopeName = p.folder ? splitFolderName(p.folder.split('/').pop() ?? '').label : 'the whole vault'

  function go(change: Partial<VaultParams>, replace = false) {
    navigate(vaultUrl({ ...p, ...change }), { replace })
  }

  const treeProps = {
    root: tree.data!,
    selected: p.folder,
    hits,
    linkFor: (path: string) => vaultUrl({ ...p, folder: path }),
  }

  return (
    <div className="vault">
      <nav className="vault-tree" aria-label="Folders">
        {tree.data ? <FolderTree {...treeProps} /> : !tree.error && <Loading />}
      </nav>
      <div className="vault-col">
        <VaultHeader
          p={p}
          node={node}
          root={tree.data ?? null}
          view={<ViewSwitch view={view} set={setView} />}
          onChanged={() => {
            tree.reload()
            result.reload()
          }}
        />
        <SearchBar p={p} scopeName={scopeName} go={go} />
        <div className="scope-row">
          <button className="chip folder-button" onClick={() => setSheet(true)} aria-haspopup="dialog">
            <Icon name={p.folder ? 'folder' : 'vault'} size={15} />
            {p.folder ? <FolderName path={p.folder} /> : 'Whole vault'}
            <Icon name="chevronDown" size={14} />
          </button>
          {facets && facets.total > 0 && (
            <button
              className={`chip${facetsOpen ? ' on' : ''}`}
              aria-expanded={facetsOpen}
              aria-controls="vault-facets"
              onClick={() => setFacetsOpen(!facetsOpen)}
            >
              <Icon name="calendar" size={14} />
              When, type, tier
            </button>
          )}
        </div>
        {tree.error && <ErrorBox error={tree.error} onRetry={tree.reload} />}
        {tree.data && p.folder && !node && (
          <Notice kind="warn">
            There is no folder {p.folder}. <Link to={vaultUrl({ ...p, folder: '' })}>Search the whole vault</Link>.
          </Notice>
        )}
          <section className="vault-main" aria-live="polite" aria-busy={result.loading}>
            {result.error && <ErrorBox error={result.error} onRetry={result.reload} />}
            {current?.warning && <Notice kind="warn">{current.warning}</Notice>}
            {!searching && node && node.children.length > 0 && <Folders nodes={node.children} p={p} view={view} />}
            {facets && facets.total > 0 && (!narrow || facetsOpen) && (
              <FacetStrip facets={facets} p={p} set={(change: Partial<Record<Filter, string>>) => go(change)} />
            )}
            {searching ? (
              <Results p={p} answer={current} loading={result.loading} go={go} view={view} />
            ) : p.folder ? (
              <Below p={p} answer={current} loading={result.loading} view={view} />
            ) : (
              <>
                {recent.data && recent.data.length > 0 && (
                  <>
                    <h2 className="section-title">Filed lately</h2>
                    <DocList docs={recent.data} sort="relevance" view={view} />
                  </>
                )}
              </>
            )}
          </section>
      </div>
      {sheet && tree.data && (
        <FolderSheet
          {...treeProps}
          label={p.q.trim() ? `Where “${p.q.trim()}” is` : 'Folders'}
          onClose={() => setSheet(false)}
        />
      )}
    </div>
  )
}

/** The way down, the open folder's number and name, its tier and settings. */
function VaultHeader({
  p,
  node,
  root,
  view,
  onChanged,
}: {
  p: VaultParams
  node: FolderNode | null
  root: FolderNode | null
  view: ReactNode
  onChanged: () => void
}) {
  const [settings, setSettings] = useState<string | null>(null)
  const open = settings === p.folder && p.folder !== ''
  const up = ancestors(p.folder)
  const { number, label } = splitFolderName(p.folder.split('/').pop() ?? '')
  // Making, renaming and deleting a folder are plans, shown here before they are
  // applied, one request at a time.
  const level = jdLevel(node)
  const child = childLevel(node)
  /** Free ID numbers below the highest in a category: Close number gaps… renumbers them away. */
  const gaps = idGaps(node)
  /** The form open for this folder: a new folder in it, or its new name. */
  const [form, setForm] = useState<{ kind: 'create' | 'rename'; folder: string } | null>(null)
  const formOpen = form && form.folder === p.folder ? form.kind : null
  const [busy, setBusy] = useState(false)
  const [flight] = useState(() => new Flight(setBusy))
  /** The plan and the refusal belong to the folder they were asked for; another folder shows neither. */
  const [plan, setPlan] = useState<{ folder: string; plan: PlanView } | null>(null)
  const [error, setError] = useState<{ folder: string; text: string } | null>(null)
  /** What the last delete did, shown in the folder it leaves you in. */
  const [done, setDone] = useState<{ folder: string; text: ReactNode } | null>(null)
  const [shown, setShown] = useState(0)
  const planBox = useRef<HTMLDivElement>(null)

  useEffect(() => {
    const box = planBox.current
    if (shown === 0 || !box) return
    const still = window.matchMedia('(prefers-reduced-motion: reduce)').matches
    box.scrollIntoView({ behavior: still ? 'auto' : 'smooth', block: 'nearest' })
    box.focus({ preventScroll: true })
  }, [shown])

  /** Asks for a folder's plan at [url]; the plan and a refusal show in this folder. */
  function propose(url: string, body: object) {
    const folder = p.folder
    void flight.run(async () => {
      setError(null)
      setDone(null)
      try {
        const next = await api.post<PlanView>(url, body)
        setPlan({ folder, plan: next })
        setShown((n) => n + 1)
      } catch (e) {
        setPlan(null)
        setError({ folder, text: message(e) })
      }
    })
  }

  /** What an applied plan did, said in the folder it leaves you in. */
  function applied(folder: string, view: PlanView) {
    const op = view.ops[0]
    const name = folder.split('/').pop()
    if (op?.op === 'renumber_folder') {
      // The category stays where it is; its ID folders have new numbers.
      setDone({ folder, text: `Closed the gaps in ${name}: ${view.ops.length} ${view.ops.length === 1 ? 'folder' : 'folders'} renumbered. Undo under Plans gives back the old numbers.` })
    } else if (op?.op === 'rename_folder' && op.to) {
      setDone({ folder: op.to, text: `Renamed ${name} to ${op.to.split('/').pop()}.` })
      navigate(vaultUrl({ ...p, folder: op.to }))
    } else if (op?.op === 'create_folder' && op.to) {
      setDone({ folder: op.to, text: `Made ${op.to.split('/').pop()}.` })
      navigate(vaultUrl({ ...p, folder: op.to }))
    } else {
      // The folder is gone: back to the folder above, which says what happened.
      const up = parentOf(folder)
      const noted = view.ops.some((o) => o.op === 'remove_folder' && o.to === '.trash')
      setDone({
        folder: up,
        text: noted ? (
          // One span: the notice lays out its children side by side.
          <span>
            Deleted {name}. Its folder note waits in the <Link to="/trash">Trash</Link>: restoring it there, or Undo
            under <Link to="/plans">Plans</Link>, brings the folder back with its settings.
          </span>
        ) : (
          `Deleted ${name}.`
        ),
      })
      navigate(vaultUrl({ ...p, folder: up }))
    }
  }

  // A new conversation with this folder attached: the chat lists what it may see of it.
  const wide = useMedia('(min-width: 761px)')
  const askable = !!node && p.folder !== ''
  const ask = () => {
    askAbout({ kind: 'folder', target: p.folder })
    navigate('/chat/new')
  }

  // A tier set here or above: a new folder's own tier can only be stricter.
  const setAbove = !!root && [...ancestors(p.folder), p.folder].some((path) => path !== '' && findNode(root, path)?.ownTier)
  return (
    <header className="vault-head">
      {p.folder && (
        <nav className="crumbs" aria-label="Folder path">
          <Link to={vaultUrl({ ...p, folder: '' })}>Vault</Link>
          {up.map((path, i) => (
            <span key={path}>
              <Icon name="chevronRight" size={14} />
              <Link to={vaultUrl({ ...p, folder: path })}>
                <FolderName path={path} tab={i === 0} />
              </Link>
            </span>
          ))}
        </nav>
      )}
      <div className="page-header">
        <h1 className="vault-title">
          {p.folder ? (
            <>
              {up.length === 0 && <AreaTab path={p.folder} />}
              {number && <span className="jd title-number">{number}</span>}
              <span>{label}</span>
            </>
          ) : (
            'Vault'
          )}
        </h1>
        <div className="page-actions">
          {view}
          {askable && wide && (
            <button onClick={ask}>
              <Icon name="chat" size={16} />
              Ask in chat
            </button>
          )}
          {node && p.folder && (
            <button className={open ? 'on' : ''} onClick={() => setSettings(open ? null : p.folder)} aria-expanded={open}>
              <Icon name="settings" size={16} />
              {open ? 'Close settings' : 'Settings'}
            </button>
          )}
          {(level || child || (askable && !wide)) && (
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
              {child && (
                <button type="button" className="menu-item" disabled={busy} onClick={() => setForm({ kind: 'create', folder: p.folder })}>
                  <Icon name="plus" size={16} />
                  New {LEVEL_NAMES[child]}…
                </button>
              )}
              {level && (
                <button type="button" className="menu-item" disabled={busy} onClick={() => setForm({ kind: 'rename', folder: p.folder })}>
                  <Icon name="edit" size={16} />
                  Rename folder…
                </button>
              )}
              {gaps.length > 0 && (
                <button
                  type="button"
                  className="menu-item"
                  disabled={busy}
                  onClick={() => {
                    setForm(null)
                    propose('/api/folders/close-gaps', { folder: p.folder })
                  }}
                >
                  <Icon name="list" size={16} />
                  Close number gaps…
                </button>
              )}
              {level && (
                <button
                  type="button"
                  className="menu-item danger"
                  disabled={busy}
                  onClick={() => {
                    setForm(null)
                    propose('/api/folders/remove', { folder: p.folder })
                  }}
                >
                  <Icon name="trash" size={16} />
                  Delete folder…
                </button>
              )}
            </Menu>
          )}
        </div>
      </div>
      {done && done.folder === p.folder && <Notice kind="ok">{done.text}</Notice>}
      {formOpen === 'create' && node && (
        <NewFolderForm
          key={`create:${p.folder}`}
          parent={node}
          setAbove={setAbove}
          busy={busy}
          onPropose={(request) => propose('/api/folders/create', request)}
          onCancel={() => setForm(null)}
        />
      )}
      {formOpen === 'rename' && node && (
        <RenameFolderForm
          key={`rename:${p.folder}`}
          node={node}
          busy={busy}
          onPropose={(request) => propose('/api/folders/rename', request)}
          onCancel={() => setForm(null)}
        />
      )}
      {error && error.folder === p.folder && <ErrorBox error={error.text} />}
      {plan && plan.folder === p.folder && (
        <div ref={planBox} className="plan-shown" tabIndex={-1} aria-label="The plan to review">
          <PlanCard
            plan={plan.plan}
            onDone={(outcome) => {
              const folder = plan.folder
              setPlan(null)
              if (outcome === 'applied') {
                setForm(null)
                applied(folder, plan.plan)
              } else {
                setDone({ folder, text: 'Plan rejected; nothing changed.' })
              }
              onChanged()
            }}
          />
        </div>
      )}
      {node && (
        <div className="folder-facts">
          <span>
            <TierBadge tier={node.tier} />
            <span className="muted">
              {', '}
              {p.folder ? (node.ownTier ? 'set by this folder' : 'inherited') : 'unless a folder sets a tier'}
            </span>
          </span>
          <span aria-hidden="true">·</span>
          <span>
            {node.documents} {node.documents === 1 ? 'document' : 'documents'}
            {p.folder ? ' here and below' : ' filed'}
          </span>
          {/* The open settings panel shows these itself. */}
          {!open &&
            (['ocrOff', 'searchMetadata', 'injectionPatterns'] as const)
              .filter((key) => node[key])
              .map((key) => (
                <span key={key} className="flag" title={FOLDER_PROCESSING[key].help}>
                  {FOLDER_PROCESSING[key].chip}
                </span>
              ))}
          {p.folder && !node.hasNote && <span className="muted">no folder note</span>}
        </div>
      )}
      {open && <FolderSettingsForm key={p.folder} folder={p.folder} onSaved={onChanged} />}
    </header>
  )
}

/** The search box: it searches the open folder; typing searches after a pause. */
function SearchBar({ p, scopeName, go }: { p: VaultParams; scopeName: string; go: (c: Partial<VaultParams>, replace?: boolean) => void }) {
  const [text, setText] = useState(p.q)
  const [shown, setShown] = useState(p.q)
  const [filters, setFilters] = useState(filtered(p))
  // Back and forward change the query: the box follows.
  if (p.q !== shown) {
    setShown(p.q)
    setText(p.q)
  }
  const pending = text.trim() !== p.q.trim() ? text : null
  useEffect(() => {
    if (pending === null) return
    const t = window.setTimeout(() => go({ q: pending }, true), 400)
    return () => window.clearTimeout(t)
    // `go` is new with every render; the pause starts again only when the text changes.
  }, [pending]) // oxlint-disable-line react-hooks/exhaustive-deps

  return (
    <>
      <form
        className="vault-search"
        role="search"
        onSubmit={(e) => {
          e.preventDefault()
          go({ q: text }, true)
        }}
      >
        <Icon name="search" />
        <input
          id="vault-search"
          type="search"
          enterKeyHint="search"
          placeholder={p.folder ? `Search in ${scopeName}` : 'Search the vault: words, a name, an amount, a question'}
          aria-label={`Search ${scopeName}`}
          value={text}
          onChange={(e) => setText(e.target.value)}
        />
        {p.folder && (
          <button
            type="button"
            className="chip scope-chip"
            title="Search the whole vault instead"
            onClick={() => go({ folder: '' })}
          >
            <Icon name="folder" size={14} />
            <span className="scope-label">in {scopeName}</span>
            <Icon name="close" size={14} />
            <span className="visually-hidden">: search the whole vault</span>
          </button>
        )}
        {text && (
          <button
            type="button"
            className="icon-button"
            aria-label="Clear the search"
            onClick={() => {
              setText('')
              go({ q: '' }, true)
            }}
          >
            <Icon name="close" size={16} />
          </button>
        )}
        <button type="button" className={`icon-button${filtered(p) ? ' on' : ''}`} aria-label="Filters" aria-expanded={filters} onClick={() => setFilters(!filters)}>
          <Icon name="filter" size={18} />
        </button>
      </form>
      {filters && <Filters p={p} go={go} />}
    </>
  )
}

function Filters({ p, go }: { p: VaultParams; go: (c: Partial<VaultParams>, replace?: boolean) => void }) {
  return (
    <div className="filters">
      <label>
        Tier
        <select value={p.tier} onChange={(e) => go({ tier: e.target.value }, true)}>
          <option value="">any</option>
          <option value="open">Open</option>
          <option value="redacted">Redacted</option>
          <option value="ask">Ask</option>
          <option value="sealed">Sealed</option>
        </select>
      </label>
      <label>
        Type
        <input value={p.type} placeholder="invoice" onChange={(e) => go({ type: e.target.value }, true)} />
      </label>
      <label>
        Tag
        <input value={p.tag} placeholder="tax" onChange={(e) => go({ tag: e.target.value }, true)} />
      </label>
      <label>
        From
        <input type="date" value={p.from} onChange={(e) => go({ from: e.target.value }, true)} />
      </label>
      <label>
        To
        <input type="date" value={p.to} onChange={(e) => go({ to: e.target.value }, true)} />
      </label>
      <label className="check">
        <input type="checkbox" checked={p.quarantine === 'true'} onChange={(e) => go({ quarantine: e.target.checked ? 'true' : '' }, true)} />
        Only in quarantine
      </label>
      <button
        type="button"
        className="ghost small"
        onClick={() => go(Object.fromEntries(FILTERS.map((f) => [f, ''])), true)}
        disabled={!filtered(p)}
      >
        Clear filters
      </button>
    </div>
  )
}

/** List or Tiles: the Vault remembers the choice in this browser. */
function ViewSwitch({ view, set }: { view: View; set: (v: View) => void }) {
  const options: [View, 'list' | 'grid', string][] = [
    ['list', 'list', 'List'],
    ['tiles', 'grid', 'Tiles'],
  ]
  return (
    <div className="segmented view-switch" role="group" aria-label="View">
      {options.map(([value, icon, label]) => (
        <button key={value} className={view === value ? 'active' : ''} aria-pressed={view === value} title={label} onClick={() => set(value)}>
          <Icon name={icon} size={16} />
          <span className="visually-hidden">{label}</span>
        </button>
      ))}
    </div>
  )
}

/**
 * The folders inside the open one: as rows (number, name, its own tier, how many documents), or
 * as tiles with the folder in its area's colour.
 */
function Folders({ nodes, p, view }: { nodes: FolderNode[]; p: VaultParams; view: View }) {
  return (
    <section className="folder-table" aria-label="Folders here">
      <h2 className="section-title">Folders</h2>
      {view === 'tiles' ? (
        <div className="folder-tiles">
          {nodes.map((c) => {
            const { number, label } = splitFolderName(c.name)
            const area = areaOf(c.path)
            return (
              <Link key={c.path} to={vaultUrl({ ...p, folder: c.path })} className="folder-tile">
                <span className="folder-tile-top">
                  <span className="folder-tile-icon" style={area === null ? undefined : { color: `var(--area-${area})` }}>
                    <Icon name="folder" size={22} />
                  </span>
                  {number && <span className="jd">{number}</span>}
                  {c.ownTier && <TierBadge tier={c.ownTier} compact title={`Its folder note sets ${c.ownTier}`} />}
                </span>
                <span className="folder-tile-name">{label}</span>
                <span className="folder-tile-count">
                  {c.documents} {c.documents === 1 ? 'document' : 'documents'}
                </span>
              </Link>
            )
          })}
        </div>
      ) : (
        <div className="folder-rows">
          {nodes.map((c) => {
            const { number, label } = splitFolderName(c.name)
            return (
              <Link key={c.path} to={vaultUrl({ ...p, folder: c.path })} className="folder-row">
                <span className="jd">{number ?? ''}</span>
                <span className="folder-row-name">{label}</span>
                <span>{c.ownTier && <TierBadge tier={c.ownTier} compact title={`Its folder note sets ${c.ownTier}`} />}</span>
                <span className="folder-row-count">
                  {c.documents} {c.documents === 1 ? 'document' : 'documents'}
                </span>
              </Link>
            )
          })}
        </div>
      )}
    </section>
  )
}

/** A search's hits, or what filters alone match, in the folder searched. */
function Results({
  p,
  answer,
  loading,
  go,
  view,
}: {
  p: VaultParams
  answer: SearchAnswer | undefined
  loading: boolean
  go: (c: Partial<VaultParams>, replace?: boolean) => void
  view: View
}) {
  if (!answer) return loading ? <Loading what="Searching" /> : null
  const facets = answer.facets
  const docs = answer.results.map((r) => r.doc)
  const sort = sortOf(p)
  const q = p.q.trim() !== ''
  const elsewhere = facets && p.folder ? facets.everywhere - (facets.folders[p.folder] ?? 0) : 0
  const where = p.folder ? <FolderName path={p.folder} /> : null

  return (
    <>
      <div className="results-head">
        <span className="results-count">
          {count(facets?.total ?? docs.length, q ? 'hit' : 'document')}
          {where && <> in {where}</>}
          {q && facets && facets.total >= facets.depth && <span className="muted"> (the best {facets.depth})</span>}
        </span>
        {elsewhere > 0 && (
          <button className="link" onClick={() => go({ folder: '' })}>
            {elsewhere} more in the whole vault
          </button>
        )}
        <SortSwitch p={p} sort={sort} relevance={q} go={go} />
      </div>
      {docs.length === 0 ? (
        <Empty icon="search">{p.folder ? 'Nothing here.' : 'Nothing found.'}</Empty>
      ) : (
        <>
          <DocList docs={docs} sort={sort} view={view} />
          {!q && (facets?.total ?? 0) > docs.length && <TheRest />}
        </>
      )}
    </>
  )
}

/** Under a list cut at its newest: the way to the others, since the list stops there. */
function TheRest() {
  return <p className="muted">These are the newest. To see the others, open a folder or pick a year in the filters.</p>
}

/** Everything below the open folder, newest first. */
function Below({ p, answer, loading, view }: { p: VaultParams; answer: SearchAnswer | undefined; loading: boolean; view: View }) {
  if (!answer) return loading ? <Loading /> : null
  const docs = answer.results.map((r) => r.doc)
  const total = answer.facets?.total ?? docs.length
  const sort = sortOf(p)
  if (docs.length === 0) return <Empty icon="folder">No documents here.</Empty>
  return (
    <>
      <div className="results-head">
        <h2 className="section-title">
          Everything below, {sort === 'folders' ? 'by folder' : 'newest first'}
          {total > docs.length && <span className="muted"> (the newest {docs.length} of {total})</span>}
        </h2>
        <SortSwitch p={p} sort={sort} relevance={false} go={(c) => navigate(vaultUrl({ ...p, ...c }), { replace: true })} />
      </div>
      <DocList docs={docs} sort={sort} here={p.folder} view={view} />
      {total > docs.length && <TheRest />}
    </>
  )
}

function SortSwitch({
  p,
  sort,
  relevance,
  go,
}: {
  p: VaultParams
  sort: Sort
  relevance: boolean
  go: (c: Partial<VaultParams>, replace?: boolean) => void
}) {
  const options: [Sort, string][] = [
    ...(relevance ? ([['relevance', 'Relevance']] as [Sort, string][]) : []),
    ['newest', 'Newest'],
    ['folders', 'By folder'],
  ]
  return (
    <div className="segmented" role="group" aria-label="Order">
      {options.map(([value, label]) => (
        <button
          key={value}
          className={sort === value ? 'active' : ''}
          aria-pressed={sort === value}
          onClick={() => go({ sort: value === (p.q.trim() ? 'relevance' : 'newest') ? '' : value }, true)}
        >
          {label}
        </button>
      ))}
    </div>
  )
}

function DocList({ docs, sort, here, view }: { docs: DocSummary[]; sort: Sort; here?: string; view: View }) {
  const tiles = view === 'tiles'
  if (sort === 'folders') {
    return (
      <div className={`doc-list grouped${tiles ? ' tiled' : ''}`}>
        {byFolder(docs).map((g) => (
          <section key={g.folder} className="doc-group">
            <h3 className="doc-group-head">
              <FolderName path={g.folder} tab />
              <span className="doc-group-up">{g.folder.split('/').slice(0, -1).map((f) => splitFolderName(f).label).join(' › ')}</span>
              <span className="doc-group-count">{g.docs.length}</span>
            </h3>
            {tiles ? (
              <DocTiles docs={g.docs} folder={false} />
            ) : (
              g.docs.map((d) => <DocRow key={d.id ?? d.path} doc={d} folder={false} />)
            )}
          </section>
        ))}
      </div>
    )
  }
  const list = sort === 'newest' ? [...docs].sort(newestFirst) : docs
  if (tiles) return <DocTiles docs={list} here={here} />
  return (
    <div className="doc-list">
      <DocListHead />
      {list.map((d) => (
        <DocRow key={d.id ?? d.path} doc={d} folder={d.folder !== here} />
      ))}
    </div>
  )
}
