// The Backups wizard's words and variables (src/backup.ts, src/backupDraft.ts). Run with `pnpm test`.
import assert from 'node:assert/strict'
import { test } from 'node:test'
import { keepText, sentence, serviceOf, targetName } from '../src/backup.ts'
import { blocks, changeDraft, labelOf, rowsOf, stepsOf, type Draft } from '../src/backupDraft.ts'
import type { BackupTargetView, BackupView } from '../src/types.ts'

const pcloud = {
  type: 'pcloud',
  options: [
    { option: 'TOKEN', required: true, help: 'the line rclone authorize "pcloud" prints' },
    { option: 'HOSTNAME', required: false, help: 'eapi.pcloud.com for an account in the EU', secret: false },
  ],
}

function view(patch: Partial<BackupView> = {}): BackupView {
  return {
    targets: [],
    schedule: { times: ['03:00'], keepDaily: 7, keepWeekly: 5, keepMonthly: 12, keepYearly: 5, restoreDays: 30, checkDays: 7 },
    zone: 'Europe/Berlin',
    kinds: [
      { kind: 'folder', label: 'Folder', remote: false, taken: false, variables: [] },
      {
        kind: 's3',
        label: 'S3',
        remote: true,
        taken: false,
        variables: [
          { name: 'AWS_ACCESS_KEY_ID', state: 'set' },
          { name: 'AWS_SECRET_ACCESS_KEY', state: 'unset' },
        ],
      },
      { kind: 'rclone', label: 'rclone', remote: true, taken: false, variables: [], remotes: [], types: [pcloud] },
    ],
    password: { name: 'CHIRO_BACKUP_PASSWORD', state: 'unset' },
    places: [],
    ...patch,
  }
}

function target(patch: Partial<BackupTargetView>): BackupTargetView {
  return {
    id: 'x',
    kind: 'folder',
    label: '',
    target: '',
    enabled: true,
    remote: false,
    unencrypted: false,
    settings: { kind: 'folder' },
    status: 'ok',
    running: false,
    checking: false,
    overdue: false,
    ...patch,
  }
}

test('a reason becomes a sentence; a name or an address at its start keeps its case', () => {
  assert.equal(sentence('pick a folder for the repository'), 'Pick a folder for the repository.')
  assert.equal(sentence('eapi.pcloud.com for an account in the EU'), 'eapi.pcloud.com for an account in the EU.')
  assert.equal(sentence('rclone cannot reach the remote'), 'rclone cannot reach the remote.')
  assert.equal(sentence('Done.'), 'Done.')
})

test('a target is called by its service, with the remote when two share one', () => {
  const data = view()
  assert.equal(targetName(target({ kind: 's3', settings: { kind: 's3', endpoint: '' } }), data), 'Amazon S3')
  assert.equal(
    targetName(target({ kind: 's3', settings: { kind: 's3', endpoint: 'https://s3.eu-central-003.backblazeb2.com' } }), data),
    'Backblaze B2',
  )
  const remotes = [
    { name: 'pcloud', type: 'pcloud', variables: [], taken: true },
    { name: 'family', type: 'pcloud', variables: [], taken: true },
    { name: 'nas', type: 'webdav2', variables: [], taken: true },
  ]
  const one = target({ id: 'rclone', kind: 'rclone', settings: { kind: 'rclone', remote: 'pcloud' } })
  const two = target({ id: 'rclone-2', kind: 'rclone', settings: { kind: 'rclone', remote: 'family' } })
  const kinds = view().kinds.map((k) => (k.kind === 'rclone' ? { ...k, remotes } : k))
  assert.equal(targetName(one, view({ kinds, targets: [one] })), 'pCloud')
  assert.equal(targetName(two, view({ kinds, targets: [one, two] })), 'pCloud (family)')
  const nas = target({ kind: 'rclone', label: 'nas (rclone)', settings: { kind: 'rclone', remote: 'nas' } })
  assert.equal(targetName(nas, view({ kinds })), 'nas', 'a type without a name of its own: the remote')
})

test('an S3 endpoint names its service by its host, not by text anywhere in it', () => {
  const data = view()
  const s3 = (endpoint: string) => target({ kind: 's3', settings: { kind: 's3', endpoint } })
  const name = (endpoint: string) => targetName(s3(endpoint), data)
  assert.equal(name('s3.eu-central-003.backblazeb2.com'), 'Backblaze B2', 'without a scheme')
  assert.equal(name('https://BackblazeB2.com'), 'Backblaze B2')
  assert.equal(name('https://s3.eu-central-2.wasabisys.com'), 'Wasabi')
  assert.equal(name('s3.wasabisys.com:443'), 'Wasabi')
  assert.equal(name('https://backblazeb2.com.example.org'), 'S3', 'the domain inside another host')
  assert.equal(name('https://evilbackblazeb2.com'), 'S3', 'a host that only ends in its letters')
  assert.equal(name('https://minio.example.org/backblazeb2.com'), 'S3', 'in the path')
  assert.equal(name('https://minio.example.org/?wasabisys.com'), 'S3', 'in the query')
  assert.equal(name('https://[bad'), 'S3', 'no URL at all')
  assert.equal(name('  '), 'Amazon S3')
  assert.equal(serviceOf(s3('s3.us-west-004.backblazeb2.com'), data), 'b2')
  assert.equal(serviceOf(s3('https://minio.example.org/backblazeb2.com'), data), 's3')
})

test('a disk takes two steps, a remote target four, a change starts after where', () => {
  assert.deepEqual(stepsOf({ step: 'where', target: { kind: 'folder' } }), ['where', 'access', 'folder', 'confirm'])
  assert.deepEqual(stepsOf({ step: 'where', service: 'disk', target: { kind: 'folder' } }), ['where', 'folder'])
  assert.deepEqual(stepsOf({ step: 'where', service: 'pcloud', target: { kind: 'rclone' } }), [
    'where',
    'access',
    'folder',
    'confirm',
  ])
  assert.deepEqual(stepsOf({ step: 'folder', service: 'disk', changing: 'folder', target: { kind: 'folder' } }), ['folder'])
})

test('pCloud before the environment defines it: its variables by the suggested name, the snippet filled in', () => {
  const d: Draft = { step: 'access', service: 'pcloud', target: { kind: 'rclone', remote: 'pcloud', path: 'Backups/chiro' } }
  const rows = rowsOf(d, view())
  assert.deepEqual(
    rows.map((r) => [r.name, r.need, r.value]),
    [
      ['RCLONE_CONFIG_PCLOUD_TYPE', 'required', 'pcloud'],
      ['RCLONE_CONFIG_PCLOUD_TOKEN', 'required', `'<what rclone authorize "pcloud" printed>'`],
      ['RCLONE_CONFIG_PCLOUD_HOSTNAME', 'optional', 'eapi.pcloud.com'],
      ['CHIRO_BACKUP_PASSWORD', 'recommended', '<a long password>'],
    ],
  )
  assert.equal(rows.filter(blocks).length, 2, 'the type and the token keep the wizard from going on')
})

test('another service of a type chiro does not know: one line stands for each of its options', () => {
  const d: Draft = {
    step: 'access',
    service: 'rclone',
    target: { kind: 'rclone', remote: 'nextcloud', path: 'Backups/chiro' },
    define: { name: 'nextcloud', type: 'webdav' },
  }
  const rows = rowsOf(d, view())
  assert.deepEqual(
    rows.map((r) => [r.name, r.need]),
    [
      ['RCLONE_CONFIG_NEXTCLOUD_TYPE', 'required'],
      ['RCLONE_CONFIG_NEXTCLOUD_<OPTION>', 'each'],
      ['CHIRO_BACKUP_PASSWORD', 'recommended'],
    ],
  )
  assert.equal(rows[0].value, 'webdav')
})

test('a remote set in the web app: each field knows where it comes from, and only a host is typed in the open', () => {
  const d: Draft = { step: 'access', service: 'pcloud', target: { kind: 'rclone', remote: 'pcloud', path: 'Backups/chiro' } }
  const set = (name: string) => ({ name, source: 'app' as const, changed: '2026-11-02T08:15:00Z' })
  const remote = {
    name: 'pcloud',
    type: 'pcloud',
    taken: false,
    variables: [
      { name: 'RCLONE_CONFIG_PCLOUD_TYPE', state: 'set' as const, secret: set('RCLONE_CONFIG_PCLOUD_TYPE'), value: 'pcloud' },
      { name: 'RCLONE_CONFIG_PCLOUD_TOKEN', state: 'set' as const, secret: set('RCLONE_CONFIG_PCLOUD_TOKEN') },
      { name: 'RCLONE_CONFIG_PCLOUD_HOSTNAME', state: 'unset' as const, optional: true, secret: { name: 'RCLONE_CONFIG_PCLOUD_HOSTNAME' } },
    ],
  }
  const data = view()
  data.kinds = data.kinds.map((k) => (k.kind === 'rclone' ? { ...k, remotes: [remote] } : k))
  const rows = rowsOf(d, data)
  assert.deepEqual(
    rows.map((r) => [r.name, r.secret?.source ?? null, !!r.plain, r.shown ?? null]),
    [
      ['RCLONE_CONFIG_PCLOUD_TYPE', 'app', true, 'pcloud'],
      ['RCLONE_CONFIG_PCLOUD_TOKEN', 'app', false, null],
      ['RCLONE_CONFIG_PCLOUD_HOSTNAME', null, true, null],
      ['CHIRO_BACKUP_PASSWORD', null, false, null],
    ],
  )
  assert.equal(rows.filter(blocks).length, 0)
})

test('a variable on the access step is named in words: an option by its own name, a fixed one by what it is', () => {
  assert.equal(labelOf('RCLONE_CONFIG_PCLOUD_TOKEN', 'pcloud'), 'Token')
  assert.equal(labelOf('RCLONE_CONFIG_PCLOUD_HOSTNAME', 'pcloud'), 'Host name')
  assert.equal(labelOf('RCLONE_CONFIG_MY_BOX_CLIENT_ID', 'my_box'), 'Client id')
  assert.equal(labelOf('AWS_SECRET_ACCESS_KEY'), 'Secret access key')
  assert.equal(labelOf('CHIRO_BACKUP_PASSWORD'), 'The backups’ password')
})

test('changing an S3 target whose secret is missing starts at access, a complete one at its folder', () => {
  const s3 = target({ id: 's3', kind: 's3', remote: true, settings: { kind: 's3', bucket: 'b', endpoint: '' } })
  assert.equal(changeDraft(s3, view({ targets: [s3] })).step, 'access')
  const kinds = view().kinds.map((k) =>
    k.kind === 's3' ? { ...k, variables: k.variables.map((v) => ({ ...v, state: 'set' as const })) } : k,
  )
  assert.equal(changeDraft(s3, view({ kinds, targets: [s3] })).step, 'folder')
})

test('forget keeps the standard counts, or every snapshot', () => {
  assert.equal(keepText(view().schedule), '7 daily, 5 weekly, 12 monthly, 5 yearly')
  assert.equal(keepText({ ...view().schedule, keepDaily: null, keepWeekly: null, keepMonthly: null, keepYearly: null }), 'every snapshot')
})
