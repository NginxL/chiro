// The Chat page's logic (src/chat.ts). Run with `pnpm test`.
import assert from 'node:assert/strict'
import { test } from 'node:test'
import {
  MOST_ATTACHED,
  apply,
  asks,
  attach,
  begin,
  keepChoices,
  keptFor,
  opened,
  planState,
  proposals,
  references,
  same,
  seenAs,
  shortens,
  shown,
  sources,
  streaming,
  thread,
  tokenCount,
  turns,
} from '../src/chat.ts'
import type { AttachedView, ChatEvent, ChatItemView, ConversationView } from '../src/types.ts'

const DOC = '01M9XDWME09KXDHGC3NE687D5M'

function conversation(patch: Partial<ConversationView> = {}): ConversationView {
  return {
    id: 'c1',
    title: 'Where is the lease?',
    client: 'chat1',
    clientName: 'Home chat',
    created: '2026-12-01T10:00:00Z',
    updated: '2026-12-01T10:00:00Z',
    items: [],
    inputTokens: 0,
    outputTokens: 0,
    calls: 0,
    running: false,
    ...patch,
  }
}

const tool = (patch: Partial<ChatItemView>): ChatItemView => ({ kind: 'tool', call: 'call_1', tool: 'search', ...patch })

function run(events: ChatEvent[], question?: string) {
  return events.reduce(apply, begin(question))
}

test('a turn comes in as events: the text streams, then its item holds all of it', () => {
  const live = run(
    [
      { n: 1, type: 'item', item: { kind: 'user', text: 'Where is the lease?' } },
      { n: 2, type: 'item', item: tool({ decision: 'running' }) },
      { n: 3, type: 'item', item: tool({ decision: 'released', results: 3 }) },
      { n: 4, type: 'delta', text: 'It lies in ' },
      { n: 5, type: 'delta', text: '**31.02**.' },
    ],
    'Where is the lease?',
  )
  // The question was on the page since it was sent, and the tool call shows once, decided.
  assert.deepEqual(
    live.items.map((i) => [i.kind, i.decision ?? null]),
    [
      ['user', null],
      ['tool', 'released'],
    ],
  )
  assert.equal(live.text, 'It lies in **31.02**.')
  assert.equal(live.status, null)

  const answered = apply(live, { n: 6, type: 'item', item: { kind: 'answer', text: 'It lies in **31.02**.' } })
  assert.equal(answered.text, '')
  assert.equal(answered.items.at(-1)?.text, 'It lies in **31.02**.')
  const done = apply(answered, { n: 7, type: 'done', status: 'done' })
  assert.equal(done.status, 'done')
  assert.equal(done.seen, 7)
})

test('an event that comes again changes nothing', () => {
  const first: ChatEvent = { n: 1, type: 'delta', text: 'Hello' }
  const live = run([first, first, { n: 2, type: 'delta', text: ' there' }, first])
  assert.equal(live.text, 'Hello there')
  assert.equal(live.seen, 2)
})

test('a turn picked up without its question shows the one the server names', () => {
  const live = run([{ n: 1, type: 'item', item: { kind: 'user', text: 'Asked on another device' } }])
  assert.deepEqual(live.items, [{ kind: 'user', text: 'Asked on another device' }])
})

test('what a failed call had sent goes with its note', () => {
  const live = run([
    { n: 1, type: 'delta', text: 'The le' },
    { n: 2, type: 'item', item: { kind: 'note', note: 'failed', text: 'The model did not answer: timeout.' } },
  ])
  assert.equal(live.text, '')
  assert.equal(live.items.length, 1)
})

test('two tool calls of one answer each take their own decision', () => {
  const live = run([
    { n: 1, type: 'item', item: tool({ call: 'a', decision: 'running' }) },
    { n: 2, type: 'item', item: tool({ call: 'a', decision: 'released', results: 2 }) },
    { n: 3, type: 'item', item: tool({ call: 'b', tool: 'get_document', decision: 'running' }) },
    { n: 4, type: 'item', item: tool({ call: 'b', tool: 'get_document', decision: 'approval_required', doc: DOC }) },
  ])
  assert.deepEqual(
    live.items.map((i) => `${i.call}:${i.decision}`),
    ['a:released', 'b:approval_required'],
  )
})

test('the page of a conversation: sent, streamed, ended, read again', () => {
  let state = thread(opened('c1'), { type: 'loaded', conversation: conversation() })
  assert.equal(streaming(state), false)

  state = thread(state, { type: 'sent', id: 'c1', text: 'Where is the lease?' })
  assert.equal(streaming(state), true)
  // An answer asked for before the turn began knows nothing of it, and does not end it.
  state = thread(state, { type: 'loaded', conversation: conversation() })
  assert.equal(streaming(state), true)

  state = thread(state, { type: 'event', event: { n: 1, type: 'item', item: { kind: 'user', text: 'Where is the lease?' } } })
  state = thread(state, { type: 'event', event: { n: 2, type: 'item', item: { kind: 'answer', text: 'In 31.02.' } } })
  assert.deepEqual(
    shown(state).map((i) => i.kind),
    ['user', 'answer'],
  )
  state = thread(state, { type: 'event', event: { n: 3, type: 'done', status: 'done' } })
  assert.equal(streaming(state), false)
  // Until the saved conversation is read, the page keeps what the turn showed.
  assert.equal(shown(state).length, 2)

  const saved = conversation({ items: [{ kind: 'user', text: 'Where is the lease?' }, { kind: 'answer', text: 'In 31.02.' }], calls: 1 })
  state = thread(state, { type: 'loaded', conversation: saved })
  assert.equal(state.live, null)
  assert.equal(shown(state).length, 2)
})

test('a conversation that answers when the page opens is read from its first event', () => {
  const state = thread(opened('c1'), { type: 'loaded', conversation: conversation({ running: true }) })
  assert.equal(streaming(state), true)
  assert.equal(state.live?.seen, 0)
})

test('a conversation made on the page keeps the page; another one starts afresh', () => {
  let state = thread(opened(null), { type: 'made', conversation: conversation() })
  assert.equal(state.id, 'c1')
  // The address now names it: nothing is loaded again.
  assert.equal(thread(state, { type: 'open', id: 'c1' }), state)
  state = thread(state, { type: 'sent', id: 'c1', text: 'Hello' })
  assert.equal(state.page, 0)
  // An answer for a conversation the page has left is dropped.
  const other = thread(state, { type: 'open', id: 'c2' })
  assert.deepEqual(other, opened('c2', 1))
  assert.equal(thread(other, { type: 'loaded', conversation: conversation() }), other)
})

test('a conversation that is gone shows nothing more; one that could not be read is asked for again', () => {
  let state = thread(opened('c1'), { type: 'loaded', conversation: conversation({ running: true }) })
  // A question sent for a conversation the page has left starts no turn here.
  assert.equal(thread(state, { type: 'sent', id: 'c2', text: 'Hello' }), state)
  assert.equal(thread(state, { type: 'failed', id: 'c2', error: 'Not this one.' }), state)

  const failed = thread(state, { type: 'failed', id: 'c1', error: 'chiro is not reachable.' })
  assert.equal(failed.error, 'chiro is not reachable.')
  assert.equal(streaming(failed), true)
  assert.equal(thread(failed, { type: 'retry' }).error, null)

  state = thread(state, { type: 'failed', id: 'c1', error: 'This conversation does not exist (any more).', gone: true })
  assert.equal(state.conversation, null)
  assert.equal(streaming(state), false)
  assert.deepEqual(thread(state, { type: 'retry' }), opened('c1'))
})

test('turns and their sources', () => {
  const items: ChatItemView[] = [
    { kind: 'user', text: 'What does the lease say?' },
    tool({ call: 'a', decision: 'released', results: 2 }),
    tool({ call: 'b', tool: 'get_document', decision: 'redacted', doc: DOC, docTitle: 'Lease' }),
    tool({ call: 'c', tool: 'get_document', decision: 'approval_required', doc: 'OTHER', docTitle: 'Payslip' }),
    tool({ call: 'd', tool: 'get_metadata', decision: 'released', doc: 'THIRD', docTitle: 'Invoice' }),
    tool({ call: 'e', tool: 'get_document', decision: 'redacted', doc: DOC, docTitle: 'Lease' }),
    { kind: 'answer', text: 'It says …' },
    { kind: 'user', text: 'And the deposit?' },
    { kind: 'answer', text: 'Three months.' },
  ]
  const all = turns(items)
  assert.equal(all.length, 2)
  assert.equal(all[0].parts.length, 6)
  // Only what the model got the text of, each once: not a document that waits, nor one it only looked up.
  assert.deepEqual(sources(all[0].parts), [{ doc: DOC, title: 'Lease', redacted: true }])
  assert.deepEqual(sources(all[1].parts), [])
  // A conversation whose first item is no question still shows it.
  assert.deepEqual(turns([{ kind: 'note', text: 'Stopped.' }]), [{ question: null, parts: [{ kind: 'note', text: 'Stopped.' }] }])
})

test('tokens and times in words', () => {
  assert.equal(tokenCount(950), '950')
  assert.equal(tokenCount(18_400), '18.4k')
  assert.equal(tokenCount(99_960), '100k')
  assert.equal(tokenCount(431_200), '431k')
  assert.equal(tokenCount(999_700), '1.0M')
  assert.equal(tokenCount(2_000_000), '2.0M')
  assert.equal(keptFor(7), '7 days after their last message')
  assert.equal(keptFor(1), '1 day after their last message')
  assert.equal(keptFor(0), 'until you remove them')
  assert.deepEqual(keepChoices(7), [1, 7, 30, 90, 365, 0])
  assert.deepEqual(keepChoices(14), [1, 7, 14, 30, 90, 365, 0])
  assert.equal(shortens(7, 1), true)
  assert.equal(shortens(0, 30), true)
  assert.equal(shortens(7, 30), false)
  assert.equal(shortens(7, 0), false)
})

test('a call that waits for your answer is asked in the conversation, until the turn says what became of it', () => {
  const reading = { call: 'call_2', tool: 'get_document', doc: DOC, docTitle: 'Mietvertrag' }
  const waiting = run(
    [
      { n: 1, type: 'item', item: tool({ ...reading, decision: 'running' }) },
      { n: 2, type: 'item', item: tool({ ...reading, decision: 'approval_required', approval: 'a1', waits: true }) },
    ],
    'Lies den Mietvertrag.',
  )
  assert.deepEqual(waiting.items.filter(asks).map((i) => i.approval), ['a1'])

  // Approved: the same call comes again with the decision, and nothing waits any more.
  const approved = apply(waiting, { n: 3, type: 'item', item: tool({ ...reading, decision: 'approved', approval: 'a1' }) })
  assert.equal(approved.items.length, 2)
  assert.equal(approved.items.some(asks), false)
  assert.deepEqual(sources(approved.items), [{ doc: DOC, title: 'Mietvertrag', redacted: false }])

  // "Not now", or no answer in time: the request still waits, on Approvals, and the turn went on.
  const left = apply(waiting, { n: 3, type: 'item', item: tool({ ...reading, decision: 'approval_required', approval: 'a1' }) })
  assert.equal(left.items.some(asks), false)
  assert.equal(left.items[1].decision, 'approval_required')

  // What a conversation keeps never asks: only a running turn does.
  assert.equal(asks(tool({ ...reading, decision: 'approval_required', approval: 'a1', waits: false })), false)
  assert.equal(asks({ kind: 'answer', text: 'Gelesen.' }), false)
})

test('a proposed plan waits, was applied, or is gone', () => {
  const items: ChatItemView[] = [
    { kind: 'user', text: 'Markiere es als geprüft.' },
    tool({ call: 'call_1', tool: 'plan_changes', decision: 'proposed', plan: 'p1' }),
    tool({ call: 'call_2', tool: 'plan_changes', decision: 'refused' }),
    tool({ call: 'call_3', tool: 'get_plan', decision: 'released', plan: 'p1' }),
    tool({ call: 'call_4', tool: 'plan_changes', decision: 'proposed', plan: 'p2' }),
    tool({ call: 'call_5', tool: 'plan_changes', decision: 'proposed', plan: 'p1' }),
  ]
  assert.deepEqual(proposals(items), ['p1', 'p2'])
  assert.deepEqual(proposals([{ kind: 'answer', text: 'Nichts zu ändern.' }]), [])

  const waiting = [{ id: 'p1' }]
  const applied = [{ plan: 'p2' }]
  assert.equal(planState('p1', waiting, applied), 'waits')
  assert.equal(planState('p2', waiting, applied), 'applied')
  assert.equal(planState('p3', waiting, applied), 'gone')
  // Until chiro said which plans wait, the page claims nothing about one.
  assert.equal(planState('p1', undefined, undefined), 'unknown')
  assert.equal(planState('p1', waiting, undefined), 'unknown')
})

test('what is attached to a question: each once, no more than it carries, and sent without its title', () => {
  const bill: AttachedView = { kind: 'document', target: DOC, title: 'Power bill 2025' }
  const folder: AttachedView = { kind: 'folder', target: '50-59 Home/52 Energy' }
  let list = attach([], bill)
  list = attach(list, folder)
  assert.equal(attach(list, { kind: 'document', target: DOC }), list)
  assert.equal(same(bill, { kind: 'document', target: DOC }), true)
  // A folder and a document of the same name are not the same thing.
  assert.equal(same(folder, { kind: 'document', target: folder.target }), false)
  assert.deepEqual(references(list), [
    { kind: 'document', target: DOC },
    { kind: 'folder', target: '50-59 Home/52 Energy' },
  ])

  let full: AttachedView[] = []
  for (let i = 0; i < MOST_ATTACHED + 2; i++) full = attach(full, { kind: 'folder', target: `10-19 Money/1${i}` })
  assert.equal(full.length, MOST_ATTACHED)

  // The question shows with what it points at before the server says so.
  const sent = thread(opened('c1'), { type: 'sent', id: 'c1', text: 'What does it say?', attached: list })
  assert.deepEqual(shown(sent), [{ kind: 'user', text: 'What does it say?', attached: list }])
})

test('a chip says what the chat may have of it', () => {
  const doc: AttachedView = { kind: 'document', target: DOC, title: 'Power bill 2025' }
  // Nothing to say for a document it reads in full, or before chiro answered.
  assert.equal(seenAs(doc, 'Home chat'), null)
  assert.equal(seenAs({ ...doc, access: 'full' }, 'Home chat'), null)
  assert.deepEqual(
    [seenAs({ ...doc, access: 'redacted' }, 'Home chat'), seenAs({ ...doc, access: 'approval' }, 'Home chat')].map((s) => [s?.words, s?.bad]),
    [
      ['redacted', false],
      ['asks you first', false],
    ],
  )
  const hidden = seenAs({ ...doc, access: 'hidden' }, 'Home chat')
  assert.equal(hidden?.words, 'not visible to Home chat')
  assert.equal(hidden?.bad, true)
  // One that left the archive says so, whatever the gate says about nothing.
  assert.equal(seenAs({ ...doc, access: 'hidden', gone: true }, 'Home chat')?.words, 'no longer in the archive')

  const folder: AttachedView = { kind: 'folder', target: '50-59 Home/52 Energy', access: 'full' }
  assert.equal(seenAs({ ...folder, documents: 6, seen: 4 }, 'Home chat')?.words, '4 of 6 documents')
  assert.equal(seenAs({ ...folder, documents: 6, seen: 6 }, 'Home chat')?.words, '6 documents')
  assert.equal(seenAs({ ...folder, documents: 1, seen: 1 }, 'Home chat')?.words, '1 document')
  assert.equal(seenAs({ ...folder, access: 'hidden', documents: 6, seen: 0 }, 'Home chat')?.bad, true)
})
