import { useState } from 'react'
import { api, message } from '../api.ts'
import { useFlight, useLoad } from '../hooks.ts'
import { ServiceHow } from '../services.tsx'
import type { Done, SecretsAnswer } from '../types.ts'
import { ActionBar, ConfirmButton, Empty, ErrorBox, FormPage, Loading, Notice, PageHeader } from '../ui.tsx'

/** The known-secrets list: masked; a value reaches the server only when you type it. */
export default function Secrets() {
  const secrets = useLoad(() => api.get<SecretsAnswer>('/api/secrets'), [])
  const [notice, setNotice] = useState<string | null>(null)
  const [error, setError] = useState<string | null>(null)

  async function remove(id: string) {
    setError(null)
    try {
      const done = await api.del<Done>(`/api/secrets/${id}`)
      setNotice(done.message ?? 'Removed.')
      secrets.reload()
    } catch (e) {
      setError(message(e))
    }
  }

  const s = secrets.data
  return (
    <FormPage
      header={
        <PageHeader
          title="Known secrets"
          description="Your own and your family’s names, address, IBANs, tax and ID numbers, which chiro replaces first in everything a cloud client gets."
          more={<p>It replaces them before any other detection. The list is encrypted outside the vault; its key lives in the server’s environment.</p>}
        />
      }
    >
      {notice && <Notice kind="ok">{notice}</Notice>}
      {error && <ErrorBox error={error} />}
      {secrets.error && <ErrorBox error={secrets.error} onRetry={secrets.reload} />}
      {!s && !secrets.error && <Loading />}
      {s && !s.configured && (
        <Notice kind="warn">
          <span>The list is off: it needs a key, which never goes into the vault or a browser.</span>
          <details className="setup">
            <summary>How to turn it on</summary>
            <ServiceHow id="secrets" />
          </details>
        </Notice>
      )}
      {s?.problem && <Notice kind="error">The list cannot be read: {s.problem}. Nothing redacted leaves until it can.</Notice>}
      {s?.configured && !s.problem && (
        <>
          {s.entries.length === 0 ? (
            <Empty icon="secrets">The list is empty.</Empty>
          ) : (
            <table className="list phone-cards">
              <thead>
                <tr>
                  <th>Type</th>
                  <th>Value</th>
                  <th>Note</th>
                  <th />
                </tr>
              </thead>
              <tbody>
                {s.entries.map((e) => (
                  <tr key={e.id}>
                    <td>{e.type.replace(/_/g, ' ')}</td>
                    <td className="mono" data-label="Value">
                      {e.masked}
                    </td>
                    <td className="muted">{e.note}</td>
                    <td className="actions">
                      <ConfirmButton
                        label="Remove"
                        title={`Remove ${e.masked} from the list?`}
                        confirm="Remove it"
                        className="ghost"
                        onConfirm={() => remove(e.id)}
                      >
                        <p>chiro no longer replaces it first; personal-data detection may still find it.</p>
                      </ConfirmButton>
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          )}
          <AddSecret
            types={s.types}
            onAdded={(msg) => {
              setNotice(msg)
              secrets.reload()
            }}
          />
          <TestText />
        </>
      )}
    </FormPage>
  )
}

function AddSecret({ types, onAdded }: { types: string[]; onAdded: (message: string) => void }) {
  const [type, setType] = useState('person')
  const [value, setValue] = useState('')
  const [note, setNote] = useState('')
  const [error, setError] = useState<string | null>(null)
  const [busy, run] = useFlight()
  return (
    <section className="panel">
      <h2>Add an entry</h2>
      <form
        className="form-grid"
        autoComplete="off"
        onSubmit={(e) => {
          e.preventDefault()
          setError(null)
          void run(async () => {
            try {
              const done = await api.post<Done>('/api/secrets', { type, value, note })
              setValue('')
              setNote('')
              onAdded(done.message ?? 'Added.')
            } catch (err) {
              setError(message(err))
            }
          })
        }}
      >
        <label>
          Type
          <select value={type} onChange={(e) => setType(e.target.value)}>
            {types.map((t) => (
              <option key={t} value={t}>
                {t.replace(/_/g, ' ')}
              </option>
            ))}
          </select>
        </label>
        <label className="wide">
          Value
          <input
            value={value}
            onChange={(e) => setValue(e.target.value)}
            placeholder={type === 'address' ? '1 Main Street, 12345 Town' : type === 'iban' ? 'Your IBAN' : 'First name Last name'}
            autoComplete="off"
            spellCheck={false}
            required
          />
        </label>
        <label className="wide">
          Note (yours, never matched)
          <input value={note} onChange={(e) => setNote(e.target.value)} placeholder="me, partner, old account" />
        </label>
        <div className="wide">
          <ActionBar>
            <button className="primary" type="submit" disabled={busy}>
              Add
            </button>
          </ActionBar>
        </div>
      </form>
      {error && <ErrorBox error={error} />}
    </section>
  )
}

function TestText() {
  const [text, setText] = useState('')
  const [result, setResult] = useState<{ text: string; found: number } | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [busy, run] = useFlight()
  return (
    <section className="panel">
      <h2>Try the list on a text</h2>
      <textarea
        rows={6}
        value={text}
        onChange={(e) => setText(e.target.value)}
        placeholder="Paste a letter’s text…"
        aria-label="Text to try the list on"
      />
      <ActionBar>
        <button
          type="button"
          disabled={busy || !text.trim()}
          onClick={() => {
            setError(null)
            void run(() => api.post<{ text: string; found: number }>('/api/secrets/test', { text }).then(setResult, (e: unknown) => setError(message(e))))
          }}
        >
          Replace what the list finds
        </button>
      </ActionBar>
      {error && <ErrorBox error={error} />}
      {result && (
        <>
          <p className="muted">{result.found} found. Personal-data detection finds more on top, in real documents.</p>
          <pre className="extracted">{result.text}</pre>
        </>
      )}
    </section>
  )
}
