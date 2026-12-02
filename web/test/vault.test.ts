// The Vault view's address and arithmetic (src/vault.ts). Run with `pnpm test`.
import assert from 'node:assert/strict'
import { test } from 'node:test'
import { splitFolderName } from '../src/format.ts'
import type { DocSummary, FolderNode } from '../src/types.ts'
import { ancestors, byFolder, childLevel, idGaps, jdLevel, newestFirst, numberHint, parentOf, readParams, sortOf, vaultUrl } from '../src/vault.ts'

test('an address holds the query, the folder and the filters, and gives them back', () => {
  const url = vaultUrl({ q: 'Rechnung März', folder: '10-19 Finanzen/11 Bank & Depot', tier: 'ask', type: '', sort: '' })
  assert.equal(url, '/vault?q=Rechnung+M%C3%A4rz&folder=10-19+Finanzen%2F11+Bank+%26+Depot&tier=ask')
  const p = readParams(new URL(url, 'http://x').searchParams)
  assert.equal(p.q, 'Rechnung März')
  assert.equal(p.folder, '10-19 Finanzen/11 Bank & Depot')
  assert.equal(p.tier, 'ask')
  assert.equal(p.type, '')
  // A blank query is no query; slashes around a folder go.
  assert.equal(vaultUrl({ q: '   ', folder: '' }), '/vault')
  assert.equal(readParams(new URLSearchParams('folder=/20-29 Arbeit/')).folder, '20-29 Arbeit')
  // Quarantine: on or off, nothing else.
  assert.equal(vaultUrl({ quarantine: 'true' }), '/vault?quarantine=true')
  assert.equal(readParams(new URLSearchParams('quarantine=true')).quarantine, 'true')
  assert.equal(readParams(new URLSearchParams('quarantine=yes')).quarantine, '')
})

test('the order: relevance only for a query, newest otherwise, by folder when asked', () => {
  const p = readParams(new URLSearchParams(''))
  assert.equal(sortOf({ ...p, q: 'x' }), 'relevance')
  assert.equal(sortOf(p), 'newest')
  assert.equal(sortOf({ ...p, sort: 'relevance' }), 'newest')
  assert.equal(sortOf({ ...p, q: 'x', sort: 'folders' }), 'folders')
})

test('the folders above a folder, and Johnny.Decimal names split', () => {
  assert.deepEqual(ancestors('10-19 Finanzen/11 Bank/11.01 Hanse'), ['10-19 Finanzen', '10-19 Finanzen/11 Bank'])
  assert.deepEqual(ancestors(''), [])
  assert.deepEqual(splitFolderName('11.01 Hanse Direktbank'), { number: '11.01', label: 'Hanse Direktbank' })
  assert.deepEqual(splitFolderName('10-19 Finanzen'), { number: '10-19', label: 'Finanzen' })
  assert.deepEqual(splitFolderName('12 Rechnungen & Belege'), { number: '12', label: 'Rechnungen & Belege' })
  assert.deepEqual(splitFolderName('Archiv 2019'), { number: null, label: 'Archiv 2019' })
})

const doc = (title: string, folder: string, date: string | null): DocSummary => ({
  id: title,
  path: `${folder}/${title}.pdf`,
  folder,
  fileName: `${title}.pdf`,
  title,
  date,
  tags: [],
  zone: 'vault',
  kind: 'file',
  flags: [],
  held: false,
})

test('documents by folder keep the list order inside a folder; folders in the tree order', () => {
  const docs = [
    doc('c', '12 B/12.10 Z', '2026-01-01'),
    doc('a', '12 B/12.02 Y', '2025-01-01'),
    doc('d', '12 B/12.10 Z', '2024-01-01'),
    doc('b', '11 A/11.01 X', null),
  ]
  assert.deepEqual(
    byFolder(docs).map((g) => [g.folder, g.docs.map((d) => d.title)]),
    [
      ['11 A/11.01 X', ['b']],
      ['12 B/12.02 Y', ['a']],
      ['12 B/12.10 Z', ['c', 'd']],
    ],
  )
  assert.deepEqual(
    [...docs].sort(newestFirst).map((d) => d.title),
    ['c', 'a', 'd', 'b'],
  )
})

test('areas, categories and ID folders are renamed and deleted, and take a folder one level down', () => {
  const node = (path: string, level: FolderNode['level'], children: FolderNode[] = []): FolderNode => ({
    path,
    name: path.split('/').pop() ?? '',
    level,
    tier: 'redacted',
    hasNote: true,
    documents: 0,
    ocrOff: false,
    searchMetadata: false,
    children,
  })
  assert.equal(jdLevel(node('30-39 Freizeit/34 Garten/34.02 Hochbeete', 'id')), 'id')
  assert.equal(jdLevel(node('30-39 Freizeit', 'area')), 'area')
  assert.equal(jdLevel(node('30-39 Freizeit/34 Garten', 'category')), 'category')
  // A plain folder inside an ID folder or a category has no number of its own.
  assert.equal(jdLevel(node('30-39 Freizeit/34 Garten/34.02 Hochbeete/Skizzen', 'id')), null)
  assert.equal(jdLevel(node('30-39 Freizeit/34 Garten/Skizzen', 'category')), null)
  assert.equal(jdLevel(node('', 'vault')), null)
  assert.equal(jdLevel(null), null)
  assert.equal(childLevel(node('', 'vault')), 'area')
  assert.equal(childLevel(node('30-39 Freizeit', 'area')), 'category')
  assert.equal(childLevel(node('30-39 Freizeit/34 Garten', 'category')), 'id')
  assert.equal(childLevel(node('30-39 Freizeit/34 Garten/34.02 Hochbeete', 'id')), null)
  assert.equal(numberHint(node('30-39 Freizeit', 'area')), 'A category in this area is numbered 30 to 39.')
  assert.equal(numberHint(node('30-39 Freizeit/34 Garten', 'category')), 'An ID in this category is numbered 34.01 to 34.99.')
  assert.equal(parentOf('30-39 Freizeit/34 Garten/34.02 Hochbeete'), '30-39 Freizeit/34 Garten')
  assert.equal(parentOf('30-39 Freizeit'), '')
})

test('a category’s free ID numbers below the highest, for Close number gaps…', () => {
  const node = (path: string, level: FolderNode['level'], children: FolderNode[] = []): FolderNode => ({
    path,
    name: path.split('/').pop() ?? '',
    level,
    tier: 'redacted',
    hasNote: true,
    documents: 0,
    ocrOff: false,
    searchMetadata: false,
    children,
  })
  const category = (...ids: string[]) =>
    node(
      '30-39 Freizeit/34 Garten',
      'category',
      ids.map((id) => node(`30-39 Freizeit/34 Garten/${id}`, 'id')),
    )
  assert.deepEqual(idGaps(category('34.01 Beete', '34.04 Teich', '34.06 Zaun')), [2, 3, 5])
  assert.deepEqual(idGaps(category('34.01 Beete', '34.02 Teich')), [])
  // .00 belongs to the category; a plain folder has no number.
  assert.deepEqual(idGaps(category('34.00 Index', '34.02 Teich')), [1])
  assert.deepEqual(idGaps(category()), [])
  assert.deepEqual(idGaps(node('30-39 Freizeit', 'area', [node('30-39 Freizeit/33 Reisen', 'category')])), [])
})
