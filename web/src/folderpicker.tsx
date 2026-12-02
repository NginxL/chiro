import { useRef, useState } from 'react'
import { Combobox, type ComboOption } from './combobox.tsx'
import { NewCategoryFields } from './folderforms.tsx'
import { FolderTree, Sheet } from './foldertree.tsx'
import { splitFolderName } from './format.ts'
import { Icon } from './icons.tsx'
import { foldersAt, nextId, nextNumber, searchAreas, searchCategories, searchFolders } from './match.ts'
import type { FolderNode } from './types.ts'
import { FolderName, TierBadge } from './ui.tsx'
import { findNode } from './vault.ts'

/** A folder offered without typing, and why (chiro's suggestion, a correspondent's usual folder). */
export type FolderHint = { path: string; why: string }

/**
 * Where a document goes: an ID folder, found by its number or name, or picked in the tree; or a
 * new ID in a category, which starts with the category's next free number (the forms' folder field). The text stays editable, for an ID chiro does not have yet. With
 * [newCategories], also a new category in an area with its first ID.
 */
export function FolderPicker({
  id,
  value,
  onChange,
  tree,
  hints = [],
  required,
  newCategories = false,
}: {
  id: string
  value: string
  onChange: (path: string) => void
  tree: FolderNode | null
  hints?: FolderHint[]
  required?: boolean
  newCategories?: boolean
}) {
  const [editing, setEditing] = useState(value === '')
  const [browsing, setBrowsing] = useState(false)
  /** The area a new category is being named in. */
  const [building, setBuilding] = useState<FolderNode | null>(null)
  const [text, setText] = useState('')
  const input = useRef<HTMLInputElement>(null)
  const node = tree ? findNode(tree, value.trim().replace(/\/+$/, '')) : null
  const exists = node !== null && node.level === 'id'

  function choose(path: string) {
    onChange(path)
    setText('')
    setEditing(false)
  }

  /** A new category in [area], named in two fields with its first ID. */
  function startCategory(area: FolderNode) {
    if (!nextNumber(area)) return
    onChange('')
    setText('')
    setEditing(false)
    setBuilding(area)
  }

  /** A new ID: the category's path and next number in the field, the cursor after it for the name. */
  function startNew(category: FolderNode) {
    const start = nextId(category)
    if (!start) return
    setEditing(true)
    setText(start)
    onChange(start.trim())
    window.setTimeout(() => {
      input.current?.focus()
      input.current?.setSelectionRange(start.length, start.length)
    })
  }

  const query = text.trim()
  const options: ComboOption[] = []
  if (!query) {
    const seen = new Set<string>()
    for (const h of hints) {
      const target = tree ? findNode(tree, h.path) : null
      if (!target || target.level !== 'id' || seen.has(h.path)) continue
      seen.add(h.path)
      options.push({ key: `id:${h.path}`, section: 'Suggested', label: <FolderOption node={target} why={h.why} /> })
    }
  } else {
    for (const f of searchFolders(tree, query)) {
      options.push({ key: `id:${f.path}`, section: 'Folders', label: <FolderOption node={f} /> })
    }
    for (const c of searchCategories(tree, query)) {
      const start = nextId(c)
      if (!start) continue
      options.push({
        key: `new:${c.path}`,
        section: 'A new ID',
        label: (
          <span className="folder-option">
            <Icon name="plus" size={15} />
            <span className="folder-option-main">
              <span>
                New ID <span className="jd">{start.trim().split('/').pop()}</span> in <FolderName path={c.path} />
              </span>
              <span className="folder-option-up">{c.path.split('/')[0]}</span>
            </span>
          </span>
        ),
      })
    }
    for (const a of newCategories ? searchAreas(tree, query) : []) {
      const start = nextNumber(a)
      if (!start) continue
      options.push({
        key: `cat:${a.path}`,
        section: 'A new category',
        label: (
          <span className="folder-option">
            <Icon name="plus" size={15} />
            <span className="folder-option-main">
              <span>
                New category <span className="jd">{start}</span> in <FolderName path={a.path} />
              </span>
              <span className="folder-option-up">with its first ID, {start}.01</span>
            </span>
          </span>
        ),
      })
    }
  }

  function pick(o: ComboOption) {
    if (o.key.startsWith('id:')) choose(o.key.slice(3))
    else if (o.key.startsWith('new:') && tree) {
      const category = findNode(tree, o.key.slice(4))
      if (category) startNew(category)
    } else if (o.key.startsWith('cat:') && tree) {
      const area = findNode(tree, o.key.slice(4))
      if (area) startCategory(area)
    }
  }

  if (building) {
    return (
      <div className="folder-picker">
        <NewCategoryFields
          id={id}
          area={building}
          onChange={onChange}
          onCancel={() => {
            setBuilding(null)
            onChange('')
            setEditing(true)
            window.setTimeout(() => input.current?.focus())
          }}
        />
      </div>
    )
  }

  return (
    <div className="folder-picker">
      {!editing && value ? (
        <button
          type="button"
          id={id}
          className="folder-value"
          onClick={() => {
            setText('')
            setEditing(true)
            window.setTimeout(() => input.current?.focus())
          }}
        >
          <Icon name="folder" size={16} />
          <span className="folder-value-path">
            {value
              .split('/')
              .filter(Boolean)
              .map((part, i) => {
                const { number, label } = splitFolderName(part)
                return (
                  <span key={i} className="folder-value-part">
                    {i > 0 && <Icon name="chevronRight" size={12} />}
                    {number && <span className="jd">{number}</span>} {label}
                  </span>
                )
              })}
          </span>
          {!exists && <span className="flag">new</span>}
          {exists && node && <TierBadge tier={node.tier} compact />}
          <span className="folder-value-change">Change</span>
        </button>
      ) : (
        <Combobox
          id={id}
          inputRef={input}
          value={text}
          onChange={(t) => {
            setText(t)
            // A path, typed or begun from a category, is the value at once, so the form says what
            // it makes (a new ID, its tier) while the name is still being typed.
            if (t.includes('/')) onChange(t.trim())
          }}
          options={options}
          onPick={pick}
          required={required && !value}
          placeholder={value ? `${value} — type to search` : 'A number or a name: 11.01, bank, invoices…'}
          empty={
            query ? (
              <>No folder fits; a full path “Area/Category/NN.NN Name” makes a new ID.</>
            ) : (
              <>Type a number or a name, or browse the folders.</>
            )
          }
          onKeyDown={(e) => {
            if (e.key === 'Escape') {
              setText('')
              if (value) setEditing(false)
            } else if (e.key === 'Enter' && query) {
              // A typed path, e.g. a new ID: taken as it is.
              e.preventDefault()
              choose(query)
            }
          }}
          onBlur={() => {
            if (query.includes('/')) choose(query)
            else if (value) {
              setText('')
              setEditing(false)
            }
          }}
        />
      )}
      <button
        type="button"
        className="browse-button"
        onClick={() => setBrowsing(true)}
        aria-haspopup="dialog"
        aria-label="Browse the folders"
      >
        <Icon name="folderOpen" size={16} />
        <span className="wide-only">Browse</span>
      </button>
      {browsing && tree && (
        <Sheet label="Choose a folder" onClose={() => setBrowsing(false)}>
          <FolderTree
            root={tree}
            selected={exists ? value : ''}
            hits={null}
            onSelect={(n) => {
              setBrowsing(false)
              if (n.level === 'id') choose(n.path)
              else if (n.level === 'category') startNew(n)
              else if (n.level === 'area' && newCategories) startCategory(n)
            }}
          />
          <p className="muted sheet-note">
            Pick an ID folder, or <Icon name="plus" size={13} /> beside a category for a new ID in it
            {newCategories && ', or an area for a new category'} ({foldersAt(tree, 'id').length} ID folders).
          </p>
        </Sheet>
      )}
    </div>
  )
}

function FolderOption({ node, why }: { node: FolderNode; why?: string }) {
  const up = node.path
    .split('/')
    .slice(0, -1)
    .map((p) => splitFolderName(p).label)
    .join(' › ')
  return (
    <span className="folder-option">
      <Icon name="folder" size={15} />
      <span className="folder-option-main">
        <FolderName path={node.path} name={node.name} />
        <span className="folder-option-up">{why ? `${why} · ${up}` : up}</span>
      </span>
      <span className="folder-option-side">
        <span className="term-count">{node.documents}</span>
        <TierBadge tier={node.tier} compact />
      </span>
    </span>
  )
}
