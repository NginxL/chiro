// Renaming and making folders in the Vault: forms that ask for a plan, which you see first.
import { useState } from 'react'
import { api } from './api.ts'
import { splitFolderName, tierName } from './format.ts'
import { useLoad } from './hooks.ts'
import { nextNumber } from './match.ts'
import type { FolderNode, PoliciesAnswer } from './types.ts'
import { ActionBar, FolderName } from './ui.tsx'
import { childLevel, jdLevel, LEVEL_NAMES, numberHint } from './vault.ts'

/**
 * "New area / category / ID…": the next free number, yours to change, and a name; the tier is
 * inherited unless you choose one, and can only be stricter than a tier a folder above sets.
 */
export function NewFolderForm({
  parent,
  setAbove,
  busy,
  onPropose,
  onCancel,
}: {
  parent: FolderNode
  /** Whether the parent or a folder above it sets a tier: then a looser one here has no effect. */
  setAbove: boolean
  busy: boolean
  onPropose: (request: { parent: string; name: string; tier: string | null }) => void
  onCancel: () => void
}) {
  const level = childLevel(parent)
  const [number, setNumber] = useState(() => nextNumber(parent) ?? '')
  const [name, setName] = useState('')
  const [tier, setTier] = useState('')
  const policies = useLoad(() => api.get<PoliciesAnswer>('/api/policies'), [])
  const tiers = policies.data?.tiers.map((t) => t.id) ?? []
  const noEffect = (t: string) => setAbove && tiers.indexOf(t) < tiers.indexOf(parent.tier)
  if (!level) return null
  const what = LEVEL_NAMES[level]
  return (
    <form
      className="surface folder-form"
      aria-labelledby="new-folder-title"
      onSubmit={(e) => {
        e.preventDefault()
        onPropose({ parent: parent.path, name: `${number.trim()} ${name.trim()}`, tier: tier || null })
      }}
    >
      <h2 id="new-folder-title">
        New {what} {parent.path ? <>in <FolderName path={parent.path} /></> : 'in the vault'}
      </h2>
      <p className="muted folder-form-lead">
        {numberHint(parent)} chiro offers the next free number. Nothing changes until you apply the plan.
      </p>
      <div className="folder-form-fields">
        <label className="folder-form-number">
          Number
          <input value={number} onChange={(e) => setNumber(e.target.value)} required spellCheck={false} inputMode="numeric" />
        </label>
        <label className="folder-form-name">
          Name
          <input value={name} onChange={(e) => setName(e.target.value)} required autoFocus />
        </label>
        <label className="folder-form-tier">
          Tier
          <select value={tier} onChange={(e) => setTier(e.target.value)}>
            <option value="">{`Inherited: ${tierName(parent.tier)}`}</option>
            {tiers.map((t) => (
              <option key={t} value={t} disabled={noEffect(t)}>
                {tierName(t)}
                {noEffect(t) && ' (no effect here)'}
              </option>
            ))}
          </select>
        </label>
      </div>
      <ActionBar>
        <button type="button" onClick={onCancel}>
          Cancel
        </button>
        <button type="submit" className="primary" disabled={busy || !number.trim() || !name.trim()}>
          Show the plan
        </button>
      </ActionBar>
    </form>
  )
}

/** "Rename folder…": a new name after the number, which stays. */
export function RenameFolderForm({
  node,
  busy,
  onPropose,
  onCancel,
}: {
  node: FolderNode
  busy: boolean
  onPropose: (request: { folder: string; name: string }) => void
  onCancel: () => void
}) {
  const level = jdLevel(node)
  const { number, label } = splitFolderName(node.name)
  // A short area name (`10 Finanzen`) gets the canonical number.
  const fixed = level === 'area' && number && /^\d\d$/.test(number) ? `${number[0]}0-${number[0]}9` : (number ?? '')
  const [name, setName] = useState(label)
  if (!level) return null
  const unchanged = `${fixed} ${name.trim()}` === node.name
  return (
    <form
      className="surface folder-form"
      aria-labelledby="rename-folder-title"
      onSubmit={(e) => {
        e.preventDefault()
        onPropose({ folder: node.path, name: `${fixed} ${name.trim()}` })
      }}
    >
      <h2 id="rename-folder-title">Rename {LEVEL_NAMES[level]}</h2>
      <p className="muted folder-form-lead">
        The number stays: chiro, the trash and mirrors know the folder by it. Everything below moves with the folder;
        its folder note is renamed with it.
      </p>
      <div className="folder-form-fields">
        <span className="folder-form-number">
          <span className="field-label">Number</span>
          <span className="jd folder-form-fixed">{fixed}</span>
        </span>
        <label className="folder-form-name">
          Name
          {/* Selected when the form opens: typing replaces the old name. */}
          <input value={name} onChange={(e) => setName(e.target.value)} onFocus={(e) => e.currentTarget.select()} required autoFocus />
        </label>
      </div>
      <ActionBar>
        <button type="button" onClick={onCancel}>
          Cancel
        </button>
        <button type="submit" className="primary" disabled={busy || !name.trim() || unchanged}>
          Show the plan
        </button>
      </ActionBar>
    </form>
  )
}

/**
 * A new category in [area] with its first ID, for filing: the category's number (the
 * next free one, yours to change) and name, and the ID's name. [onChange] gets the full path once
 * both names are there, else ''.
 */
export function NewCategoryFields({
  id,
  area,
  onChange,
  onCancel,
}: {
  id: string
  area: FolderNode
  onChange: (path: string) => void
  onCancel: () => void
}) {
  const [number, setNumber] = useState(() => nextNumber(area) ?? '')
  const [name, setName] = useState('')
  const [first, setFirst] = useState('')

  function update(n: string, c: string, i: string) {
    setNumber(n)
    setName(c)
    setFirst(i)
    onChange(c.trim() && i.trim() && n.trim() ? `${area.path}/${n.trim()} ${c.trim()}/${n.trim()}.01 ${i.trim()}` : '')
  }

  return (
    <div className="new-category" role="group" aria-label={`A new category in ${area.name}`}>
      <div className="new-category-row">
        <span className="new-category-label">
          New category in <FolderName path={area.path} />
        </span>
        <input
          className="new-category-number"
          aria-label="Category number"
          value={number}
          onChange={(e) => update(e.target.value, name, first)}
          required
          inputMode="numeric"
          spellCheck={false}
        />
        <input id={id} aria-label="Category name" placeholder="Category name" value={name} onChange={(e) => update(number, e.target.value, first)} required autoFocus />
      </div>
      <div className="new-category-row">
        <span className="new-category-label">its first ID</span>
        <span className="jd new-category-number">{number.trim() ? `${number.trim()}.01` : '—'}</span>
        <input aria-label="Name of its first ID" placeholder="Name of the ID" value={first} onChange={(e) => update(number, name, e.target.value)} required />
      </div>
      <button type="button" className="link" onClick={onCancel}>
        Choose another folder
      </button>
    </div>
  )
}
