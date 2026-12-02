// The Backups page's words: the services a target can go to, a target's name, and when
// things happen, in short English.

import type { BackupSchedule, BackupTargetView, BackupView, RcloneRemote, TargetKind } from './types.ts'

export type ServiceId = 'disk' | 'pcloud' | 'drive' | 'dropbox' | 'b2' | 's3' | 'rest' | 'rclone'

/** A place backups can go, as the owner thinks of it: a disk, pCloud, Backblaze B2 … and the kind chiro stores. */
export type Service = {
  id: ServiceId
  name: string
  kind: TargetKind
  group: 'server' | 'cloud' | 'other'
  /** The tile's icon. */
  icon: 'disk' | 'cloud' | 'bucket' | 'server' | 'plug'
  /** The tile's one line under the name: what it is, short enough for one line. */
  text: string
  /** An rclone service: its type, and the remote's name when chiro's environment defines none yet. */
  rclone?: { type: string; remote: string }
}

/**
 * The services the wizard offers, the common ones by name. OneDrive and Box are left
 * out: they replace the refresh token on every use, and chiro never saves rclone's config back, so
 * the token in the environment would stop working. They still work for a while as another service.
 */
export const SERVICES: Service[] = [
  { id: 'disk', name: 'A disk', kind: 'folder', group: 'server', icon: 'disk', text: 'Another disk, or a NAS share' },
  { id: 'b2', name: 'Backblaze B2', kind: 's3', group: 'cloud', icon: 'bucket', text: 'A B2 bucket' },
  { id: 's3', name: 'Amazon S3', kind: 's3', group: 'cloud', icon: 'bucket', text: 'Or Wasabi, MinIO and the like' },
  { id: 'drive', name: 'Google Drive', kind: 'rclone', group: 'cloud', icon: 'cloud', text: 'Through rclone', rclone: { type: 'drive', remote: 'gdrive' } },
  { id: 'dropbox', name: 'Dropbox', kind: 'rclone', group: 'cloud', icon: 'cloud', text: 'Through rclone', rclone: { type: 'dropbox', remote: 'dropbox' } },
  { id: 'pcloud', name: 'pCloud', kind: 'rclone', group: 'cloud', icon: 'cloud', text: 'Through rclone', rclone: { type: 'pcloud', remote: 'pcloud' } },
  { id: 'rest', name: 'restic REST server', kind: 'rest', group: 'other', icon: 'server', text: 'At home or elsewhere' },
  { id: 'rclone', name: 'Another service', kind: 'rclone', group: 'other', icon: 'plug', text: 'WebDAV, SFTP and more' },
]

/** The rclone types with a tile of their own. */
const FEATURED = new Set(SERVICES.flatMap((s) => (s.rclone ? [s.rclone.type] : [])))

/** How people call rclone's types; any other is shown by the remote's name. */
const TYPE_NAMES: Record<string, string> = {
  pcloud: 'pCloud',
  drive: 'Google Drive',
  dropbox: 'Dropbox',
  onedrive: 'OneDrive',
  webdav: 'WebDAV',
  sftp: 'SFTP',
  protondrive: 'Proton Drive',
  box: 'Box',
  mega: 'MEGA',
  koofr: 'Koofr',
  jottacloud: 'Jottacloud',
  b2: 'Backblaze B2',
  s3: 'S3',
  smb: 'SMB',
  ftp: 'FTP',
}

export function service(id: ServiceId | undefined): Service | undefined {
  return SERVICES.find((s) => s.id === id)
}

/** The rclone remotes chiro's environment defines. */
export function remotesOf(data: BackupView): RcloneRemote[] {
  return data.kinds.find((k) => k.kind === 'rclone')?.remotes ?? []
}

/** Whether an rclone type has a tile of its own; any other goes under "Another service". */
export function featured(type: string): boolean {
  return FEATURED.has(type)
}

/** The service a target goes to, for changing it. */
export function serviceOf(t: BackupTargetView, data: BackupView): ServiceId {
  switch (t.kind) {
    case 'folder':
      return 'disk'
    case 'rest':
      return 'rest'
    case 's3':
      return endpointOn(t.settings.endpoint, 'backblazeb2.com') ? 'b2' : 's3'
    default: {
      const type = remotesOf(data).find((r) => r.name === t.settings.remote)?.type
      return (SERVICES.find((s) => s.rclone?.type === type)?.id ?? 'rclone') as ServiceId
    }
  }
}

/** A target's name on its card: "pCloud", "Backblaze B2", "Disk"; with the remote's name when two share a service. */
export function targetName(t: BackupTargetView, data: BackupView): string {
  switch (t.kind) {
    case 'folder':
      return 'Disk'
    case 'rest':
      return 'REST server'
    case 's3': {
      if (!t.settings.endpoint?.trim()) return 'Amazon S3'
      if (endpointOn(t.settings.endpoint, 'backblazeb2.com')) return 'Backblaze B2'
      if (endpointOn(t.settings.endpoint, 'wasabisys.com')) return 'Wasabi'
      return 'S3'
    }
    case 'rclone': {
      const remotes = remotesOf(data)
      const type = remotes.find((r) => r.name === t.settings.remote)?.type
      const name = type ? TYPE_NAMES[type] : undefined
      if (!name) return t.settings.remote || t.label
      const same = data.targets.filter(
        (o) => o.kind === 'rclone' && remotes.find((r) => r.name === o.settings.remote)?.type === type,
      )
      return same.length > 1 ? `${name} (${t.settings.remote})` : name
    }
    default:
      return t.label
  }
}

/**
 * Whether an S3 endpoint's host is [domain] or a name under it. An endpoint without a scheme is read
 * as https; one that is no URL is on no domain.
 */
function endpointOn(endpoint: string | undefined, domain: string): boolean {
  const e = (endpoint ?? '').trim()
  if (!e) return false
  let host: string
  try {
    host = new URL(/^[a-z][a-z\d+.-]*:\/\//i.test(e) ? e : `https://${e}`).hostname.toLowerCase()
  } catch {
    return false
  }
  return host === domain || host.endsWith(`.${domain}`)
}

/** The server's lowercase reasons as a sentence; a name or an address at the start keeps its case. */
export function sentence(text: string): string {
  const t = text.trim()
  if (!t) return t
  const word = /^[a-z]+(?=[\s,;:]|$)/.test(t) && !/^(restic|rclone|chiro)\b/.test(t)
  return (word ? t.charAt(0).toUpperCase() + t.slice(1) : t) + (/[.!?]$/.test(t) ? '' : '.')
}

/** When something comes: "within minutes", "today at 03:00", "tomorrow at 03:00", or its day. */
export function when(time: string): string {
  const at = new Date(time)
  const now = new Date()
  if (Number.isNaN(at.getTime())) return time
  if (at.getTime() - now.getTime() < 5 * 60_000) return 'within minutes'
  const clock = at.toLocaleTimeString(undefined, { hour: '2-digit', minute: '2-digit' })
  const days = Math.round((startOfDay(at) - startOfDay(now)) / 86_400_000)
  if (days === 0) return `today at ${clock}`
  if (days === 1) return `tomorrow at ${clock}`
  // A weekday is a word in an English sentence; a date follows the browser, as format.ts says.
  if (days < 7) return `${at.toLocaleDateString('en', { weekday: 'long' })} at ${clock}`
  return `on ${at.toLocaleDateString(undefined, { dateStyle: 'medium' })}`
}

function startOfDay(d: Date): number {
  return new Date(d.getFullYear(), d.getMonth(), d.getDate()).getTime()
}

/** How long since [time]: "4 minutes", "2 hours", "3 days". */
export function since(time: string): string {
  const seconds = Math.max(0, (Date.now() - new Date(time).getTime()) / 1000)
  const units: [number, string][] = [
    [86_400, 'day'],
    [3_600, 'hour'],
    [60, 'minute'],
  ]
  for (const [size, unit] of units) {
    const n = Math.floor(seconds / size)
    if (n >= 1) return `${n} ${unit}${n === 1 ? '' : 's'}`
  }
  return 'a moment'
}

/** The rhythm of a check in words: "weekly", "monthly", "every 10 days". */
export function every(days: number): string {
  if (days === 1) return 'daily'
  if (days === 7) return 'weekly'
  if (days === 30) return 'monthly'
  return `every ${days} days`
}

/** The retention restic's forget keeps, as the page's standard. */
export const STANDARD_KEEP = { keepDaily: 7, keepWeekly: 5, keepMonthly: 12, keepYearly: 5 }

/** What forget keeps, in words: "7 daily, 5 weekly, 12 monthly, 5 yearly". */
export function keepText(s: BackupSchedule): string {
  const parts = (
    [
      [s.keepDaily, 'daily'],
      [s.keepWeekly, 'weekly'],
      [s.keepMonthly, 'monthly'],
      [s.keepYearly, 'yearly'],
    ] as const
  )
    .filter(([n]) => n != null && n > 0)
    .map(([n, span]) => `${n} ${span}`)
  return parts.length ? parts.join(', ') : 'every snapshot'
}
