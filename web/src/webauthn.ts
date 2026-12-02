// Passkeys in the browser: the server's options carry binary fields as base64url; the
// WebAuthn API takes ArrayBuffers and answers with a PublicKeyCredential, which goes back as JSON
// in the shape of PublicKeyCredential.toJSON(). Written out by hand, since toJSON() and
// parseCreationOptionsFromJSON() are not in every browser yet.

type Json = Record<string, unknown>

function fromB64url(value: string): ArrayBuffer {
  const base64 = value.replace(/-/g, '+').replace(/_/g, '/') + '='.repeat((4 - (value.length % 4)) % 4)
  const raw = atob(base64)
  const bytes = new Uint8Array(raw.length)
  for (let i = 0; i < raw.length; i++) bytes[i] = raw.charCodeAt(i)
  return bytes.buffer
}

function toB64url(buffer: ArrayBuffer | null | undefined): string | null {
  if (!buffer) return null
  const bytes = new Uint8Array(buffer)
  let raw = ''
  for (const b of bytes) raw += String.fromCharCode(b)
  return btoa(raw).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '')
}

function descriptors(list: unknown): PublicKeyCredentialDescriptor[] {
  return ((list as { type: string; id: string }[] | undefined) ?? []).map((d) => ({
    type: 'public-key',
    id: fromB64url(d.id),
  }))
}

/** Whether this browser can use passkeys here at all. */
export function passkeysAvailable(): string | null {
  if (!window.isSecureContext) return 'This page is not on https: passkeys need chiro’s https address.'
  if (!window.PublicKeyCredential || !navigator.credentials) return 'This browser does not support passkeys.'
  return null
}

/** `navigator.credentials.create()` with the server's options; the new credential as JSON. */
export async function createPasskey(options: Json): Promise<Json> {
  const user = options.user as { id: string; name: string; displayName: string }
  const publicKey: PublicKeyCredentialCreationOptions = {
    ...(options as object),
    challenge: fromB64url(options.challenge as string),
    user: { ...user, id: fromB64url(user.id) },
    excludeCredentials: descriptors(options.excludeCredentials),
  } as PublicKeyCredentialCreationOptions
  const credential = (await navigator.credentials.create({ publicKey })) as PublicKeyCredential | null
  if (!credential) throw new Error('No passkey was made.')
  const response = credential.response as AuthenticatorAttestationResponse
  return {
    id: credential.id,
    rawId: toB64url(credential.rawId),
    type: credential.type,
    response: {
      clientDataJSON: toB64url(response.clientDataJSON),
      attestationObject: toB64url(response.attestationObject),
      transports: typeof response.getTransports === 'function' ? response.getTransports() : [],
    },
    clientExtensionResults: credential.getClientExtensionResults(),
    authenticatorAttachment: credential.authenticatorAttachment ?? null,
  }
}

/** `navigator.credentials.get()` with the server's options; the assertion as JSON. */
export async function getPasskey(options: Json): Promise<Json> {
  const publicKey: PublicKeyCredentialRequestOptions = {
    ...(options as object),
    challenge: fromB64url(options.challenge as string),
    allowCredentials: descriptors(options.allowCredentials),
  } as PublicKeyCredentialRequestOptions
  const credential = (await navigator.credentials.get({ publicKey })) as PublicKeyCredential | null
  if (!credential) throw new Error('No passkey was used.')
  const response = credential.response as AuthenticatorAssertionResponse
  return {
    id: credential.id,
    rawId: toB64url(credential.rawId),
    type: credential.type,
    response: {
      clientDataJSON: toB64url(response.clientDataJSON),
      authenticatorData: toB64url(response.authenticatorData),
      signature: toB64url(response.signature),
      userHandle: toB64url(response.userHandle),
    },
    clientExtensionResults: credential.getClientExtensionResults(),
    authenticatorAttachment: credential.authenticatorAttachment ?? null,
  }
}

/** A cancelled or timed-out prompt says so plainly. */
export function passkeyError(error: unknown): string {
  if (error instanceof DOMException && error.name === 'NotAllowedError') {
    return 'The passkey prompt was cancelled or timed out.'
  }
  if (error instanceof DOMException && error.name === 'InvalidStateError') {
    return 'This device holds a passkey for chiro already.'
  }
  if (error instanceof DOMException && error.name === 'SecurityError') {
    return 'The browser refused: open chiro at its https address (CHIRO_PUBLIC_URL).'
  }
  return error instanceof Error ? error.message : String(error)
}
