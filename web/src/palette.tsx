import { useEffect, useId, useRef, useState, type KeyboardEvent, type ReactNode } from 'react'
import { api, query } from './api.ts'
import { askable, hand, remembered } from './ask.ts'
import { PALETTE_KEY, areaOf, formatDate, splitFolderName } from './format.ts'
import { useLoad, useMedia } from './hooks.ts'
import { Icon, type IconName } from './icons.tsx'
import { fold, searchFolders } from './match.ts'
import { navigate } from './router.ts'
import { Thumb } from './thumbs.tsx'
import type { AttachedView, ChatClientView, ChatView, DocSummary, FolderNode, SearchAnswer } from './types.ts'
import { AreaTab, FolderName, QuarantineBadge, TierBadge } from './ui.tsx'
import { vaultUrl } from './vault.ts'

/** A page of the app the palette can go to. */
export type PageLink = { label: string; path: string; icon: IconName }

type Item =
  | { kind: 'doc'; doc: DocSummary }
  | { kind: 'folder'; node: FolderNode }
  | { kind: 'page'; page: PageLink }
  | { kind: 'all'; q: string }
  /** What was typed, as a question for a chat: [first] is the one Tab asks. */
  | { kind: 'ask'; chat: ChatClientView; q: string; first: boolean }

type Section = { title: string; items: Item[] }

const ENTER_ALL = PALETTE_KEY.startsWith('⌘') ? '⌘↵' : 'Ctrl ↵'

/** The most chats the palette offers to ask: the one used last and two more. The Chat page has them all. */
const MOST_CHATS = 3

/**
 * The search palette, from ⌘K or Ctrl+K anywhere, the search button in the navigation,
 * or on a phone the one in the top bar. As you type it finds folders, documents and pages; Enter
 * opens the one chosen, ⌘Enter shows every hit in the Vault with its facets. On a wide screen the
 * chosen document shows beside the list with its first page.
 *
 * Typing only searches: nothing goes to a model. What was typed becomes a question once you say
 * so, with Tab or the row that names the chat and where its model runs; it opens a new chat.
 *
 * With [pick] it chooses instead of going anywhere: it finds filed documents and folders, and
 * Enter hands the chosen one over, as the Chat page's Attach does.
 */
export function SearchPalette({
  pages,
  pick,
  onClose,
}: {
  pages: PageLink[]
  pick?: (one: AttachedView) => void
  onClose: () => void
}) {
  const [text, setText] = useState('')
  const [q, setQ] = useState('')
  const [selected, setSelected] = useState(0)
  const wide = useMedia('(min-width: 761px)')
  const id = useId()
  const input = useRef<HTMLInputElement>(null)

  // The search waits for a short pause in typing; folders and pages answer at once.
  useEffect(() => {
    const next = text.trim()
    const t = window.setTimeout(() => setQ(next), next ? 160 : 0)
    return () => window.clearTimeout(t)
  }, [text])

  // Focus comes back to where it was; the page behind does not scroll.
  useEffect(() => {
    const before = document.activeElement as HTMLElement | null
    const overflow = document.body.style.overflow
    document.body.style.overflow = 'hidden'
    input.current?.focus()
    return () => {
      document.body.style.overflow = overflow
      before?.focus?.()
    }
  }, [])

  const tree = useLoad(() => api.get<FolderNode>('/api/tree'), [])
  const recent = useLoad(() => api.get<DocSummary[]>('/api/recent?limit=6'), [])
  const found = useLoad(
    () => (q ? api.get<SearchAnswer>(`/api/search${query({ q, limit: 8 })}`) : Promise.resolve(null)),
    [q],
  )
  // The chats that could be asked. A chiro without a chat, or one that cannot say, offers none.
  const chat = useLoad(() => (pick ? Promise.resolve(null) : api.get<ChatView>('/api/chat').catch(() => null)), [])
  const chats = pick ? [] : askable(chat.data?.chats, remembered())

  // What can be attached is what a chat could ever read: a filed document with its id, or a folder.
  const offered = (docs: DocSummary[]) => (pick ? docs.filter((d) => d.id && d.zone === 'vault') : docs)
  const typed = text.trim()
  const sections: Section[] = []
  if (!typed) {
    const lately = offered(recent.data ?? [])
    if (lately.length) sections.push({ title: 'Filed lately', items: lately.map((doc) => ({ kind: 'doc', doc })) })
    if (!pick) sections.push({ title: 'Go to', items: pages.map((page) => ({ kind: 'page', page })) })
  } else if (pick) {
    const folders = searchFolders(tree.data, typed, 5, ['area', 'category', 'id', 'folder'])
    if (folders.length) sections.push({ title: 'Folders', items: folders.map((node) => ({ kind: 'folder', node })) })
    const docs = offered(found.data?.results.map((r) => r.doc) ?? [])
    if (docs.length) sections.push({ title: 'Documents', items: docs.map((doc) => ({ kind: 'doc', doc })) })
  } else {
    const folders = searchFolders(tree.data, typed, 3, ['area', 'category', 'id', 'folder'])
    if (folders.length) sections.push({ title: 'Folders', items: folders.map((node) => ({ kind: 'folder', node })) })
    const docs = found.data?.results.map((r) => r.doc) ?? []
    if (docs.length) sections.push({ title: 'Documents', items: docs.map((doc) => ({ kind: 'doc', doc })) })
    const words = fold(typed)
    const matching = pages.filter((p) => fold(p.label).split(/\s+/).some((w) => w.startsWith(words)))
    if (matching.length) sections.push({ title: 'Pages', items: matching.map((page) => ({ kind: 'page', page })) })
    sections.push({ title: 'Vault', items: [{ kind: 'all', q: typed }] })
    if (chats.length) {
      sections.push({ title: 'Ask', items: chats.slice(0, MOST_CHATS).map((c, i) => ({ kind: 'ask', chat: c, q: typed, first: i === 0 })) })
    }
  }
  const items = sections.flatMap((s) => s.items)
  const sel = Math.min(selected, Math.max(0, items.length - 1))
  const current = items[sel] ?? null
  const searching = typed !== '' && (q !== typed || found.loading)
  const nothing = typed !== '' && !searching && !found.error && found.data?.results.length === 0

  useEffect(() => {
    document.getElementById(`${id}-${sel}`)?.scrollIntoView({ block: 'nearest' })
  }, [id, sel])

  function open(item: Item | null, all = false) {
    if (pick) {
      if (item?.kind === 'doc' && item.doc.id) pick({ kind: 'document', target: item.doc.id, title: item.doc.title })
      else if (item?.kind === 'folder') pick({ kind: 'folder', target: item.node.path })
      else return
    } else if (all || item?.kind === 'all') {
      if (typed) navigate(vaultUrl({ q: typed }))
    } else if (item?.kind === 'doc') {
      navigate(item.doc.id ? `/documents/${item.doc.id}` : item.doc.zone === 'inbox' ? '/inbox' : vaultUrl({ folder: item.doc.folder }))
    } else if (item?.kind === 'folder') {
      navigate(vaultUrl({ folder: item.node.path }))
    } else if (item?.kind === 'page') {
      navigate(item.page.path)
    } else if (item?.kind === 'ask') {
      // The Chat page makes the conversation and sends the question, as if it were written there.
      hand(item.chat.id, item.q)
      navigate('/chat/new')
    } else {
      return
    }
    onClose()
  }

  function onKey(e: KeyboardEvent<HTMLInputElement>) {
    const n = items.length
    const ask = items.find((i) => i.kind === 'ask' && i.first)
    if (e.key === 'Tab' && !e.shiftKey && ask) {
      // Tab asks what was typed; the arrows still walk the list.
      e.preventDefault()
      open(ask)
    } else if (e.key === 'ArrowDown' || (e.key === 'Tab' && !e.shiftKey)) {
      e.preventDefault()
      if (n) setSelected((sel + 1) % n)
    } else if (e.key === 'ArrowUp' || (e.key === 'Tab' && e.shiftKey)) {
      e.preventDefault()
      if (n) setSelected((sel - 1 + n) % n)
    } else if (e.key === 'Enter' && !e.nativeEvent.isComposing) {
      e.preventDefault()
      open(current, !pick && (e.metaKey || e.ctrlKey))
    } else if (e.key === 'Escape') {
      e.preventDefault()
      e.stopPropagation()
      if (text) setText('')
      else onClose()
    }
  }

  let index = -1
  return (
    <div className="palette-layer" onKeyDown={(e) => e.key === 'Escape' && onClose()}>
      <div className="palette-scrim" aria-hidden="true" onClick={onClose} />
      <div className="palette" role="dialog" aria-modal="true" aria-label={pick ? 'Attach a document or a folder' : 'Search'}>
        <div className="palette-input">
          <Icon name="search" size={20} />
          <input
            ref={input}
            type="search"
            enterKeyHint="go"
            placeholder={pick ? 'Attach a document or a folder' : chats.length ? 'Search, or ask a chat' : 'Search documents, folders and pages'}
            aria-label={
              pick
                ? 'Find a document or a folder to attach'
                : chats.length
                  ? 'Search documents, folders and pages, or ask a chat'
                  : 'Search documents, folders and pages'
            }
            role="combobox"
            aria-expanded="true"
            aria-controls={`${id}-list`}
            aria-activedescendant={current ? `${id}-${sel}` : undefined}
            aria-autocomplete="list"
            autoComplete="off"
            spellCheck={false}
            value={text}
            onChange={(e) => {
              setText(e.target.value)
              setSelected(0)
            }}
            onKeyDown={onKey}
          />
          {searching && <span className="palette-busy" aria-hidden="true" />}
          {typed && chats.length > 0 && (
            // What was typed, as a question: the same as the Ask row below, in reach without scrolling.
            <button
              type="button"
              className="palette-ask"
              title={`Ask ${chats[0].name} in a new chat`}
              onClick={() => open({ kind: 'ask', chat: chats[0], q: typed, first: true })}
            >
              <Icon name="chat" size={16} />
              <span>
                Ask<span className="palette-ask-name"> {chats[0].name}</span>
              </span>
              <kbd aria-hidden="true">tab</kbd>
            </button>
          )}
          <button type="button" className="link palette-cancel" onClick={onClose}>
            Cancel
          </button>
        </div>
        <div className="palette-body">
          <div className="palette-list" id={`${id}-list`} role="listbox" aria-label="Results">
            {sections.map((section) => (
              <div key={section.title} role="group" aria-labelledby={`${id}-${section.title}`}>
                {section.title === 'Vault' && nothing && <p className="palette-note">No document fits “{typed}”.</p>}
                <div className="palette-section" id={`${id}-${section.title}`} role="presentation">
                  {section.title}
                </div>
                {section.items.map((item) => {
                  index += 1
                  const i = index
                  return (
                    <div
                      key={keyOf(item)}
                      id={`${id}-${i}`}
                      role="option"
                      aria-selected={i === sel}
                      className={`palette-item${i === sel ? ' selected' : ''}`}
                      onMouseMove={() => i !== sel && setSelected(i)}
                      onClick={() => open(item)}
                    >
                      <Row item={item} />
                    </div>
                  )
                })}
              </div>
            ))}
            {pick && typed && !searching && !found.error && items.length === 0 && (
              <p className="palette-note">No filed document and no folder fits “{typed}”.</p>
            )}
            {typed && !searching && found.error && <p className="palette-note">The search failed: {found.error}</p>}
          </div>
          {wide && (
            <aside className="palette-preview" aria-live="polite">
              {current && <Preview item={current} />}
            </aside>
          )}
        </div>
        {wide && (
          <footer className="palette-foot" aria-hidden="true">
            <span>
              <kbd>↑</kbd>
              <kbd>↓</kbd> choose
            </span>
            <span>
              <kbd>↵</kbd> {pick ? 'attach' : 'open'}
            </span>
            {!pick && (
              <span>
                <kbd>{ENTER_ALL}</kbd> all hits in the Vault
              </span>
            )}
            {typed && chats.length > 0 && (
              <span>
                <kbd>tab</kbd> ask {chats[0].name}
              </span>
            )}
            <span>
              <kbd>esc</kbd> close
            </span>
          </footer>
        )}
      </div>
    </div>
  )
}

function keyOf(item: Item): string {
  switch (item.kind) {
    case 'doc':
      return `d:${item.doc.id ?? item.doc.path}`
    case 'folder':
      return `f:${item.node.path}`
    case 'page':
      return `p:${item.page.path}`
    case 'all':
      return 'all'
    case 'ask':
      return `a:${item.chat.id}`
  }
}

/** Where a chat's model runs, as the row and the preview say it. */
function runs(chat: ChatClientView): string {
  return chat.trust === 'local' ? 'local' : 'cloud'
}

/** The folder's icon in its area's colour. */
function FolderIcon({ path, size = 20 }: { path: string; size?: number }) {
  const area = areaOf(path)
  return (
    <span className="palette-icon folder-tile-icon" style={area === null ? undefined : { color: `var(--area-${area})` }}>
      <Icon name="folder" size={size} />
    </span>
  )
}

/** One result: a document as the Vault lists it, in two lines; a folder; a page; the Vault's search. */
function Row({ item }: { item: Item }) {
  switch (item.kind) {
    case 'doc': {
      const d = item.doc
      const { number } = splitFolderName(d.folder.split('/').pop() ?? '')
      return (
        <>
          <Thumb doc={d} width={30} className="palette-thumb" />
          <span className="palette-text">
            <span className="palette-title">
              <TierBadge tier={d.tier} compact />
              <span className="palette-name">{d.title}</span>
              <QuarantineBadge flags={d.flags} compact />
            </span>
            <span className="palette-meta">{[d.correspondent, d.date ? formatDate(d.date) : null].filter(Boolean).join(' · ')}</span>
          </span>
          {number && (
            <span className="palette-side" title={d.folder}>
              <AreaTab path={d.folder} />
              <span className="jd">{number}</span>
            </span>
          )}
        </>
      )
    }
    case 'folder': {
      const n = item.node
      const up = n.path.split('/').slice(0, -1).map((f) => splitFolderName(f).label)
      return (
        <>
          <FolderIcon path={n.path} />
          <span className="palette-text">
            <span className="palette-title">
              <FolderName path={n.path} name={n.name} />
            </span>
            <span className="palette-meta">
              {[...up, `${n.documents} ${n.documents === 1 ? 'document' : 'documents'}`].join(' · ')}
            </span>
          </span>
        </>
      )
    }
    case 'page':
      return (
        <>
          <span className="palette-icon">
            <Icon name={item.page.icon} size={20} />
          </span>
          <span className="palette-text">
            <span className="palette-title">{item.page.label}</span>
          </span>
        </>
      )
    case 'all':
      return (
        <>
          <span className="palette-icon">
            <Icon name="vault" size={20} />
          </span>
          <span className="palette-text">
            <span className="palette-title">All hits for “{item.q}” in the Vault</span>
          </span>
          <kbd className="palette-side" aria-hidden="true">
            {ENTER_ALL}
          </kbd>
        </>
      )
    case 'ask':
      return (
        <>
          <span className="palette-icon">
            <Icon name="chat" size={20} />
          </span>
          <span className="palette-text">
            <span className="palette-title">
              <span className="palette-name">Ask {item.chat.name}</span>
            </span>
            <span className="palette-meta">
              {item.chat.model} at {item.chat.providerName} · {runs(item.chat)} · opens a new chat
            </span>
          </span>
          {item.first && (
            <kbd className="palette-side palette-tab" aria-hidden="true">
              tab
            </kbd>
          )}
        </>
      )
  }
}

/** What the chosen result is, beside the list on a wide screen: a document with its first page. */
function Preview({ item }: { item: Item }) {
  switch (item.kind) {
    case 'doc': {
      const d = item.doc
      const facts: [string, ReactNode][] = [
        ['From', d.correspondent],
        ['Date', d.date ? formatDate(d.date) : null],
        ['Type', d.type],
        ['Folder', d.folder ? <FolderName path={d.folder} tab /> : d.zone === 'inbox' ? 'Inbox' : null],
        ['Tier', d.tier ? <TierBadge tier={d.tier} /> : null],
      ]
      return (
        <>
          <Thumb doc={d} width={300} className="palette-page" />
          <h2 className="palette-preview-title">{d.title}</h2>
          <QuarantineBadge flags={d.flags} />
          <dl className="palette-facts">
            {facts
              .filter(([, v]) => v)
              .map(([k, v]) => (
                <div key={k}>
                  <dt>{k}</dt>
                  <dd>{v}</dd>
                </div>
              ))}
          </dl>
        </>
      )
    }
    case 'folder': {
      const n = item.node
      return (
        <>
          <FolderIcon path={n.path} size={40} />
          <h2 className="palette-preview-title">
            <FolderName path={n.path} name={n.name} />
          </h2>
          <dl className="palette-facts">
            <div>
              <dt>Documents</dt>
              <dd>{n.documents}</dd>
            </div>
            <div>
              <dt>Tier</dt>
              <dd>
                <TierBadge tier={n.tier} />
                <span className="muted">{n.ownTier ? ', set by this folder' : ', inherited'}</span>
              </dd>
            </div>
            {n.children.length > 0 && (
              <div>
                <dt>Folders</dt>
                <dd>{n.children.length}</dd>
              </div>
            )}
          </dl>
        </>
      )
    }
    case 'page':
      return (
        <p className="palette-hint">
          <Icon name={item.page.icon} size={40} />
          Open {item.page.label}.
        </p>
      )
    case 'all':
      return (
        <p className="palette-hint">
          <Icon name="vault" size={40} />
          The Vault shows every hit for “{item.q}”, where they lie in the folders, and filters by year, type and tier.
        </p>
      )
    case 'ask': {
      const c = item.chat
      return (
        <>
          <span className="palette-icon palette-ask-icon">
            <Icon name="chat" size={40} />
          </span>
          <h2 className="palette-preview-title">Ask {c.name}</h2>
          <p className="palette-question">“{item.q}”</p>
          <dl className="palette-facts">
            <div>
              <dt>Model</dt>
              <dd>
                {c.model} at {c.providerName}
              </dd>
            </div>
            <div>
              <dt>Runs</dt>
              <dd>
                {c.trust === 'local'
                  ? 'Local: it gets text in clear up to its limit.'
                  : 'Cloud: what it reads leaves this server, with personal data replaced where the tier asks for it.'}
              </dd>
            </div>
            <div>
              <dt>Sees up to</dt>
              <dd>
                <TierBadge tier={c.limit} />
              </dd>
            </div>
          </dl>
          <p className="palette-hint palette-ask-note">Nothing was sent while you typed. Asking opens a new chat with this question.</p>
        </>
      )
    }
  }
}
