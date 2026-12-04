// The owner API's answers, as the server's DTOs in chiro.server.web define them.

export type Session = {
  signedIn: boolean
  device?: { id: string; name: string } | null
  csrf?: string | null
  passkeys?: { ready: boolean; message?: string | null; origin?: string | null; enrolled: boolean } | null
  /** First setup: whether the setup code is open, and whether the folder holds a vault yet. */
  setup?: { open: boolean; vault: 'none' | 'blank' | 'ready' | 'foreign' } | null
}

export type PasskeyInfo = {
  id: string
  name: string
  created: string
  lastUsed?: string | null
  current: boolean
  synced?: boolean | null
}

export type SessionView = {
  id: string
  passkey: string
  created: string
  lastUsed: string
  agent: string
  current: boolean
}

export type DocSummary = {
  id: string | null
  path: string
  folder: string
  fileName: string
  title: string
  date?: string | null
  correspondent?: string | null
  type?: string | null
  tags: string[]
  tier?: string | null
  zone: 'vault' | 'inbox' | 'system' | 'trash'
  kind: 'file' | 'markdown'
  flags: string[]
  held: boolean
  added?: string | null
  /** When a filed document was filed: its `filed`, else `added`. */
  filed?: string | null
}

export type TierCount = { tier: string; name: string; documents: number }

export type Overview = {
  version: string
  commit: string
  vault: string
  filed: number
  inbox: number
  trash: number
  /** Filed documents in quarantine, and those in the inbox. */
  quarantined?: number
  quarantinedInbox?: number
  tiers: TierCount[]
  pendingPlans: number
  clientPlans: number
  pendingApprovals: number
  lastSync?: string | null
  lastFullScan?: string | null
  semanticSearch?: string | null
  piiDetection?: string | null
  ocr?: string | null
  injection?: string | null
  knownSecrets: string
  pushes: boolean
  publicUrl?: string | null
  /** `ok`, `running`, `failed: …`, `overdue`, `no backup yet`; absent when backups are off. */
  backup?: string | null
  /** When the last snapshot was made. */
  backupAt?: string | null
  /** The doctor's last check; absent before the first. */
  doctor?: { problems: number; notices: number; finished: string; running: boolean } | null
  /** Counts, sizes, text, format. */
  facts?: VaultFacts | null
  /** Documents the PII check has analysed, of those that need it. */
  piiCoverage?: Coverage | null
  /** Documents the injection classifier has checked as they are, of those it reads. */
  injectionCoverage?: Coverage | null
}

export type Coverage = { done: number; of: number }

/** A few facts about the vault. */
export type VaultFacts = {
  areas: number
  categories: number
  ids: number
  filed: number
  inbox: number
  trash: number
  filedBytes: number
  inboxBytes: number
  trashBytes: number
  totalBytes: number
  /** Filed documents by kind: pdf, image, markdown, other. */
  kinds: Record<string, number>
  types: number
  oldest?: string | null
  newest?: string | null
  text: { files: number; withText: number; ocr: number; noText: number; needOcr: number; unchecked: number }
  format: string
  notesVersions: Record<string, number>
}

/** One finding of the doctor: where, what, and the document it is about. */
export type DoctorFinding = { path: string; message: string; document?: string | null }

/** The findings of one kind, with what it means and what to do. */
export type DoctorKind = {
  code: string
  label: string
  notice: boolean
  meaning: string
  action: string
  findings: DoctorFinding[]
}

export type DoctorReport = {
  finished: string
  millis: number
  /** `owner` or `schedule`. */
  trigger: string
  documents: number
  folderNotes: number
  tiers: boolean
  problems: number
  notices: number
  kinds: DoctorKind[]
  repairs: string[]
}

export type DoctorRunning = {
  trigger: string
  started: string
  step: string
  done: number
  total: number
  cancelling: boolean
}

export type DoctorState = {
  running?: DoctorRunning | null
  last?: DoctorReport | null
  failed?: string | null
  scheduled: boolean
}

export type SearchAnswer = {
  results: { doc: DocSummary; score: number }[]
  warning?: string | null
  facets?: SearchFacets | null
}

/** Where a search's hits lie (`facets=true`). */
export type SearchFacets = {
  /** Hits per folder, each counting those below it, with every filter but the folder. */
  folders: Record<string, number>
  everywhere: number
  /** Hits in the folder searched. */
  total: number
  years: Record<string, number>
  types: Record<string, number>
  tiers: Record<string, number>
  /** … in quarantine. */
  quarantined?: number
  depth: number
}

export type FolderNode = {
  path: string
  name: string
  level: 'vault' | 'area' | 'category' | 'id' | 'folder'
  tier: string
  ownTier?: string | null
  hasNote: boolean
  documents: number
  ocrOff: boolean
  searchMetadata: boolean
  injectionPatterns?: boolean
  children: FolderNode[]
}

export type BrowseAnswer = { folder: FolderNode; documents: DocSummary[] }

export type TierWhy = {
  effective: string
  folderTier: string
  ruleTier?: string | null
  ownTier?: string | null
  rules: string[]
  held: boolean
  setBy: Record<string, string>
}

export type HistoryEntry = {
  ts: string
  type: string
  by: string
  plan?: string | null
  from?: string | null
  to?: string | null
  path?: string | null
}

export type Json = string | number | boolean | null | Json[] | { [key: string]: Json }

export type DocDetail = {
  doc: DocSummary
  meta: Record<string, Json>
  notesPath?: string | null
  body?: string | null
  tier?: TierWhy | null
  media: 'pdf' | 'image' | 'markdown' | 'text' | 'other'
  size?: number | null
  suggestion?: Record<string, Json> | null
  history: HistoryEntry[]
  /** Why the injection classifier flagged it, while the flag is on or its plan waits. */
  injection?: InjectionWhy | null
  /** What chiro's PDF check finds for a flagged PDF. */
  checks?: string | null
  /** The same, item by item, with the hidden text itself. */
  pdf?: PdfFindings | null
}

/**
 * What chiro's PDF check finds in a flagged PDF, for the owner alone. The
 * hidden text is the file's own and untrusted: shown as plain text, never as HTML or a link.
 */
export type PdfFindings = {
  /** The hidden text, run by run (at most 50). */
  hidden?: HiddenRun[]
  /** How many more runs there are than `hidden` holds. */
  hiddenMore?: number
  /** Hidden characters, blanks not counted. */
  hiddenCharacters?: number
  /** The hidden text reads like instructions to a model. */
  hiddenInstructions?: boolean
  /** JavaScript actions and document scripts. */
  javascript?: number
  /** Metadata entries that read like instructions to a model. */
  metadata?: string[]
  /** Why the visible text reads like an attack on a model, by chiro's patterns. */
  visible?: string[]
}

/** A run of hidden text: its page, why a reader does not see it, and the text. */
export type HiddenRun = { page: number; why: string; text: string }

/** Why the injection classifier flagged a document: the page, its score, the passage. */
export type InjectionWhy = {
  doc: string
  title?: string | null
  page?: number | null
  notes: boolean
  score: number
  passage: string
  passageScore: number
  garbled: boolean
}

export type TextAnswer = {
  text: string
  firstPage?: number | null
  lastPage?: number | null
  pageCount?: number | null
  truncated: boolean
  nextPages?: string | null
}

export type PreviewAnswer = {
  trust: 'cloud' | 'local'
  tier: string
  release: string
  flags: string[]
  state: string
  title?: string | null
  correspondent?: string | null
  fileName?: string | null
  tags: string[]
  text?: string | null
  pages?: string | null
  truncated: boolean
  note: string
}

export type Done = { ok: boolean; message?: string | null }

export type FieldChange = {
  key: string
  before?: Json | null
  after?: Json | null
  removed: boolean
}

export type OpView = {
  index: number
  op: string
  doc?: string | null
  summary: string
  from?: string | null
  to?: string | null
  tierBefore?: string | null
  tierAfter?: string | null
  changes: FieldChange[]
  noteBefore?: string | null
  noteAfter?: string | null
  danger: boolean
}

export type PlanView = {
  id: string
  by: string
  byName?: string | null
  byClient: boolean
  title: string
  created: string
  expires: string
  risks: string[]
  /** chiro's plan to flag documents injection_suspect: "not an attack" answers it. */
  flagsInjection?: boolean
  /** Why the classifier flags them, where chiro kept it. */
  why?: InjectionWhy[]
  ops: OpView[]
}

export type AppliedPlan = {
  plan: string
  by: string
  byName?: string | null
  ts: string
  summary: string[]
  undoable: boolean
}

export type Suggestion = {
  folder?: string | null
  newFolder: boolean
  title?: string | null
  date?: string | null
  correspondent?: string | null
  type?: string | null
  tags: string[]
  by?: string | null
  /** What the cloud classifier answered beside the folder, taken or not; its tags are those it added. */
  classifier?: SuggestedValues | null
  /** The rules' values where the classifier's took their place. */
  rules?: SuggestedValues | null
}

/** A suggestion's type, title, correspondent and tags as one side gave them. */
export type SuggestedValues = {
  type?: string | null
  title?: string | null
  correspondent?: string | null
  tags: string[]
}

export type InboxDoc = {
  doc: DocSummary
  adopted: boolean
  suggestion?: Suggestion | null
  ocr?: boolean | null
  pages?: number | null
  size?: number | null
  /** Its `source`: `upload`, `mirror:laptop`, `client:<id>`… */
  source?: string | null
  /** Who brought it in, for a client or a mirror; null for the owner's own. */
  addedBy?: string | null
}

export type InboxAnswer = {
  documents: InboxDoc[]
  folders: string[]
  categories: string[]
  tiers: string[]
}

export type FileAnswer = {
  plan: PlanView
  applied: boolean
  message?: string | null
}

export type ApprovalView = {
  id: string
  client: string
  clientName: string
  doc: string
  docTitle?: string | null
  pages?: string | null
  tier: string
  reasons: string[]
  redacted: boolean
  created: string
  expires: string
  status: string
  scope?: string | null
  decided?: string | null
  flagged: boolean
  payload?: string | null
  /** `read`, a document's text, or `reveal`, values in clear. */
  kind?: string
  placeholders?: string[] | null
  trust?: string | null
  hourAllowed?: boolean
}

export type TrashItem = {
  doc: DocSummary
  trashedAt?: string | null
  trashedFrom?: string | null
  trashedBy?: string | null
  purgeOn?: string | null
  held: boolean
  replacedBy?: string | null
}

/** A deleted folder's note in the trash: restoring it brings the folder back. */
export type TrashedFolder = {
  entry: string
  folder: string
  tier?: string | null
  trashedAt?: string | null
  trashedBy?: string | null
  purgeOn?: string | null
  held: boolean
  /** Documents trashed from the folder still in the trash: the note stays while they do. */
  documents: number
}

export type ClientView = {
  id: string
  name: string
  trust: 'cloud' | 'local'
  tierLimit?: string | null
  /** None for the cloud classifier: it never passes the gate. */
  limit?: string | null
  maxLimit?: string | null
  writeMode: string
  /** Whether it may add documents to the inbox. */
  addToInbox?: boolean
  created?: string | null
  revoked?: string | null
  kind?: string | null
  connects: boolean
  active?: boolean | null
  model?: string | null
  /** For the classifier: whether its provider can be called now. */
  apiKey?: boolean | null
  /** For the classifier: its AI provider's id, that provider's name, and why it cannot be called. */
  provider?: string | null
  providerName?: string | null
  providerProblem?: string | null
}

/** An AI provider as the AI providers page shows it; never its key, only where that comes from. */
export type ProviderView = {
  id: string
  name: string
  type: 'anthropic' | 'openai'
  baseUrl?: string | null
  trust: 'cloud' | 'local'
  builtIn: boolean
  keyVariables: string[]
  keyFrom?: string | null
  /** Where its key comes from: the environment, the web app, or nowhere yet. */
  key: KeyState
  needsKey: boolean
  unusable?: string | null
  warnings: string[]
  usedBy: string[]
  /** Those of `usedBy` that are chats: they are as local as this provider. */
  chats: string[]
  /** The tokens, in and out together, chiro's calls to it may use in a calendar month; none for no limit. */
  budgetTokens?: number | null
  /** What a million tokens cost, going in and coming out, as you entered it: for the estimate only. */
  inputPrice?: number | null
  outputPrice?: number | null
  /** What chiro's calls to it used in this calendar month. */
  inputTokens: number
  outputTokens: number
  calls: number
  /** The month's tokens at its prices, as an estimate; none without prices. */
  cost?: number | null
  /** The first day of the next month, when the count starts again. */
  resets: string
  /** Why no call starts now: its budget is used up. */
  exhausted?: string | null
}

export type AiView = { providers: ProviderView[]; editable: boolean; store?: StoreView | null }

export type ProviderCheck = { ok: boolean; message: string; models: string[] }

/** One folder of a mail account, and what chiro does with the mail in it. */
export type MailFolderRule = {
  folder: string
  /** What chiro takes: the attachments, or also the mail itself, with its text beside it or as a PDF. */
  take: 'attachments' | 'markdown' | 'pdf'
  /** What happens to a mail chiro is done with. It never deletes one. */
  after: 'leave' | 'read' | 'move'
  moveTo?: string | null
  /** Whether the mail already there when chiro first reads the folder is taken too. */
  existing: boolean
}

/** A mail, or a part of one, that chiro did not take. What it says of itself is the sender's word. */
export type MailLeft = {
  time: string
  folder: string
  from?: string | null
  subject?: string | null
  /** The part's name, when the rest of the mail was taken. */
  name?: string | null
  reason: string
}

/** A mail account as the Mail page shows it. Its password is never part of this: only where it comes from. */
export type MailAccountView = {
  id: string
  name: string
  host: string
  /** The port as set; null for the usual one. */
  port?: number | null
  portInUse: number
  security: 'tls' | 'starttls'
  user: string
  enabled: boolean
  folders: MailFolderRule[]
  dailyLimit: number
  /** Addresses and `@domains` whose mail chiro takes; none: everyone's. */
  senders: string[]
  /** The name the provider signs its checks of senders with. */
  authserv?: string | null
  password: KeyState
  running: boolean
  lastLook?: string | null
  lastSuccess?: string | null
  lastTaken?: string | null
  failure?: string | null
  /** Documents taken today, and how many the bulk brake allows today. */
  taken: number
  allowed: number
  /** The bulk brake stopped the last look. */
  held: boolean
  waiting: number
  /** Today's mails from senders that are not on its list. */
  unlisted: number
  notes: string[]
  left: MailLeft[]
}

export type MailPageView = {
  accounts: MailAccountView[]
  everyMinutes: number
  editable: boolean
  store?: StoreView | null
  /** The largest mail chiro takes, in MiB. */
  maxMegabytes: number
}

export type MailTestView = {
  ok: boolean
  message: string
  folders: string[]
  authserv?: string | null
  /** How many of the `sampled` newest mails name `authserv`, and what others among them name instead. */
  authservIn?: number
  sampled?: number
  authservOthers?: string[]
}

/** A chat of `clients.yaml` as the Chat page offers it. */
export type ChatClientView = {
  id: string
  name: string
  provider: string
  providerName: string
  model: string
  /** The trust the gate serves it with: never more local than its provider. */
  trust: 'cloud' | 'local'
  /** The tier it sees up to, as the gate applies it now. */
  limit: string
  /** Whether it may propose plans. */
  proposes: boolean
  /** Why it cannot answer now, as a sentence. */
  problem?: string | null
  /** That reason is its provider's monthly budget, which is used up. */
  budget?: boolean
}

export type ConversationRef = {
  id: string
  title: string
  client: string
  clientName: string
  created: string
  updated: string
  running?: boolean
  /** The tokens its model calls used, and what they come to at its provider's prices, if it has any. */
  inputTokens?: number
  outputTokens?: number
  cost?: number | null
}

export type ChatView = {
  chats: ChatClientView[]
  conversations: ConversationRef[]
  /** Days a conversation is kept after its last message; 0: until it is removed. */
  retentionDays: number
  editable: boolean
}

/** A document or a folder a question points at: a document by its id, a folder by its path. */
export type Reference = { kind: 'document' | 'folder'; target: string }

/** A [Reference] as you read it; asked for a chat, also what that chat may have of it. */
export type AttachedView = Reference & {
  /** A document's title; a folder's path is its name. */
  title?: string | null
  /** The archive has it no more. */
  gone?: boolean
  /** What the chat may have of it; `hidden` when it does not see it. */
  access?: 'full' | 'redacted' | 'approval' | 'hidden' | null
  /** For a folder: the documents in and below it, and how many of them the chat sees. */
  documents?: number | null
  seen?: number | null
}

/** Something a conversation shows: what you wrote, an answer, a tool call and what chiro decided, or a note of chiro's. */
export type ChatItemView = {
  kind: string
  text?: string
  /** For a question: the documents and folders attached to it. */
  attached?: AttachedView[]
  /** For a tool call: its id, the tool and its arguments as the model gave them: data, shown as text. */
  call?: string | null
  tool?: string | null
  args?: Record<string, unknown> | null
  /** What chiro decided about it; `running` until it has. */
  decision?: string | null
  doc?: string | null
  docTitle?: string | null
  results?: number | null
  plan?: string | null
  approval?: string | null
  /** For a tool call of a running turn: the turn waits for your answer to `approval` now. */
  waits?: boolean
  /** For a note: `stopped`, `failed` or `limit`. */
  note?: string | null
}

export type ConversationView = {
  id: string
  title: string
  client: string
  clientName: string
  created: string
  updated: string
  items: ChatItemView[]
  inputTokens: number
  outputTokens: number
  calls: number
  /** What its tokens come to at its provider's prices, as an estimate; none without prices. */
  cost?: number | null
  running: boolean
  /** Its chat as it is now; none once that was removed. */
  chat?: ChatClientView | null
  /** Why it takes no further message, as a sentence. */
  closed?: string | null
}

/** One thing a running turn tells the page: a piece of the answer, something to show, or its end. */
export type ChatEvent = {
  n: number
  type: 'delta' | 'item' | 'done'
  text?: string | null
  item?: ChatItemView | null
  status?: string | null
}

export type ClientsAnswer = { clients: ClientView[]; tiers: string[]; redacts: boolean }

export type LimitPreview = { from: string; to: string; raises: boolean; documents: Record<string, number> }

/** One request of a client in the audit log; a classifier call's records come as one. */
export type ActivityEntry = {
  ts: string
  request: string
  tool: string
  /** For a classifier call: `answered` or `failed` once one is recorded, else `released`. */
  decision: string
  /** `user` for your decision on one of its approval requests. */
  by?: string | null
  doc?: string | null
  docTitle?: string | null
  tier?: string | null
  results?: number | null
  pages?: string | null
  approval?: string | null
  error?: string | null
  /** The tool's arguments as the client gave them: data, shown as text. */
  args?: Record<string, unknown> | null
  reasons?: string[] | null
  scope?: string | null
  plan?: string | null
  model?: string | null
  files?: number | null
  examples?: number | null
  excerpts?: number | null
  folders?: number | null
  documents?: ClassifiedDoc[] | null
  /** Whether what it sent can be read: false once pruned; absent when nothing is kept for such a request. */
  kept?: boolean | null
  /** A classifier call: whether what came back can be read: false once pruned; absent when the log names no reply. */
  replyKept?: boolean | null
  /** A classifier call that got a reply: why the model stopped, and the tokens the call used. */
  stopReason?: string | null
  inputTokens?: number | null
  outputTokens?: number | null
}

/** A document a classifier call was about: what came back for it, and where it is now. */
export type ClassifiedDoc = {
  id: string
  title?: string | null
  now: 'inbox' | 'filed' | 'trash' | 'gone'
  folder?: string | null
  kind?: 'id' | 'sealed' | 'new' | null
  code?: string | null
  folderName?: string | null
  newName?: string | null
  agreed: boolean
  taken?: boolean | null
  /** What the model answered beside the folder, as it passed chiro's checks. */
  type?: string | null
  tags: string[]
  answeredTitle?: string | null
  correspondent?: string | null
  /** Fields whose value chiro dropped: not in the lists offered, or holding a placeholder. */
  dropped: string[]
}

/** What a request sent, or what came back for a classifier call, checked against the SHA-256 in the audit log. */
export type KeptText = {
  request: string
  check: 'verified' | 'mismatch' | 'gone'
  text?: string | null
  sha256?: string | null
}

export type PolicySettings = {
  defaultTier: string
  askSearch: string
  askSearchMetadata: string
  trashRetentionDays: number
  bulkBrakeDocuments: number
  bulkBrakeKilobytes: number
  bulkBrakeReveals: number
  searchModel?: string
}

/** A tier as policies.yaml defines it; `local` and `cloud` are release words such as `full`. */
export type TierView = { id: string; name: string; local: string; cloud: string; reveal?: boolean }

export type RuleView = {
  name: string
  /** The conditions in words. */
  match: string
  tier?: string | null
  holdYears?: number | null
  /** The conditions one by one: a list means any of them. */
  tags?: string[]
  types?: string[]
  correspondents?: string[]
  paths?: string[]
}

export type PoliciesAnswer = {
  path: string
  text: string
  sha256: string
  settings: PolicySettings
  tiers: TierView[]
  rules: RuleView[]
  /** Whether the form can write tiers and rules back without losing what the file says. */
  formEditable?: boolean
  /** `tiers` or `rules` to why that part is edited as text. */
  formLimits?: Record<string, string>
  /** Comments inside the `rules:` block, which a change of the rules in the form drops. */
  rulesComments?: number
}

/** A tier gives one kind of client something else now. */
export type ReleaseChange = { tier: string; client: string; before: string; after: string; looser: boolean }

export type TierImpact = {
  changes: Record<string, number>
  looser: number
  tighter: number
  errors: string[]
  /** Tiers the change lets clients ask for values in clear. */
  revealOn?: string[]
  /** What tiers now give local or cloud clients; a looser one needs the confirmation. */
  releases?: ReleaseChange[]
}

export type FolderSettings = {
  folder: string
  name: string
  level: string
  hasNote: boolean
  tier?: string | null
  ocrOff: boolean
  searchMetadata: boolean
  injectionPatterns?: boolean
  trashRetentionDays?: number | null
  hold?: string | null
  /** Without a tier of its own: what the folders above set, else the default. */
  inheritedTier: string
  /** The folder above that sets inheritedTier; null when none does and the default applies. */
  tierSetBy?: string | null
  defaultTier: string
  heldBy?: string | null
  inheritedTrashRetentionDays: number
  trashRetentionBy?: string | null
  /** The folder above that sets `ocr: off`, `search: metadata`, `injection: patterns`. */
  ocrOffBy?: string | null
  searchMetadataBy?: string | null
  injectionPatternsBy?: string | null
  documents: number
  tiers: string[]
}

export type SecretsAnswer = {
  configured: boolean
  problem?: string | null
  entries: { id: string; type: string; note?: string | null; masked: string }[]
  types: string[]
}

export type JobStatus = {
  id: string
  kind: string
  state: 'queued' | 'running' | 'done' | 'failed'
  title: string
  done: number
  total: number
  current?: string | null
  started: string
  finished?: string | null
  errors: string[]
  plans: string[]
  message?: string | null
}

export type OcrItem = { doc: DocSummary; need: string; pages: number; offBy?: string | null }

export type OcrAnswer = {
  tools: string
  available: boolean
  candidates: OcrItem[]
  off: OcrItem[]
  job?: JobStatus | null
  /** Files not checked for a text layer yet; the server checks them in the background. */
  unchecked?: number
}

export type BlobState = { sha256: string; size: number; received: number }

export type ImportStatus = {
  id: string
  name: string
  created: string
  updated: string
  by: string
  state: 'open' | 'running' | 'proposed' | 'failed'
  files: number
  bytes: number
  received: number
  digest?: string | null
  missing: BlobState[]
  ignored: Record<string, string>
  job?: JobStatus | null
  plans: string[]
  message?: string | null
  /** It reads the server's import folder. */
  server?: boolean
}

export type ImportPreview = {
  files: number
  targets: { folder: string; files: number; newFolder: boolean }[]
  sources: { folder: string; files: number; target: string }[]
  skipped: Record<string, string>
  inbox: number
  inboxWithFolder: number
  inboxByCategory: Record<string, number>
  ocr: { path: string; need: string; pages: number; offBy?: string | null }[]
  ocrPages: number
  ocrOff: { path: string; need: string; pages: number; offBy?: string | null }[]
  warnings: string[]
  settings: { folder: string; settings: string; writes?: string | null }[]
  errors: string[]
  /** While chiro has no vault: how the start makes it. */
  newVault?: { from: 'source' | 'starter'; categories: number; language: string } | null
}

export type PendingConnect = { code: string; name: string; from: string; requested: string; expires: string }

export type CliKey = { id: string; name: string; created: string; expires: string; allowedBy: string }

/** A value the vault uses and how often; for a correspondent, the folder most of its documents are in. */
export type Term = { value: string; count: number; folder?: string | null }

/** What filed documents say, most used first: the forms suggest from it. */
export type Vocabulary = { correspondents: Term[]; types: Term[]; tags: Term[] }

/** One step of the first setup. */
export type SetupStep = {
  id: 'passkey' | 'vault' | 'policies' | 'services' | 'phone' | 'client' | 'backup'
  done: boolean
  detail?: string | null
}

/** `/api/setup`: where the vault stands, the starter structures, the steps and the checklist. */
export type SetupState = {
  vault: 'blank' | 'ready'
  steps: SetupStep[]
  /** The Overview shows the checklist. */
  card: boolean
  hidden: boolean
}

/** A service chiro may use: on, off or with a problem, and the variables that set it. */
export type SetupService = {
  id: 'address' | 'ocr' | 'pii' | 'injection' | 'semantic' | 'secrets' | 'pushes' | 'backup' | 'classifier'
  state: 'on' | 'off' | 'problem'
  detail?: string | null
  variables: string[]
  /** Where its setting comes from while on: a variable, a secret's file, a companion, a page. */
  source?: string | null
}

/** A secret as the Server page shows it: its name, and where it comes from; never its value. */
export type SecretSetting = { name: string; source?: string | null; problem?: string | null }

/** A key or password: where it comes from (the environment wins) and when it changed; never its value. */
export type KeyState = {
  name: string
  source?: 'environment' | 'app' | null
  /** `NAME` or `NAME_FILE`, for one from the environment. */
  via?: string | null
  /** When it was set in the web app. */
  changed?: string | null
  /** Why the environment's variable cannot be used. */
  problem?: string | null
  /** The web app holds a value too, which waits until the environment no longer sets it. */
  shadowed?: boolean
}

/** Whether the web app can keep keys and passwords: its master key and `secrets.age`. */
export type StoreView = {
  state: 'ready' | 'no_key' | 'locked' | 'no_data_folder'
  /** What to do, while it is not ready. */
  message?: string | null
  file?: string | null
}

/** `/api/keys`: the store, the master key, and the keys and passwords that are set (or have a problem). */
export type KeysView = { store: StoreView; masterKey: KeyState; secrets: KeyState[] }

/** The Server page: how this instance is configured. */
export type ServerView = {
  version: string
  commit: string
  publicUrl?: string | null
  vault: string
  data?: string | null
  companions: Record<string, string>
  secrets: SecretSetting[]
  keys: KeysView
  problems: string[]
  services: SetupService[]
}

/** A one-time link that enrolls a passkey on another device. */
export type EnrollLink = { link: string; name: string; minutes: number }

/** A backup run or clean-up that failed: when, in plain words, and what restic said. */
export type BackupFailure = {
  time: string
  kind: string
  words: string
  detail: string
  /** What to do about it, for a cause chiro knows (an rclone remote's). */
  hint?: string | null
}

/** The last snapshot chiro made. */
export type BackupSnapshot = { id: string; time: string; files: number; bytes: number; added: number; seconds: number }

/** A variable chiro reads from its environment: by name, set or not, never its value. */
export type BackupSecret = {
  name: string
  state: 'set' | 'unset' | 'problem'
  via?: string | null
  problem?: string | null
  /** An rclone option the page knows: unset is fine, and `help` says when to set it. */
  optional?: boolean
  help?: string | null
  /** Where it comes from, the environment or the web app. */
  secret?: KeyState | null
  /** The value of an rclone option that is no secret (the remote's type, pCloud's host name). */
  value?: string | null
}

/** The kinds of backup target (0063: Backblaze B2 is an S3 target). */
export type TargetKind = 'folder' | 'rest' | 's3' | 'sftp' | 'rclone'

/** `/api/backup`: the targets and how each stands, the shared schedule, and what to add. */
export type BackupView = {
  targets: BackupTargetView[]
  schedule: BackupSchedule
  zone: string
  overdueAfterHours?: number | null
  kinds: BackupKindView[]
  /** `CHIRO_BACKUP_PASSWORD`, one for every repository; none for now. */
  password?: BackupSecret | null
  /** Disks and shares mounted into chiro's container. */
  places: BackupPlace[]
  /** chiro runs in a container: a disk target needs one of [places]. */
  container?: boolean
  /** Every file of the vault, as the first backup copies it. */
  vaultBytes?: number | null
  excludes?: { folders: string[]; patterns: string[]; documents: number } | null
  /** Whether keys and passwords can be set in the web app. */
  store?: StoreView | null
}

/** One target and how its backups stand. */
export type BackupTargetView = {
  id: string
  kind: TargetKind
  label: string
  target: string
  enabled: boolean
  remote: boolean
  unencrypted: boolean
  settings: BackupTarget
  problem?: string | null
  /** `off`, `ok`, `running`, `failed: …`, `overdue`, `no backup yet`. */
  status: string
  running: boolean
  /** While it runs: restic looks for the repository, makes it, or backs up. */
  phase?: 'checking' | 'making' | 'backing up' | null
  /** The repository was found or made once: a missing one is then a problem, never made again on its own. */
  ready?: boolean
  /** When chiro made the repository, if it did. */
  made?: string | null
  checking: boolean
  next?: string | null
  overdue: boolean
  lastAttempt?: string | null
  last?: BackupSnapshot | null
  failure?: BackupFailure | null
  cleanup?: BackupFailure | null
  snapshots?: number | null
  restore?: RestoreResult | null
  check?: { time: string; passed: boolean; subset: string; detail?: string | null } | null
  nextRestore?: string | null
  nextCheck?: string | null
}

/** A kind of target, and the variables it needs. */
export type BackupKindView = {
  kind: TargetKind
  label: string
  remote: boolean
  /** Why it cannot be added yet. */
  unavailable?: string | null
  /** A remote kind with a target already: one account each. rclone: every remote has one. */
  taken: boolean
  variables: BackupSecret[]
  /** rclone: the remotes chiro's environment defines. */
  remotes?: RcloneRemote[]
  /** rclone: the types whose options chiro knows, to define a remote of one. */
  types?: RcloneType[]
}

/** An rclone type chiro knows: the options a remote of it needs, by rclone's names. */
export type RcloneType = { type: string; options: { option: string; required: boolean; help: string; secret?: boolean }[] }

/** An rclone remote chiro's environment defines: its name, its type, its variables by name; never a value. */
export type RcloneRemote = {
  name: string
  type: string
  variables: BackupSecret[]
  /** A target goes there already. */
  taken: boolean
}

/** A target's fields, as the page sets them; no secret. */
export type BackupTarget = {
  id?: string
  kind: TargetKind
  enabled?: boolean
  folder?: string
  url?: string
  endpoint?: string
  bucket?: string
  path?: string
  region?: string
  /** rclone: the remote's name, `pcloud` for `RCLONE_CONFIG_PCLOUD_…`. */
  remote?: string
}

/** When, how long and how often checked, once for every target. Counts of null keep every snapshot. */
export type BackupSchedule = {
  times: string[]
  keepDaily?: number | null
  keepWeekly?: number | null
  keepMonthly?: number | null
  keepYearly?: number | null
  restoreDays: number
  checkDays: number
}

/** A disk or share mounted into chiro's container. */
export type BackupPlace = { path: string; free: number; total: number; writable: boolean }

/** A test restore: every document compared with its notes file. */
export type RestoreResult = {
  time: string
  snapshot: string
  passed: boolean
  documents: number
  files: number
  bytes: number
  damaged: string[]
  damagedCount: number
  missing: string[]
  missingCount: number
  unsettled: number
  seconds: number
  error?: string | null
}

/** Why a mirror waits for the owner. */
export type MirrorPause = { reason: 'deletes' | 'vanished' | 'device'; since: string; count: number; sample: string[] }

/** A device's change on its way back as a plan. */
export type WaitingChange = {
  path: string
  kind: 'edit' | 'move' | 'delete' | 'conflict'
  to?: string | null
  doc?: string | null
  plan?: string | null
  since: string
}

/** One mirror on the Mirrors page. */
export type MirrorInfo = {
  name: string
  tierLimit?: string | null
  areas?: string[] | null
  active: boolean
  revoked?: string | null
  syncTool?: string | null
  folder: string
  documents: number
  bytes: number
  files: number
  lastSync?: string | null
  pause?: MirrorPause | null
  error?: string | null
  foreign: number
  edited: number
  changed: number
  inboxTaken: number
  inboxKnown: number
  inboxLast?: string | null
  inboxLeft: { path: string; reason: string }[]
  inboxWaiting: number
  /** Sync tools' conflict copies of chiro's files in the folder. */
  conflicts: number
  /** Write-back: a device's changes come back as plans. */
  writeBack: boolean
  waiting: WaitingChange[]
  devicePause?: MirrorPause | null
  refused: { path: string; reason: string; at: string }[]
}

/** `/api/mirrors`: the mirrors, what is wrong with mirrors.yaml, and its text. */
export type MirrorsView = {
  available: boolean
  root?: string | null
  mirrors: MirrorInfo[]
  problems: string[]
  text?: string | null
  sha256?: string | null
  /** For the form. */
  tiers: { id: string; name: string }[]
  areas: { number: string; folder: string }[]
}
