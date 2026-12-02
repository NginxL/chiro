import { useMemo, useState } from 'react'
import { api, message } from './api.ts'
import { qrCode, qrPath } from './qr.ts'
import type { EnrollLink } from './types.ts'
import { Copy, ErrorBox } from './ui.tsx'

/**
 * A one-time link that makes a passkey on another device, as a QR code and as text: for a phone or
 * a computer without a passkey that syncs. The server makes it; it works once, for a few minutes.
 */
export function DeviceLink({ initialName = 'Phone', label = 'Make a link' }: { initialName?: string; label?: string }) {
  const [name, setName] = useState(initialName)
  const [link, setLink] = useState<EnrollLink | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)

  async function make() {
    if (busy) return
    setBusy(true)
    setError(null)
    try {
      setLink(await api.post<EnrollLink>('/api/passkeys/link', { name }))
    } catch (e) {
      setError(message(e))
    } finally {
      setBusy(false)
    }
  }

  return (
    <>
      {link ? (
        <div className="setup-link">
          <QrCode text={link.link} />
          <div>
            <p>
              Scan it with the device’s camera, or open the link there. It makes the passkey “{link.name}” once, within{' '}
              {link.minutes} minutes.
            </p>
            <p className="break">
              <code>{link.link}</code> <Copy text={link.link} />
            </p>
            <button type="button" onClick={() => setLink(null)}>
              Make another
            </button>
          </div>
        </div>
      ) : (
        <form
          className="inline-form"
          onSubmit={(e) => {
            e.preventDefault()
            void make()
          }}
        >
          <input value={name} onChange={(e) => setName(e.target.value)} maxLength={60} required aria-label="Name of the device’s passkey" />
          <button type="submit" disabled={busy || !name.trim()}>
            {label}
          </button>
        </form>
      )}
      {error && <ErrorBox error={error} />}
    </>
  )
}

/** A QR code, dark on light whatever the theme, so every camera reads it. */
export function QrCode({ text }: { text: string }) {
  const modules = useMemo(() => qrCode(text), [text])
  const size = modules.length + 8
  return (
    <svg className="qr" viewBox={`0 0 ${size} ${size}`} role="img" aria-label="QR code of the link" shapeRendering="crispEdges">
      <rect width={size} height={size} fill="#fff" />
      <path d={qrPath(modules)} fill="#000" />
    </svg>
  )
}
