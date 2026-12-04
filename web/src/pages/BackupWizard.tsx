import { useState, type ReactNode } from 'react'
import { api, message } from '../api.ts'
import { SERVICES, remotesOf, sentence, service as serviceById, targetName, when, type Service, type ServiceId } from '../backup.ts'
import {
  PASSWORD_WARNING,
  blocks,
  freeRemotes,
  labelOf,
  placeName,
  prefix,
  remoteOf,
  rowsOf,
  stepsOf,
  type Draft,
  type Row,
  type Step,
} from '../backupDraft.ts'
import { bytes, count } from '../format.ts'
import { KeyField, StoreNotice } from '../keys.tsx'
import type { BackupTarget, BackupView, Done, StoreView, TargetKind } from '../types.ts'
import { ActionBar, Copy, ErrorBox, HelpRail, Loading, Notice, Tile, Wizard } from '../ui.tsx'
import type { Apply } from './Backups.tsx'

const STEP_NAMES: Record<Step, string> = { where: 'Where', access: 'Access', folder: 'Folder', confirm: 'Confirm', setup: 'Setting up' }

function stepName(step: Step, kind: TargetKind): string {
  if (step === 'folder' && kind === 'rest') return 'Address'
  if (step === 'folder' && kind === 's3') return 'Bucket'
  return STEP_NAMES[step]
}

/** What every step's frame shares: the title, the × and the steps. */
type Frame = { title: string; onClose: () => void; steps: string[]; current: number }

/**
 * Adding a backup target, or changing one: where, the variables it needs, the
 * folder, one confirmation for a target off this server, then its first backup. chiro makes the
 * repository. Each step stands in the wizard's frame, with what it needs in the rail beside it.
 */
export function BackupWizard({
  data,
  draft: d,
  apply,
  reload,
  onDraft,
}: {
  data: BackupView
  draft: Draft
  apply: Apply
  reload: () => Promise<void>
  /** The next draft, or null to close the wizard. */
  onDraft: (draft: Draft | null) => void
}) {
  const set = (patch: Partial<Draft>) => onDraft({ ...d, ...patch })
  const close = () => onDraft(null)
  const svc = serviceById(d.service)
  const changing = d.changing ? data.targets.find((t) => t.id === d.changing) : undefined

  if (d.step === 'setup') return <Setup data={data} draft={d} apply={apply} onClose={close} />

  const steps = stepsOf(d)
  const index = steps.indexOf(d.step)
  const back = index > 0 ? () => set({ step: steps[index - 1] }) : undefined
  const next = (patch: Partial<Draft> = {}) => set({ ...patch, step: steps[index + 1] })
  const frame: Frame = {
    title: changing ? `Change ${targetName(changing, data)}` : 'Add a backup target',
    onClose: close,
    steps: steps.map((s) => stepName(s, d.target.kind)),
    current: index,
  }

  if (d.step === 'where' || !svc) {
    return <Where frame={frame} data={data} draft={d} onPick={(patch) => set({ ...patch, step: stepsOf({ ...d, ...patch })[1] })} />
  }
  if (d.step === 'access') return <Access frame={frame} data={data} draft={d} svc={svc} set={set} reload={reload} back={back} next={next} />
  if (d.step === 'folder') return <Folder frame={frame} data={data} draft={d} svc={svc} set={set} apply={apply} back={back} onClose={close} />
  return <Confirm frame={frame} data={data} draft={d} svc={svc} set={set} apply={apply} back={back} onClose={close} />
}

/** Back on the left, or Cancel on the first step; the way on at the right. Sticky, so it stays in reach. */
function StepActions({ frame, back, children }: { frame: Frame; back?: () => void; children: ReactNode }) {
  return (
    <ActionBar
      sticky
      start={
        <button type="button" onClick={back ?? frame.onClose}>
          {back ? 'Back' : 'Cancel'}
        </button>
      }
    >
      {children}
    </ActionBar>
  )
}

const GROUPS: [Service['group'], string][] = [
  ['server', 'On this server'],
  ['cloud', 'Cloud storage'],
  ['other', 'Your own server, or anything else'],
]

/** Why a service cannot take another target; null when it can. */
function takenWhy(svc: Service, data: BackupView): string | null {
  const kind = data.kinds.find((k) => k.kind === svc.kind)
  if (!kind || kind.unavailable) return 'Not available'
  if (svc.kind === 's3' || svc.kind === 'rest') return kind.taken ? 'Has a target: chiro holds one account' : null
  if (svc.rclone) {
    const all = remotesOf(data).filter((r) => r.type === svc.rclone?.type)
    return all.length > 0 && all.every((r) => r.taken) ? 'Has a target already' : null
  }
  return null
}

/** What chiro sees of a service already, as the tile's line; null for the service's own line. */
function seen(svc: Service, data: BackupView): string | null {
  if (svc.kind === 'folder') return data.places.length > 0 ? `${data.places.map((p) => p.path).join(', ')} mounted` : null
  if (svc.kind === 'rclone') {
    const free = freeRemotes(svc, data)
    return free.length > 0 ? `Set up: ${free.map((r) => r.name).join(', ')}` : null
  }
  const kind = data.kinds.find((k) => k.kind === svc.kind)
  return kind && kind.variables.length > 0 && kind.variables.every((v) => v.state === 'set') ? 'Access is set' : null
}

/** In a container, a disk target needs a disk mounted into it; outside one, any folder on a disk works. */
function noDisk(data: BackupView): boolean {
  return !!data.container && data.places.length === 0
}

/** A new target's fields for [svc]: a folder on the first disk, a remote chiro sees, the usual folder. */
function startOf(svc: Service, data: BackupView): Pick<Draft, 'target' | 'define'> {
  switch (svc.kind) {
    case 'folder':
      return { target: { kind: 'folder', folder: data.places[0] ? `${data.places[0].path}/chiro` : '' } }
    case 'rclone': {
      const remote = freeRemotes(svc, data)[0]?.name ?? svc.rclone?.remote ?? ''
      return { target: { kind: 'rclone', remote, path: 'Backups/chiro' }, define: svc.rclone ? undefined : { name: '', type: '' } }
    }
    case 's3':
      return { target: { kind: 's3', endpoint: '', bucket: '', path: '', region: '' } }
    default:
      return { target: { kind: svc.kind, url: '' } }
  }
}

const MOUNT_HELP =
  'chiro sees no disk of its own: a container sees only what is mounted into it. Add a line under volumes in compose.override.yaml, run docker compose up -d, and it shows here.'

function Where({ frame, data, draft, onPick }: { frame: Frame; data: BackupView; draft: Draft; onPick: (patch: Partial<Draft>) => void }) {
  const [mountHelp, setMountHelp] = useState(false)
  const picked = draft.service
  // A pick goes on at once; coming back, the pick shows pressed and Continue keeps it.
  const go = (id: ServiceId | undefined) => {
    const svc = serviceById(id)
    if (svc) onPick(id === picked ? {} : { service: svc.id, ...startOf(svc, data) })
  }
  return (
    <Wizard
      {...frame}
      rail={<Needs data={data} draft={draft} />}
      actions={
        <StepActions frame={frame}>
          <button type="button" className="primary" disabled={!picked} onClick={() => go(picked)}>
            Continue
          </button>
        </StepActions>
      }
    >
      <h2>Where should the copies go?</h2>
      {GROUPS.map(([group, label]) => (
        <div key={group} className="tile-group" role="group" aria-labelledby={`backup-group-${group}`}>
          <h3 id={`backup-group-${group}`} className="tile-group-name">
            {label}
          </h3>
          <div className="tiles">
            {SERVICES.filter((s) => s.group === group).map((s) => {
              if (s.kind === 'folder' && noDisk(data)) {
                return (
                  <Tile
                    key={s.id}
                    icon={s.icon}
                    name={s.name}
                    unavailable
                    line={
                      <>
                        No disk mounted ·{' '}
                        <button type="button" className="link" aria-expanded={mountHelp} onClick={() => setMountHelp(!mountHelp)}>
                          How to mount one
                        </button>
                      </>
                    }
                  />
                )
              }
              const why = takenWhy(s, data)
              if (why) return <Tile key={s.id} icon={s.icon} name={s.name} line={why} unavailable />
              return <Tile key={s.id} icon={s.icon} name={s.name} line={seen(s, data) ?? s.text} pressed={picked === s.id} onClick={() => go(s.id)} />
            })}
          </div>
          {group === 'server' && mountHelp && <Notice>{MOUNT_HELP}</Notice>}
        </div>
      ))}
    </Wizard>
  )
}

function Access({
  frame,
  data,
  draft: d,
  svc,
  set,
  reload,
  back,
  next,
}: {
  frame: Frame
  data: BackupView
  draft: Draft
  svc: Service
  set: (patch: Partial<Draft>) => void
  reload: () => Promise<void>
  back?: () => void
  next: (patch?: Partial<Draft>) => void
}) {
  const [checking, setChecking] = useState(false)
  const [checked, setChecked] = useState<string | null>(null)
  const own = data.targets.find((t) => t.id === d.changing)?.settings.remote
  const rclone = d.target.kind === 'rclone'
  const free = rclone ? freeRemotes(svc, data, own) : []
  // A remote the environment now defines under another name than the one suggested: the only one of its type.
  const remote = rclone ? (remoteOf(d, data) ?? (svc.rclone && free.length === 1 ? free[0] : undefined)) : undefined
  const defining = rclone && !remote
  const draft = remote ? { ...d, target: { ...d.target, remote: remote.name } } : d
  const rows = rowsOf(draft, data)
  const missing = rows.filter((r) => r.state !== 'set')
  const ready = rows.length > 0 && !rows.some(blocks) && (!rclone || !!remote)
  const type = remote?.type ?? svc.rclone?.type ?? d.define?.type ?? ''
  const snippet = missing.map((r) => (r.need === 'optional' ? `# ${r.name}=${r.value}` : `${r.name}=${r.value}`)).join('\n')
  const where = placeName(svc, draft)
  // chiro keeps keys and passwords set here: each is a field, and nothing waits for a restart.
  const keeps = data.store?.state === 'ready'
  const named = (draft.target.remote ?? '').trim()
  const fields = rows.filter((r) => r.need !== 'each' && !(defining && r.name.endsWith('_TYPE')))
  const unknown = defining && rows.some((r) => r.need === 'each')

  async function check() {
    setChecking(true)
    setChecked(null)
    try {
      await reload()
      setChecked('Checked just now.')
    } catch (e) {
      setChecked(`${message(e)}: chiro may still be restarting.`)
    } finally {
      setChecking(false)
    }
  }

  /** What chiro said of a change, and the page as it stands after it. */
  async function changed(said: string) {
    setChecked(said)
    try {
      await reload()
    } catch (e) {
      setChecked(`${said} ${message(e)}.`)
    }
  }

  /** Defines the remote being set up, by its type, before its first option: rclone knows a remote by its type. */
  async function define() {
    if (!named || !type) throw new Error('Give the remote a name and its rclone type first')
    await api.post<Done>(`/api/keys/${encodeURIComponent(`${prefix(named)}TYPE`)}`, { value: type })
  }

  const lines = snippet && (
    <div className="surface backup-snippet">
      <div className="backup-snippet-head">
        <span className="muted small">
          For <code>.env</code> beside <code>compose.yaml</code>
        </span>
        <Copy text={snippet + '\n'} />
      </div>
      <pre>{snippet}</pre>
      {!rclone && <p className="muted small">Each can also be NAME_FILE, the path of a file that holds it.</p>}
    </div>
  )

  const howRemote = defining && !svc.rclone && (
    <>
      <li>
        On a computer with rclone, make the remote: <code>rclone config</code>.
      </li>
      <li>
        <code>rclone config show {named || '<name>'}</code> prints its options
        {type ? (
          <>
            ;{' '}
            <a href={`https://rclone.org/${encodeURIComponent(type)}/`} target="_blank" rel="noreferrer">
              rclone’s page for {type}
            </a>{' '}
            says what each means
          </>
        ) : null}
        .
      </li>
    </>
  )

  const howToken = defining && svc.rclone && (
    <li>
      On a computer with a browser, run <code>rclone authorize "{svc.rclone.type}"</code>: it opens {svc.name}’s sign-in and
      prints a token.
    </li>
  )

  return (
    <Wizard
      {...frame}
      rail={<Needs data={data} draft={draft} svc={svc} rows={rows} />}
      actions={
        <StepActions frame={frame} back={back}>
          {!keeps && (
            <button type="button" disabled={checking} onClick={() => void check()}>
              {checking ? 'Checking…' : 'Check again'}
            </button>
          )}
          <button type="button" className="primary" disabled={!ready} onClick={() => next({ target: draft.target })}>
            Continue
          </button>
        </StepActions>
      }
    >
      <h2>{defining ? (svc.rclone ? `Connect chiro to ${svc.name}` : 'Define the service for rclone') : `chiro needs access to ${where}`}</h2>

      {rclone && (svc.rclone ? free.length > 1 : free.length > 0) && (
        <div className="tile-group" role="group" aria-labelledby="backup-remote">
          <h3 id="backup-remote" className="tile-group-name">
            Which remote?
          </h3>
          <div className="tiles">
            {free.map((r) => (
              <Tile key={r.name} name={r.name} line={r.type} pressed={remote?.name === r.name} onClick={() => set({ target: { ...d.target, remote: r.name } })} />
            ))}
            {!svc.rclone && (
              <Tile name="Another one" line="Define it" pressed={!remote} onClick={() => set({ target: { ...d.target, remote: d.define?.name ?? '' } })} />
            )}
          </div>
        </div>
      )}

      {defining && !svc.rclone && (
        <div className="settings-fields">
          <div className="setting-field">
            <label htmlFor="backup-define-name">A name for it</label>
            <input
              id="backup-define-name"
              value={d.define?.name ?? ''}
              placeholder="nextcloud"
              spellCheck={false}
              onChange={(e) => {
                const name = e.target.value.replace(/[^A-Za-z0-9_]/g, '').toLowerCase()
                set({ define: { name, type: d.define?.type ?? '' }, target: { ...d.target, remote: name } })
              }}
            />
          </div>
          <div className="setting-field">
            <label htmlFor="backup-define-type">rclone type</label>
            <input
              id="backup-define-type"
              value={d.define?.type ?? ''}
              placeholder="webdav"
              spellCheck={false}
              onChange={(e) => set({ define: { name: d.define?.name ?? '', type: e.target.value.trim().toLowerCase() } })}
            />
          </div>
        </div>
      )}

      {keeps ? (
        <>
          {missing.length === 0 && ready && <Notice kind="ok">chiro has access to {where}.</Notice>}
          {defining && (
            <ol className="how-steps">
              {howRemote}
              {howToken}
              <li>
                {svc.rclone
                  ? 'Paste it below: chiro defines the remote with it.'
                  : 'Set each option below, its name as rclone prints it. Passwords stay as rclone obscured them.'}
              </li>
            </ol>
          )}
          {(named || !rclone) && fields.length > 0 && (
            <ul className="key-fields" aria-label="What chiro needs">
              {fields.map((r) => (
                <li key={r.name}>
                  <AccessField
                    r={r}
                    store={data.store}
                    remote={rclone ? named : undefined}
                    // The remote's own options define it first; the backups' password is no part of it.
                    before={defining && r.name.startsWith(prefix(named)) ? define : undefined}
                    onChanged={(said) => void changed(said)}
                  />
                </li>
              ))}
              {(unknown || (remote && !svc.rclone)) && (
                <li>
                  <MoreOption remote={named} store={data.store} before={defining ? define : undefined} onChanged={(said) => void changed(said)} />
                </li>
              )}
            </ul>
          )}
        </>
      ) : missing.length === 0 && ready ? (
        <Notice kind="ok">chiro has access to {where}.</Notice>
      ) : (
        <>
          <StoreNotice store={data.store} />
          <ol className="how-steps">
            {howRemote}
            {howToken}
            {lines && (
              <li>
                <div className="how-lines">
                  {defining && !svc.rclone
                    ? 'Write each option as a line, its name in capitals, and restart chiro. Passwords stay as rclone obscured them.'
                    : 'Add these lines to chiro’s environment, then restart chiro.'}
                  {lines}
                </div>
              </li>
            )}
            <li>Check again: chiro reads its environment anew.</li>
          </ol>
        </>
      )}

      {checked && (
        <p className="muted small" role="status">
          {checked}
        </p>
      )}
    </Wizard>
  )
}

/** A variable of the access step as a field: set, replaced or cleared here, never shown. */
function AccessField({
  r,
  store,
  remote,
  before,
  onChanged,
}: {
  r: Row
  store?: StoreView | null
  remote?: string
  before?: () => Promise<void>
  onChanged: (said: string) => void
}) {
  const password = r.name === 'CHIRO_BACKUP_PASSWORD'
  return (
    <KeyField
      secret={r.secret ?? { name: r.name }}
      store={store}
      label={labelOf(r.name, remote)}
      name
      plain={r.plain}
      shown={r.shown}
      help={r.problem ? undefined : r.help ? sentence(r.help) : undefined}
      note={password ? 'Keep a copy offline: no backup can be restored without it.' : undefined}
      warning={password ? sentence(PASSWORD_WARNING) : undefined}
      before={before}
      onChanged={onChanged}
    />
  )
}

/** Another option of an rclone remote, by the name rclone gives it: `url` is `RCLONE_CONFIG_<NAME>_URL`. */
function MoreOption({
  remote,
  store,
  before,
  onChanged,
}: {
  remote: string
  store?: StoreView | null
  before?: () => Promise<void>
  onChanged: (said: string) => void
}) {
  const [option, setOption] = useState('')
  const name = `${prefix(remote)}${option}`
  return (
    <div className="key-field">
      <div className="setting-field">
        <label htmlFor="backup-more-option">{before ? 'An option' : 'Another option'}</label>
        <input
          id="backup-more-option"
          value={option}
          placeholder="url"
          spellCheck={false}
          autoCapitalize="off"
          onChange={(e) => setOption(e.target.value.toUpperCase().replace(/[^A-Z0-9_]/g, ''))}
        />
      </div>
      {option && (
        <KeyField
          key={name}
          secret={{ name }}
          store={store}
          label={labelOf(name, remote)}
          name
          plain={!/PASS|TOKEN|SECRET|KEY/.test(option)}
          before={before}
          onChanged={(said) => {
            setOption('')
            onChanged(said)
          }}
        />
      )}
    </div>
  )
}

/** One of the variables a target needs, with its state; its help while it is not set. */
function VarLine({ r }: { r: Row }) {
  const [mark, tone, word] =
    r.state === 'set'
      ? ['✓', 'ok', 'is set']
      : r.state === 'problem'
        ? ['✕', 'bad', 'cannot be used']
        : r.need === 'required'
          ? ['✕', 'bad', 'is missing']
          : r.need === 'recommended'
            ? ['!', 'warn', 'recommended']
            : r.need === 'each'
              ? ['○', 'faint', 'one line for each option']
              : ['○', 'faint', 'optional']
  return (
    <Need mark={mark} tone={tone} help={r.problem ? sentence(r.problem) : r.state !== 'set' && r.help ? sentence(r.help) : undefined}>
      <code>{r.name}</code> <span className={tone === 'ok' || tone === 'faint' ? 'muted' : `need-word ${tone}`}>{word}</span>
    </Need>
  )
}

/** A line of the rail: its mark (the words say it too), the line, and help under it. */
function Need({ mark, tone, help, children }: { mark: string; tone: string; help?: string; children: ReactNode }) {
  return (
    <li>
      <span className={`need-mark ${tone}`} aria-hidden="true">
        {mark}
      </span>
      <span>{children}</span>
      {help && <span className="muted">{help}</span>}
    </li>
  )
}

/**
 * "What you need": access to the place (its variables on the access step), whether the
 * copies are encrypted, and the room the first backup takes. The steps keep to what to do.
 */
function Needs({ data, draft: d, svc, rows }: { data: BackupView; draft: Draft; svc?: Service; rows?: Row[] }) {
  const remote = !svc || svc.kind !== 'folder'
  const encrypted = data.password?.state === 'set'
  const folder = d.target.kind === 'folder' ? (d.target.folder ?? '') : ''
  const place = svc?.kind === 'folder' ? data.places.find((p) => folder === p.path || folder.startsWith(`${p.path}/`)) : undefined
  const size = data.vaultBytes
  return (
    <HelpRail title="What you need">
      <ul className="needs">
        {rows ? rows.map((r) => <VarLine key={r.name} r={r} />) : <AccessNeed data={data} draft={d} svc={svc} />}
        {!rows?.some((r) => r.name === 'CHIRO_BACKUP_PASSWORD') &&
          (encrypted ? (
            <Need mark="✓" tone="ok">
              The copies are encrypted with the backups’ password.
            </Need>
          ) : remote ? (
            <Need mark="!" tone="warn">
              The backups’ password is not set: {svc ? 'the copies' : 'copies that leave this server'} would not be encrypted.
            </Need>
          ) : (
            // Every step says it, the disk's too: a disk can be carried away.
            <Need mark="·" tone="faint">
              Not encrypted, as the backups’ password is not set: whoever has the disk can read the copies.
            </Need>
          ))}
        {size != null &&
          (place ? (
            <Need mark={place.free > size ? '✓' : '✕'} tone={place.free > size ? 'ok' : 'bad'}>
              About {bytes(size)} for the first backup; {bytes(place.free)} free on <code>{place.path}</code>.
            </Need>
          ) : (
            <Need mark="○" tone="faint">
              About {bytes(size)} for the first backup, the whole vault; later ones add what changed.
            </Need>
          ))}
      </ul>
      {rows &&
        (data.store?.state === 'ready' ? (
          <p className="muted">
            What you set here, chiro keeps encrypted with its master key and never shows again. A variable in its
            environment, <code>.env</code> beside <code>compose.yaml</code>, comes first.
          </p>
        ) : (
          <p className="muted">
            chiro reads these from its environment, <code>.env</code> beside <code>compose.yaml</code>, until it has its
            master key.
          </p>
        ))}
    </HelpRail>
  )
}

/** Access in one line, on the steps that do not list the variables. */
function AccessNeed({ data, draft: d, svc }: { data: BackupView; draft: Draft; svc?: Service }) {
  if (!svc) {
    return (
      <Need mark="○" tone="faint">
        Access to the place: once you pick one, chiro shows what it needs.
      </Need>
    )
  }
  if (svc.kind === 'folder') {
    if (data.places.length > 0) {
      return (
        <Need mark="✓" tone="ok">
          {data.places.length === 1 ? 'A disk is' : `${data.places.length} disks are`} mounted into chiro.
        </Need>
      )
    }
    return noDisk(data) ? (
      <Need mark="✕" tone="bad" help={MOUNT_HELP}>
        No disk is mounted into chiro.
      </Need>
    ) : (
      <Need mark="○" tone="faint">
        A folder on another disk than the vault’s.
      </Need>
    )
  }
  const rows = rowsOf(d, data)
  const where = placeName(svc, d)
  return rows.length > 0 && !rows.some(blocks) ? (
    <Need mark="✓" tone="ok">
      chiro has access to {where}.
    </Need>
  ) : (
    <Need mark="○" tone="faint">
      Access to {where}: the next step lists what chiro needs.
    </Need>
  )
}

/** Whether the change moves the target to another repository: a new one to make, a first backup to watch. */
function moves(before: BackupTarget, after: BackupTarget): boolean {
  const keys: (keyof BackupTarget)[] = ['folder', 'url', 'endpoint', 'bucket', 'path', 'remote']
  return keys.some((k) => (before[k] ?? '').toString().trim() !== (after[k] ?? '').toString().trim())
}

/** Saves the draft's target: added or changed, or the address the server wants confirmed. */
async function save(
  d: Draft,
  data: BackupView,
  apply: Apply,
  confirm: boolean,
): Promise<{ done: Partial<Draft> | 'close' } | { confirm: string } | { error: string }> {
  const changing = data.targets.find((t) => t.id === d.changing)
  const body = { ...d.target, enabled: changing?.enabled ?? true }
  const path = `${changing ? `/api/backup/targets/${changing.id}` : '/api/backup/targets'}${confirm ? '?confirm=true' : ''}`
  const before = new Set(data.targets.map((t) => t.id))
  try {
    const view = await apply('post', path, body)
    if (changing) return { done: moves(changing.settings, d.target) && body.enabled ? { step: 'setup', added: changing.id } : 'close' }
    const added = view.targets.find((t) => !before.has(t.id))
    return { done: { step: 'setup', added: added?.id } }
  } catch (e) {
    const said = message(e)
    const asked = /^backups would go to (.*), off this server; confirm it$/.exec(said)
    return asked ? { confirm: asked[1] } : { error: said }
  }
}

function Folder({
  frame,
  data,
  draft: d,
  svc,
  set,
  apply,
  back,
  onClose,
}: {
  frame: Frame
  data: BackupView
  draft: Draft
  svc: Service
  set: (patch: Partial<Draft>) => void
  apply: Apply
  back?: () => void
  onClose: () => void
}) {
  const [saving, setSaving] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const t = d.target
  const field = (patch: Partial<BackupTarget>) => {
    setError(null)
    set({ target: { ...t, ...patch } })
  }
  const filled =
    t.kind === 'folder' ? !!t.folder?.trim() : t.kind === 'rest' ? !!t.url?.trim() : t.kind === 's3' ? !!t.bucket?.trim() : !!t.path?.trim()
  const last = t.kind === 'folder'

  async function go() {
    setSaving(true)
    setError(null)
    const answer = await save(d, data, apply, false)
    setSaving(false)
    if ('error' in answer) setError(answer.error)
    else if ('confirm' in answer) set({ step: 'confirm', confirming: answer.confirm })
    else if (answer.done === 'close') onClose()
    else set(answer.done)
  }

  return (
    <Wizard
      {...frame}
      rail={<Needs data={data} draft={d} svc={svc} />}
      actions={
        <StepActions frame={frame} back={back}>
          <button type="button" className="primary" disabled={saving || !filled} onClick={() => void go()}>
            {saving ? 'Checking…' : last ? (d.changing ? 'Save' : 'Start backups') : 'Continue'}
          </button>
        </StepActions>
      }
    >
      <h2>{t.kind === 'folder' ? 'Which disk?' : t.kind === 'rclone' ? `Which folder in ${svc.rclone ? svc.name : t.remote}?` : t.kind === 'rest' ? 'Which server?' : 'Which bucket?'}</h2>
      {t.kind === 'folder' && <DiskPicker data={data} folder={t.folder ?? ''} onFolder={(folder) => field({ folder })} />}
      <div className="settings-fields">
        {t.kind === 'folder' && (
          <TextField id="folder" label="Folder" value={t.folder} placeholder="/backup/chiro" onChange={(folder) => field({ folder })}>
            A full path on a mounted disk; chiro makes the folder.
          </TextField>
        )}
        {t.kind === 'rclone' && (
          <TextField id="path" label="Folder" value={t.path} placeholder="Backups/chiro" onChange={(path) => field({ path })}>
            chiro makes it, with a restic repository inside. Pick an empty folder, or one with chiro’s repository in it.
          </TextField>
        )}
        {t.kind === 'rest' && (
          <TextField id="url" label="Address" value={t.url} placeholder="https://backup.example:8000/chiro" onChange={(url) => field({ url })}>
            The rest-server’s URL with the repository’s path, without an account.
          </TextField>
        )}
        {t.kind === 's3' && (
          <>
            <TextField
              id="endpoint"
              label="Endpoint"
              value={t.endpoint}
              placeholder={svc.id === 'b2' ? 's3.eu-central-003.backblazeb2.com' : 'empty for Amazon S3'}
              onChange={(endpoint) => field({ endpoint })}
            >
              {svc.id === 'b2' ? 'Backblaze shows it on the bucket’s page.' : 'Another provider’s, such as https://s3.wasabisys.com.'}
            </TextField>
            <TextField id="bucket" label="Bucket" value={t.bucket} placeholder="chiro-backups" onChange={(bucket) => field({ bucket })}>
              Make it at the provider first.
            </TextField>
            <TextField id="s3-path" label="Folder" value={t.path} placeholder="optional" onChange={(path) => field({ path })} />
            {svc.id !== 'b2' && (
              <TextField id="region" label="Region" value={t.region} placeholder="eu-central-1" onChange={(region) => field({ region })}>
                If the provider asks for one.
              </TextField>
            )}
          </>
        )}
      </div>
      {error && <ErrorBox error={sentence(error)} />}
    </Wizard>
  )
}

function TextField({
  id,
  label,
  value,
  placeholder,
  onChange,
  children,
}: {
  id: string
  label: string
  value?: string
  placeholder: string
  onChange: (value: string) => void
  children?: ReactNode
}) {
  return (
    <div className="setting-field">
      <label htmlFor={`backup-${id}`}>{label}</label>
      <input id={`backup-${id}`} value={value ?? ''} placeholder={placeholder} spellCheck={false} onChange={(e) => onChange(e.target.value)} />
      {children && <p className="setting-help">{children}</p>}
    </div>
  )
}

/** The disks mounted into chiro, with their free space; picking one fills the folder. */
function DiskPicker({ data, folder, onFolder }: { data: BackupView; folder: string; onFolder: (folder: string) => void }) {
  if (data.places.length === 0) return noDisk(data) ? <Notice>{MOUNT_HELP}</Notice> : null
  const on = data.places.find((p) => folder === p.path || folder.startsWith(`${p.path}/`))
  return (
    <div className="tiles">
      {data.places.map((p) =>
        p.writable ? (
          <Tile
            key={p.path}
            icon="disk"
            name={<code>{p.path}</code>}
            line={`${bytes(p.free)} free of ${bytes(p.total)}`}
            pressed={on?.path === p.path}
            onClick={() => onFolder(`${p.path}/chiro`)}
          />
        ) : (
          <Tile key={p.path} icon="disk" name={<code>{p.path}</code>} line="chiro may not write there" unavailable />
        ),
      )}
    </div>
  )
}

function Confirm({
  frame,
  data,
  draft: d,
  svc,
  set,
  apply,
  back,
  onClose,
}: {
  frame: Frame
  data: BackupView
  draft: Draft
  svc: Service
  set: (patch: Partial<Draft>) => void
  apply: Apply
  back?: () => void
  onClose: () => void
}) {
  const [saving, setSaving] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const encrypted = data.password?.state === 'set'
  const name = placeName(svc, d)

  async function go() {
    setSaving(true)
    setError(null)
    const answer = await save(d, data, apply, true)
    setSaving(false)
    if ('error' in answer) setError(answer.error)
    else if ('confirm' in answer) setError('chiro asked again to confirm; try once more')
    else if (answer.done === 'close') onClose()
    else set(answer.done)
  }

  return (
    <Wizard
      {...frame}
      rail={<Needs data={data} draft={d} svc={svc} />}
      actions={
        <StepActions frame={frame} back={back}>
          <button type="button" className="primary" disabled={saving} onClick={() => void go()}>
            {d.changing ? 'Send backups there' : 'Start backups'}
          </button>
        </StepActions>
      }
    >
      <h2>Send backups to {name}?</h2>
      <div className="surface">
        <dl className="facts">
          <dt>Where</dt>
          <dd>
            <code>{d.confirming}</code>
          </dd>
          <dt>Encryption</dt>
          <dd>
            {encrypted ? (
              <>on, with the backups’ password</>
            ) : (
              <span className="warn">off: whoever can read {name} can read the vault</span>
            )}
          </dd>
          <dt>When</dt>
          <dd>{d.changing ? 'From the next backup' : `Right away, then daily at ${data.schedule.times.join(' and ')}`}</dd>
        </dl>
      </div>
      <p className="muted">
        The vault leaves this server. chiro sends a push and notes it in the audit log, so nobody can redirect your backups
        unnoticed.
      </p>
      {error && <ErrorBox error={sentence(error)} />}
    </Wizard>
  )
}

type Progress = 'done' | 'now' | 'failed' | 'later'

/** The new target's first steps, as chiro takes them: the repository found or made, then the first backup. */
function Setup({ data, draft: d, apply, onClose }: { data: BackupView; draft: Draft; apply: Apply; onClose: () => void }) {
  const [sending, setSending] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const t = data.targets.find((x) => x.id === d.added)
  if (!t) {
    return (
      <Wizard title="Setting up" onClose={onClose} closeLabel="Back to Backups">
        <Loading />
      </Wizard>
    )
  }
  const name = t.kind === 'folder' ? 'the disk' : targetName(t, data)
  const f = t.failure
  const ready = !!t.ready || !!t.last
  const repository: Progress = ready ? 'done' : t.running && t.phase !== 'backing up' ? 'now' : f ? 'failed' : 'later'
  const first: Progress = t.last ? 'done' : t.running && t.phase === 'backing up' ? 'now' : f && ready ? 'failed' : 'later'
  const done = !!t.last
  const failed = !t.running && !!f && !done

  async function retry() {
    setSending(true)
    setError(null)
    try {
      await apply('post', `/api/backup/targets/${t?.id}/run`)
    } catch (e) {
      setError(message(e))
    } finally {
      setSending(false)
    }
  }

  return (
    <Wizard
      title={done ? `Backups to ${name} are set up` : `Setting up ${name}`}
      onClose={onClose}
      closeLabel="Back to Backups"
      actions={
        <ActionBar>
          <button type="button" className={done ? 'primary' : undefined} onClick={onClose}>
            Go to Backups
          </button>
          {failed && (
            <button type="button" className="primary" disabled={sending} onClick={() => void retry()}>
              Try again
            </button>
          )}
        </ActionBar>
      }
    >
      <ul className="backup-progress">
        <ProgressLine state="done">Target saved</ProgressLine>
        <ProgressLine state={repository}>
          {ready ? (t.made ? 'Repository made in ' : 'Repository found in ') : repository === 'now' ? 'Looking for the repository in ' : 'The repository in '}
          <code>{t.target}</code>
        </ProgressLine>
        <ProgressLine
          state={first}
          note={first === 'now' ? 'The first one copies everything and can take a while. You can leave this page; Backups shows how it went.' : undefined}
        >
          {t.last ? `First backup done: ${bytes(t.last.bytes)} in ${count(t.last.files, 'file')}` : 'First backup'}
        </ProgressLine>
      </ul>
      {failed && f && (
        <div className="notice error backup-setup-failed">
          <div>
            <p>{sentence(f.words)}</p>
            {f.hint && <p className="muted">{sentence(f.hint)}</p>}
            {f.detail && (
              <details className="backup-raw">
                <summary>{t.kind === 'rclone' ? 'What rclone and restic said' : 'What restic said'}</summary>
                <pre>{f.detail}</pre>
              </details>
            )}
          </div>
        </div>
      )}
      {error && <ErrorBox error={error} />}
      {t.unencrypted && (
        <Notice kind="warn">
          <span>
            <strong>Not encrypted.</strong> The copies go to {name} without a password: whoever can read them there can read
            the whole vault. The backups’ password, on the Backups page, encrypts a repository made after it is set.
          </span>
        </Notice>
      )}
      {done && t.next && <p className="muted">The next one runs {when(t.next)}.</p>}
    </Wizard>
  )
}

function ProgressLine({ state, note, children }: { state: Progress; note?: string; children: ReactNode }) {
  return (
    <li className={`backup-step ${state}`}>
      <span className="backup-mark" aria-hidden="true">
        {state === 'done' ? '✓' : state === 'failed' ? '✕' : state === 'now' ? <span className="backup-spinner" /> : '○'}
      </span>
      <span>{children}</span>
      {note && <span className="muted small backup-var-help">{note}</span>}
    </li>
  )
}
