import { useEffect, useState, type ReactNode } from 'react'
import { api, message } from '../api.ts'
import { STANDARD_KEEP, every, keepText, sentence, since, targetName, when } from '../backup.ts'
import { bytes, count, formatDate, relative } from '../format.ts'
import { useLoad } from '../hooks.ts'
import { Icon } from '../icons.tsx'
import type { BackupSchedule, BackupTargetView, BackupView } from '../types.ts'
import { ActionBar, ConfirmDialog, ErrorBox, Loading, Menu, PageHeader } from '../ui.tsx'
import { PASSWORD_WARNING, changeDraft, loadDraft, newDraft, saveDraft, type Draft } from '../backupDraft.ts'
import { KeyField, StoreNotice } from '../keys.tsx'
import { BackupWizard } from './BackupWizard.tsx'

/** Sends a change and shows the answer: the view, or throws what the server said. */
export type Apply = (method: 'post' | 'del', path: string, body?: object) => Promise<BackupView>

/**
 * Scheduled restic backups of the vault: a calm card per target, a wizard
 * that adds one, and the rhythm every target shares.
 */
export default function Backups() {
  const backup = useLoad(() => api.get<BackupView>('/api/backup'), [])
  const [answer, setAnswer] = useState<BackupView | null>(null)
  const [draft, setDraft] = useState<Draft | null>(() => loadDraft())
  const data = answer ?? backup.data ?? null

  // While a target runs, or the wizard waits for a first backup, ask again every two seconds.
  const setup = draft?.step === 'setup' ? data?.targets.find((t) => t.id === draft.added) : undefined
  const watching =
    !!data?.targets.some((t) => t.running || t.checking) || (!!setup && !setup.last && !setup.failure && setup.enabled)
  useEffect(() => {
    if (!watching) return
    const timer = window.setTimeout(() => {
      api.get<BackupView>('/api/backup').then(setAnswer, () => undefined)
    }, 2000)
    return () => window.clearTimeout(timer)
  }, [data, watching])

  const apply: Apply = async (method, path, body = {}) => {
    const view = method === 'del' ? await api.del<BackupView>(path) : await api.post<BackupView>(path, body)
    setAnswer(view)
    return view
  }
  const reload = async () => {
    setAnswer(await api.get<BackupView>('/api/backup'))
  }
  const open = (next: Draft | null) => {
    saveDraft(next)
    setDraft(next)
  }

  if (draft) {
    if (!data) return backup.error ? <ErrorBox error={backup.error} onRetry={backup.reload} /> : <Loading />
    return <BackupWizard data={data} draft={draft} apply={apply} reload={reload} onDraft={open} />
  }

  return (
    <>
      <PageHeader title="Backups" description="chiro keeps a copy of the whole vault at every target.">
        {data && data.targets.length > 0 && (
          <button type="button" className="primary" onClick={() => open(newDraft())}>
            <Icon name="plus" size={16} />
            Add a target
          </button>
        )}
      </PageHeader>
      {backup.error && !data && <ErrorBox error={backup.error} onRetry={backup.reload} />}
      {!data && !backup.error && <Loading />}
      {data && data.targets.length === 0 && (
        <section className="surface backup-empty" aria-labelledby="backup-empty-title">
          <Icon name="alert" size={24} className="warn" />
          <h2 id="backup-empty-title">No backups yet</h2>
          <p className="muted">
            The vault lives on this server only. Set up a nightly copy to another disk or to the cloud: it takes a few
            minutes.
          </p>
          <button type="button" className="primary" onClick={() => open(newDraft())}>
            Set up backups
          </button>
        </section>
      )}
      {data && data.targets.length > 0 && (
        <>
          <div className="backup-cards">
            {data.targets.map((t) => (
              <TargetCard key={t.id} t={t} data={data} apply={apply} onChange={() => open(changeDraft(t, data))} />
            ))}
          </div>
          <Shared data={data} apply={apply} reload={reload} />
        </>
      )}
    </>
  )
}

type Tone = 'ok' | 'bad' | 'warn' | 'busy' | 'off' | 'idle'
type Action = 'run' | 'retry' | 'remake' | 'on' | 'change' | 'check'
type Dialog = 'off' | 'on' | 'remove' | 'remake'

/** How a target stands, for its card: one line, maybe a second with what to do, and the one action that fits. */
type Standing = {
  tone: Tone
  line: ReactNode
  more?: ReactNode
  /** restic's or rclone's own words, folded. */
  raw?: string
  foot?: string
  action?: Action
}

function standing(t: BackupTargetView): Standing {
  if (!t.enabled) return { tone: 'off', line: 'Turned off: no backups go here.', action: 'on' }
  if (t.problem) return { tone: 'bad', line: sentence(t.problem), action: 'change' }
  if (t.running) {
    if (t.phase === 'checking') return { tone: 'busy', line: t.ready ? 'Starting the backup…' : 'Looking for the repository…' }
    if (t.phase === 'making') return { tone: 'busy', line: 'Making the repository…' }
    if (t.last) return { tone: 'busy', line: 'Backing up now…' }
    const how = t.lastAttempt ? `, for ${since(t.lastAttempt)}` : ''
    return { tone: 'busy', line: `First backup running${how}. You can leave this page.` }
  }
  if (t.checking) return { tone: 'busy', line: 'Testing a restore…' }
  const f = t.failure
  if (f && f.kind === 'NO_REPOSITORY' && t.ready) {
    return {
      tone: 'warn',
      line: (
        <>
          The repository is gone from <code>{t.target}</code>.
        </>
      ),
      more:
        t.kind === 'folder'
          ? 'Is the disk mounted? chiro does not make a new one there on its own: it could land on the server’s own disk.'
          : 'chiro does not make a new one on its own.',
      raw: f.detail,
      action: 'remake',
    }
  }
  if (f) {
    return {
      tone: 'bad',
      line: `The backup failed ${relative(f.time)}: ${f.words}.`,
      more: f.hint ? sentence(f.hint) : undefined,
      raw: f.detail,
      foot: `${t.last ? `Last good backup ${relative(t.last.time)}` : 'No backup yet'} · chiro tries again within the hour`,
      action: 'retry',
    }
  }
  const r = t.restore
  if (r && !r.passed) {
    return {
      tone: 'bad',
      line: r.error
        ? `The test restore ${relative(r.time)} could not be made.`
        : `The test restore ${relative(r.time)} found ${count(r.damagedCount + r.missingCount, 'document')} not as their notes files say.`,
      more:
        r.damaged.length + r.missing.length > 0 ? (
          <ul className="backup-problems">
            {r.damaged.map((p) => (
              <li key={p}>{p}: other bytes</li>
            ))}
            {r.missing.map((p) => (
              <li key={p}>{p}: did not come back</li>
            ))}
          </ul>
        ) : undefined,
      raw: r.error ?? undefined,
      action: 'check',
    }
  }
  const c = t.check
  if (c && !c.passed) {
    return { tone: 'bad', line: `restic’s check ${relative(c.time)} found errors in the repository.`, raw: c.detail ?? undefined, action: 'check' }
  }
  if (t.overdue && t.last) return { tone: 'warn', line: `No backup for ${since(t.last.time)}.`, action: 'run' }
  if (!t.last) {
    return { tone: 'idle', line: t.next ? `No backup yet; the first starts ${when(t.next)}.` : 'No backup yet.', action: 'run' }
  }
  const parts = [`Backed up ${relative(t.last.time)}`, t.next ? `next ${when(t.next)}` : null, bytes(t.last.bytes)]
  return { tone: 'ok', line: parts.filter(Boolean).join(' · '), action: 'run' }
}

/** One target: a dot and its name, one line on how it stands, the action that fits, the rest in a menu. */
function TargetCard({ t, data, apply, onChange }: { t: BackupTargetView; data: BackupView; apply: Apply; onChange: () => void }) {
  const [dialog, setDialog] = useState<Dialog | null>(null)
  const [sending, setSending] = useState(false)
  // What a press was told, for as long as the target stands where it stood then.
  const [said, setSaid] = useState<{ at: string; text: string } | null>(null)
  const name = targetName(t, data)
  // In a sentence: "the disk", "pCloud".
  const called = t.kind === 'folder' ? 'the disk' : name
  const base = `/api/backup/targets/${t.id}`
  const s = standing(t)
  const working = sending || t.running || t.checking
  const at = `${t.lastAttempt}|${t.running}|${t.checking}|${t.enabled}`
  const error = said && said.at === at ? said.text : null

  async function act(path: string, body: object = {}) {
    setSending(true)
    setSaid(null)
    try {
      await apply('post', path, body)
    } catch (e) {
      setSaid({ at, text: message(e) })
    } finally {
      setSending(false)
    }
  }

  /** For a dialog: sends, and answers null or what went wrong. */
  const send = (method: 'post' | 'del', path: string, body: object = {}) =>
    apply(method, path, body).then(
      () => null,
      (e: unknown) => message(e),
    )

  const turnOn = () => (t.remote ? setDialog('on') : void act(base, { ...t.settings, enabled: true }))
  const buttons: Record<Action, ReactNode> = {
    run: (
      <button type="button" disabled={working} onClick={() => void act(`${base}/run`)}>
        Back up now
      </button>
    ),
    retry: (
      <button type="button" disabled={working} onClick={() => void act(`${base}/run`)}>
        Try again
      </button>
    ),
    remake: (
      <button type="button" disabled={working} onClick={() => setDialog('remake')}>
        Make it again…
      </button>
    ),
    on: (
      <button type="button" disabled={working} onClick={turnOn}>
        Turn on{t.remote ? '…' : ''}
      </button>
    ),
    change: (
      <button type="button" disabled={working} onClick={onChange}>
        Change…
      </button>
    ),
    check: (
      <button type="button" disabled={working} onClick={() => void act(`${base}/check`)}>
        Test again
      </button>
    ),
  }
  const canRun = t.enabled && !t.problem
  const canTest = canRun && !!t.last

  return (
    <section className="surface backup-card" aria-labelledby={`backup-${t.id}`}>
      <div className="backup-card-head">
        <span className={`backup-dot ${s.tone}`} aria-hidden="true" />
        <h2 id={`backup-${t.id}`}>
          {name}
          {t.kind === 'folder' && (
            <code className="backup-folder" title={t.settings.folder}>
              {t.settings.folder}
            </code>
          )}
        </h2>
        {s.action && buttons[s.action]}
        <Menu title={`More for ${name}`} className="ghost icon-only" label={<Icon name="more" size={18} />}>
          {canRun && s.action !== 'run' && s.action !== 'retry' && (
            <button type="button" className="menu-item" disabled={working} onClick={() => void act(`${base}/run`)}>
              Back up now
            </button>
          )}
          {s.action !== 'check' && (
            <button type="button" className="menu-item" disabled={!canTest || working} onClick={() => void act(`${base}/check`)}>
              Test a restore
            </button>
          )}
          {s.action !== 'change' && (
            <button type="button" className="menu-item" disabled={t.running || t.checking} onClick={onChange}>
              Change…
            </button>
          )}
          {t.enabled ? (
            <button type="button" className="menu-item" onClick={() => setDialog('off')}>
              Turn off…
            </button>
          ) : (
            s.action !== 'on' && (
              <button type="button" className="menu-item" onClick={turnOn}>
                Turn on
              </button>
            )
          )}
          <button type="button" className="menu-item danger" onClick={() => setDialog('remove')}>
            Remove…
          </button>
        </Menu>
      </div>
      <div className="backup-card-body">
        <p className={s.tone === 'bad' ? 'backup-line bad' : 'backup-line'}>{s.line}</p>
        {s.more && <div className="muted">{s.more}</div>}
        {t.unencrypted && (
          <p className="muted">
            <span className="warn">Not encrypted:</span> whoever can read {called} can read the vault.
          </p>
        )}
        {error && <ErrorBox error={error} />}
        {s.raw && (
          <details className="backup-raw">
            <summary>{t.kind === 'rclone' ? 'What rclone and restic said' : 'What restic said'}</summary>
            <pre>{s.raw}</pre>
          </details>
        )}
        {s.foot && <p className="muted small">{s.foot}</p>}
        <Details t={t} name={name} />
      </div>
      {dialog === 'off' && (
        <ConfirmDialog
          title={`Turn off ${called}?`}
          confirm="Turn off"
          onConfirm={() => send('post', base, { ...t.settings, enabled: false })}
          onClose={() => setDialog(null)}
        >
          <p>
            Backups stop going there until you turn it on again. The copies there stay.
            {t.running ? ' The backup running now stops.' : ''}
          </p>
          <p>chiro sends a push and notes it in the audit log.</p>
        </ConfirmDialog>
      )}
      {dialog === 'on' && (
        <ConfirmDialog
          title={`Send backups to ${called} again?`}
          confirm="Turn on"
          onConfirm={() => send('post', `${base}?confirm=true`, { ...t.settings, enabled: true })}
          onClose={() => setDialog(null)}
        >
          <p>
            The vault leaves this server again, to <code>{t.target}</code>. chiro sends a push and notes it in the audit log.
          </p>
        </ConfirmDialog>
      )}
      {dialog === 'remove' && (
        <ConfirmDialog
          title={`Remove ${called}?`}
          confirm="Remove"
          danger
          onConfirm={() => send('del', base)}
          onClose={() => setDialog(null)}
        >
          <p>
            Backups stop going there. The copies already there stay; add the target again to use them.
            {t.running ? ' The backup running now stops.' : ''}
          </p>
          {t.enabled && <p>chiro sends a push and notes it in the audit log.</p>}
        </ConfirmDialog>
      )}
      {dialog === 'remake' && (
        <ConfirmDialog
          title="Make a new repository?"
          confirm="Make it"
          onConfirm={() => send('post', `${base}/init`)}
          onClose={() => setDialog(null)}
        >
          <p>
            chiro makes an empty repository at <code>{t.target}</code> and backs up into it at once.
          </p>
          <p>
            {t.kind === 'folder'
              ? 'Only if the disk is mounted: otherwise the copy lands on whatever the folder points at now.'
              : 'The old snapshots are not in it.'}
          </p>
        </ConfirmDialog>
      )}
    </section>
  )
}

/** What is known of a target beyond its line, folded: where, its snapshots, the checks, encryption. */
function Details({ t, name }: { t: BackupTargetView; name: string }) {
  const r = t.restore
  const c = t.check
  return (
    <details className="backup-details">
      <summary>Details</summary>
      <dl className="facts">
        <dt>Where</dt>
        <dd>
          <code>{t.target}</code>
        </dd>
        {t.last && (
          <>
            <dt>Last backup</dt>
            <dd>
              <span title={formatDate(t.last.time)}>{relative(t.last.time)}</span>: {bytes(t.last.bytes)} in{' '}
              {count(t.last.files, 'file')}, {bytes(t.last.added)} new
            </dd>
          </>
        )}
        {t.snapshots != null && (
          <>
            <dt>Snapshots</dt>
            <dd>{t.snapshots}</dd>
          </>
        )}
        {(r || t.nextRestore) && (
          <>
            <dt>Test restore</dt>
            <dd>
              {r && (
                <span title={formatDate(r.time)}>
                  {relative(r.time)}:{' '}
                  {r.passed ? `all ${count(r.documents, 'document')} came back` : r.error ? 'could not be made' : 'found problems'}
                </span>
              )}
              {r && t.nextRestore && ' · '}
              {t.nextRestore && `next ${when(t.nextRestore)}`}
              {r && r.unsettled > 0 && (
                <span className="muted"> · {count(r.unsettled, 'document')} differ from their notes file in the vault itself</span>
              )}
            </dd>
          </>
        )}
        {(c || t.nextCheck) && (
          <>
            <dt>restic’s check</dt>
            <dd>
              {c && (
                <span title={formatDate(c.time)}>
                  {relative(c.time)}: {!c.passed ? 'errors' : c.detail ? 'could not look' : `in order, ${c.subset} of the data read`}
                </span>
              )}
              {c && t.nextCheck && ' · '}
              {t.nextCheck && `next ${when(t.nextCheck)}`}
            </dd>
          </>
        )}
        {t.remote && (
          <>
            <dt>Encryption</dt>
            <dd>{t.unencrypted ? <span className="warn">off: whoever can read {name} can read the vault</span> : 'on'}</dd>
          </>
        )}
        {t.cleanup && (
          <>
            <dt>Clean-up</dt>
            <dd>
              failed {relative(t.cleanup.time)}: {t.cleanup.words}
            </dd>
          </>
        )}
      </dl>
    </details>
  )
}

/** The rhythm and what is left out, once for every target: a few lines, and a form behind Change. */
function Shared({ data, apply, reload }: { data: BackupView; apply: Apply; reload: () => Promise<void> }) {
  const [editing, setEditing] = useState(false)
  const [said, setSaid] = useState<string | null>(null)
  const password = data.password
  const s = data.schedule
  const ex = data.excludes
  const zone = Intl.DateTimeFormat().resolvedOptions().timeZone
  const left = [
    'chiro’s cache',
    ex && ex.folders.length > 0 ? count(ex.folders.length, 'folder') : null,
    ex && ex.patterns.length > 0 ? count(ex.patterns.length, 'pattern') : null,
  ].filter(Boolean)

  return (
    <section className="panel backup-shared" aria-labelledby="backup-shared-title">
      <div className="section-head">
        <h2 id="backup-shared-title">For every target</h2>
        {!editing && (
          <button type="button" className="ghost" onClick={() => setEditing(true)}>
            Change
          </button>
        )}
      </div>
      {editing ? (
        <ScheduleForm data={data} apply={apply} onDone={() => setEditing(false)} />
      ) : (
        <dl className="facts backup-shared-facts">
          <dt>When</dt>
          <dd>
            Daily at {s.times.join(' and ')}
            {data.zone !== zone && <span className="muted"> ({data.zone})</span>}
          </dd>
          <dt>Keep</dt>
          <dd>{keepText(s)}</dd>
          <dt>Checks</dt>
          <dd>
            {s.restoreDays > 0 ? `Test restore ${every(s.restoreDays)}` : 'No test restores'},{' '}
            {s.checkDays > 0 ? `restic’s check ${every(s.checkDays)}` : 'no repository check'}
          </dd>
          <dt>Left out</dt>
          <dd>
            <details className="backup-left-out">
              <summary>
                {left.join(', ')}
                {ex && ex.documents > 0 ? ` (${count(ex.documents, 'document')})` : ''}
              </summary>
              <ul>
                <li>
                  <code>.chiro/</code> <span className="muted">chiro’s cache; it rebuilds it</span>
                </li>
                {ex?.folders.map((f) => (
                  <li key={f}>
                    {f} <span className="muted">its folder note says backup: exclude</span>
                  </li>
                ))}
                {ex?.patterns.map((p) => (
                  <li key={p}>
                    <code>{p}</code> <span className="muted">from backup.ignore</span>
                  </li>
                ))}
              </ul>
              <p className="muted small">
                To leave out more, give a folder note <code>backup: exclude</code>, or write patterns into{' '}
                <code>00-09 System/01 Chiro/backup.ignore</code>.
              </p>
            </details>
          </dd>
        </dl>
      )}
      {password && (
        <div className="backup-password">
          <KeyField
            secret={password.secret ?? { name: password.name }}
            store={data.store}
            label="The backups’ password"
            help="It encrypts every repository chiro makes. Keep a copy offline: no backup can be restored without it."
            note="Keep a copy offline: no backup can be restored without it."
            warning={sentence(PASSWORD_WARNING)}
            onChanged={(text) => {
              setSaid(text)
              reload().catch((e: unknown) => setSaid(`${text} ${message(e)}.`))
            }}
          />
          {!password.secret?.source && <StoreNotice store={data.store} />}
          {said && (
            <p className="muted small" role="status">
              {said}
            </p>
          )}
        </div>
      )}
    </section>
  )
}

type Keep = 'standard' | 'all' | 'custom'

function keepOf(s: BackupSchedule): Keep {
  if (s.keepDaily == null && s.keepWeekly == null && s.keepMonthly == null && s.keepYearly == null) return 'all'
  const standard =
    s.keepDaily === STANDARD_KEEP.keepDaily &&
    s.keepWeekly === STANDARD_KEEP.keepWeekly &&
    s.keepMonthly === STANDARD_KEEP.keepMonthly &&
    s.keepYearly === STANDARD_KEEP.keepYearly
  return standard ? 'standard' : 'custom'
}

/** The shared rhythm: when, how long, how often checked. */
function ScheduleForm({ data, apply, onDone }: { data: BackupView; apply: Apply; onDone: () => void }) {
  const [s, setS] = useState<BackupSchedule>(data.schedule)
  const [times, setTimes] = useState(data.schedule.times.join(', '))
  const [keep, setKeep] = useState<Keep>(keepOf(data.schedule))
  const [saving, setSaving] = useState(false)
  const [said, setSaid] = useState<string | null>(null)
  const toCount = (text: string) => (text.trim() === '' ? 0 : Math.max(0, Math.floor(Number(text))))

  function pickKeep(next: Keep) {
    setKeep(next)
    if (next === 'standard') setS({ ...s, ...STANDARD_KEEP })
    if (next === 'all') setS({ ...s, keepDaily: null, keepWeekly: null, keepMonthly: null, keepYearly: null })
    if (next === 'custom' && keep === 'all') setS({ ...s, ...STANDARD_KEEP })
  }

  async function save() {
    setSaving(true)
    setSaid(null)
    try {
      await apply('post', '/api/backup/schedule', { ...s, times: times.split(',').map((t) => t.trim()) })
      onDone()
    } catch (e) {
      setSaid(message(e))
      setSaving(false)
    }
  }

  return (
    <div className="surface backup-form">
      <div className="settings-fields">
        <div className="setting-field">
          <label htmlFor="backup-times">Each day at</label>
          <input id="backup-times" value={times} placeholder="03:00" onChange={(e) => setTimes(e.target.value)} />
          <p className="setting-help">Several with commas, in {data.zone}.</p>
        </div>
        <div className="setting-field">
          <label htmlFor="backup-keep">Keep</label>
          <select id="backup-keep" value={keep} onChange={(e) => pickKeep(e.target.value as Keep)}>
            <option value="standard">{keepText({ ...s, ...STANDARD_KEEP })}</option>
            <option value="all">Every snapshot</option>
            <option value="custom">Other counts</option>
          </select>
          <p className="setting-help">A document you delete stays in the backups that long.</p>
        </div>
        {keep === 'custom' && (
          <div className="setting-field">
            <span className="setting-label">Snapshots to keep</span>
            <div className="backup-keep">
              {(
                [
                  ['keepDaily', 'daily'],
                  ['keepWeekly', 'weekly'],
                  ['keepMonthly', 'monthly'],
                  ['keepYearly', 'yearly'],
                ] as const
              ).map(([key, label]) => (
                <label key={key}>
                  <input
                    type="number"
                    min={0}
                    value={s[key] ?? 0}
                    onChange={(e) => setS({ ...s, [key]: toCount(e.target.value) })}
                  />
                  {label}
                </label>
              ))}
            </div>
          </div>
        )}
        <div className="setting-field">
          <label htmlFor="backup-restore-days">Test restore every</label>
          <input
            id="backup-restore-days"
            type="number"
            min={0}
            value={s.restoreDays}
            onChange={(e) => setS({ ...s, restoreDays: toCount(e.target.value) })}
          />
          <p className="setting-help">days; each document compared with its notes file. 0: never.</p>
        </div>
        <div className="setting-field">
          <label htmlFor="backup-check-days">restic’s check every</label>
          <input
            id="backup-check-days"
            type="number"
            min={0}
            value={s.checkDays}
            onChange={(e) => setS({ ...s, checkDays: toCount(e.target.value) })}
          />
          <p className="setting-help">days; a twelfth of the data read each time. 0: never.</p>
        </div>
      </div>
      {said && <ErrorBox error={said} />}
      <ActionBar>
        <button type="button" disabled={saving} onClick={onDone}>
          Cancel
        </button>
        <button type="button" className="primary" disabled={saving} onClick={() => void save()}>
          Save
        </button>
      </ActionBar>
    </div>
  )
}
