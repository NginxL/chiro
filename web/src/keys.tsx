import { useId, useState, type ReactNode } from 'react'
import { api, message } from './api.ts'
import { relative } from './format.ts'
import { useFlight } from './hooks.ts'
import type { Done, KeyState, StoreView } from './types.ts'
import { ConfirmButton, Copy, ErrorBox, Notice } from './ui.tsx'

/** The line that makes chiro's master key, run beside compose.yaml. */
export const KEYGEN = 'docker compose exec -T chiro chiro keygen >> .env'

/** Where a key or password stands, in words: never its value. */
export function KeySource({ secret }: { secret: KeyState }) {
  if (secret.problem) return <span className="key-problem">{secret.problem}</span>
  if (secret.source === 'app') {
    return (
      <span title={secret.changed ?? undefined}>
        set in the web app{secret.changed && <>, {relative(secret.changed)}</>}
      </span>
    )
  }
  if (secret.source === 'environment') {
    return (
      <span>
        set in the environment (<code>{secret.via ?? secret.name}</code>)
      </span>
    )
  }
  return <span className="muted">not set</span>
}

/**
 * One key or password: where it comes from, and setting, replacing or clearing it in the web app.
 * The value goes to chiro once and never comes back: the field starts empty every time.
 */
export function KeyField({
  secret,
  store,
  label,
  help,
  onChanged,
  name = false,
  plain = false,
  shown,
  note,
  warning,
  before,
}: {
  secret: KeyState
  /** Whether the web app can keep values; without it, only where the secret stands is shown. */
  store?: StoreView | null
  /** What it is, for the owner: "Key", "Password", or the variable's name. */
  label: ReactNode
  /** One sentence on what it is or where to get it. */
  help?: ReactNode
  /** Called with what chiro said after a change. */
  onChanged: (said: string) => void
  /** Whether to show the variable's name beside the label. */
  name?: boolean
  /** No secret, such as a host name: typed in the open. */
  plain?: boolean
  /** The value of one that is no secret, as chiro uses it. */
  shown?: string | null
  /** A line under the field while a value is typed, such as to keep a copy offline. */
  note?: ReactNode
  /** What replacing or clearing it breaks, said before either. */
  warning?: ReactNode
  /** Runs before the value is sent, such as defining the rclone remote it belongs to. */
  before?: () => Promise<void>
}) {
  const [editing, setEditing] = useState(false)
  const [value, setValue] = useState('')
  const [error, setError] = useState<string | null>(null)
  const [busy, run] = useFlight()
  const id = useId()
  const ready = store?.state === 'ready'
  const fromEnv = secret.source === 'environment'
  const inApp = secret.source === 'app' || secret.shadowed

  function close() {
    setEditing(false)
    setValue('')
    setError(null)
  }

  async function save() {
    setError(null)
    await run(async () => {
      try {
        if (before) await before()
        const done = await api.post<Done>(`/api/keys/${encodeURIComponent(secret.name)}`, { value })
        close()
        onChanged(done.message ?? 'Saved.')
      } catch (e) {
        setError(message(e))
      }
    })
  }

  async function clear(): Promise<string | null> {
    try {
      const done = await api.del<Done>(`/api/keys/${encodeURIComponent(secret.name)}`)
      onChanged(done.message ?? 'Cleared.')
      return null
    } catch (e) {
      return message(e)
    }
  }

  return (
    <div className="key-field">
      <div className="key-line">
        <span className="key-label" id={id}>
          {label}
          {name && (
            <>
              {' '}
              <code className="muted">{secret.name}</code>
            </>
          )}
          :{' '}
          {plain && shown && (
            <>
              <code>{shown}</code>,{' '}
            </>
          )}
          <KeySource secret={secret} />
        </span>
        {ready && !editing && (
          <span className="key-actions">
            <button type="button" className="small" onClick={() => setEditing(true)}>
              {fromEnv ? 'Set here too…' : secret.source === 'app' ? 'Replace…' : 'Set…'}
            </button>
            {inApp && (
              <ConfirmButton
                label="Clear"
                confirm="Clear"
                className="small"
                title={`Clear ${secret.name}?`}
                onConfirm={clear}
              >
                <p>
                  The web app forgets the value it holds for <code>{secret.name}</code>.{' '}
                  {fromEnv
                    ? 'The environment’s value stays in use.'
                    : 'What uses it stops working until it is set again.'}
                </p>
                {warning && !fromEnv && <p>{warning}</p>}
              </ConfirmButton>
            )}
          </span>
        )}
      </div>
      {fromEnv && secret.shadowed && (
        <p className="muted key-note">
          A value set here waits: it is used once <code>{secret.name}</code> is gone from the environment.
        </p>
      )}
      {help && !editing && <p className="muted key-note">{help}</p>}
      {editing && (
        <form
          className="inline-form key-form"
          onSubmit={(e) => {
            e.preventDefault()
            if (value.trim()) void save()
          }}
        >
          <input
            type={plain ? 'text' : 'password'}
            aria-labelledby={id}
            autoComplete="new-password"
            spellCheck={false}
            autoCapitalize="off"
            autoCorrect="off"
            value={value}
            placeholder={plain ? 'The value' : secret.source === 'app' ? 'The new value' : 'Paste the value'}
            onChange={(e) => setValue(e.target.value)}
            autoFocus
          />
          <button type="button" onClick={close} disabled={busy}>
            Cancel
          </button>
          <button type="submit" className="primary" disabled={busy || !value.trim()}>
            Save
          </button>
          <p className="muted key-note">
            {plain ? 'chiro keeps it encrypted.' : 'chiro keeps it encrypted and never shows it again.'}
            {fromEnv && <> The environment’s value stays in use while it is set there.</>}
            {note && <> {note}</>}
          </p>
          {warning && secret.source === 'app' && <p className="key-warning">{warning}</p>}
        </form>
      )}
      {error && <ErrorBox error={error} />}
    </div>
  )
}

/**
 * What to do while the web app cannot keep keys and passwords: no master key yet, a store it does
 * not open, no data folder. Nothing while it can.
 */
export function StoreNotice({ store }: { store?: StoreView | null }) {
  if (!store || store.state === 'ready') return null
  if (store.state === 'no_key') {
    return (
      <Notice kind="warn">
        <span>
          To set keys and passwords here, chiro needs its master key, the one secret in its environment. Beside{' '}
          <code>compose.yaml</code>, run <code>{KEYGEN}</code> <Copy text={KEYGEN} />, then{' '}
          <code>docker compose up -d</code>. Keep a copy of the key offline: what is set here cannot be read without it.
        </span>
      </Notice>
    )
  }
  return <Notice kind={store.state === 'locked' ? 'error' : 'info'}>{store.message}</Notice>
}
