// A question handed from the search palette to a new conversation (src/ask.ts). Run with `pnpm test`.
import assert from 'node:assert/strict'
import { test } from 'node:test'
import { ASKED_FOR, askable, fresh, hand, handed, remembered, take, watch } from '../src/ask.ts'
import type { ChatClientView } from '../src/types.ts'

function chat(id: string, problem: string | null = null): ChatClientView {
  return { id, name: id, provider: 'p', providerName: 'P', model: 'm', trust: 'cloud', limit: 'ask', proposes: true, problem }
}

test('the chats that can answer are offered, the one used last first', () => {
  const chats = [chat('a'), chat('b', 'No key.'), chat('c'), chat('d')]
  assert.deepEqual(
    askable(chats, 'c').map((c) => c.id),
    ['c', 'a', 'd'],
  )
  // One that cannot answer is not offered, even when it was used last; without one used last, the order stays.
  assert.deepEqual(
    askable(chats, 'b').map((c) => c.id),
    ['a', 'c', 'd'],
  )
  assert.deepEqual(
    askable(chats, null).map((c) => c.id),
    ['a', 'c', 'd'],
  )
  assert.deepEqual(askable(undefined, 'a'), [])
  assert.deepEqual(askable([chat('a', 'Its budget is used up.')], null), [])
})

test('a handed question waits until it is taken, and tells who watches', () => {
  let told = 0
  const end = watch(() => {
    told += 1
  })
  assert.equal(handed(), null)
  const asked = hand('a', 'Where is my contract?', 1_000)
  assert.equal(handed(), asked)
  assert.deepEqual(asked, { chat: 'a', text: 'Where is my contract?', attached: [], at: 1_000 })
  assert.equal(told, 1)

  // A later question takes its place; taking the earlier one changes nothing.
  const later = hand('b', 'And the bill?', 2_000)
  take(asked)
  assert.equal(handed(), later)
  assert.equal(told, 2)

  take(later)
  assert.equal(handed(), null)
  assert.equal(told, 3)
  take(later)
  assert.equal(told, 3)

  end()
  hand('a', 'Once more', 3_000)
  assert.equal(told, 3)
  take(handed()!)
})

test('a question that waited too long is not sent any more', () => {
  const asked = hand('a', 'Where is it?', 5_000)
  assert.equal(fresh(asked, 5_000), true)
  assert.equal(fresh(asked, 5_000 + ASKED_FOR), true)
  assert.equal(fresh(asked, 5_001 + ASKED_FOR), false)
  take(asked)
})

test('a document or a folder is handed over with no question and no chat', () => {
  const folder = { kind: 'folder' as const, target: '10-19 Finanzen/11 Bank & Depot' }
  const asked = hand(null, '', 7_000, [folder])
  assert.deepEqual(handed(), { chat: null, text: '', attached: [folder], at: 7_000 })
  take(asked)
  assert.equal(handed(), null)
})

test('without a browser there is no chat used last', () => {
  assert.equal(remembered(), null)
})
