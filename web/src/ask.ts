// A question on its way to a new conversation: from where it was written (the search palette) to
// the Chat page, which makes the conversation and sends it. It is handed over in memory and never
// through an address: a link cannot make chiro ask a model.
import type { ChatClientView } from './types.ts'

/** The chat this browser used last: a new conversation starts with it. */
const LAST_CHAT = 'chiro.chat'

export function remembered(): string | null {
  try {
    return window.localStorage.getItem(LAST_CHAT)
  } catch {
    return null
  }
}

export function remember(id: string) {
  try {
    window.localStorage.setItem(LAST_CHAT, id)
  } catch {
    // No storage (a private window): the first chat is offered each time.
  }
}

/** The chats that can answer now, the one used [last] first. */
export function askable(chats: ChatClientView[] | null | undefined, last: string | null): ChatClientView[] {
  const able = (chats ?? []).filter((c) => !c.problem)
  return [...able.filter((c) => c.id === last), ...able.filter((c) => c.id !== last)]
}

/** A question for a new conversation with the chat [chat], and when it was handed over. */
export type Asked = { chat: string; text: string; at: number }

/** How long a handed question waits for the Chat page, in milliseconds: one that was not taken by then is not sent later. */
export const ASKED_FOR = 10_000

let waiting: Asked | null = null
const listeners = new Set<() => void>()

function changed() {
  listeners.forEach((listener) => listener())
}

/** Hands a question to the Chat page's new conversation. The page that is open at `/chat/new` takes it. */
export function hand(chat: string, text: string, now = Date.now()): Asked {
  waiting = { chat, text, at: now }
  changed()
  return waiting
}

/** The question that waits, if one does. */
export function handed(): Asked | null {
  return waiting
}

/** [asked] is taken: it waits no longer. */
export function take(asked: Asked) {
  if (waiting !== asked) return
  waiting = null
  changed()
}

/** Whether [asked] is still to be sent at [now]: a question that waited too long was meant for a page that never came. */
export function fresh(asked: Asked, now = Date.now()): boolean {
  return now - asked.at <= ASKED_FOR
}

/** Tells [listener] when a question is handed over or taken; the answer ends it. */
export function watch(listener: () => void): () => void {
  listeners.add(listener)
  return () => {
    listeners.delete(listener)
  }
}
