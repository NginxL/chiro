import { useEffect, useRef, useState, type ReactNode } from 'react'
import { tierName } from './format.ts'
import { Icon } from './icons.tsx'
import type { FolderNode } from './types.ts'
import { FolderName, Link, TierBadge } from './ui.tsx'
import { ancestors } from './vault.ts'

type TreeProps = {
  root: FolderNode
  /** The open folder ("" for the whole vault). */
  selected: string
  /** With a search: hits per folder. Without: the folders show how many documents they hold. */
  hits: Record<string, number> | null
  /** Where a folder's link goes, when the tree navigates. */
  linkFor?: (path: string) => string
  /**
   * When the tree picks instead (a form's folder field): an ID folder is picked by a press, an
   * area or a category opens, and a category's + asks for a new ID in it.
   */
  onSelect?: (node: FolderNode) => void
  /** Called after a folder is picked (the phone's sheet closes). */
  onPick?: () => void
  /** Whether a search hides the folders without hits until the owner says otherwise. */
  onlyHitsByDefault?: boolean
}

/** The switch's last position, per place: beside the page and in the phone's sheet. */
function storedOnlyHits(key: string, fallback: boolean): boolean {
  try {
    const value = window.localStorage.getItem(key)
    return value === null ? fallback : value === '1'
  } catch {
    return fallback
  }
}

/**
 * The vault's folders. With a search they show where its hits lie: a count beside each
 * folder with hits, the others dimmed or hidden, the branches with hits open.
 */
export function FolderTree({ root, selected, hits, linkFor, onSelect, onPick, onlyHitsByDefault = false }: TreeProps) {
  const key = onlyHitsByDefault ? 'chiro.vault.onlyHits.sheet' : 'chiro.vault.onlyHits'
  // Opened by what is shown: the open folder's way down, and with a search every branch with hits.
  // A click on a twisty changes it until the folder or the hits change.
  const basis = `${selected}|${hits ? Object.keys(hits).sort().join('\n') : ''}`
  const [shownBasis, setShownBasis] = useState('')
  const [open, setOpen] = useState<Set<string>>(new Set())
  const [onlyHits, setOnlyHits] = useState(() => storedOnlyHits(key, onlyHitsByDefault))
  if (basis !== shownBasis) {
    setShownBasis(basis)
    const next = new Set([...ancestors(selected), selected])
    if (hits) for (const [path, n] of Object.entries(hits)) if (n > 0) next.add(path)
    setOpen(next)
  }

  function toggle(path: string) {
    setOpen((current) => {
      const next = new Set(current)
      if (next.has(path)) next.delete(path)
      else next.add(path)
      return next
    })
  }

  function setOnly(value: boolean) {
    setOnlyHits(value)
    try {
      window.localStorage.setItem(key, value ? '1' : '0')
    } catch {
      // Private mode: it lasts as long as the page.
    }
  }

  // The longest hit bar is the folder with the most hits.
  const most = hits ? Math.max(1, ...Object.values(hits)) : 1
  const keep = new Set([...ancestors(selected), selected])
  const hide = (node: FolderNode) => hits !== null && onlyHits && !(hits[node.path] > 0) && !keep.has(node.path)

  function rows(nodes: FolderNode[]) {
    return nodes
      .filter((n) => !hide(n))
      .map((node) => {
        const kids = node.children.filter((c) => !hide(c))
        const isOpen = open.has(node.path) && kids.length > 0
        const isSelected = node.path === selected
        const count = hits ? (hits[node.path] ?? 0) : null
        return (
          <li key={node.path}>
            <div className={`tree-row level-${node.level}${isSelected ? ' selected' : ''}${count === 0 ? ' dim' : ''}`}>
              {kids.length > 0 ? (
                <button
                  type="button"
                  className="twisty"
                  aria-label={`${isOpen ? 'Collapse' : 'Expand'} ${node.name}`}
                  aria-expanded={isOpen}
                  onClick={() => toggle(node.path)}
                >
                  <Icon name={isOpen ? 'chevronDown' : 'chevronRight'} size={14} />
                </button>
              ) : (
                <span className="twisty" />
              )}
              {onSelect ? (
                <button
                  type="button"
                  className="tree-pick"
                  aria-current={isSelected ? 'true' : undefined}
                  aria-expanded={node.level === 'id' ? undefined : isOpen}
                  onClick={() => (node.level === 'id' ? onSelect(node) : toggle(node.path))}
                >
                  <FolderName path={node.path} name={node.name} tab={node.level === 'area'} />
                </button>
              ) : (
                <Link
                  to={linkFor?.(node.path) ?? '#'}
                  aria-current={isSelected ? 'page' : undefined}
                  onClick={() => {
                    if (kids.length > 0) setOpen((s) => new Set(s).add(node.path))
                    onPick?.()
                  }}
                >
                  <FolderName path={node.path} name={node.name} tab={node.level === 'area'} />
                </Link>
              )}
              {node.ownTier && (
                <TierBadge tier={node.ownTier} compact title={`This folder sets ${tierName(node.ownTier)} for everything in it`} />
              )}
              {count === null ? (
                <span className="tree-count">
                  {node.documents}
                  <span className="visually-hidden"> documents</span>
                </span>
              ) : (
                count > 0 && (
                  <span className="hit-count">
                    {count}
                    <span className="visually-hidden"> hits</span>
                    <span className="hit-bar" aria-hidden="true">
                      <i style={{ width: `${Math.max(12, Math.round((100 * count) / most))}%` }} />
                    </span>
                  </span>
                )
              )}
              {onSelect && node.level === 'category' && (
                <button
                  type="button"
                  className="icon-button tree-new"
                  aria-label={`A new ID in ${node.name}`}
                  title="A new ID here"
                  onClick={() => onSelect(node)}
                >
                  <Icon name="plus" size={14} />
                </button>
              )}
            </div>
            {isOpen && <ul>{rows(kids)}</ul>}
          </li>
        )
      })
  }

  return (
    <div className="folder-tree">
      {!onSelect && (
        <div className="tree-head">
          <Link
            to={linkFor?.('') ?? '#'}
            className={`tree-root${selected === '' ? ' selected' : ''}`}
            aria-current={selected === '' ? 'page' : undefined}
            onClick={onPick}
          >
            Whole vault
          </Link>
          {hits && (
            <label className="switch">
              <input type="checkbox" checked={onlyHits} onChange={(e) => setOnly(e.target.checked)} />
              <span>Only with hits</span>
            </label>
          )}
        </div>
      )}
      <ul>{rows(root.children)}</ul>
    </div>
  )
}

/**
 * A sheet: on a phone from below, on a wider screen in the middle; a modal dialog, so Escape or a
 * press beside it closes it and the page behind does not take the focus.
 */
export function Sheet({ label, onClose, children }: { label: string; onClose: () => void; children: ReactNode }) {
  const ref = useRef<HTMLDialogElement>(null)
  // Unmounting takes the dialog out of the page, and with it out of the top layer; closing it
  // here would fire its close event (twice mounted in development, it would close at once).
  useEffect(() => {
    const dialog = ref.current
    if (dialog && !dialog.open) dialog.showModal()
  }, [])
  return (
    <dialog
      ref={ref}
      className="sheet"
      aria-label={label}
      onClose={onClose}
      onClick={(e) => {
        // A press on the backdrop lands on the dialog itself.
        if (e.target === e.currentTarget) onClose()
      }}
    >
      <div className="sheet-head">
        <span className="sheet-grab" aria-hidden="true" />
        <h2>
          <Icon name="folderOpen" />
          {label}
        </h2>
        <button type="button" className="icon-button" aria-label="Close" onClick={onClose}>
          <Icon name="close" />
        </button>
      </div>
      {children}
    </dialog>
  )
}

/** The Vault's tree on a phone: a sheet from below. */
export function FolderSheet({ label, onClose, ...tree }: TreeProps & { label: string; onClose: () => void }) {
  return (
    <Sheet label={label} onClose={onClose}>
      <FolderTree {...tree} onPick={onClose} onlyHitsByDefault />
    </Sheet>
  )
}
