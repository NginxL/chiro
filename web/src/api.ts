// The owner API. Same origin only; the passkey session's cookie signs every request, and
// every change carries the CSRF token that /api/session hands this browser.

export class ApiError extends Error {
  readonly status: number

  constructor(status: number, message: string) {
    super(message)
    this.status = status
  }
}

let csrf: string | null = null

/** Fired after every change that succeeded, so counts and lists elsewhere can load again. */
export const CHANGED = 'chiro:changed'

/** Called once the session is known; every change sends this token. */
export function setCsrf(token: string | null) {
  csrf = token
}

/** Listeners for "the session ended" (a 401 from any request). */
const signedOut = new Set<() => void>()

export function onSignedOut(listener: () => void): () => void {
  signedOut.add(listener)
  return () => signedOut.delete(listener)
}

async function request<T>(method: string, path: string, body?: unknown): Promise<T> {
  const headers: Record<string, string> = { Accept: 'application/json' }
  if (method !== 'GET' && method !== 'HEAD') {
    if (csrf) headers['X-Chiro-CSRF'] = csrf
  }
  let payload: BodyInit | undefined
  if (body instanceof Blob || body instanceof ArrayBuffer) {
    payload = body
    headers['Content-Type'] = 'application/octet-stream'
  } else if (body !== undefined) {
    payload = JSON.stringify(body)
    headers['Content-Type'] = 'application/json'
  }
  const response = await fetch(path, {
    method,
    headers,
    body: payload,
    credentials: 'same-origin',
    cache: 'no-store',
  })
  if (response.status === 401 && path !== '/api/session') {
    signedOut.forEach((listener) => listener())
  }
  if (!response.ok) {
    let message = `HTTP ${response.status}`
    try {
      const data = (await response.json()) as { error?: string }
      if (data.error) message = data.error
    } catch {
      // Not JSON: keep the status.
    }
    throw new ApiError(response.status, message)
  }
  if (method !== 'GET' && method !== 'HEAD') window.dispatchEvent(new Event(CHANGED))
  if (response.status === 204) return undefined as T
  return (await response.json()) as T
}

export const api = {
  get: <T>(path: string) => request<T>('GET', path),
  post: <T>(path: string, body?: unknown) => request<T>('POST', path, body ?? {}),
  put: <T>(path: string, body?: unknown) => request<T>('PUT', path, body ?? {}),
  del: <T>(path: string) => request<T>('DELETE', path),
}

/** `?a=1&b=x` from the defined values only. */
export function query(params: Record<string, string | number | undefined | null>): string {
  const search = new URLSearchParams()
  for (const [key, value] of Object.entries(params)) {
    if (value !== undefined && value !== null && value !== '') search.set(key, String(value))
  }
  const text = search.toString()
  return text ? `?${text}` : ''
}

export function message(error: unknown): string {
  if (error instanceof ApiError) return error.message
  if (error instanceof Error) return error.message
  return String(error)
}
