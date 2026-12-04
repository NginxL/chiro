// chiro's service worker. It does one thing: it takes the files another app shares with chiro (the
// share target in manifest.webmanifest), keeps them in this browser's IndexedDB and opens the page that
// lists them, where the signed-in owner adds them to the inbox or discards them. It caches nothing: every
// other request goes to the network as if there were no service worker. web/src/shared.ts reads the
// same store; the names below are the same there.

const SHARE_PATH = '/inbox/shared'
const DB_NAME = 'chiro-shared'
const STORE = 'files'
/** At most this many files wait at once; a share past it keeps what fits. */
const MAX_WAITING = 50
/** chiro's own limit for one file in the inbox. */
const MAX_BYTES = 200 * 1024 * 1024

self.addEventListener('install', (event) => {
  // A new version takes over at once: it holds no state of its own to hand over.
  self.skipWaiting()
  // Where the browser can, a GET does not even start this worker. Elsewhere the fetch handler below
  // lets every request but the share pass untouched.
  if ('addRoutes' in event) {
    try {
      event.waitUntil(event.addRoutes([{ condition: { requestMethod: 'GET' }, source: 'network' }]).catch(() => undefined))
    } catch {
      // A browser that knows the call but not this rule: the fetch handler does the same.
    }
  }
})

self.addEventListener('fetch', (event) => {
  const request = event.request
  if (request.method !== 'POST') return
  const url = new URL(request.url)
  if (url.origin !== self.location.origin || url.pathname !== SHARE_PATH) return
  event.respondWith(receive(request))
})

/** The shared files kept, then the page that lists them, which says how many were not kept. */
async function receive(request) {
  let refused = 0
  try {
    const form = await request.formData()
    const files = form.getAll('files').filter((f) => typeof f !== 'string')
    const db = await open()
    try {
      let room = MAX_WAITING - (await waiting(db))
      const records = []
      for (const file of files) {
        if (file.size === 0 || file.size > MAX_BYTES || room <= 0) {
          refused++
          continue
        }
        room--
        records.push({ id: crypto.randomUUID(), name: file.name, type: file.type, size: file.size, added: Date.now(), file })
      }
      await keep(db, records)
    } finally {
      db.close()
    }
  } catch {
    // A form that cannot be read, or storage that is full or off (a private window): the page says
    // that nothing was kept.
    return Response.redirect(`${SHARE_PATH}?failed=1`, 303)
  }
  return Response.redirect(refused > 0 ? `${SHARE_PATH}?refused=${refused}` : SHARE_PATH, 303)
}

function open() {
  return new Promise((resolve, reject) => {
    const request = indexedDB.open(DB_NAME, 1)
    request.onupgradeneeded = () => request.result.createObjectStore(STORE, { keyPath: 'id' })
    request.onsuccess = () => resolve(request.result)
    request.onerror = () => reject(request.error)
  })
}

function waiting(db) {
  return new Promise((resolve, reject) => {
    const request = db.transaction(STORE, 'readonly').objectStore(STORE).count()
    request.onsuccess = () => resolve(request.result)
    request.onerror = () => reject(request.error)
  })
}

function keep(db, records) {
  return new Promise((resolve, reject) => {
    const tx = db.transaction(STORE, 'readwrite')
    const store = tx.objectStore(STORE)
    for (const record of records) store.put(record)
    tx.oncomplete = () => resolve()
    tx.onerror = () => reject(tx.error)
    tx.onabort = () => reject(tx.error)
  })
}
