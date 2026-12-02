import { useEffect, useRef, useState, type ReactNode, type Ref } from 'react'
import { api, message } from '../api.ts'
import { count, RELEASE, tierName } from '../format.ts'
import { useFlight, useLoad } from '../hooks.ts'
import { draftOf, emptyRule, redacts, requestOf, type PolicyDraft, type RuleDraft } from '../policyForm.ts'
import type { Done, PoliciesAnswer, PolicySettings, TierImpact, TierView } from '../types.ts'
import { ActionBar, ConfirmButton, ErrorBox, FormPage, Loading, Notice, PageHeader, TierBadge } from '../ui.tsx'

/** The release words in the order of the selects, most open first. */
const RELEASES = ['full', 'redacted', 'approve', 'approve_redacted', 'deny']

function releaseWords(value: string): string {
  return RELEASE[value]?.words ?? value
}

function Release({ value }: { value: string }) {
  const r = RELEASE[value]
  if (!r) return <code>{value}</code>
  return (
    <span className={`release release-${r.kind}`} title={value}>
      <span className="release-mark" aria-hidden="true">
        {r.mark}
      </span>
      {r.words}
    </span>
  )
}

/**
 * The policies as one form: tiers, rules and settings, reviewed before
 * they are saved. The whole file stays editable as text below it.
 */
export default function Policies() {
  const policies = useLoad(() => api.get<PoliciesAnswer>('/api/policies'), [])
  const [notice, setNotice] = useState<string | null>(null)
  const [textOpen, setTextOpen] = useState(false)
  const textRef = useRef<HTMLElement>(null)

  function saved(msg: string) {
    setNotice(msg)
    policies.reload()
    window.scrollTo({ top: 0, behavior: 'smooth' })
  }

  function openText() {
    setTextOpen(true)
    requestAnimationFrame(() => textRef.current?.scrollIntoView({ behavior: 'smooth', block: 'start' }))
  }

  return (
    <FormPage
      header={
        <PageHeader title="Policies" description="What AI clients get of your documents: change it, review what the change does, then save." />
      }
    >
      {notice && <Notice kind="ok">{notice}</Notice>}
      {policies.error && <ErrorBox error={policies.error} onRetry={policies.reload} />}
      {!policies.data && !policies.error && <Loading />}
      {policies.data && (
        <>
          <PolicyForm key={policies.data.sha256} p={policies.data} onSaved={saved} onText={openText} />
          <TextEditor
            key={`text-${policies.data.sha256}`}
            ref={textRef}
            p={policies.data}
            open={textOpen}
            onToggle={() => setTextOpen(!textOpen)}
            onSaved={saved}
          />
        </>
      )}
    </FormPage>
  )
}

function PolicyForm({ p, onSaved, onText }: { p: PoliciesAnswer; onSaved: (message: string) => void; onText: () => void }) {
  const [initial] = useState(() => draftOf(p))
  const [d, setD] = useState<PolicyDraft>(initial)
  const [impact, setImpact] = useState<TierImpact | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)
  const reviewRef = useRef<HTMLDivElement>(null)
  const request = requestOf(d, p)
  const changed = JSON.stringify(request) !== JSON.stringify(requestOf(initial, p))
  const limits = p.formLimits ?? {}

  // What a review found, in view above the actions.
  useEffect(() => {
    if (impact || error) reviewRef.current?.scrollIntoView({ behavior: 'smooth', block: 'nearest' })
  }, [impact, error])

  function edit(next: PolicyDraft) {
    setD(next)
    setImpact(null)
    setError(null)
  }

  async function review() {
    setError(null)
    setBusy(true)
    try {
      setImpact(await api.post<TierImpact>('/api/policies/form/check', request))
    } catch (e) {
      setError(message(e))
    } finally {
      setBusy(false)
    }
  }

  async function save(confirm: boolean) {
    setError(null)
    setBusy(true)
    try {
      const done = await api.put<Done>('/api/policies/form', { ...request, confirm })
      onSaved(done.message ?? 'Saved.')
    } catch (e) {
      setError(message(e))
      setImpact(null)
    } finally {
      setBusy(false)
    }
  }

  const reviewed = impact !== null && impact.errors.length === 0
  const loosens = (impact?.releases ?? []).some((r) => r.looser)
  const reveals = (impact?.revealOn ?? []).length > 0
  const confirmWords =
    impact && impact.looser > 0
      ? `Save, loosening ${count(impact.looser, 'document')}`
      : loosens
        ? 'Save, giving clients more'
        : reveals
          ? 'Save, allowing single values'
          : null

  return (
    <form
      className="policy-form"
      onSubmit={(e) => {
        e.preventDefault()
        if (changed && !busy) void review()
      }}
    >
      <Tiers d={d} limit={limits.tiers} onChange={(tiers) => edit({ ...d, tiers })} onText={onText} />
      <Rules d={d} p={p} limit={limits.rules} onChange={(rules) => edit({ ...d, rules })} onText={onText} />
      <Settings d={d} onChange={(settings) => edit({ ...d, settings })} />
      <div ref={reviewRef} className="policy-review" aria-live="polite">
        {error && <ErrorBox error={error} />}
        {impact && <Impact impact={impact} tiers={d.tiers} />}
      </div>
      <div className={`policy-actions${changed ? ' changed' : ''}`}>
        <ActionBar
          start={
            <span className="muted">
              {!changed
                ? 'Nothing changed yet.'
                : reviewed
                  ? 'Nothing is saved until you save.'
                  : 'Review shows what the change does to your documents.'}
            </span>
          }
        >
          {changed && (
            <button type="button" onClick={() => edit(initial)}>
              Discard changes
            </button>
          )}
          {reviewed ? (
            confirmWords ? (
              <ConfirmButton label="Save" title="Save these policies?" confirm={confirmWords} className="primary" disabled={busy} onConfirm={() => save(true)}>
                <p>The review above shows what changes for your documents.</p>
              </ConfirmButton>
            ) : (
              <button type="button" className="primary" disabled={busy} onClick={() => void save(false)}>
                Save
              </button>
            )
          ) : (
            <button type="submit" className="primary" disabled={!changed || busy}>
              Review changes
            </button>
          )}
        </ActionBar>
      </div>
    </form>
  )
}

// --- Tiers -------------------------------------------------------------------------------------

function Tiers({
  d,
  limit,
  onChange,
  onText,
}: {
  d: PolicyDraft
  limit?: string
  onChange: (tiers: TierView[]) => void
  onText: () => void
}) {
  const last = d.tiers.length - 1

  function set(i: number, change: Partial<TierView>) {
    const next = { ...d.tiers[i], ...change }
    // With no redacted text left, there is nothing to ask for in clear.
    if (('local' in change || 'cloud' in change) && !redacts(next)) next.reveal = false
    onChange(d.tiers.map((t, j) => (j === i ? next : t)))
  }

  return (
    <section className="panel" aria-labelledby="policy-tiers">
      <h2 id="policy-tiers">Tiers</h2>
      <p className="section-lead">
        Every document has a tier, and the tier decides what an AI client gets of it. Local clients are models running on your
        own machines; cloud clients are providers such as Claude.
      </p>
      {limit && <AsText part="tiers" reason={limit} onText={onText} />}
      <table className="policy-tiers">
        <thead>
          <tr>
            <th scope="col">Tier</th>
            <th scope="col">Local clients get</th>
            <th scope="col">Cloud clients get</th>
            <th scope="col">May ask for single values</th>
          </tr>
        </thead>
        <tbody>
          {d.tiers.map((t, i) => (
            <tr key={t.id}>
              <td>
                <span className="policy-tier-name">
                  <TierBadge tier={t.id} compact />
                  {limit || i === last ? (
                    <span>{t.name}</span>
                  ) : (
                    <input
                      aria-label={`Name of the tier ${tierName(t.id)}`}
                      value={t.name}
                      onChange={(e) => set(i, { name: e.target.value })}
                    />
                  )}
                </span>
              </td>
              {i === last ? (
                <td colSpan={3} className="muted" data-label="Clients get">
                  Never leaves the server
                </td>
              ) : limit ? (
                <>
                  <td data-label="Local clients get">
                    <Release value={t.local} />
                  </td>
                  <td data-label="Cloud clients get">
                    <Release value={t.cloud} />
                  </td>
                  <td data-label="May ask for single values">{t.reveal ? 'Yes, after you approve' : 'No'}</td>
                </>
              ) : (
                <>
                  <td data-label="Local clients get">
                    <ReleaseSelect label={`What local clients get at ${t.name}`} value={t.local} onChange={(local) => set(i, { local })} />
                  </td>
                  <td data-label="Cloud clients get">
                    <ReleaseSelect label={`What cloud clients get at ${t.name}`} value={t.cloud} onChange={(cloud) => set(i, { cloud })} />
                  </td>
                  <td data-label="May ask for single values" className={`policy-reveal${redacts(t) || t.reveal ? '' : ' none'}`}>
                    {redacts(t) || t.reveal ? (
                      <input
                        type="checkbox"
                        aria-label={`At ${t.name}, clients may ask for single values`}
                        checked={t.reveal ?? false}
                        onChange={(e) => set(i, { reveal: e.target.checked })}
                      />
                    ) : (
                      <span className="muted" title="Nothing is redacted at this tier">
                        —<span className="visually-hidden">: nothing is redacted at this tier</span>
                      </span>
                    )}
                  </td>
                </>
              )}
            </tr>
          ))}
        </tbody>
      </table>
      <p className="section-note">
        <b>May ask for single values:</b> a client that got redacted text may ask you to show one value, such as an IBAN. You
        approve each request, once.
      </p>
      <details className="setting-why">
        <summary>What clients get</summary>
        <ul>
          <li>
            <b>Full text:</b> the whole text.
          </li>
          <li>
            <b>Redacted text:</b> the text with names, IBANs and the like replaced by placeholders such as{' '}
            <code>&lt;PERSON_1&gt;</code>.
          </li>
          <li>
            <b>After you approve:</b> the whole text, once you approve the request.
          </li>
          <li>
            <b>After you approve, redacted:</b> the redacted text, once you approve the request.
          </li>
          <li>
            <b>Never:</b> nothing; the document stays invisible to the client.
          </li>
        </ul>
        <p>
          Tiers go from the most open to the strictest. Their order stays, and so does the last one: it never leaves the server.
          Folders and documents name tiers by their id, so a new name changes only what you read here.
        </p>
      </details>
    </section>
  )
}

function ReleaseSelect({ label, value, onChange }: { label: string; value: string; onChange: (value: string) => void }) {
  return (
    <select aria-label={label} value={value} onChange={(e) => onChange(e.target.value)}>
      {RELEASES.map((r) => (
        <option key={r} value={r}>
          {releaseWords(r)}
        </option>
      ))}
      {!RELEASES.includes(value) && <option value={value}>{value}</option>}
    </select>
  )
}

/** A part of the file the form cannot write back: what it is, and the way to the text editor. */
function AsText({ part, reason, onText }: { part: string; reason: string; onText: () => void }) {
  return (
    <Notice kind="info">
      <span>
        The {part} are written in a way this form cannot keep ({reason}), so they are edited as text.{' '}
        <button type="button" className="link" onClick={onText}>
          Edit policies.yaml as text
        </button>
      </span>
    </Notice>
  )
}

// --- Rules -------------------------------------------------------------------------------------

function Rules({
  d,
  p,
  limit,
  onChange,
  onText,
}: {
  d: PolicyDraft
  p: PoliciesAnswer
  limit?: string
  onChange: (rules: RuleDraft[]) => void
  onText: () => void
}) {
  const [added, setAdded] = useState<number | null>(null)

  function set(i: number, change: Partial<RuleDraft>) {
    onChange(d.rules.map((r, j) => (j === i ? { ...r, ...change } : r)))
  }

  function add() {
    const rule = emptyRule()
    setAdded(rule.key)
    onChange([...d.rules, rule])
  }

  return (
    <section className="panel" aria-labelledby="policy-rules">
      <h2 id="policy-rules">Rules</h2>
      <p className="section-lead">
        A rule makes the documents it matches at least as strict as its tier, and can keep them from deletion for some years. All
        rules apply, and the strictest wins.
      </p>
      {limit ? (
        <>
          <AsText part="rules" reason={limit} onText={onText} />
          <ul className="policy-rules-read">
            {p.rules.map((r) => (
              <li key={r.name}>
                <b>{r.name}</b> <span className="muted">{r.match}</span> {r.tier && <TierBadge tier={r.tier} />}{' '}
                {r.holdYears ? <span className="muted">kept for {count(r.holdYears, 'year')}</span> : null}
              </li>
            ))}
          </ul>
        </>
      ) : (
        <>
          <p className="section-note">
            Separate several values with commas: a document matches if it has any of them. <code>*</code> matches anything, as in{' '}
            <code>tax/*</code>. Where you fill more than one field, all of them must match.
          </p>
          {d.rules.length === 0 && <p className="muted">No rules yet.</p>}
          <ol className="policy-rules">
            {d.rules.map((r, i) => (
              <RuleFields
                key={r.key}
                r={r}
                tiers={d.tiers}
                autoFocus={r.key === added}
                onChange={(change) => set(i, change)}
                onRemove={() => onChange(d.rules.filter((_, j) => j !== i))}
              />
            ))}
          </ol>
          <div className="form-actions">
            <button type="button" onClick={add}>
              Add a rule
            </button>
            {(p.rulesComments ?? 0) > 0 && (
              <span className="muted">
                A change to the rules writes them anew in {p.path.split('/').pop()}: the {count(p.rulesComments ?? 0, 'comment')}{' '}
                among them go.
              </span>
            )}
          </div>
        </>
      )}
    </section>
  )
}

function RuleFields({
  r,
  tiers,
  autoFocus,
  onChange,
  onRemove,
}: {
  r: RuleDraft
  tiers: TierView[]
  autoFocus: boolean
  onChange: (change: Partial<RuleDraft>) => void
  onRemove: () => void
}) {
  const id = `rule-${r.key}`
  const conditions: [keyof RuleDraft, string][] = [
    ['tags', 'Tags'],
    ['types', 'Type'],
    ['correspondents', 'Correspondent'],
    ['paths', 'Path'],
  ]
  return (
    <li className="policy-rule">
      <div className="policy-rule-head">
        <label htmlFor={`${id}-name`} className="visually-hidden">
          Name of the rule
        </label>
        <input
          id={`${id}-name`}
          className="policy-rule-name"
          placeholder="Name, such as Tax papers"
          autoFocus={autoFocus}
          value={r.name}
          onChange={(e) => onChange({ name: e.target.value })}
        />
        <ConfirmButton label="Remove" title={r.name ? `Remove the rule ${r.name}?` : 'Remove this rule?'} confirm="Remove the rule" className="ghost" onConfirm={onRemove}>
          <p>It goes when you save the policies; until then, Discard changes brings it back.</p>
        </ConfirmButton>
      </div>
      <fieldset className="policy-rule-match">
        <legend>Applies to</legend>
        <div className="policy-rule-fields">
          {conditions.map(([key, label]) => (
            <label key={key} htmlFor={`${id}-${key}`}>
              {label}
              <input
                id={`${id}-${key}`}
                value={r[key] as string}
                onChange={(e) => onChange({ [key]: e.target.value })}
              />
            </label>
          ))}
        </div>
      </fieldset>
      <div className="policy-rule-effect">
        <label htmlFor={`${id}-tier`}>
          At least
          <select id={`${id}-tier`} value={r.tier} onChange={(e) => onChange({ tier: e.target.value })}>
            <option value="">No tier change</option>
            {tiers.map((t) => (
              <option key={t.id} value={t.id}>
                {t.name}
              </option>
            ))}
            {r.tier !== '' && !tiers.some((t) => t.id === r.tier) && <option value={r.tier}>{r.tier}</option>}
          </select>
        </label>
        <label htmlFor={`${id}-years`} title="Counted from the document’s date. Until then it cannot be deleted.">
          Keep for
          <span className="policy-years">
            <input
              id={`${id}-years`}
              type="number"
              min={1}
              max={100}
              inputMode="numeric"
              value={r.holdYears}
              placeholder="—"
              onChange={(e) => onChange({ holdYears: e.target.value })}
            />
            years
          </span>
        </label>
      </div>
    </li>
  )
}

// --- Settings ----------------------------------------------------------------------------------

function Settings({ d, onChange }: { d: PolicyDraft; onChange: (settings: PolicySettings) => void }) {
  const s = d.settings
  const set = (change: Partial<PolicySettings>) => onChange({ ...s, ...change })
  return (
    <section className="panel" aria-labelledby="policy-settings">
      <h2 id="policy-settings">Settings</h2>
      <fieldset className="settings-group">
        <legend>Defaults</legend>
        <div className="settings-fields">
          <Field id="policy-default-tier" label="Default tier" help={HELP.defaultTier[0]} yaml={HELP.defaultTier[1]}>
            <select id="policy-default-tier" value={s.defaultTier} onChange={(e) => set({ defaultTier: e.target.value })}>
              {d.tiers.map((t) => (
                <option key={t.id} value={t.id}>
                  {t.name}
                </option>
              ))}
            </select>
          </Field>
          <Field id="policy-trash-days" label="Days in the trash" help={HELP.trash[0]} yaml={HELP.trash[1]}>
            <input
              id="policy-trash-days"
              type="number"
              min={1}
              value={s.trashRetentionDays}
              onChange={(e) => set({ trashRetentionDays: Number(e.target.value) })}
            />
          </Field>
        </div>
      </fieldset>
      <fieldset className="settings-group">
        <legend>Documents that wait for your approval</legend>
        <div className="settings-fields">
          <Field id="policy-ask-search" label="A client’s search finds them" help={HELP.askSearch[0]} yaml={HELP.askSearch[1]}>
            <select id="policy-ask-search" value={s.askSearch} onChange={(e) => set({ askSearch: e.target.value })}>
              <option value="text">By their text</option>
              <option value="none">Not at all</option>
            </select>
          </Field>
          <Field id="policy-ask-metadata" label="A client sees of them" help={HELP.askMetadata[0]} yaml={HELP.askMetadata[1]}>
            <select id="policy-ask-metadata" value={s.askSearchMetadata} onChange={(e) => set({ askSearchMetadata: e.target.value })}>
              <option value="minimal">Id, type, date and folder</option>
              <option value="title">Those and the title</option>
              <option value="full">All their metadata</option>
            </select>
          </Field>
        </div>
      </fieldset>
      <fieldset className="settings-group">
        <legend>Limits per client and hour</legend>
        <div className="settings-fields">
          <Field id="policy-brake-docs" label="Documents" help={HELP.documents[0]} yaml={HELP.documents[1]}>
            <input
              id="policy-brake-docs"
              type="number"
              min={1}
              value={s.bulkBrakeDocuments}
              onChange={(e) => set({ bulkBrakeDocuments: Number(e.target.value) })}
            />
          </Field>
          <Field id="policy-brake-kb" label="Kilobytes of text" help={HELP.kilobytes[0]} yaml={HELP.kilobytes[1]}>
            <input
              id="policy-brake-kb"
              type="number"
              min={1}
              value={s.bulkBrakeKilobytes}
              onChange={(e) => set({ bulkBrakeKilobytes: Number(e.target.value) })}
            />
          </Field>
          <Field id="policy-brake-reveals" label="Requests for single values" help={HELP.reveals[0]} yaml={HELP.reveals[1]}>
            <input
              id="policy-brake-reveals"
              type="number"
              min={0}
              value={s.bulkBrakeReveals}
              onChange={(e) => set({ bulkBrakeReveals: Number(e.target.value) })}
            />
          </Field>
        </div>
      </fieldset>
      <fieldset className="settings-group">
        <legend>Search</legend>
        <div className="settings-fields">
          <Field id="policy-search-model" label="Search model" help={HELP.searchModel[0]} yaml={HELP.searchModel[1]}>
            <select id="policy-search-model" value={s.searchModel ?? 'idle'} onChange={(e) => set({ searchModel: e.target.value })}>
              <option value="idle">Unloaded when idle</option>
              <option value="keep">Always loaded</option>
            </select>
          </Field>
        </div>
      </fieldset>
      <details className="setting-why">
        <summary>What these mean</summary>
        <ul>
          {SETTING_HELP.map(([label, [help, key]]) => (
            <li key={key}>
              <b>{label}:</b> {help} <code className="setting-key">{key}</code>
            </li>
          ))}
        </ul>
      </details>
    </section>
  )
}

/** Each setting's help, and its key in policies.yaml. */
const HELP = {
  defaultTier: ['The tier of a document whose folders set none.', 'default_tier'],
  trash: ['Then the daily clean-up deletes a trashed document for good, unless its folder sets its own days.', 'trash.retention_days'],
  askSearch: ['A match tells a client a little of what is in one, never its text. Every match is in the audit log.', 'ask_search'],
  askMetadata: ['In lists and search results, before you approve. Cloud clients get it redacted.', 'ask_search_metadata'],
  documents: ['Past this many, or past the kilobytes, the next documents wait for your approval, even at the most open tier.', 'bulk_brake.documents'],
  kilobytes: ['The text a client gets, counted together.', 'bulk_brake.kilobytes'],
  reveals: ['Requests to show a redacted value such as an IBAN. 0 allows none.', 'bulk_brake.reveals'],
  searchModel: [
    'In Ollama. Always loaded, the first search after a pause is fast, and it holds about 1 GB of the server’s memory.',
    'search_model',
  ],
} as const satisfies Record<string, readonly [string, string]>

const SETTING_HELP: [string, readonly [string, string]][] = [
  ['Default tier', HELP.defaultTier],
  ['Days in the trash', HELP.trash],
  ['A client’s search finds them', HELP.askSearch],
  ['A client sees of them', HELP.askMetadata],
  ['Documents', HELP.documents],
  ['Kilobytes of text', HELP.kilobytes],
  ['Requests for single values', HELP.reveals],
  ['Search model', HELP.searchModel],
]

/** One setting: its label and its control. Its help and its key in policies.yaml are one click away. */
function Field({ id, label, help, yaml, children }: { id: string; label: string; help: string; yaml: string; children: ReactNode }) {
  return (
    <div className="setting-field" title={`${help} (policies.yaml: ${yaml})`}>
      <label htmlFor={id}>{label}</label>
      {children}
    </div>
  )
}

// --- The file as text --------------------------------------------------------------------------

function TextEditor({
  p,
  open,
  onToggle,
  onSaved,
  ref,
}: {
  p: PoliciesAnswer
  open: boolean
  onToggle: () => void
  onSaved: (message: string) => void
  ref: Ref<HTMLElement>
}) {
  const [text, setText] = useState(p.text)
  const [impact, setImpact] = useState<TierImpact | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [checking, run] = useFlight()

  async function check() {
    setError(null)
    await run(async () => {
      try {
        setImpact(await api.post<TierImpact>('/api/policies/check', { sha256: p.sha256, text }))
      } catch (e) {
        setError(message(e))
      }
    })
  }

  async function save() {
    setError(null)
    try {
      const done = await api.put<Done>('/api/policies', { sha256: p.sha256, text, confirm: true })
      onSaved(done.message ?? 'Saved.')
    } catch (e) {
      setError(message(e))
    }
  }

  const gives = (impact?.releases ?? []).some((r) => r.looser)
  return (
    <section className="panel policy-text" ref={ref}>
      <h2>
        <button type="button" className="link handle" onClick={onToggle} aria-expanded={open}>
          {open ? '▾' : '▸'} Advanced: edit policies.yaml as text
        </button>
      </h2>
      {open && (
        <>
          <p className="muted">
            Everything the form shows, and anything it cannot. Tier ids and their order stay; the last tier stays on the server.
            Review changes shows what the change does before you save. Unsaved changes in the form above are not part of it.
          </p>
          <textarea
            rows={24}
            spellCheck={false}
            aria-label="policies.yaml"
            value={text}
            onChange={(e) => {
              setText(e.target.value)
              setImpact(null)
            }}
          />
          {error && <ErrorBox error={error} />}
          {impact && <Impact impact={impact} />}
          <ActionBar>
            <button type="button" onClick={() => setText(p.text)}>
              Discard changes
            </button>
            <button type="button" className={impact && impact.errors.length === 0 ? undefined : 'primary'} onClick={() => void check()} disabled={checking || text === p.text}>
              Review changes
            </button>
            {impact && impact.errors.length === 0 && (
              <ConfirmButton
                label="Save"
                title="Save policies.yaml?"
                confirm={
                  impact.looser > 0
                    ? `Save, loosening ${count(impact.looser, 'document')}`
                    : gives
                      ? 'Save, giving clients more'
                      : (impact.revealOn ?? []).length > 0
                        ? 'Save, allowing single values'
                        : 'Save it'
                }
                className="primary"
                onConfirm={() => save()}
              >
                <p>The check above shows what changes for your documents.</p>
              </ConfirmButton>
            )}
          </ActionBar>
        </>
      )}
    </section>
  )
}

// --- What a change does ------------------------------------------------------------------------

/**
 * What a change of policies or of a folder's settings does, in plain words: what tiers give
 * clients now, single values newly allowed, and the documents whose tier changes.
 */
export function Impact({ impact, tiers }: { impact: TierImpact; tiers?: TierView[] }) {
  if (impact.errors.length > 0) {
    return (
      <Notice kind="error">
        <div>
          <strong>This cannot be saved yet:</strong>
          <ul className="impact-list">
            {impact.errors.map((e, i) => (
              <li key={i}>{e}</li>
            ))}
          </ul>
        </div>
      </Notice>
    )
  }
  const name = (id: string) => tiers?.find((t) => t.id === id)?.name ?? tierName(id)
  const releases = impact.releases ?? []
  const reveal = impact.revealOn ?? []
  const entries = Object.entries(impact.changes)
  const more = impact.looser > 0 || reveal.length > 0 || releases.some((r) => r.looser)
  const quiet = entries.length === 0 && releases.length === 0 && reveal.length === 0
  return (
    <Notice kind={more ? 'warn' : quiet ? 'ok' : 'info'}>
      {more && <strong>This gives clients more than before.</strong>}
      <ul className="impact-list">
        {releases.map((r) => (
          <li key={`${r.tier}-${r.client}`}>
            {name(r.tier)}: {r.client} clients get <b>{releaseWords(r.after)}</b> instead of {releaseWords(r.before).toLowerCase()}.
          </li>
        ))}
        {reveal.map((id) => (
          <li key={`reveal-${id}`}>
            {name(id)}: a client that got redacted text may ask you to show single values, such as an IBAN. You approve each request,
            once.
          </li>
        ))}
        {impact.looser > 0 && (
          <li>
            {count(impact.looser, 'document')} {impact.looser === 1 ? 'gets' : 'get'} a looser tier.
          </li>
        )}
        {impact.tighter > 0 && (
          <li>
            {count(impact.tighter, 'document')} {impact.tighter === 1 ? 'gets' : 'get'} a stricter tier.
          </li>
        )}
        {entries.map(([change, n]) => (
          <li key={change} className="impact-move">
            {change.split(' → ').map(name).join(' → ')}: {count(n, 'document')}
          </li>
        ))}
        {entries.length === 0 && <li>No filed document changes its tier.</li>}
      </ul>
    </Notice>
  )
}
