import type { SetupStep } from './types.ts'

/** The steps of the first setup, and the backup, in order. */
export const SETUP_STEPS: { id: SetupStep['id']; title: string }[] = [
  { id: 'passkey', title: 'Your passkey' },
  { id: 'vault', title: 'The vault' },
  { id: 'policies', title: 'Policies' },
  { id: 'services', title: 'Services' },
  { id: 'phone', title: 'Your phone' },
  { id: 'client', title: 'An AI client' },
  { id: 'backup', title: 'Backups' },
]
