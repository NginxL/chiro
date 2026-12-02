// The Policies form's fields (src/policyForm.ts). Run with `pnpm test`.
import assert from 'node:assert/strict'
import { test } from 'node:test'
import { draftOf, joinList, redacts, requestOf, splitList } from '../src/policyForm.ts'
import type { PoliciesAnswer } from '../src/types.ts'

test('a field splits at commas, except in a glob’s braces or in quotes', () => {
  assert.deepEqual(splitList('steuer/*, rente/*'), ['steuer/*', 'rente/*'])
  assert.deepEqual(splitList(' a ,, b ,'), ['a', 'b'])
  assert.deepEqual(splitList('{rechnung,beleg}/*, *.pdf'), ['{rechnung,beleg}/*', '*.pdf'])
  assert.deepEqual(splitList('"Nordlicht, Kiel", Ost'), ['Nordlicht, Kiel', 'Ost'])
  assert.deepEqual(splitList('"Sag ""ja"", bitte"'), ['Sag "ja", bitte'])
  assert.deepEqual(splitList('Sag "ja"'), ['Sag "ja"'])
  assert.deepEqual(splitList(''), [])
})

test('values read back from the field they are written into', () => {
  const values = ['steuer/*', '{a,b}', 'Nordlicht, Kiel', '"zitiert"', 'Sag "ja", bitte', 'äöü: #1', "'x'"]
  const text = joinList(values)
  assert.equal(text.startsWith('steuer/*, {a,b}, "Nordlicht, Kiel"'), true)
  assert.deepEqual(splitList(text), values)
})

const answer: PoliciesAnswer = {
  path: '00-09 System/01 Chiro/policies.yaml',
  text: '',
  sha256: 'abc',
  settings: {
    defaultTier: 'redacted',
    askSearch: 'text',
    askSearchMetadata: 'title',
    trashRetentionDays: 30,
    bulkBrakeDocuments: 50,
    bulkBrakeKilobytes: 2048,
    bulkBrakeReveals: 10,
    searchModel: 'idle',
  },
  tiers: [
    { id: 'open', name: 'Open', local: 'full', cloud: 'full', reveal: false },
    { id: 'redacted', name: 'Redacted', local: 'full', cloud: 'redacted', reveal: true },
    { id: 'sealed', name: 'Sealed', local: 'deny', cloud: 'deny', reveal: false },
  ],
  rules: [
    { name: 'Verträge', match: '', tags: ['vertrag/*', '{a,b}'], types: [], correspondents: ['Nordlicht, Kiel'], paths: [], tier: 'redacted', holdYears: 4 },
    { name: 'Nur halten', match: '', tags: [], types: ['note'], correspondents: [], paths: [], tier: null, holdYears: null },
  ],
}

test('the form as loaded makes the request the file already says', () => {
  const r = requestOf(draftOf(answer), answer)
  assert.deepEqual(r.rules, [
    { name: 'Verträge', tags: ['vertrag/*', '{a,b}'], types: [], correspondents: ['Nordlicht, Kiel'], paths: [], tier: 'redacted', holdYears: 4 },
    { name: 'Nur halten', tags: [], types: ['note'], correspondents: [], paths: [], tier: null, holdYears: null },
  ])
  assert.deepEqual(r.tiers, answer.tiers)
  assert.equal(r.sha256, 'abc')
})

test('a part the form cannot write back is left out of the request', () => {
  const limited = { ...answer, formLimits: { rules: 'rule "x" tests something the form does not know: folder' } }
  const r = requestOf(draftOf(limited), limited)
  assert.equal(r.rules, undefined)
  assert.equal(r.tiers?.length, 3)
})

test('values in clear only where some client gets the text redacted', () => {
  assert.equal(redacts({ local: 'full', cloud: 'redacted' }), true)
  assert.equal(redacts({ local: 'approve', cloud: 'approve_redacted' }), true)
  assert.equal(redacts({ local: 'full', cloud: 'full' }), false)
  assert.equal(redacts({ local: 'approve', cloud: 'deny' }), false)
})
