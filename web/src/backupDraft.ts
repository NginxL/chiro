// The Backups wizard's state: where it stands, kept in the tab's session, and the
// variables a target needs, set or not, with a line for each in the snippet.

import { featured, remotesOf, service as serviceById, serviceOf, type Service, type ServiceId } from './backup.ts'
import type { BackupKindView, BackupSecret, BackupTarget, BackupTargetView, BackupView, KeyState, RcloneRemote } from './types.ts'

export type Step = 'where' | 'access' | 'folder' | 'confirm' | 'setup'

/** Where the wizard stands; kept in the tab's session, so a restart of chiro for a variable does not lose it. */
export type Draft = {
  step: Step
  service?: ServiceId
  target: BackupTarget
  /** Changing this target instead of adding one. */
  changing?: string
  /** The target being set up, once saved. */
  added?: string
  /** Another rclone service: the remote's name and type, before the environment defines it. */
  define?: { name: string; type: string }
  /** The address the server asks to confirm. */
  confirming?: string
}

const KEY = 'chiro.backup-wizard'

export function loadDraft(): Draft | null {
  try {
    const text = window.sessionStorage.getItem(KEY)
    return text ? (JSON.parse(text) as Draft) : null
  } catch {
    return null
  }
}

export function saveDraft(draft: Draft | null) {
  try {
    if (draft) window.sessionStorage.setItem(KEY, JSON.stringify(draft))
    else window.sessionStorage.removeItem(KEY)
  } catch {
    // A private window without storage: the wizard still works, it only forgets on a reload.
  }
}

export function newDraft(): Draft {
  return { step: 'where', target: { kind: 'folder' } }
}

/** Changing a target: its access first where something is missing, else its folder. */
export function changeDraft(t: BackupTargetView, data: BackupView): Draft {
  const id = serviceOf(t, data)
  const draft: Draft = { step: 'folder', service: id, target: { ...t.settings }, changing: t.id }
  if (t.kind !== 'folder' && rowsOf(draft, data).some(blocks)) draft.step = 'access'
  return draft
}

/** The steps a draft walks through: a disk needs no access and no confirmation. */
export function stepsOf(d: Draft): Step[] {
  // Before a service is picked, every step a remote target takes.
  const remote = !d.service || d.target.kind !== 'folder'
  return [...(d.changing ? [] : (['where'] as Step[])), ...(remote ? (['access'] as Step[]) : []), 'folder', ...(remote ? (['confirm'] as Step[]) : [])]
}

/** The place in a sentence: "pCloud", "your REST server", the remote's name for another service. */
export function placeName(svc: Service, d: Draft): string {
  if (svc.kind === 'folder') return 'the disk'
  if (svc.kind === 'rest') return 'your REST server'
  if (svc.kind === 'rclone' && !svc.rclone) return d.target.remote || 'the service'
  return svc.name
}

/** The rclone remotes of [svc] that have no target yet, or are the target's own. */
export function freeRemotes(svc: Service, data: BackupView, own?: string): RcloneRemote[] {
  return remotesOf(data).filter(
    (r) => (svc.rclone ? r.type === svc.rclone.type : !featured(r.type)) && (!r.taken || r.name === own),
  )
}

/** A variable on the access step: whether it is set, whether it is needed, what it holds, and a line for the snippet. */
export type Row = {
  name: string
  state: 'set' | 'unset' | 'problem'
  /** `each`: the stand-in for every option of a type chiro does not know. */
  need: 'required' | 'optional' | 'recommended' | 'each'
  help?: string | null
  problem?: string | null
  /** What the snippet puts after the `=`. */
  value: string
  /** Where it comes from, the environment or the web app; none for a variable of a remote not defined yet. */
  secret?: KeyState | null
  /** No secret, such as an rclone remote's type or pCloud's host name: typed in the open. */
  plain?: boolean
  /** The value of one that is no secret. */
  shown?: string | null
}

const S3_HELP: Record<string, [string, string]> = {
  AWS_ACCESS_KEY_ID: ['The access key’s ID.', 'The application key’s keyID, from Backblaze’s Application Keys page.'],
  AWS_SECRET_ACCESS_KEY: ['Its secret key.', 'The applicationKey. Backblaze shows it only once.'],
}

const REST_HELP: Record<string, string> = {
  RESTIC_REST_USERNAME: 'An account on the REST server.',
  RESTIC_REST_PASSWORD: 'Its password.',
}

/** The remote the access step is about: the one picked, the only one chiro sees, or the one being defined. */
export function remoteOf(d: Draft, data: BackupView): RcloneRemote | undefined {
  return remotesOf(data).find((r) => r.name === (d.target.remote ?? '').toLowerCase())
}

/** The rclone variables' prefix for a remote's name: `RCLONE_CONFIG_PCLOUD_`. */
export function prefix(remote: string): string {
  return `RCLONE_CONFIG_${remote.toUpperCase()}_`
}

/** What the snippet suggests for a variable chiro does not see yet. */
function example(name: string, d: Draft, type: string): string {
  if (name.endsWith('_TYPE') && name.startsWith('RCLONE_')) return type || '<type>'
  if (name.endsWith('_TOKEN') && name.startsWith('RCLONE_')) return `'<what rclone authorize "${type}" printed>'`
  if (name.endsWith('_HOSTNAME') && type === 'pcloud') return 'eapi.pcloud.com'
  if (name === 'AWS_ACCESS_KEY_ID') return d.service === 'b2' ? '<keyID>' : '<access key ID>'
  if (name === 'AWS_SECRET_ACCESS_KEY') return d.service === 'b2' ? '<applicationKey>' : '<secret access key>'
  if (name === 'RESTIC_REST_USERNAME') return '<user>'
  if (name === 'RESTIC_REST_PASSWORD' || name === 'CHIRO_BACKUP_PASSWORD') return '<a long password>'
  return '<value>'
}

/** The variables the draft's target needs, set or not; the backup password last, as recommended. */
export function rowsOf(d: Draft, data: BackupView): Row[] {
  const kind = data.kinds.find((k) => k.kind === d.target.kind)
  const fromSecret = (v: BackupSecret, need: Row['need'], help: string | null | undefined, type: string): Row => ({
    name: v.name,
    state: v.state,
    need,
    help: v.help ?? help,
    problem: v.problem,
    value: example(v.name, d, type),
    secret: v.secret,
    plain: v.name.endsWith('_TYPE') || noSecret(kind, type, v.name),
    shown: v.value,
  })
  let rows: Row[] = []
  if (d.target.kind === 'rclone') {
    const remote = remoteOf(d, data)
    if (remote) {
      rows = remote.variables.map((v) => fromSecret(v, v.optional ? 'optional' : 'required', null, remote.type))
    } else {
      // Not defined yet: its type's variables, by the name the wizard suggests.
      const type = serviceById(d.service)?.rclone?.type ?? d.define?.type.trim().toLowerCase() ?? ''
      const name = (d.target.remote ?? '').trim()
      if (!name) return []
      const p = prefix(name)
      const options = kind?.types?.find((t) => t.type === type)?.options ?? []
      rows = [
        { name: `${p}TYPE`, state: 'unset', need: 'required', value: type || '<type>' },
        // A type chiro does not know: one line stands for each of its options.
        ...(options.length === 0 ? [{ name: `${p}<OPTION>`, state: 'unset', need: 'each', value: '<value>' } as Row] : []),
        ...options.map(
          (o): Row => ({
            name: p + o.option,
            state: 'unset',
            need: o.required ? 'required' : 'optional',
            help: o.help,
            value: example(p + o.option, d, type),
            plain: o.secret === false,
          }),
        ),
      ]
    }
  } else if (kind) {
    rows = kind.variables.map((v) =>
      fromSecret(v, 'required', d.target.kind === 's3' ? S3_HELP[v.name]?.[d.service === 'b2' ? 1 : 0] : REST_HELP[v.name], ''),
    )
  }
  if (data.password) {
    const svc = serviceById(d.service)
    const where = svc ? placeName(svc, d) : 'the target'
    rows.push({
      ...fromSecret(
        data.password,
        'recommended',
        `Encrypts the copies: without it, whoever can read ${where} can read the vault. Keep it safe; the backups cannot be read without it.`,
        '',
      ),
      value: example('CHIRO_BACKUP_PASSWORD', d, ''),
    })
  }
  return rows
}

/** Whether rclone's [name] is an option of [type] that chiro knows is no secret, such as pCloud's host name. */
function noSecret(kind: BackupKindView | undefined, type: string, name: string): boolean {
  const option = kind?.types?.find((t) => t.type === type)?.options.find((o) => name.endsWith(`_${o.option}`))
  return option?.secret === false
}

/** A row that keeps the wizard from going on: a required variable missing, or one chiro cannot use. */
export function blocks(r: Row): boolean {
  return r.state === 'problem' || (r.need === 'required' && r.state !== 'set')
}

const LABELS: Record<string, string> = {
  CHIRO_BACKUP_PASSWORD: 'The backups’ password',
  AWS_ACCESS_KEY_ID: 'Access key ID',
  AWS_SECRET_ACCESS_KEY: 'Secret access key',
  RESTIC_REST_USERNAME: 'User',
  RESTIC_REST_PASSWORD: 'Password',
}

/** What a variable on the access step is, in words: an option of the rclone remote [remote] by its own name (`TOKEN`: Token). */
export function labelOf(name: string, remote?: string): string {
  const fixed = LABELS[name]
  if (fixed) return fixed
  const p = remote ? prefix(remote) : ''
  const option = p && name.startsWith(p) ? name.slice(p.length) : name
  if (option === 'HOSTNAME') return 'Host name'
  const words = option.toLowerCase().replace(/_/g, ' ')
  return words.charAt(0).toUpperCase() + words.slice(1)
}

/** What replacing or clearing the backups' password breaks. */
export const PASSWORD_WARNING =
  'restic opens a repository only with the password it was made with: after a change, every target made with the old one fails until it is back.'
