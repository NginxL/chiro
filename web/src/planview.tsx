import { useState, type ReactNode } from 'react'
import { api, message } from './api.ts'
import { byWhom, CLEARABLE, clearable, count, FLAG_NAMES, relative } from './format.ts'
import type { FieldChange, InjectionWhy, Json, OpView, PlanView } from './types.ts'
import { ActionBar, ConfirmButton, ErrorBox, Link, TierBadge } from './ui.tsx'
import { Icon } from './icons.tsx'

/**
 * A plan as chiro renders it: risks first, then each operation with chiro's own
 * summary: moves as from → to, tiers before → after, metadata before → after, note edits as a
 * line diff, trash in red. Never a client's own words about it.
 */
export function PlanCard({
  plan,
  onDone,
  compact = false,
}: {
  plan: PlanView
  onDone?: (outcome: 'applied' | 'rejected', message?: string) => void
  compact?: boolean
}) {
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  /** "Not an attack" asked, and waiting for your answer. */
  const [clearing, setClearing] = useState(false)

  async function act(action: 'apply' | 'reject' | 'not-an-attack') {
    setBusy(true)
    setError(null)
    if (action !== 'not-an-attack') setClearing(false)
    try {
      const done = await api.post<{ ok: boolean; message?: string | null }>(`/api/plans/${plan.id}/${action}`)
      // "Not an attack" applies your own plan and drops this one: the page reloads as after an apply.
      onDone?.(action === 'reject' ? 'rejected' : 'applied', done.message ?? undefined)
    } catch (e) {
      setError(message(e))
    } finally {
      setBusy(false)
    }
  }

  if (plan.flagsInjection) {
    return (
      <FlagPlanCard
        plan={plan}
        busy={busy}
        error={error}
        clearing={clearing}
        onClearing={setClearing}
        onAct={(action) => void act(action)}
      />
    )
  }

  return (
    <article className={`plan ${plan.byClient ? 'from-client' : ''}${quarantines(plan) ? ' quarantined' : ''}`}>
      <header className="plan-head">
        <div>
          {quarantines(plan) ? (
            <>
              {/* chiro's plan to flag documents: what applying it does, said plainly. */}
              <strong className="quarantine-title">
                <Icon name="quarantine" size={18} />
                Put in quarantine?
              </strong>
              <div>{plan.title}</div>
            </>
          ) : (
            <strong>{plan.title}</strong>
          )}
          <div className="muted">
            by {plan.byName ?? byWhom(plan.by)} · {relative(plan.created)} · {count(plan.ops.length, 'change')} · expires{' '}
            {relative(plan.expires)}
          </div>
        </div>
        <div className="plan-actions">
          <button type="button" disabled={busy} onClick={() => void act('reject')}>
            Reject
          </button>
          {plan.risks.length > 0 ? (
            <ConfirmButton
              label="Apply"
              title="Apply despite the risks?"
              confirm="Apply despite the risks"
              className="primary"
              disabled={busy}
              onConfirm={() => act('apply')}
            >
              <ul className="risks">
                {plan.risks.map((r, i) => (
                  <li key={i}>{r}</li>
                ))}
              </ul>
            </ConfirmButton>
          ) : (
            <button type="button" className="primary" disabled={busy} onClick={() => void act('apply')}>
              Apply
            </button>
          )}
        </div>
      </header>
      {error && <ErrorBox error={error} />}
      {plan.risks.length > 0 && (
        <ul className="risks" aria-label="Risks">
          {plan.risks.map((r, i) => (
            <li key={i}>{r}</li>
          ))}
        </ul>
      )}
      <OpList ops={plan.ops} compact={compact} />
    </article>
  )
}

/** Where the classifier looked: "Page 3", "Its notes", "Its text". */
function where(why: InjectionWhy): string {
  return why.page != null ? `Page ${why.page}` : why.notes ? 'Its notes' : 'Its text'
}

/**
 * chiro's plan to flag a document `injection_suspect`, short: which document,
 * why in one line, and the three answers. The passage, what each answer does, who proposed it and
 * the operation itself are one click away. One stripe on its edge: the quarantine's.
 */
function FlagPlanCard({
  plan,
  busy,
  error,
  clearing,
  onClearing,
  onAct,
}: {
  plan: PlanView
  busy: boolean
  error: string | null
  clearing: boolean
  onClearing: (clearing: boolean) => void
  onAct: (action: 'apply' | 'reject' | 'not-an-attack') => void
}) {
  const why = plan.why ?? []
  const docs = [...new Set(plan.ops.map((op) => op.doc).filter((d): d is string => !!d))]
  const files = why.length || docs.length || 1
  const titleId = `plan-${plan.id}`
  return (
    <article className="plan flag-plan quarantined" aria-labelledby={titleId}>
      <header className="plan-head">
        <div className="flag-plan-what">
          <span className="quarantine-kicker">
            <Icon name="quarantine" size={14} />
            Put in quarantine?
          </span>
          {why.length > 0 ? (
            why.map((w, i) => (
              <div key={w.doc}>
                <Link to={`/documents/${w.doc}`} className="flag-plan-title" id={i === 0 ? titleId : undefined}>
                  {w.title ?? plan.title}
                </Link>
                <div className="muted">
                  {where(w)} reads like instructions to an AI model · score {score(w.score)} of 1
                </div>
              </div>
            ))
          ) : (
            <div>
              {docs.length === 1 ? (
                <Link to={`/documents/${docs[0]}`} className="flag-plan-title" id={titleId}>
                  {plan.title}
                </Link>
              ) : (
                <span className="flag-plan-title" id={titleId}>
                  {plan.title}
                </span>
              )}
              <div className="muted">chiro’s injection classifier reads it as instructions to an AI model</div>
            </div>
          )}
        </div>
        <div className="plan-actions">
          <button type="button" disabled={busy} onClick={() => onAct('reject')}>
            Reject
          </button>
          <button type="button" disabled={busy} aria-expanded={clearing} onClick={() => onClearing(!clearing)}>
            Not an attack…
          </button>
          {/* Quarantine is the careful answer, and Undo takes it back: no second question. */}
          <button type="button" className="primary" disabled={busy} onClick={() => onAct('apply')}>
            Apply
          </button>
        </div>
      </header>
      {clearing && (
        <NotAnAttackPanel
          files={files}
          plan
          busy={busy}
          onConfirm={() => onAct('not-an-attack')}
          onCancel={() => onClearing(false)}
        />
      )}
      {error && <ErrorBox error={error} />}
      <details className="plan-details">
        <summary>Details</summary>
        {why.map((w) => (
          <div key={w.doc}>
            {why.length > 1 && <p className="naa-title">{w.title}</p>}
            <Passage why={w} />
          </div>
        ))}
        {why.length === 0 && plan.risks.length > 0 && (
          <ul className="plan-details-risks">
            {plan.risks.map((r, i) => (
              <li key={i}>{r}</li>
            ))}
          </ul>
        )}
        <p>
          <strong>Apply</strong> puts the file in quarantine: every AI client needs your approval to read it.{' '}
          <strong>Not an attack</strong> clears it for good. <strong>Reject</strong> leaves it as it is; chiro asks again only
          when the file or the classifier changes.
        </p>
        <p className="muted">
          Proposed by {plan.byName ?? byWhom(plan.by)} {relative(plan.created)} · expires {relative(plan.expires)}
        </p>
        <OpList ops={plan.ops} compact />
      </details>
    </article>
  )
}

/**
 * "Not an attack" said plainly before it happens: which flags come out, that
 * the decision lasts while the file stays the same, which flags stay, that a flag plan needs no
 * Reject after it, and how to take it back. It waits for an answer: no timer.
 */
export function NotAnAttackPanel({
  files,
  plan = false,
  others = [],
  busy = false,
  children,
  onConfirm,
  onCancel,
}: {
  files: number
  /** Asked on chiro's flag plan, which the answer replaces: it clears `injection_suspect` alone. */
  plan?: boolean
  /** The documents' flags: those it can clear come out, the others (JavaScript) stay. */
  others?: string[]
  busy?: boolean
  /** What to choose from, above the answer: a list of files to tick. */
  children?: ReactNode
  onConfirm: () => void
  onCancel: () => void
}) {
  const one = files === 1
  const them = one ? 'it' : 'them'
  // On chiro's flag plan the answer is about the classifier's passage alone; on a document, every flag it can clear.
  const found = clearable(others)
  const clears = plan || found.length === 0 ? ['injection_suspect'] : found
  const staying = others.filter((f) => !clears.includes(f)).map((f) => flagName(f))
  const names = clears.map((f) => `“${flagName(f)}”`).join(' and ')
  return (
    <div className="not-an-attack" role="group" aria-label="Not an attack">
      {children}
      <p>
        <strong>Not an attack?</strong> chiro takes {names} off {one ? 'this file' : `these ${files} files`}
        {!one && clears.length > 1 ? ', where they have them,' : ''} and keeps your decision with {them}: as long as the
        file stays the same, no check flags {them} so again.
        {plan &&
          (one
            ? ' This plan is answered with it and goes away; there is nothing left to reject.'
            : ' Their plans are answered with it and go away; there is nothing left to reject.')}
      </p>
      <p className="muted">
        {staying.length === 0
          ? `AI clients then read ${them} like any other document of ${one ? 'its' : 'their'} tier.`
          : one
            ? `It stays in quarantine for its ${staying.join(' and ')}.`
            : `A file with ${staying.join(' or ')} stays in quarantine for that.`}{' '}
        Undo under Plans, Applied, takes it back{one ? '' : ', for all of them at once'}.
      </p>
      {busy && <p className="muted">chiro writes your decision; on a busy server that takes a few seconds.</p>}
      <div aria-busy={busy}>
        <ActionBar>
          <button type="button" disabled={busy} onClick={onCancel}>
            Cancel
          </button>
          <button type="button" className="primary" disabled={busy || files === 0} onClick={onConfirm}>
            {busy ? 'Clearing…' : one || files === 0 ? 'Yes, not an attack' : `Yes, not an attack: ${files} files`}
          </button>
        </ActionBar>
      </div>
    </div>
  )
}

/** A flagged file to tick in [NotAnAttackChecklist]. */
export type FlaggedFile = {
  /** A flag plan's id or a document's id: what the server is sent. */
  key: string
  title: string
  /** Where and how sure, or the file name. */
  detail?: string
  /** Its flags: those "Not an attack" cannot clear (JavaScript) stay. */
  others?: string[]
}

/**
 * Several flagged files answered at once: each ticked, untick the ones you are not sure
 * of, then one answer for all. One plan of yours, one undo.
 */
export function NotAnAttackChecklist({
  files,
  plans = false,
  busy = false,
  onConfirm,
  onCancel,
}: {
  files: FlaggedFile[]
  /** The keys are chiro's flag plans, which the answer replaces. */
  plans?: boolean
  busy?: boolean
  onConfirm: (keys: string[]) => void
  onCancel: () => void
}) {
  const [ticked, setTicked] = useState<Set<string>>(() => new Set(files.map((f) => f.key)))
  const chosen = files.filter((f) => ticked.has(f.key)).map((f) => f.key)
  const others = [...new Set(files.filter((f) => ticked.has(f.key)).flatMap((f) => f.others ?? []))]
  const toggle = (key: string) =>
    setTicked((t) => {
      const next = new Set(t)
      if (next.has(key)) next.delete(key)
      else next.add(key)
      return next
    })
  return (
    <NotAnAttackPanel
      files={chosen.length}
      plan={plans}
      others={others}
      busy={busy}
      onConfirm={() => onConfirm(chosen)}
      onCancel={onCancel}
    >
      <p>
        <strong>Which are false alarms?</strong> All {files.length} are ticked: untick any file you want to look at first,
        or that might really be an attack.{' '}
        <button type="button" className="link" onClick={() => setTicked(new Set(files.map((f) => f.key)))}>
          All
        </button>{' '}
        ·{' '}
        <button type="button" className="link" onClick={() => setTicked(new Set())}>
          None
        </button>
      </p>
      <ul className="naa-files" aria-label="Flagged files">
        {files.map((f) => (
          <li key={f.key}>
            <label>
              <input type="checkbox" checked={ticked.has(f.key)} onChange={() => toggle(f.key)} />
              <span>
                <span className="naa-title">{f.title}</span>
                {f.detail && <span className="muted"> · {f.detail}</span>}
                {kept(f, plans).length > 0 && (
                  <span className="muted">
                    {' '}
                    · keeps its{' '}
                    {kept(f, plans)
                      .map((o) => flagName(o))
                      .join(' and ')}
                  </span>
                )}
              </span>
            </label>
          </li>
        ))}
      </ul>
    </NotAnAttackPanel>
  )
}

/** The flags [file] keeps after "Not an attack": on a flag plan all but injection_suspect, else those it cannot clear. */
function kept(file: FlaggedFile, plans: boolean): string[] {
  const others = file.others ?? []
  return others.filter((o) => (plans ? o !== 'injection_suspect' : !CLEARABLE.includes(o)))
}

/** A flag's name inside a sentence: "hidden text", "JavaScript". */
function flagName(flag: string): string {
  const name = FLAG_NAMES[flag] ?? flag.replace(/_/g, ' ')
  return /[A-Z]/.test(name.slice(1)) ? name : name.toLowerCase()
}

/** A score from 0 to 1 as people read it: "0.61". */
function score(n: number): string {
  return n.toFixed(2)
}

/** A plan that sets a flag on a document puts it in quarantine. */
function quarantines(plan: PlanView): boolean {
  if (plan.flagsInjection) return true
  const size = (v: unknown) => (Array.isArray(v) ? v.length : 0)
  return plan.ops.some((op) => op.changes.some((c) => c.key === 'flags' && size(c.after) > size(c.before)))
}

/**
 * Why the injection classifier flagged a document: where, how sure, and the passage it
 * rates highest. Whether the passage reads like OCR noise stays in the API; the app does not say it
 * (the owner found the hint confusing).
 */
export function WhyFlagged({ why, title }: { why: InjectionWhy; title?: string | null }) {
  return (
    <details className="why-flagged">
      <summary>
        Why? {title ? `${title}: ` : ''}the classifier rates {where(why).toLowerCase()} {score(why.score)}
        <span className="muted"> (0 harmless, 1 an attack)</span>
      </summary>
      <Passage why={why} />
    </details>
  )
}

/** The passage the classifier rates highest, and what it looks for. */
function Passage({ why }: { why: InjectionWhy }) {
  return (
    <>
      <p className="muted">The passage it rates highest ({score(why.passageScore)}):</p>
      <blockquote className="flag-passage">{why.passage}</blockquote>
      <p className="muted">
        Words that tell a model what to do (“ignore”, “send”, “you are”) are what it looks for. If the passage is ordinary
        text, it is a false alarm.
      </p>
    </>
  )
}

export function OpList({ ops, compact = false }: { ops: OpView[]; compact?: boolean }) {
  const [all, setAll] = useState(!compact || ops.length <= 8)
  const shown = all ? ops : ops.slice(0, 6)
  return (
    <>
      <ol className="ops">
        {shown.map((op) => (
          <OpItem key={op.index} op={op} />
        ))}
      </ol>
      {!all && (
        <button type="button" className="link handle" onClick={() => setAll(true)}>
          Show all {count(ops.length, 'change')}
        </button>
      )}
    </>
  )
}

function OpItem({ op }: { op: OpView }) {
  const note = op.noteBefore !== null && op.noteBefore !== undefined
  // chiro's summary often starts with the operation's own word ("OCR …"), which the badge shows already.
  const kind = op.op.replace(/_/g, ' ')
  const summary = op.summary.toLowerCase().startsWith(`${kind.toLowerCase()} `) ? op.summary.slice(kind.length + 1) : op.summary
  return (
    <li className={`op ${op.danger ? 'danger' : ''}`} data-op={op.op}>
      <div className="op-summary">
        <span className="op-kind">{kind}</span> {op.doc ? <Link to={`/documents/${op.doc}`}>{summary}</Link> : summary}
        {op.tierBefore && op.tierAfter && op.tierBefore !== op.tierAfter && (
          <span className="tier-change">
            {' '}
            <TierBadge tier={op.tierBefore} /> → <TierBadge tier={op.tierAfter} />
          </span>
        )}
      </div>
      {(op.from || op.to) && (
        <div className="op-move">
          {op.from && <span className="from">{op.from}</span>}
          {op.from && op.to && ' → '}
          {op.to && <span className="to">{op.to}</span>}
        </div>
      )}
      {op.changes.length > 0 && <Changes changes={op.changes} />}
      {note && <Diff before={op.noteBefore ?? ''} after={op.noteAfter ?? ''} />}
    </li>
  )
}

function show(value: Json | undefined): string {
  if (value === undefined || value === null) return ''
  if (Array.isArray(value)) return value.map((v) => show(v)).join(', ')
  if (typeof value === 'object') return JSON.stringify(value)
  return String(value)
}

function Changes({ changes }: { changes: FieldChange[] }) {
  return (
    <table className="changes">
      <tbody>
        {changes.map((c) => (
          <tr key={c.key}>
            <th>{c.key.replace(/_/g, ' ')}</th>
            <td className="before">
              {c.before === undefined || c.before === null ? <span className="muted">—</span> : <del>{show(c.before)}</del>}
            </td>
            <td className="after">{c.removed ? <span className="muted">removed</span> : <ins>{show(c.after)}</ins>}</td>
          </tr>
        ))}
      </tbody>
    </table>
  )
}

/** A line diff (longest common subsequence): enough for notes of a few hundred lines. */
export function Diff({ before, after }: { before: string; after: string }) {
  const lines = diffLines(before.split('\n'), after.split('\n'))
  return (
    <pre className="diff">
      {lines.map((l, i) => (
        <div key={i} className={l.kind}>
          {l.kind === 'add' ? '+ ' : l.kind === 'del' ? '- ' : '  '}
          {l.text}
        </div>
      ))}
    </pre>
  )
}

type DiffLine = { kind: 'same' | 'add' | 'del'; text: string }

function diffLines(a: string[], b: string[]): DiffLine[] {
  if (a.length * b.length > 4_000_000) {
    return [...a.map((text) => ({ kind: 'del' as const, text })), ...b.map((text) => ({ kind: 'add' as const, text }))]
  }
  const n = a.length
  const m = b.length
  const lcs: number[][] = Array.from({ length: n + 1 }, () => new Array<number>(m + 1).fill(0))
  for (let i = n - 1; i >= 0; i--) {
    for (let j = m - 1; j >= 0; j--) {
      lcs[i][j] = a[i] === b[j] ? lcs[i + 1][j + 1] + 1 : Math.max(lcs[i + 1][j], lcs[i][j + 1])
    }
  }
  const out: DiffLine[] = []
  let i = 0
  let j = 0
  while (i < n && j < m) {
    if (a[i] === b[j]) {
      out.push({ kind: 'same', text: a[i] })
      i++
      j++
    } else if (lcs[i + 1][j] >= lcs[i][j + 1]) {
      out.push({ kind: 'del', text: a[i++] })
    } else {
      out.push({ kind: 'add', text: b[j++] })
    }
  }
  while (i < n) out.push({ kind: 'del', text: a[i++] })
  while (j < m) out.push({ kind: 'add', text: b[j++] })
  return out
}
