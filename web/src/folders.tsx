import { useState, type ReactNode } from 'react'
import { api, message } from './api.ts'
import { FOLDER_PROCESSING, tierName, type FolderProcessing } from './format.ts'
import { useFlight, useLoad } from './hooks.ts'
import { Impact } from './pages/Policies.tsx'
import type { Done, FolderSettings, TierImpact } from './types.ts'
import { ActionBar, ConfirmButton, ErrorBox, FolderName, Loading, Notice, TierBadge } from './ui.tsx'

/** A folder note's settings: access and keeping, processing, with what a change does. */
export function FolderSettingsForm({ folder, onSaved }: { folder: string; onSaved: () => void }) {
  const settings = useLoad(() => api.get<FolderSettings>(`/api/folders/settings?folder=${encodeURIComponent(folder)}`), [folder])
  if (settings.error) return <ErrorBox error={settings.error} onRetry={settings.reload} />
  if (!settings.data) return <Loading />
  return (
    <Form
      key={JSON.stringify(settings.data)}
      s={settings.data}
      onSaved={() => {
        settings.reload()
        onSaved()
      }}
    />
  )
}

function Form({ s, onSaved }: { s: FolderSettings; onSaved: () => void }) {
  const initial = {
    tier: s.tier ?? '',
    ocrOff: s.ocrOff,
    searchMetadata: s.searchMetadata,
    injectionPatterns: s.injectionPatterns ?? false,
    trashRetentionDays: s.trashRetentionDays ?? null,
    hold: s.hold ?? '',
  }
  const [v, setV] = useState(initial)
  const [impact, setImpact] = useState<TierImpact | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [saved, setSaved] = useState<string | null>(null)
  const changed = JSON.stringify(v) !== JSON.stringify(initial)

  async function update(next: typeof v) {
    setV(next)
    setSaved(null)
    setError(null)
    try {
      setImpact(await api.post<TierImpact>('/api/folders/settings/preview', { folder: s.folder, ...next }))
    } catch (e) {
      setError(message(e))
    }
  }

  const [busy, run] = useFlight()
  async function save() {
    setError(null)
    await run(async () => {
      try {
        const done = await api.put<Done>('/api/folders/settings', { folder: s.folder, ...v, confirm: true })
        setSaved(done.message ?? 'Saved.')
        onSaved()
      } catch (e) {
        setError(message(e))
      }
    })
  }

  function reset() {
    setV(initial)
    setImpact(null)
    setError(null)
  }

  // A folder's tier only tightens what a folder above sets; with none set above, any tier counts.
  const rank = (tier: string) => s.tiers.indexOf(tier)
  const floor = s.tierSetBy ? s.inheritedTier : null
  const noEffect = (tier: string) => floor !== null && tier !== '' && rank(tier) < rank(floor)
  const holdDate = v.hold !== '' && v.hold !== 'true'
  const looser = (impact?.looser ?? 0) > 0

  return (
    <section className="surface folder-settings" aria-labelledby="folder-settings-title">
      <h2 id="folder-settings-title">Folder settings</h2>
      <p className="muted folder-settings-lead">
        {s.hasNote ? 'Kept in this folder’s note' : 'Saving writes a folder note here'}; they apply to everything below it.
      </p>

      <fieldset className="settings-group">
        <legend>Access and keeping</legend>
        <div className="settings-fields">
          <div className="setting-field">
            <label htmlFor="setting-tier">Tier</label>
            <select id="setting-tier" value={v.tier} onChange={(e) => void update({ ...v, tier: e.target.value })}>
              <option value="">
                {s.tierSetBy ? 'Inherited' : 'Default'}: {tierName(s.inheritedTier)}
              </option>
              {s.tiers.map((t) => (
                <option key={t} value={t} disabled={noEffect(t) && t !== v.tier}>
                  {tierName(t)}
                  {noEffect(t) && ' (no effect here)'}
                </option>
              ))}
            </select>
            {/* Only what is not plain from the field: a folder above that sets the tier. */}
            {s.tierSetBy && (
              <Help warn={noEffect(v.tier)}>
                {noEffect(v.tier) ? (
                  <>
                    {tierName(v.tier)} has no effect: <FolderName path={s.tierSetBy} /> above sets{' '}
                    <TierBadge tier={s.inheritedTier} />.
                  </>
                ) : (
                  <>
                    <FolderName path={s.tierSetBy} /> above sets <TierBadge tier={s.inheritedTier} />; a tier here can only be
                    stricter.
                  </>
                )}
              </Help>
            )}
          </div>

          <div className="setting-field">
            <label htmlFor="setting-hold">On hold</label>
            <div className="setting-inline">
              <select
                id="setting-hold"
                value={holdDate ? 'date' : v.hold}
                onChange={(e) =>
                  void update({ ...v, hold: e.target.value === 'date' ? new Date().toISOString().slice(0, 10) : e.target.value })
                }
              >
                <option value="">No</option>
                <option value="true">Yes</option>
                <option value="date">Until a date</option>
              </select>
              {holdDate && (
                <input
                  type="date"
                  aria-label="On hold until"
                  value={v.hold}
                  onChange={(e) => void update({ ...v, hold: e.target.value })}
                />
              )}
            </div>
            {s.heldBy && (
              <Help>
                <FolderName path={s.heldBy} /> above holds everything here already.
              </Help>
            )}
          </div>

          <div className="setting-field">
            <label htmlFor="setting-retention">Days in the trash</label>
            <input
              id="setting-retention"
              type="number"
              min={1}
              inputMode="numeric"
              value={v.trashRetentionDays ?? ''}
              placeholder={`${s.inheritedTrashRetentionDays} (${s.trashRetentionBy ? 'inherited' : 'default'})`}
              onChange={(e) => void update({ ...v, trashRetentionDays: e.target.value ? Number(e.target.value) : null })}
            />
            {s.trashRetentionBy && (
              <Help>
                {s.inheritedTrashRetentionDays} days from <FolderName path={s.trashRetentionBy} /> unless set here.
              </Help>
            )}
          </div>
        </div>
      </fieldset>

      <fieldset className="settings-group">
        <legend>Processing</legend>
        <div className="setting-toggles">
          {(['ocrOff', 'searchMetadata', 'injectionPatterns'] as const).map((key) => (
            <Toggle key={key} setting={key} own={v[key]} by={s[`${key}By` as const]} onChange={(on) => void update({ ...v, [key]: on })} />
          ))}
        </div>
        <details className="setting-why">
          <summary>What these do</summary>
          <p>How chiro reads the files below. None of it changes who may see them.</p>
          <ul>
            {(['ocrOff', 'searchMetadata', 'injectionPatterns'] as const).map((key) => (
              <li key={key}>
                <b>{FOLDER_PROCESSING[key].label}:</b> {FOLDER_PROCESSING[key].help}
              </li>
            ))}
          </ul>
        </details>
      </fieldset>

      {impact && changed && <Impact impact={impact} />}
      {error && <ErrorBox error={error} />}
      {saved && <Notice kind="ok">{saved}</Notice>}
      <ActionBar sticky>
        {changed && (
          <button type="button" onClick={reset}>
            Discard changes
          </button>
        )}
        {looser ? (
          <ConfirmButton label="Save" title="Loosen the tier?" confirm={`Save, loosening ${impact?.looser}`} className="primary" disabled={busy} onConfirm={() => save()}>
            <p>Clients get more of {impact?.looser === 1 ? 'one document' : `${impact?.looser} documents`}, as shown above.</p>
          </ConfirmButton>
        ) : (
          <button type="button" className="primary" disabled={busy || !changed || (impact?.errors.length ?? 0) > 0} onClick={() => void save()}>
            Save
          </button>
        )}
      </ActionBar>
    </section>
  )
}

/** A processing setting: set here, or set by a folder above (then it cannot be turned off here). */
function Toggle({ setting, own, by, onChange }: { setting: FolderProcessing; own: boolean; by?: string | null; onChange: (on: boolean) => void }) {
  const { label, help } = FOLDER_PROCESSING[setting]
  const id = `setting-${setting}`
  const locked = !!by && !own
  return (
    <div className={`setting-toggle${locked ? ' inherited' : ''}`} title={help}>
      <input
        id={id}
        type="checkbox"
        role="switch"
        checked={own || !!by}
        disabled={locked}
        onChange={(e) => onChange(e.target.checked)}
      />
      <div className="setting-toggle-text">
        <label htmlFor={id}>{label}</label>
        {by && (
          <span className="setting-from">
            {own ? 'also set by' : 'set by'} <FolderName path={by} />
          </span>
        )}
      </div>
    </div>
  )
}

function Help({ children, warn }: { children: ReactNode; warn?: boolean }) {
  return <p className={`setting-help${warn ? ' warn' : ''}`}>{children}</p>
}
