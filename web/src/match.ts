// Finding what the owner means while typing: vault words and folders (the filing forms).
import { splitFolderName } from './format.ts'
import type { FolderNode, Term } from './types.ts'

/** Lower case without accents: "Bohnenglück" is found by "bohnengluck" too. */
export function fold(text: string): string {
  return text.normalize('NFD').replace(/\p{Diacritic}/gu, '').toLowerCase()
}

/**
 * The terms that fit [text], best first: those starting with it (or a word or tag part of them
 * starting with it), then those holding it; within each, the most used. Without text, the most used.
 */
export function matchTerms(terms: Term[], text: string, limit = 8, leaveOut: string[] = []): Term[] {
  const q = fold(text.trim())
  const skip = new Set(leaveOut.map(fold))
  const fits = terms.filter((t) => !skip.has(fold(t.value)))
  if (!q) return fits.slice(0, limit)
  const rank = (t: Term) => {
    const v = fold(t.value)
    if (v === q) return 0
    if (v.startsWith(q)) return 1
    if (v.split(/[\s/\-_.]+/).some((part) => part.startsWith(q))) return 2
    return v.includes(q) ? 3 : 9
  }
  return fits
    .map((t) => [t, rank(t)] as const)
    .filter(([, r]) => r < 9)
    .sort(([a, x], [b, y]) => x - y || b.count - a.count)
    .slice(0, limit)
    .map(([t]) => t)
}

/** Every folder of [root] at [level], in the tree's order. */
export function foldersAt(root: FolderNode | null | undefined, level: FolderNode['level']): FolderNode[] {
  const out: FolderNode[] = []
  const walk = (node: FolderNode) => {
    if (node.level === level) out.push(node)
    node.children.forEach(walk)
  }
  if (root) walk(root)
  return out
}

/** "1101" and "11.01" alike: a query word that is only digits matches a number without its dot. */
function numberFits(number: string, word: string): boolean {
  const n = number.replace(/[.-]/g, '')
  const w = word.replace(/[.-]/g, '')
  return w !== '' && /^\d+$/.test(w) && n.startsWith(w)
}

/**
 * The ID folders for [text] (or those at [levels]), best first. Every word of the query must fit
 * the folder's way down: a number ("11.01", "1101", "11") or the start of a word of a name ("hanse", "bank").
 */
export function searchFolders(
  root: FolderNode | null | undefined,
  text: string,
  limit = 8,
  levels: FolderNode['level'][] = ['id'],
): FolderNode[] {
  const words = fold(text)
    .split(/[\s/]+/)
    .filter(Boolean)
  if (words.length === 0) return []
  const scored: [FolderNode, number][] = []
  for (const node of levels.flatMap((level) => foldersAt(root, level))) {
    const parts = node.path.split('/').map((p) => splitFolderName(p))
    const own = parts[parts.length - 1]
    let score = 0
    let all = true
    for (const word of words) {
      const ownNumber = own.number !== null && numberFits(own.number, word)
      const anyNumber = parts.some((p) => p.number !== null && numberFits(p.number, word))
      const ownName = fold(own.label)
        .split(/[\s\-_.&]+/)
        .some((w) => w.startsWith(word))
      const anyName = parts.some((p) =>
        fold(p.label)
          .split(/[\s\-_.&]+/)
          .some((w) => w.startsWith(word)),
      )
      const anywhere = fold(node.path).includes(word)
      if (ownNumber) score += 6
      else if (ownName) score += 4
      else if (anyNumber) score += 3
      else if (anyName) score += 2
      else if (anywhere) score += 1
      else all = false
    }
    if (all) scored.push([node, score])
  }
  return scored
    .sort(([a, x], [b, y]) => y - x || b.documents - a.documents || a.path.localeCompare(b.path))
    .slice(0, limit)
    .map(([node]) => node)
}

/** The categories for [text]: where a new ID may go. */
export function searchCategories(root: FolderNode | null | undefined, text: string, limit = 2): FolderNode[] {
  const words = fold(text)
    .split(/[\s/]+/)
    .filter(Boolean)
  if (words.length === 0) return []
  return foldersAt(root, 'category')
    .filter((c) => {
      const { number, label } = splitFolderName(c.path.split('/').pop() ?? '')
      return words.every(
        (w) =>
          (number !== null && numberFits(number, w)) ||
          fold(label)
            .split(/[\s\-_.&]+/)
            .some((x) => x.startsWith(w)) ||
          fold(c.path).includes(w),
      )
    })
    .slice(0, limit)
}

/** The areas for [text]: where a new category may go. */
export function searchAreas(root: FolderNode | null | undefined, text: string, limit = 2): FolderNode[] {
  const words = fold(text)
    .split(/[\s/]+/)
    .filter(Boolean)
  if (words.length === 0) return []
  return foldersAt(root, 'area')
    .filter((a) => !a.path.includes('/'))
    .filter((a) => {
      const { number, label } = splitFolderName(a.path)
      return words.every(
        (w) =>
          (number !== null && numberFits(number, w)) ||
          fold(label)
            .split(/[\s\-_.&]+/)
            .some((x) => x.startsWith(w)),
      )
    })
    .slice(0, limit)
}

/** The number after the highest of [used], else the lowest gap, from [first] to [last]; null when all are taken. */
function nextFree(used: number[], first: number, last: number): number | null {
  const after = Math.max(first - 1, ...used) + 1
  if (after <= last) return after
  for (let n = first; n <= last; n++) if (!used.includes(n)) return n
  return null
}

/**
 * The number chiro offers for a new folder in [parent]: the next free one after the
 * highest, else the lowest gap. `50-59` for an area in the vault, `95` for a category in
 * `90-99 …`, `12.04` for an ID in `12 …`. Johnny.Decimal keeps `x0` and `.00` for the folder
 * above, so the first category is `x1` and the first ID `.01`. Null when none is free, or [parent]
 * takes no folders with numbers.
 */
export function nextNumber(parent: FolderNode): string | null {
  const numbers = parent.children.map((c) => splitFolderName(c.name).number).filter((n): n is string => n !== null)
  if (parent.level === 'vault') {
    const used = numbers.filter((n) => /^\d0-\d9$/.test(n)).map((n) => Number(n[0]))
    const n = nextFree(used, 1, 9)
    return n === null ? null : `${n}0-${n}9`
  }
  const own = splitFolderName(parent.path.split('/').pop() ?? '').number
  const depth = parent.path.split('/').length
  if (parent.level === 'area' && depth === 1 && own && /^\d0-\d9$/.test(own)) {
    const used = numbers.filter((n) => /^\d\d$/.test(n) && n[0] === own[0]).map((n) => Number(n[1]))
    const n = nextFree(used, 1, 9)
    return n === null ? null : `${own[0]}${n}`
  }
  if (parent.level === 'category' && own && /^\d\d$/.test(own)) {
    const used = numbers.filter((n) => n.startsWith(`${own}.`)).map((n) => Number(n.slice(3)))
    const n = nextFree(used, 1, 99)
    return n === null ? null : `${own}.${String(n).padStart(2, '0')}`
  }
  return null
}

/**
 * Where a new ID in [category] begins: its path and the next free number, `…/12.04 `. Johnny.Decimal
 * keeps `.00` for the category itself, so the first ID is `.01`. Null for a category without a number.
 */
export function nextId(category: FolderNode): string | null {
  const next = nextNumber({ ...category, level: 'category' })
  return next === null ? null : `${category.path}/${next} `
}
