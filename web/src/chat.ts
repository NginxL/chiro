// The Chat page's logic, apart from its components: how a running turn's events become what the
// page shows, and what a conversation's items say about sources and tokens.
import type { AttachedView, ChatEvent, ChatItemView, ConversationView, Reference } from './types.ts'

/** A turn while it comes in. */
export type LiveTurn = {
  /** The number of the last event taken in: a stream that connects again is asked for what came after. */
  seen: number
  items: ChatItemView[]
  /** The answer's text so far, until the item that holds all of it comes. */
  text: string
  /** How it ended, once its last event came. */
  status: string | null
}

/** A turn that starts: with [question] it shows what you asked, and what you attached, before the server says so. */
export function begin(question?: string, attached: AttachedView[] = []): LiveTurn {
  return { seen: 0, items: question ? [{ kind: 'user', text: question, attached }] : [], text: '', status: null }
}

/** [turn] after [event]. An event taken in before changes nothing: a stream that connects again may repeat. */
export function apply(turn: LiveTurn, event: ChatEvent): LiveTurn {
  if (event.n <= turn.seen) return turn
  const next = { ...turn, seen: event.n }
  if (event.type === 'delta') return { ...next, text: turn.text + (event.text ?? '') }
  if (event.type === 'done') return { ...next, status: event.status ?? 'done' }
  const item = event.item
  if (!item) return next
  // The question is on the page since it was sent.
  if (item.kind === 'user' && turn.items.some((i) => i.kind === 'user')) return next
  // A tool call comes twice: running, then with what chiro decided.
  const at = item.kind === 'tool' && item.call ? turn.items.findIndex((i) => i.kind === 'tool' && i.call === item.call) : -1
  const items = at < 0 ? [...turn.items, item] : turn.items.map((i, index) => (index === at ? item : i))
  // An item ends the text that streamed before it: an answer holds all of it, and what a failed
  // call had sent by then is not part of the conversation.
  return { ...next, items, text: '' }
}

/** What the page of one conversation holds. */
export type Thread = {
  /** The conversation shown; null for one that is not made yet. */
  id: string | null
  /** Counts the conversations this page showed: what belongs to one, such as a draft, starts afresh with the next. */
  page: number
  conversation: ConversationView | null
  /** The turn that runs, or just ended and is not read from the server yet. */
  live: LiveTurn | null
  error: string | null
}

export type ThreadAction =
  | { type: 'open'; id: string | null }
  | { type: 'made'; conversation: ConversationView }
  | { type: 'loaded'; conversation: ConversationView }
  | { type: 'sent'; id: string; text: string; attached?: AttachedView[] }
  | { type: 'event'; event: ChatEvent }
  /** A conversation could not be read; [gone] when the server has none of that id (any more). */
  | { type: 'failed'; id: string; error: string; gone?: boolean }
  | { type: 'retry' }

export function opened(id: string | null, page = 0): Thread {
  return { id, page, conversation: null, live: null, error: null }
}

export function thread(state: Thread, action: ThreadAction): Thread {
  switch (action.type) {
    case 'open':
      return state.id === action.id ? state : opened(action.id, state.page + 1)
    case 'made':
      // The page stays the one the question was written on.
      return { ...state, id: action.conversation.id, conversation: action.conversation, live: null, error: null }
    case 'loaded': {
      const conversation = action.conversation
      // An answer for a conversation this page has left since.
      if (conversation.id !== state.id) return state
      if (state.live && state.live.status === null) {
        // A turn's own events say when it ends: an answer asked for before it began knows nothing of it.
        return conversation.running ? { ...state, conversation, error: null } : state
      }
      return { ...state, conversation, live: conversation.running ? begin() : null, error: null }
    }
    case 'sent':
      return action.id === state.id ? { ...state, live: begin(action.text, action.attached), error: null } : state
    case 'event':
      return state.live ? { ...state, live: apply(state.live, action.event) } : state
    case 'failed':
      if (action.id !== state.id) return state
      // One that is gone shows nothing more, and no turn of it is read on.
      return action.gone ? { ...opened(state.id, state.page), error: action.error } : { ...state, error: action.error }
    case 'retry':
      // Without the error the page asks again for a conversation it has not read.
      return { ...state, error: null }
  }
}

/** Whether a turn runs whose events the page reads. */
export function streaming(state: Thread): boolean {
  return state.live !== null && state.live.status === null
}

/** Everything the conversation shows now: what is saved, then the running turn. */
export function shown(state: Thread): ChatItemView[] {
  return [...(state.conversation?.items ?? []), ...(state.live?.items ?? [])]
}

/** A question and what followed it, up to the next question. */
export type Turn = { question: ChatItemView | null; parts: ChatItemView[] }

export function turns(items: ChatItemView[]): Turn[] {
  const all: Turn[] = []
  for (const item of items) {
    if (item.kind === 'user') all.push({ question: item, parts: [] })
    else if (all.length === 0) all.push({ question: null, parts: [item] })
    else all[all.length - 1].parts.push(item)
  }
  return all
}

/** The most documents and folders one question points at. */
export const MOST_ATTACHED = 8

/** Whether [a] and [b] point at the same document or folder. */
export function same(a: Reference, b: Reference): boolean {
  return a.kind === b.kind && a.target === b.target
}

/** [list] with [one] attached too: each once, and no more than a question carries. */
export function attach(list: AttachedView[], one: AttachedView): AttachedView[] {
  return list.some((a) => same(a, one)) || list.length >= MOST_ATTACHED ? list : [...list, one]
}

/** What goes to the server of what is attached: what each points at, and no title. */
export function references(list: AttachedView[]): Reference[] {
  return list.map(({ kind, target }) => ({ kind, target }))
}

/** What a chip says about what a chat may have of it. */
export type SeenAs = {
  words: string
  /** The same in a sentence, for a tooltip. */
  why: string
  /** The chat gets nothing of it. */
  bad: boolean
}

/**
 * What the chat named [chat] may have of [one], as its chip says it before the question is sent;
 * null when there is nothing to say: a document it reads in full, or one chiro has not answered for yet.
 */
export function seenAs(one: AttachedView, chat: string): SeenAs | null {
  if (one.gone) {
    return { words: 'no longer in the archive', why: 'It was deleted or moved since.', bad: true }
  }
  switch (one.access) {
    case 'hidden':
      return {
        words: `not visible to ${chat}`,
        why: `It lies above what ${chat} sees. The model is told only that something is attached that it may not see.`,
        bad: true,
      }
    case 'redacted':
      return { words: 'redacted', why: `${chat} gets its text with personal data replaced.`, bad: false }
    case 'approval':
      return { words: 'asks you first', why: `Its text goes to ${chat} only once you approve it, here in the conversation.`, bad: false }
    case 'full': {
      if (one.kind !== 'folder' || typeof one.documents !== 'number') return null
      const seen = one.seen ?? 0
      const all = `${one.documents} ${one.documents === 1 ? 'document' : 'documents'}`
      return seen < one.documents
        ? { words: `${seen} of ${all}`, why: `${chat} sees ${seen} of the ${all} in and below this folder.`, bad: false }
        : { words: all, why: `${chat} sees every document in and below this folder.`, bad: false }
    }
    default:
      return null
  }
}

/** Whether the running turn waits at [item] for your answer: the page asks you there. */
export function asks(item: ChatItemView): boolean {
  return item.kind === 'tool' && item.waits === true && !!item.approval
}

/** The plans the model proposed in [items] and chiro took, each once, in the order they came. */
export function proposals(items: ChatItemView[]): string[] {
  const all: string[] = []
  for (const item of items) {
    if (item.kind !== 'tool' || item.tool !== 'plan_changes' || item.decision !== 'proposed' || !item.plan) continue
    if (!all.includes(item.plan)) all.push(item.plan)
  }
  return all
}

/**
 * Where a plan the model proposed stands: it `waits` for you, you `applied` it, or it is `gone`
 * (rejected, or expired unanswered). `unknown` until chiro said which plans wait and which were applied.
 */
export type PlanState = 'waits' | 'applied' | 'gone' | 'unknown'

export function planState(id: string, waiting: { id: string }[] | undefined, applied: { plan: string }[] | undefined): PlanState {
  if (!waiting || !applied) return 'unknown'
  if (waiting.some((p) => p.id === id)) return 'waits'
  return applied.some((p) => p.plan === id) ? 'applied' : 'gone'
}

/** The decisions with which a document's text went to the model. */
const READ = ['released', 'redacted', 'approved', 'revealed']

/** A document the model read for an answer. */
export type Source = {
  doc: string
  /** Its title as you see it; none once it left the vault. */
  title: string | null
  /** Whether the model got its text with personal data replaced. */
  redacted: boolean
}

/**
 * The documents whose text chiro gave the model in [parts], each once, in the order it read
 * them. They come from what the gate decided, not from what the model says it read.
 */
export function sources(parts: ChatItemView[]): Source[] {
  const all: Source[] = []
  for (const item of parts) {
    if (item.kind !== 'tool' || !item.doc || !READ.includes(item.decision ?? '')) continue
    if (item.tool !== 'get_document' && item.tool !== 'reveal') continue
    const before = all.find((s) => s.doc === item.doc)
    if (before) before.redacted = before.redacted || item.decision === 'redacted'
    else all.push({ doc: item.doc, title: item.docTitle ?? null, redacted: item.decision === 'redacted' })
  }
  return all
}

/** A number of tokens, short: 950, 18.4k, 2.0M. */
export function tokenCount(n: number): string {
  if (n < 1000) return String(n)
  if (n < 99_950) return `${(n / 1000).toFixed(1)}k`
  if (n < 999_500) return `${Math.round(n / 1000)}k`
  return `${(n / 1_000_000).toFixed(1)}M`
}

/** How long conversations are kept, after "kept": "7 days", "until you remove them". */
export function keptFor(days: number): string {
  if (days <= 0) return 'until you remove them'
  return days === 1 ? '1 day after their last message' : `${days} days after their last message`
}

/** The times the page offers for keeping conversations, in days; [current] among them, whatever it is. */
export function keepChoices(current: number): number[] {
  const usual = [1, 7, 30, 90, 365, 0]
  if (usual.includes(current)) return usual
  // 0, "until removed", stays last.
  return [...usual.slice(0, -1), current].sort((a, b) => a - b).concat(0)
}

/** Whether keeping for [next] days instead of [now] removes conversations at once. */
export function shortens(now: number, next: number): boolean {
  return next > 0 && (now <= 0 || next < now)
}
