// What the filing fields find while the owner types (src/match.ts). Run with `pnpm test`.
import assert from 'node:assert/strict'
import { test } from 'node:test'
import { fold, matchTerms, nextId, nextNumber, searchAreas, searchCategories, searchFolders } from '../src/match.ts'
import type { FolderNode, Term } from '../src/types.ts'

function folder(path: string, children: FolderNode[] = [], documents = 1): FolderNode {
  const depth = path.split('/').length
  return {
    path,
    name: path.split('/').pop()!,
    level: depth === 1 ? 'area' : depth === 2 ? 'category' : 'id',
    tier: 'redacted',
    hasNote: false,
    documents,
    ocrOff: false,
    searchMetadata: false,
    children,
  }
}

const bank = folder('10-19 Finanzen/11 Bank & Depot', [
  folder('10-19 Finanzen/11 Bank & Depot/11.01 Hanse Direktbank', [], 4),
  folder('10-19 Finanzen/11 Bank & Depot/11.02 Kranich Invest', [], 3),
])
const bills = folder('10-19 Finanzen/12 Rechnungen & Belege', [
  folder('10-19 Finanzen/12 Rechnungen & Belege/12.01 Voltwerk Elektronik'),
  folder('10-19 Finanzen/12 Rechnungen & Belege/12.02 Bohnenglück'),
  folder('10-19 Finanzen/12 Rechnungen & Belege/12.09 Hammer & Nagel'),
])
const empty = folder('10-19 Finanzen/13 Kredite', [], 0)
const health = folder('40-49 Gesundheit/44 Rezepte & Rechnungen', [folder('40-49 Gesundheit/44 Rezepte & Rechnungen/44.01 Physiotherapie')])
const root: FolderNode = {
  ...folder('Vault'),
  path: '',
  level: 'vault',
  children: [folder('10-19 Finanzen', [bank, bills, empty]), folder('40-49 Gesundheit', [health])],
}
const paths = (nodes: FolderNode[]) => nodes.map((n) => n.path.split('/').pop())

test('terms: the start of a value or of a part of it first, the most used next; accents do not matter', () => {
  const terms: Term[] = [
    { value: 'steuer/2025', count: 6 },
    { value: 'finanzen/bank', count: 9 },
    { value: 'bank-statement', count: 3 },
    { value: 'Bohnenglück', count: 1 },
  ]
  assert.deepEqual(
    matchTerms(terms, 'bank').map((t) => t.value),
    ['bank-statement', 'finanzen/bank'],
  )
  assert.deepEqual(
    matchTerms(terms, 'BOHNENGLUCK').map((t) => t.value),
    ['Bohnenglück'],
  )
  assert.deepEqual(
    matchTerms(terms, '').map((t) => t.value),
    ['steuer/2025', 'finanzen/bank', 'bank-statement', 'Bohnenglück'],
  )
  assert.deepEqual(
    matchTerms(terms, 'ban', 8, ['finanzen/bank']).map((t) => t.value),
    ['bank-statement'],
  )
  assert.equal(fold('Ärztin Ü'), 'arztin u')
})

test('folders by number, with or without the dot, and by the start of a name', () => {
  assert.deepEqual(paths(searchFolders(root, '11.01')), ['11.01 Hanse Direktbank'])
  assert.deepEqual(paths(searchFolders(root, '1102')), ['11.02 Kranich Invest'])
  assert.deepEqual(paths(searchFolders(root, 'hanse')), ['11.01 Hanse Direktbank'])
  assert.deepEqual(paths(searchFolders(root, 'bohnenglu')), ['12.02 Bohnenglück'])
  // A category's number or name finds its IDs; every word must fit.
  assert.deepEqual(paths(searchFolders(root, '11')), ['11.01 Hanse Direktbank', '11.02 Kranich Invest'])
  assert.deepEqual(paths(searchFolders(root, 'rechnungen physio')), ['44.01 Physiotherapie'])
  assert.deepEqual(paths(searchFolders(root, 'nothing')), [])
  assert.deepEqual(searchFolders(root, '  '), [])
})

test('categories for a new ID, and its next free number', () => {
  assert.deepEqual(paths(searchCategories(root, 'rechnungen')), ['12 Rechnungen & Belege', '44 Rezepte & Rechnungen'])
  assert.equal(nextId(bank), '10-19 Finanzen/11 Bank & Depot/11.03 ')
  // After the highest number, not into a gap; an empty category starts at .01.
  assert.equal(nextId(bills), '10-19 Finanzen/12 Rechnungen & Belege/12.10 ')
  assert.equal(nextId(empty), '10-19 Finanzen/13 Kredite/13.01 ')
  assert.equal(nextId({ ...empty, path: '10-19 Finanzen/Misc' }), null)
})

test('areas for a new category, and the next free number at every level', () => {
  const finance = folder('10-19 Finanzen', [bank, bills, empty])
  const personal = folder('90-99 Persönlich', [folder('90-99 Persönlich/91 Ausweise'), folder('90-99 Persönlich/94 Sonstiges')])
  const full = folder('80-89 Digital', [1, 2, 3, 4, 5, 6, 7, 8, 9].map((n) => folder(`80-89 Digital/8${n} Teil ${n}`)))
  const vault: FolderNode = { ...folder('', [finance, personal]), path: '', name: 'Vault', level: 'vault' }
  assert.deepEqual(paths(searchAreas(vault, 'persö')), ['90-99 Persönlich'])
  assert.deepEqual(paths(searchAreas(vault, '9')), ['90-99 Persönlich'])
  // After the highest number; x0 and .00 belong to the folder above.
  assert.equal(nextNumber(personal), '95')
  assert.equal(nextNumber(folder('70-79 Bildung')), '71')
  assert.equal(nextNumber(full), null)
  assert.equal(nextNumber(bank), '11.03')
  assert.equal(nextNumber(vault), '20-29')
  // With the highest taken, the lowest gap.
  assert.equal(nextNumber({ ...vault, children: [finance, personal, folder('20-29 Arbeit')] }), '30-39')
  assert.equal(nextNumber(folder('90-99 Persönlich', [folder('90-99 Persönlich/99 Rest')])), '91')
})
