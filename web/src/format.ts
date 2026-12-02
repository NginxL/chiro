import type { IconName } from './icon-shapes.ts'
import type { DocSummary } from './types.ts'

// Formatting for dates, sizes and folder names.

export function formatDate(value?: string | null): string {
  if (!value) return ''
  const d = new Date(value)
  if (Number.isNaN(d.getTime())) return value
  if (/^\d{4}-\d{2}-\d{2}$/.test(value)) return d.toLocaleDateString(undefined, { dateStyle: 'medium' })
  return d.toLocaleString(undefined, { dateStyle: 'medium', timeStyle: 'short' })
}

/** How long ago (or how soon), in English like the rest of the app: dates follow the browser, sentences do not. */
export function relative(value?: string | null): string {
  if (!value) return ''
  const d = new Date(value)
  const seconds = (Date.now() - d.getTime()) / 1000
  if (Number.isNaN(seconds)) return value
  const rtf = new Intl.RelativeTimeFormat('en', { numeric: 'auto' })
  const steps: [number, Intl.RelativeTimeFormatUnit][] = [
    [60, 'second'],
    [60, 'minute'],
    [24, 'hour'],
    [30, 'day'],
    [12, 'month'],
  ]
  let amount = -seconds
  for (const [size, unit] of steps) {
    if (Math.abs(amount) < size) return rtf.format(Math.round(amount), unit)
    amount /= size
  }
  return rtf.format(Math.round(amount), 'year')
}

/** A number with its noun: "1 document", "6 documents"; [plural] where adding an s is wrong. */
export function count(n: number, noun: string, plural = `${noun}s`): string {
  return `${n} ${n === 1 ? noun : plural}`
}

/** A document type as people write it: `bank-statement` reads "Bank statement". The vault keeps the id. */
export function typeName(type: string): string {
  const words = type.replace(/[-_]+/g, ' ').trim()
  return words.charAt(0).toUpperCase() + words.slice(1)
}

/** Who did something, for a sentence: the owner is "you". */
export function byWhom(by?: string | null): string {
  return by === 'user' ? 'you' : (by ?? '')
}

export function bytes(n?: number | null): string {
  if (n === undefined || n === null) return ''
  if (n < 1024) return `${n} B`
  if (n < 1024 * 1024) return `${(n / 1024).toFixed(0)} KB`
  if (n < 1024 * 1024 * 1024) return `${(n / 1024 / 1024).toFixed(1)} MB`
  return `${(n / 1024 / 1024 / 1024).toFixed(2)} GB`
}

/** The last segment of a vault path, without the Johnny.Decimal number. */
export function folderName(path: string): string {
  return path.split('/').pop() ?? path
}

/**
 * A Johnny.Decimal folder name split into its number and its name: `11.01 Hanse Direktbank`,
 * `12 Rechnungen`, `10-19 Finanzen`. Anything else is all name.
 */
export function splitFolderName(name: string): { number: string | null; label: string } {
  const m = /^(\d\d-\d\d|\d\d\.\d\d|\d\d)\s+(.+)$/.exec(name)
  return m ? { number: m[1], label: m[2] } : { number: null, label: name }
}

/**
 * The Johnny.Decimal area a vault path lies in, 0 to 9: the first digit of its first part
 * (`10-19 Finanzen/…` is 1, `40-49 Gesundheit` is 4). Null outside the scheme. The area's colour
 * is a small tab beside its numbers.
 */
export function areaOf(path: string | null | undefined): number | null {
  const m = /^(\d)\d(?:-\d\d|\.\d\d)?(?:\s|$)/.exec(path ?? '')
  return m ? Number(m[1]) : null
}

/** What kind of file a document is: the icon and the short name its tile shows. */
export function fileKind(doc: Pick<DocSummary, 'fileName' | 'kind'>): { icon: IconName; ext: string } {
  const ext = doc.fileName.includes('.') ? doc.fileName.split('.').pop()!.toLowerCase() : ''
  if (doc.kind === 'markdown' || ext === 'md' || ext === 'txt') return { icon: 'fileText', ext: ext || 'md' }
  if (['png', 'jpg', 'jpeg', 'gif', 'webp', 'heic', 'heif', 'tif', 'tiff', 'bmp'].includes(ext)) return { icon: 'image', ext }
  return { icon: 'file', ext }
}

/** The files the server draws a picture of: a PDF's first page, or an image. */
const DRAWN = /\.(pdf|png|jpe?g|gif|bmp|tiff?)$/i

export function hasThumb(doc: Pick<DocSummary, 'id' | 'fileName'>): boolean {
  return !!doc.id && DRAWN.test(doc.fileName)
}

/** ⌘K on a Mac, Ctrl K elsewhere: the search palette's key, as its button shows it. */
export const PALETTE_KEY = /Mac|iPhone|iPad/.test(navigator.platform || navigator.userAgent) ? '⌘K' : 'Ctrl K'

/**
 * A document is in quarantine while a check's flag is on it: every client needs the
 * owner's approval to read it, whatever its tier.
 */
export function isQuarantined(doc: { flags: string[] }): boolean {
  return doc.flags.length > 0
}

/** A flag's name, as people write it. */
export const FLAG_NAMES: Record<string, string> = {
  injection_suspect: 'Injection suspect',
  hidden_text: 'Hidden text',
  javascript: 'JavaScript',
}

/** What a flag means, in plain words. */
export const FLAG_WORDS: Record<string, string> = {
  injection_suspect: 'Text that reads like instructions to an AI model',
  hidden_text: 'Text in the PDF that a reader does not see',
  javascript: 'JavaScript in the PDF',
}

/** The flags "Not an attack" clears; `javascript` stays. */
export const CLEARABLE = ['injection_suspect', 'hidden_text']

/** The flags of [flags] that "Not an attack" clears. */
export function clearable(flags: string[]): string[] {
  return flags.filter((f) => CLEARABLE.includes(f))
}

const TIER_NAMES: Record<string, string> = { open: 'Open', redacted: 'Redacted', ask: 'Ask', sealed: 'Sealed' }

/** A tier's name as the app shows it: the default tiers capitalised, any other by its id. */
export function tierName(tier: string): string {
  return TIER_NAMES[tier] ?? tier
}

/**
 * A folder note's processing settings in the app's words. The vault keeps
 * its own keys: `ocr: off`, `search: metadata`, `injection: patterns`.
 */
export const FOLDER_PROCESSING = {
  ocrOff: {
    label: 'No OCR',
    chip: 'no OCR',
    help: 'Scans stay as they are, without a text layer. For long scans nobody needs to search.',
  },
  searchMetadata: {
    label: 'Search titles and tags only',
    chip: 'search: titles and tags',
    help: 'Pages stay out of search; documents are found by title, correspondent, type, folders and tags. For books and long texts.',
  },
  injectionPatterns: {
    label: 'Quick injection check only',
    chip: 'quick injection check',
    help: 'Patterns read every page, the slower classifier none. For texts you trust, such as books you bought.',
  },
} as const

export type FolderProcessing = keyof typeof FOLDER_PROCESSING

/** What a tier gives a client, in words, with a mark that reads without colour too. */
export const RELEASE: Record<string, { mark: string; kind: string; words: string }> = {
  full: { mark: '●', kind: 'full', words: 'Full text' },
  redacted: { mark: '◐', kind: 'redacted', words: 'Redacted text' },
  approve: { mark: '?', kind: 'ask', words: 'After you approve' },
  approve_redacted: { mark: '?', kind: 'ask', words: 'After you approve, redacted' },
  deny: { mark: '✕', kind: 'never', words: 'Never' },
}
