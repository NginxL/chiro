// Files another app shared with chiro on this device. The service worker (public/sw.js) keeps them in
// this browser's IndexedDB when the share arrives and opens SHARE_PATH, where the signed-in owner adds
// them to the inbox or discards them. They leave this browser only into chiro's inbox, through the
// owner's own upload. The names below are the service worker's too.

const DB_NAME = 'chiro-shared'
const STORE = 'files'

/** The share target's address (manifest.webmanifest) and the page that lists what waits. */
export const SHARE_PATH = '/inbox/shared'

/** A file waiting in this browser: as it was shared, and when. */
export type SharedFile = { id: string; name: string; type: string; size: number; added: number; file: Blob }

/** The database, or null in a browser without IndexedDB (some private windows). */
function open(): Promise<IDBDatabase | null> {
  if (typeof indexedDB === 'undefined') return Promise.resolve(null)
  return new Promise((resolve, reject) => {
    const request = indexedDB.open(DB_NAME, 1)
    request.onupgradeneeded = () => request.result.createObjectStore(STORE, { keyPath: 'id' })
    request.onsuccess = () => resolve(request.result)
    request.onerror = () => reject(request.error ?? new Error('This browser’s storage could not be opened.'))
  })
}

async function withStore<T>(mode: IDBTransactionMode, fn: (store: IDBObjectStore) => IDBRequest<T> | null): Promise<T | null> {
  const db = await open()
  if (!db) return null
  try {
    return await new Promise<T | null>((resolve, reject) => {
      const tx = db.transaction(STORE, mode)
      const request = fn(tx.objectStore(STORE))
      tx.oncomplete = () => resolve(request ? request.result : null)
      tx.onerror = () => reject(tx.error ?? new Error('This browser’s storage refused.'))
      tx.onabort = () => reject(tx.error ?? new Error('This browser’s storage refused.'))
    })
  } finally {
    db.close()
  }
}

/** What waits, the oldest first. */
export async function sharedFiles(): Promise<SharedFile[]> {
  const all = (await withStore<SharedFile[]>('readonly', (store) => store.getAll() as IDBRequest<SharedFile[]>)) ?? []
  return all.sort((a, b) => a.added - b.added || a.name.localeCompare(b.name))
}

/** How many files wait; 0 where nothing can. */
export async function countShared(): Promise<number> {
  try {
    return (await withStore<number>('readonly', (store) => store.count())) ?? 0
  } catch {
    return 0
  }
}

/** Removes [ids] from this browser. */
export async function forget(ids: string[]): Promise<void> {
  await withStore('readwrite', (store) => {
    for (const id of ids) store.delete(id)
    return null
  })
}

/** The types chiro takes into its inbox (the server's list), and the one for each shared MIME type. */
const TAKEN = ['pdf', 'png', 'jpg', 'jpeg', 'heic', 'heif', 'webp', 'tif', 'tiff', 'gif', 'txt', 'md']
const BY_TYPE: Record<string, string> = {
  'application/pdf': 'pdf',
  'image/jpeg': 'jpg',
  'image/png': 'png',
  'image/heic': 'heic',
  'image/heif': 'heif',
  'image/webp': 'webp',
  'image/tiff': 'tif',
  'image/gif': 'gif',
}

/** The longest name the inbox takes. */
const MAX_NAME = 200

/**
 * The name a shared file goes into the inbox with: its own, with the extension of its type when it
 * has none chiro takes (a scanner app may share "Scan 4 Dec" as a PDF). Folders and leading dots go,
 * since the inbox takes neither, and a name too long for it is shortened before its extension.
 */
export function uploadName(name: string, type: string): string {
  const own = (name.split(/[\\/]/).pop() ?? '').replace(/^[\s.]+/, '').trim()
  const dot = own.lastIndexOf('.')
  const ext = dot > 0 ? own.slice(dot + 1).toLowerCase() : ''
  const kept = own !== '' && TAKEN.includes(ext)
  const base = kept ? own.slice(0, dot) : own || 'Shared file'
  const suffix = kept ? own.slice(dot) : BY_TYPE[type.toLowerCase()] ? `.${BY_TYPE[type.toLowerCase()]}` : ''
  return `${base.slice(0, MAX_NAME - suffix.length).trim()}${suffix}`
}

/** Registers the service worker that receives shares. Nothing where the browser has none or refuses. */
export function registerShareTarget() {
  if (!('serviceWorker' in navigator) || !window.isSecureContext) return
  window.addEventListener('load', () => {
    navigator.serviceWorker.register('/sw.js', { scope: '/', updateViaCache: 'none' }).catch(() => undefined)
  })
}
