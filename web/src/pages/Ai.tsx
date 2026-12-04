import { useState } from 'react'
import { api, message } from '../api.ts'
import { tokenCount } from '../chat.ts'
import { CONFIGURATION } from '../docs.ts'
import { count } from '../format.ts'
import { useFlight, useLoad } from '../hooks.ts'
import { Icon } from '../icons.tsx'
import { KeyField, KeySource, StoreNotice } from '../keys.tsx'
import type { AiView, Done, ProviderCheck, ProviderView, StoreView } from '../types.ts'
import { ActionBar, ConfirmButton, ErrorBox, Loading, Notice, PageHeader } from '../ui.tsx'
import { budgetField, estimate, parseBudget, parsePrice, priceField, share } from '../usage.ts'

/** The key's variable for a provider id, as the server makes it. */
function keyVariable(id: string) {
  return `CHIRO_AI_${id.toUpperCase().replace(/-/g, '_')}_KEY`
}

/** A name as an id: small letters, digits and single dashes, a letter first. */
function slug(name: string) {
  return name
    .toLowerCase()
    .replace(/[^a-z0-9]+/g, '-')
    .replace(/^[^a-z]+|-+$/g, '')
    .slice(0, 32)
    .replace(/-+$/, '')
}

/** The AI providers chiro calls itself: where each is, how far it is trusted, and whether its key is set. */
export default function Ai() {
  const ai = useLoad(() => api.get<AiView>('/api/ai'), [])
  const [notice, setNotice] = useState<string | null>(null)
  const [open, setOpen] = useState<string | null>(null)
  const [adding, setAdding] = useState(false)

  return (
    <>
      <PageHeader
        title="AI providers"
        description="Where chiro reaches the models it calls itself, and the keys it signs in with."
        moreLabel="How a provider gets its key"
        more={
          <p>
            Set a provider’s key under Manage. chiro keeps it encrypted with its master key and never shows it again,
            only whether it is set. A key can also come from chiro’s environment, under the name shown there (or as{' '}
            <code>NAME_FILE</code>): the environment’s wins. A model on your own machine, such as Ollama, usually needs
            none.{' '}
            <a href={CONFIGURATION} target="_blank" rel="noopener">
              The configuration guide
            </a>{' '}
            has the details.
          </p>
        }
      >
        {!adding && ai.data?.editable && (
          <button type="button" className="primary" onClick={() => setAdding(true)}>
            <Icon name="plus" size={16} />
            Add a provider
          </button>
        )}
      </PageHeader>
      {notice && <Notice kind="ok">{notice}</Notice>}
      {adding && (
        <AddProvider
          taken={ai.data?.providers.map((p) => p.id) ?? []}
          onAdded={(msg) => {
            setAdding(false)
            setNotice(msg)
            ai.reload()
          }}
          onCancel={() => setAdding(false)}
        />
      )}
      {ai.error && <ErrorBox error={ai.error} onRetry={ai.reload} />}
      {!ai.data && !ai.error && <Loading />}
      <StoreNotice store={ai.data?.store} />
      {ai.data?.providers.map((p) => (
        <ProviderCard
          key={p.id}
          p={p}
          store={ai.data?.store}
          open={open === p.id}
          onToggle={() => setOpen(open === p.id ? null : p.id)}
          onChanged={(msg) => {
            setNotice(msg)
            ai.reload()
          }}
        />
      ))}
    </>
  )
}

/** Whether a provider is expected to have a key: Anthropic's API and any cloud service; a local model rarely asks. */
function keyExpected(p: ProviderView): boolean {
  return p.needsKey || p.trust !== 'local'
}

/** Whether the key is set, and where; for a provider that needs none, nothing while it has none. */
function KeyState({ p }: { p: ProviderView }) {
  if (!p.key.source && !p.key.problem) return <>{keyExpected(p) ? 'no key yet' : 'no key'}</>
  return (
    <>
      key <KeySource secret={p.key} />
    </>
  )
}

function ProviderCard({
  p,
  store,
  open,
  onToggle,
  onChanged,
}: {
  p: ProviderView
  store?: StoreView | null
  open: boolean
  onToggle: () => void
  onChanged: (message: string) => void
}) {
  const [name, setName] = useState(p.name)
  const [baseUrl, setBaseUrl] = useState(p.baseUrl ?? '')
  const [trust, setTrust] = useState<string>(p.trust)
  // The month's budget, in million tokens, and the prices: text until it is saved.
  const [budget, setBudget] = useState(budgetField(p.budgetTokens))
  const [inputPrice, setInputPrice] = useState(priceField(p.inputPrice))
  const [outputPrice, setOutputPrice] = useState(priceField(p.outputPrice))
  const [error, setError] = useState<string | null>(null)
  const [check, setCheck] = useState<ProviderCheck | null>(null)
  const [busy, run] = useFlight()
  const changed = !p.builtIn && (name !== p.name || baseUrl !== (p.baseUrl ?? '') || trust !== p.trust)
  const limits = { budgetTokens: parseBudget(budget), inputPrice: parsePrice(inputPrice), outputPrice: parsePrice(outputPrice) }
  const limitsValid = limits.budgetTokens !== undefined && limits.inputPrice !== undefined && limits.outputPrice !== undefined
  const limitsChanged =
    limits.budgetTokens !== (p.budgetTokens ?? null) ||
    limits.inputPrice !== (p.inputPrice ?? null) ||
    limits.outputPrice !== (p.outputPrice ?? null)
  const savable = (changed || limitsChanged) && limitsValid && name.trim() !== ''
  const used = p.inputTokens + p.outputTokens

  async function post(path: string, body: unknown) {
    setError(null)
    await run(async () => {
      try {
        const done = await api.post<Done>(path, body)
        onChanged(done.message ?? 'Saved.')
      } catch (e) {
        setError(message(e))
      }
    })
  }

  /** Saves what changed: the provider itself, then its budget and prices, which every provider has. */
  async function save(confirm = false) {
    setError(null)
    await run(async () => {
      try {
        const said: string[] = []
        if (changed) {
          const done = await api.post<Done>(`/api/ai/providers/${p.id}`, { name, baseUrl, trust, ...(confirm ? { confirm } : {}) })
          said.push(done.message ?? 'Saved.')
        }
        if (limitsChanged) {
          const done = await api.post<Done>(`/api/ai/providers/${p.id}/budget`, limits)
          said.push(done.message ?? 'Saved.')
        }
        onChanged(said.join(' ') || 'Saved.')
      } catch (e) {
        setError(message(e))
      }
    })
  }

  async function runCheck() {
    setError(null)
    setCheck(null)
    await run(async () => {
      try {
        setCheck(await api.post<ProviderCheck>(`/api/ai/providers/${p.id}/check`, {}))
      } catch (e) {
        setError(message(e))
      }
    })
  }

  return (
    <article className="panel client">
      <header className="plan-head">
        <div>
          <strong>{p.name}</strong> {p.builtIn && <span className="flag">built in</span>}
          <div className="muted">
            <Icon name={p.trust === 'local' ? 'computer' : 'cloud'} size={15} /> {p.trust === 'local' ? 'Local' : 'Cloud'} ·{' '}
            {p.type === 'anthropic' ? 'Anthropic API' : 'OpenAI-compatible API'}
            {p.baseUrl && (
              <>
                {' '}
                at <code>{p.baseUrl}</code>
              </>
            )}{' '}
            · <KeyState p={p} />
            {p.usedBy.length > 0 && <> · used by {p.usedBy.join(', ')}</>}
          </div>
          {(p.calls > 0 || p.budgetTokens != null) && (
            <div className="muted provider-month">
              This month: {tokenCount(used)} {p.budgetTokens ? `of ${tokenCount(p.budgetTokens)} tokens` : 'tokens'}
              {p.calls > 0 && <> in {count(p.calls, 'call')}</>}
              {typeof p.cost === 'number' && p.calls > 0 && (
                <span title="From the prices you entered. What the provider bills may differ."> · {estimate(p.cost)}</span>
              )}
            </div>
          )}
        </div>
        <button type="button" className="ghost" onClick={onToggle} aria-expanded={open}>
          {open ? 'Close' : 'Manage'}
        </button>
      </header>
      {p.budgetTokens != null && (
        <div
          className={`progress provider-budget${p.exhausted ? ' spent' : ''}`}
          role="progressbar"
          aria-label={`This month’s tokens of ${p.name} against its budget`}
          aria-valuenow={share(used, p.budgetTokens)}
          aria-valuemin={0}
          aria-valuemax={100}
        >
          <span style={{ width: `${share(used, p.budgetTokens)}%` }} />
        </div>
      )}
      {p.exhausted && <Notice kind="warn">{p.exhausted}</Notice>}
      {p.warnings.map((w) => (
        <Notice key={w} kind="warn">
          {w}
        </Notice>
      ))}
      {open && (
        <div className="client-body">
          {p.unusable && <Notice kind="warn">{p.unusable}</Notice>}
          <KeyField
            secret={p.key}
            store={store}
            label="Key"
            help={
              keyExpected(p)
                ? undefined
                : 'Only if the server asks for one; a model on your own machine usually does not.'
            }
            onChanged={onChanged}
          />
          {p.builtIn ? (
            <p className="muted">
              Anthropic’s own API, which chiro has without any setting. Its key is <code>ANTHROPIC_API_KEY</code> (or{' '}
              <code>ANTHROPIC_AUTH_TOKEN</code> in the environment), and it always counts as cloud.
            </p>
          ) : (
            <div className="form-grid hinted">
              <label>
                Name
                <input value={name} onChange={(e) => setName(e.target.value)} maxLength={80} />
              </label>
              <label>
                Address
                <input
                  value={baseUrl}
                  onChange={(e) => setBaseUrl(e.target.value)}
                  spellCheck={false}
                  inputMode="url"
                  placeholder="https://openrouter.ai/api/v1"
                />
                <span className="setting-help">Up to and including the version, as its documentation gives it.</span>
              </label>
              <label>
                Trust
                <select value={trust} onChange={(e) => setTrust(e.target.value)}>
                  <option value="cloud">Cloud: gets Redacted and Ask text redacted</option>
                  <option value="local">Local: a model on your own machines</option>
                </select>
                <span className="setting-help">chiro cannot check which it is. Local is your word for it.</span>
              </label>
            </div>
          )}
          <div className="form-grid hinted">
            <label>
              Monthly budget
              <input
                value={budget}
                onChange={(e) => setBudget(e.target.value)}
                inputMode="decimal"
                placeholder="No limit"
                aria-invalid={limits.budgetTokens === undefined}
              />
              <span className="setting-help">
                In million tokens: what goes in and what comes out, of every call chiro makes to it in a calendar month. Once
                it is used up, no new call starts until the next month.
              </span>
            </label>
            <label>
              Input price
              <input
                value={inputPrice}
                onChange={(e) => setInputPrice(e.target.value)}
                inputMode="decimal"
                placeholder="None"
                aria-invalid={limits.inputPrice === undefined}
              />
              <span className="setting-help">US dollars for a million tokens going in, as the provider lists it.</span>
            </label>
            <label>
              Output price
              <input
                value={outputPrice}
                onChange={(e) => setOutputPrice(e.target.value)}
                inputMode="decimal"
                placeholder="None"
                aria-invalid={limits.outputPrice === undefined}
              />
              <span className="setting-help">
                US dollars for a million tokens coming out. Prices only make the estimate beside the tokens: they never stop a
                call.
              </span>
            </label>
          </div>
          {!limitsValid && (
            <p className="setting-help warn">A budget is a number above zero, such as 2 or 0.5; a price is a number from 0 up.</p>
          )}
          {check && (
            <Notice kind={check.ok ? 'ok' : 'error'}>
              <span>{check.message}</span>
              {check.models.length > 0 && (
                <details className="setup">
                  <summary>Its models</summary>
                  <p className="muted small-print">{check.models.join(', ')}</p>
                </details>
              )}
            </Notice>
          )}
          {error && <ErrorBox error={error} />}
          <ActionBar
            start={
              !p.builtIn && (
                <ConfirmButton
                  label="Remove"
                  title={`Remove ${p.name}?`}
                  confirm="Remove it"
                  onConfirm={() => post(`/api/ai/providers/${p.id}/remove`, {})}
                >
                  <p>
                    chiro forgets its address, and its key if it was set here. A key in chiro’s environment stays until you
                    take it out there.
                  </p>
                </ConfirmButton>
              )
            }
          >
            <button type="button" disabled={busy} onClick={() => void runCheck()}>
              Check it answers
            </button>
            {changed && trust === 'local' && p.trust !== 'local' && p.chats.length > 0 ? (
              // Its chats become local with it: they get in clear what a cloud model gets redacted.
              <ConfirmButton
                label="Save"
                title={`Trust ${name.trim() || p.name} as local?`}
                confirm="Yes, it runs on my machines"
                className="primary"
                disabled={busy || !savable}
                onConfirm={() => save(true)}
              >
                <p>
                  {p.chats.join(', ')} {p.chats.length === 1 ? 'becomes a local chat' : 'become local chats'}: within{' '}
                  {p.chats.length === 1 ? 'its limit' : 'their limits'}, the model gets text in clear that a cloud model gets
                  redacted. chiro cannot check where the model runs.
                </p>
              </ConfirmButton>
            ) : (
              <button type="button" className="primary" disabled={busy || !savable} onClick={() => void save()}>
                Save
              </button>
            )}
          </ActionBar>
        </div>
      )}
    </article>
  )
}

function AddProvider({ taken, onAdded, onCancel }: { taken: string[]; onAdded: (message: string) => void; onCancel: () => void }) {
  const [name, setName] = useState('')
  const [id, setId] = useState<string | null>(null)
  const [type, setType] = useState('openai')
  const [baseUrl, setBaseUrl] = useState('')
  const [trust, setTrust] = useState('cloud')
  const [error, setError] = useState<string | null>(null)
  const [busy, run] = useFlight()
  // The id follows the name until you write your own.
  const shownId = id ?? slug(name)
  const idTaken = taken.includes(shownId)

  return (
    <section className="surface client-add" aria-labelledby="provider-add-title">
      <h2 id="provider-add-title">Add a provider</h2>
      <p className="muted">
        An API chiro may call: OpenAI, OpenRouter, Mistral, Groq, or a model on your own machine such as Ollama or LM Studio.
        Nothing is sent to it until a client of chiro’s uses it.
      </p>
      <form
        onSubmit={(e) => {
          e.preventDefault()
          setError(null)
          void run(async () => {
            try {
              const done = await api.post<Done>('/api/ai/providers', { id: shownId, name, type, baseUrl, trust })
              onAdded(done.message ?? 'Added.')
            } catch (e) {
              setError(message(e))
            }
          })
        }}
      >
        <div className="form-grid hinted">
          <label>
            Name
            <input value={name} onChange={(e) => setName(e.target.value)} placeholder="OpenRouter" maxLength={80} required autoFocus />
          </label>
          <label>
            Id
            <input
              value={shownId}
              onChange={(e) => setId(e.target.value.toLowerCase())}
              spellCheck={false}
              maxLength={32}
              pattern="[a-z][a-z0-9]*(-[a-z0-9]+)*"
              required
            />
            <span className={idTaken ? 'setting-help warn' : 'setting-help'}>
              {idTaken ? (
                'A provider with this id exists already.'
              ) : (
                <>
                  Set its key once it is added; in chiro’s environment it would be{' '}
                  <code>{keyVariable(shownId || 'id')}</code>.
                </>
              )}
            </span>
          </label>
          <label>
            Kind
            <select value={type} onChange={(e) => setType(e.target.value)}>
              <option value="openai">OpenAI-compatible API</option>
              <option value="anthropic">Anthropic API at another address</option>
            </select>
          </label>
          <label>
            Address
            <input
              value={baseUrl}
              onChange={(e) => setBaseUrl(e.target.value)}
              spellCheck={false}
              inputMode="url"
              placeholder={type === 'openai' ? 'https://openrouter.ai/api/v1' : 'https://gateway.example.com'}
              required
            />
            <span className="setting-help">
              {type === 'openai' ? (
                <>
                  Up to and including the version: for Ollama beside chiro, <code>http://ollama:11434/v1</code>.
                </>
              ) : (
                'Without a path: the API’s routes are added to it.'
              )}
            </span>
          </label>
          <label>
            Trust
            <select value={trust} onChange={(e) => setTrust(e.target.value)}>
              <option value="cloud">Cloud: gets Redacted and Ask text redacted</option>
              <option value="local">Local: a model on your own machines</option>
            </select>
            <span className="setting-help">chiro cannot check which it is. Local is your word for it.</span>
          </label>
        </div>
        <ActionBar>
          <button type="button" onClick={onCancel}>
            Cancel
          </button>
          <button className="primary" type="submit" disabled={busy || !name.trim() || !shownId || idTaken}>
            Add provider
          </button>
        </ActionBar>
      </form>
      {error && <ErrorBox error={error} />}
    </section>
  )
}
