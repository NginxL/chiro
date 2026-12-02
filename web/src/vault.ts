// The Vault view's address and the folder tree's arithmetic.
import { query } from './api.ts'
import { splitFolderName } from './format.ts'
import type { DocSummary, FolderNode } from './types.ts'

export const FILTERS = ['tier', 'type', 'tag', 'from', 'to', 'quarantine'] as const
export type Filter = (typeof FILTERS)[number]
export type Sort = 'relevance' | 'newest' | 'folders'

/** What the Vault shows, all of it in its address: a query, the open folder, filters, the order. */
export type VaultParams = { q: string; folder: string; sort: string } & Record<Filter, string>

export function readParams(search: URLSearchParams): VaultParams {
  const get = (key: string) => search.get(key) ?? ''
  return {
    q: get('q'),
    folder: get('folder').replace(/^\/+|\/+$/g, ''),
    sort: get('sort'),
    tier: get('tier'),
    type: get('type'),
    tag: get('tag'),
    from: get('from'),
    to: get('to'),
    quarantine: get('quarantine') === 'true' ? 'true' : '',
  }
}

/** `/vault?…` for [p], empty values left out. */
export function vaultUrl(p: Partial<VaultParams>): string {
  return `/vault${query({
    q: p.q?.trim() ? p.q : undefined,
    folder: p.folder,
    tier: p.tier,
    type: p.type,
    tag: p.tag,
    from: p.from,
    to: p.to,
    quarantine: p.quarantine,
    sort: p.sort,
  })}`
}

export function filtered(p: VaultParams): boolean {
  return FILTERS.some((f) => p[f] !== '')
}

/** The order a list takes: by relevance only for a query; newest first otherwise. */
export function sortOf(p: VaultParams): Sort {
  const q = p.q.trim() !== ''
  if (p.sort === 'folders' || p.sort === 'newest') return p.sort
  return q ? 'relevance' : 'newest'
}

export function findNode(root: FolderNode, path: string): FolderNode | null {
  if (root.path === path) return root
  for (const child of root.children) {
    if (path === child.path || path.startsWith(`${child.path}/`)) return findNode(child, path)
  }
  return null
}

/** `a`, `a/b` for `a/b/c`: the folders above [path]. */
export function ancestors(path: string): string[] {
  const parts = path.split('/').filter(Boolean)
  return parts.slice(0, -1).map((_, i) => parts.slice(0, i + 1).join('/'))
}

/** A Johnny.Decimal level: an area (`40-49 …`), a category (`42 …`), an ID folder (`42.01 …`). */
export type JdLevel = 'area' | 'category' | 'id'

/**
 * The Johnny.Decimal level of a folder itself, which "Rename folder…" and "Delete folder…" are
 * for; null for the vault and a plain folder inside an ID folder or a category.
 * Whether a folder is empty enough to delete, the server says.
 */
export function jdLevel(node: FolderNode | null): JdLevel | null {
  if (!node) return null
  const depth = node.path.split('/').filter(Boolean).length
  if (node.level === 'area' && depth === 1) return 'area'
  if (node.level === 'category' && depth === 2) return 'category'
  if (node.level === 'id' && depth === 3) return 'id'
  return null
}

/** What "New folder…" makes in [node]: an area in the vault, a category in an area, an ID in a category. */
export function childLevel(node: FolderNode | null): JdLevel | null {
  if (!node) return null
  if (node.level === 'vault') return 'area'
  const level = jdLevel(node)
  return level === 'area' ? 'category' : level === 'category' ? 'id' : null
}

/**
 * The free ID numbers below the highest in a category: `.01` up, `.00` aside.
 * Empty for any other folder.
 */
export function idGaps(node: FolderNode | null): number[] {
  if (jdLevel(node) !== 'category') return []
  const taken = new Set(
    node!.children
      .filter((c) => c.level === 'id')
      .map((c) => /^\d\d\.(\d\d) /.exec(c.name)?.[1])
      .filter((n): n is string => !!n)
      .map(Number)
      .filter((n) => n >= 1),
  )
  const highest = Math.max(0, ...taken)
  return Array.from({ length: highest }, (_, i) => i + 1).filter((n) => !taken.has(n))
}

/** How the app names a level to you. */
export const LEVEL_NAMES: Record<JdLevel, string> = { area: 'area', category: 'category', id: 'ID' }

/** The folder [path] is in: '' for an area. */
export function parentOf(path: string): string {
  const parts = path.split('/').filter(Boolean)
  return parts.slice(0, -1).join('/')
}

const collator = new Intl.Collator(undefined, { numeric: true, sensitivity: 'base' })

/** Newest first; documents without a date last. */
export function newestFirst(a: DocSummary, b: DocSummary): number {
  if (a.date !== b.date) return (b.date ?? '').localeCompare(a.date ?? '')
  return collator.compare(a.title, b.title)
}

/** Documents under their folders, the folders in the tree's order, each keeping the list's order. */
export function byFolder(docs: DocSummary[]): { folder: string; docs: DocSummary[] }[] {
  const groups = new Map<string, DocSummary[]>()
  for (const d of docs) {
    const key = d.folder || d.path
    groups.set(key, [...(groups.get(key) ?? []), d])
  }
  return [...groups.entries()]
    .sort(([a], [b]) => collator.compare(a, b))
    .map(([folder, list]) => ({ folder, docs: list }))
}

/** What the number of a new folder in [parent] may be, in words. */
export function numberHint(parent: FolderNode): string {
  const own = splitFolderName(parent.path.split('/').pop() ?? '').number ?? ''
  switch (childLevel(parent)) {
    case 'area':
      return 'An area is numbered 10-19 to 90-99; 00-09 is chiro’s.'
    case 'category':
      return `A category in this area is numbered ${own[0]}0 to ${own[0]}9.`
    case 'id':
      return `An ID in this category is numbered ${own}.01 to ${own}.99.`
    default:
      return ''
  }
}
