import { useEffect, useId, useRef, useState, type MouseEvent, type AnchorHTMLAttributes, type ReactNode } from 'react'
import { FLAG_WORDS, areaOf, formatDate, isQuarantined, splitFolderName, tierName } from './format.ts'
import { Icon, type IconName } from './icons.tsx'
import { navigate } from './router.ts'
import type { DocSummary } from './types.ts'

export function Loading({ what = 'Loading' }: { what?: string }) {
  return <p className="muted loading">{what}…</p>
}

export function ErrorBox({ error, onRetry }: { error: string; onRetry?: () => void }) {
  return (
    <div className="notice error" role="alert">
      <span>{error}</span>
      {onRetry && (
        <button type="button" className="small" onClick={onRetry}>
          Try again
        </button>
      )}
    </div>
  )
}

export function Notice({ kind = 'info', children }: { kind?: 'info' | 'warn' | 'error' | 'ok'; children: ReactNode }) {
  return <div className={`notice ${kind}`}>{children}</div>
}

/** An empty list or page: what is not there, and the action that fills it, when there is one. */
export function Empty({ children, icon, action }: { children: ReactNode; icon?: IconName; action?: ReactNode }) {
  return (
    <div className="empty">
      {icon && <Icon name={icon} size={28} />}
      <p>{children}</p>
      {action && <div className="empty-action">{action}</div>}
    </div>
  )
}

/** Each tier has a shape beside its colour, so it reads without colour too. */
const TIER_ICONS: Record<string, IconName> = {
  open: 'tierOpen',
  redacted: 'tierRedacted',
  ask: 'tierAsk',
  sealed: 'tierSealed',
}

/**
 * A tier: its shape in its colour, and its name. [compact] shows the shape alone, as lists do;
 * the name is then the title and a hidden span.
 */
export function TierBadge({ tier, title, compact }: { tier?: string | null; title?: string; compact?: boolean }) {
  if (!tier) return null
  const name = tierName(tier)
  const icon = TIER_ICONS[tier]
  return (
    <span className={`tier tier-${tier}${compact ? ' compact' : ''}`} title={title ?? `Tier: ${name}`}>
      {icon && <Icon name={icon} size={16} />}
      {compact ? <span className="visually-hidden">{name}</span> : <span className="tier-name">{name}</span>}
    </span>
  )
}

/** The colour tab of the Johnny.Decimal area [path] lies in; nothing outside the scheme. */
export function AreaTab({ path }: { path?: string | null }) {
  const area = areaOf(path)
  if (area === null) return null
  return <i className={`area area-${area}`} aria-hidden="true" />
}

/** A folder's last part with its number set apart; [path] is the title. [tab] adds the area's tab. */
export function FolderName({ path, name, tab }: { path: string; name?: string; tab?: boolean }) {
  const { number, label } = splitFolderName(name ?? path.split('/').pop() ?? path)
  return (
    <span className="folder-name" title={path}>
      {tab && <AreaTab path={path} />}
      {number && <span className="jd">{number}</span>}
      <span className="folder-label">{label}</span>
    </span>
  )
}

export function Flags({ flags }: { flags: string[] }) {
  if (flags.length === 0) return null
  return (
    <>
      {flags.map((f) => (
        <span key={f} className="flag" title={FLAG_HELP[f] ?? f}>
          {f.replace(/_/g, ' ')}
        </span>
      ))}
    </>
  )
}

/** The mark of a document in quarantine; what a check found is in its title. */
export function QuarantineBadge({ flags, compact }: { flags: string[]; compact?: boolean }) {
  if (flags.length === 0) return null
  const found = flags.map((f) => FLAG_WORDS[f] ?? f.replace(/_/g, ' ')).join('; ')
  return (
    <span
      className={`quarantine-badge${compact ? ' compact' : ''}`}
      title={`In quarantine: ${found}. Every AI client needs your approval to read it.`}
    >
      <Icon name="quarantine" size={13} />
      {compact ? <span className="visually-hidden">In quarantine</span> : 'Quarantine'}
    </span>
  )
}

const FLAG_HELP: Record<string, string> = {
  hidden_text: 'The PDF has text a reader does not see; clients need your approval',
  javascript: 'The PDF carries JavaScript; clients need your approval',
  injection_suspect: 'Reads like instructions to a model; at least Ask, always approval',
}

/** A folder's way down, each part a link to it in the Vault. */
export function FolderPath({ path }: { path: string }) {
  const parts = path.split('/').filter(Boolean)
  return (
    <span className="folder-path">
      {parts.map((part, i) => {
        const to = parts.slice(0, i + 1).join('/')
        return (
          <span key={to} className="folder-path-part">
            {i > 0 && <Icon name="chevronRight" size={12} />}
            <Link to={`/vault?folder=${encodeURIComponent(to)}`}>
              <FolderName path={to} name={part} tab={i === 0} />
            </Link>
          </span>
        )
      })}
    </span>
  )
}

/** The column heads over a list of DocRows, on the same grid. */
export function DocListHead({ folder = true }: { folder?: boolean }) {
  return (
    <div className="doc-head" aria-hidden="true">
      <span />
      <span>Title</span>
      <span>From</span>
      <span>{folder ? 'No.' : ''}</span>
      <span className="doc-date">Date</span>
    </div>
  )
}

/**
 * One document in a list, one line (two on a phone): its tier's shape, the title with what is
 * special about it, the correspondent, the folder's number with its area's tab, and the date.
 */
export function DocRow({ doc, extra, folder = true }: { doc: DocSummary; extra?: ReactNode; folder?: boolean }) {
  const last = doc.folder ? (doc.folder.split('/').pop() ?? '') : ''
  const { number, label } = splitFolderName(last)
  const body = (
    <>
      <span className="doc-tier">
        <TierBadge tier={doc.tier} compact />
      </span>
      <span className="doc-main">
        <span className="doc-title">{doc.title}</span>
        {doc.held && (
          <span className="flag" title="On hold: it cannot be trashed by a client, and no purge deletes it.">
            on hold
          </span>
        )}
        <QuarantineBadge flags={doc.flags} />
        {extra}
      </span>
      <span className="doc-from">{doc.correspondent}</span>
      <span className="doc-where" title={doc.folder || doc.path}>
        {folder && (
          <>
            <AreaTab path={doc.folder} />
            {number ? <span className="jd">{number}</span> : <span className="folder-label">{label || doc.path}</span>}
          </>
        )}
      </span>
      <span className="doc-date">{doc.date ? formatDate(doc.date) : ''}</span>
    </>
  )
  return doc.id ? (
    <Link to={`/documents/${doc.id}`} className={`doc-row${isQuarantined(doc) ? ' quarantined' : ''}`}>
      {body}
    </Link>
  ) : (
    <div className={`doc-row${isQuarantined(doc) ? ' quarantined' : ''}`}>{body}</div>
  )
}

/** A button with a short list of less used actions under it; a choice, Escape or a tap elsewhere closes it. */
export function Menu({
  label,
  title,
  className,
  disabled,
  children,
}: {
  label: ReactNode
  /** The button's name for a screen reader, when its label is an icon. */
  title?: string
  className?: string
  disabled?: boolean
  children: ReactNode
}) {
  const [open, setOpen] = useState(false)
  const box = useRef<HTMLDivElement>(null)
  useEffect(() => {
    if (!open) return
    const outside = (e: Event) => {
      if (!box.current?.contains(e.target as Node)) setOpen(false)
    }
    const escape = (e: KeyboardEvent) => {
      if (e.key === 'Escape') setOpen(false)
    }
    document.addEventListener('pointerdown', outside)
    document.addEventListener('keydown', escape)
    return () => {
      document.removeEventListener('pointerdown', outside)
      document.removeEventListener('keydown', escape)
    }
  }, [open])
  return (
    <div className="menu" ref={box}>
      <button
        type="button"
        className={className}
        aria-label={title}
        title={title}
        disabled={disabled}
        aria-haspopup="true"
        aria-expanded={open}
        onClick={() => setOpen(!open)}
      >
        {label}
      </button>
      {open && (
        <div className="menu-list" onClick={() => setOpen(false)}>
          {children}
        </div>
      )}
    </div>
  )
}

/**
 * A button that asks before it acts: it opens a ConfirmDialog with the question, what
 * happens, Cancel and the confirming verb. The verb is red when something is lost, unless the
 * opener is the way forward (primary): then it is primary too. The label gets its "…".
 */
export function ConfirmButton({
  label,
  confirm,
  onConfirm,
  className,
  danger,
  title,
  children,
  disabled,
}: {
  label: string
  /** The dialog's confirming button. */
  confirm: string
  /**
   * The change. While a promise it returns is on its way, the dialog stays with its buttons off; a
   * string it ends with is a refusal the dialog shows instead of closing.
   */
  onConfirm: () => unknown
  /** The opener's kind: secondary when none is given. */
  className?: string
  /** Whether something is lost; by default, unless the opener is primary. */
  danger?: boolean
  /** The dialog's question; by default the label as one. */
  title?: string
  /** What happens, in a sentence or two. */
  children?: ReactNode
  disabled?: boolean
}) {
  const [asking, setAsking] = useState(false)
  const bare = label.replace(/…$/, '')
  const red = danger ?? !(className ?? '').split(' ').includes('primary')
  return (
    <>
      <button type="button" className={className} disabled={disabled} onClick={() => setAsking(true)}>
        {bare}…
      </button>
      {asking && (
        <ConfirmDialog
          title={title ?? `${bare}?`}
          confirm={confirm}
          danger={red}
          onConfirm={async () => {
            const answer = await onConfirm()
            return typeof answer === 'string' ? answer : null
          }}
          onClose={() => setAsking(false)}
        >
          {children}
        </ConfirmDialog>
      )}
    </>
  )
}

/**
 * A question before a change that matters, in a modal dialog: what will happen, then Cancel or the
 * change. Escape, Cancel or a press beside it says no. The dialog stays while the change is sent,
 * with its button off, and shows what the server said if it refused.
 */
export function ConfirmDialog({
  title,
  confirm,
  danger,
  onConfirm,
  onClose,
  children,
}: {
  title: string
  confirm: string
  danger?: boolean
  /** Sends the change: null when done, else what went wrong. */
  onConfirm: () => Promise<string | null>
  onClose: () => void
  children: ReactNode
}) {
  const ref = useRef<HTMLDialogElement>(null)
  const id = useId()
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  // As in the Sheet: opened once; unmounting takes it out of the top layer. Focus then goes back to
  // what opened it, as a closed dialog's would.
  useEffect(() => {
    const dialog = ref.current
    const opener = document.activeElement instanceof HTMLElement ? document.activeElement : null
    if (dialog && !dialog.open) dialog.showModal()
    return () => {
      if (opener?.isConnected) opener.focus()
    }
  }, [])
  async function go() {
    setBusy(true)
    setError(null)
    const problem = await onConfirm()
    if (problem) {
      setBusy(false)
      setError(problem)
    } else {
      onClose()
    }
  }
  return (
    <dialog
      ref={ref}
      className="confirm-dialog"
      aria-labelledby={id}
      onClose={onClose}
      onClick={(e) => {
        // A press on the backdrop lands on the dialog itself; its content is a box inside it.
        if (e.target === e.currentTarget && !busy) onClose()
      }}
    >
      <div className="dialog-body">
        <h2 id={id}>{title}</h2>
        {children}
        {error && <ErrorBox error={error} />}
        <ActionBar>
          <button type="button" disabled={busy} onClick={onClose}>
            Cancel
          </button>
          <button type="button" className={danger ? 'danger' : 'primary'} disabled={busy} autoFocus onClick={() => void go()}>
            {confirm}
          </button>
        </ActionBar>
      </div>
    </dialog>
  )
}

export function Copy({ text }: { text: string }) {
  const [done, setDone] = useState(false)
  return (
    <button
      className="small"
      onClick={() => {
        navigator.clipboard?.writeText(text).then(
          () => {
            setDone(true)
            window.setTimeout(() => setDone(false), 1500)
          },
          () => undefined,
        )
      }}
    >
      {done ? 'Copied' : 'Copy'}
    </button>
  )
}

/**
 * A page's title, one sentence on what the page is for, and the page's actions on the right.
 * No icon beside the title: the navigation has those.
 */
export function PageHeader({
  title,
  description,
  more,
  moreLabel = 'How this works',
  hidden,
  children,
}: {
  title: ReactNode
  /** One sentence; more goes into [more] or the help rail. */
  description?: ReactNode
  /** What the description leaves out, in a fold under it. */
  more?: ReactNode
  moreLabel?: string
  hidden?: boolean
  children?: ReactNode
}) {
  return (
    <header className="page-header" hidden={hidden}>
      <div className="page-title">
        <h1>{title}</h1>
        {description && <p className="page-description">{description}</p>}
        {more && (
          <details className="page-more">
            <summary>{moreLabel}</summary>
            <div className="page-more-body">{more}</div>
          </details>
        )}
      </div>
      {children && <div className="page-actions">{children}</div>}
    </header>
  )
}

/**
 * A form's or a wizard's frame: the header across, then an 880 px column under the
 * title, and beside it a help rail when there is one. On a narrower screen the rail goes below.
 * Lists need no frame: they use the page's whole width.
 */
export function FormPage({
  header,
  rail,
  actions,
  children,
}: {
  header: ReactNode
  rail?: ReactNode
  /** The form's ActionBar: under the column, and on a narrow screen after the rail, so a sticky one stays to the end. */
  actions?: ReactNode
  children: ReactNode
}) {
  return (
    <div className={rail ? 'form-page with-rail' : 'form-page'}>
      <div className="form-page-head">{header}</div>
      <div className="form-page-column">
        <div className="form-page-main">{children}</div>
        {actions && <div className="form-page-actions">{actions}</div>}
      </div>
      {rail}
    </div>
  )
}

/** The help beside a form: what it needs, in a few lines. */
export function HelpRail({ title, children }: { title: string; children: ReactNode }) {
  const id = useId()
  return (
    <aside className="help-rail" aria-labelledby={id}>
      <h2 id={id}>{title}</h2>
      {children}
    </aside>
  )
}

/**
 * The buttons that end a form, a step or a dialog. The way forward is the last child
 * and stands at the right; Cancel or another secondary before it. [start] stands at the far left:
 * Back in a wizard, or a button that removes what the form edits. [sticky] keeps the bar at the
 * bottom of the screen while the form scrolls.
 */
export function ActionBar({ start, sticky, children }: { start?: ReactNode; sticky?: boolean; children?: ReactNode }) {
  return (
    <div className={sticky ? 'action-bar sticky' : 'action-bar'}>
      {start && <div className="action-start">{start}</div>}
      <div className="action-end">{children}</div>
    </div>
  )
}

/**
 * A choice among a few: an icon, a name and one line. Tiles in a `.tiles` grid are of
 * equal height. An [unavailable] tile is not a button: it is dashed and muted, and its line says
 * why, maybe with a link to the help.
 */
export function Tile({
  icon,
  name,
  line,
  pressed,
  unavailable,
  onClick,
}: {
  icon?: IconName
  name: ReactNode
  line?: ReactNode
  pressed?: boolean
  unavailable?: boolean
  onClick?: () => void
}) {
  const body = (
    <>
      {icon && <Icon name={icon} size={22} className="tile-icon" />}
      <span className="tile-name">{name}</span>
      {line && <span className="tile-line">{line}</span>}
    </>
  )
  if (unavailable) {
    return (
      <div className={icon ? 'tile off' : 'tile off no-icon'} aria-disabled="true">
        {body}
      </div>
    )
  }
  return (
    <button type="button" className={icon ? 'tile' : 'tile no-icon'} aria-pressed={pressed} onClick={onClick}>
      {body}
    </button>
  )
}

/** Where a wizard stands: one segment per step, and "Step 2 of 4 · Access" under it. */
export function Stepper({ steps, current }: { steps: string[]; current: number }) {
  return (
    <div className="stepper">
      <ol className="stepper-bar" aria-label="Steps">
        {steps.map((s, i) => (
          <li key={s} className={i < current ? 'done' : i === current ? 'current' : undefined} aria-current={i === current ? 'step' : undefined}>
            <span className="visually-hidden">
              {s}
              {i < current ? ', done' : ''}
            </span>
          </li>
        ))}
      </ol>
      <p className="stepper-text" aria-hidden="true">
        <b>
          Step {current + 1} of {steps.length}
        </b>{' '}
        · {steps[current]}
      </p>
    </div>
  )
}

/**
 * A wizard's frame: the title with an × that cancels, the steps as a bar, the step
 * itself in the form column with its help rail beside it, and a sticky action bar at the bottom.
 */
export function Wizard({
  title,
  onClose,
  closeLabel = 'Cancel',
  steps,
  current = 0,
  rail,
  actions,
  children,
}: {
  title: ReactNode
  onClose: () => void
  /** What the × does, for a screen reader and as its title. */
  closeLabel?: string
  steps?: string[]
  current?: number
  rail?: ReactNode
  /** The step's ActionBar. */
  actions?: ReactNode
  children: ReactNode
}) {
  return (
    <FormPage
      rail={rail}
      actions={actions}
      header={
        <>
          <header className="page-header wizard-head">
            <div className="page-title">
              <h1>{title}</h1>
            </div>
            <button type="button" className="ghost icon-only" aria-label={closeLabel} title={closeLabel} onClick={onClose}>
              <Icon name="close" size={20} />
            </button>
          </header>
          {steps && steps.length > 1 && <Stepper steps={steps} current={current} />}
        </>
      }
    >
      <div className="wizard-step">{children}</div>
    </FormPage>
  )
}

type LinkProps = AnchorHTMLAttributes<HTMLAnchorElement> & { to: string }

export function Link({ to, onClick, ...rest }: LinkProps) {
  function handle(event: MouseEvent<HTMLAnchorElement>) {
    onClick?.(event)
    if (event.defaultPrevented) return
    if (event.button !== 0 || event.metaKey || event.ctrlKey || event.shiftKey || event.altKey) return
    event.preventDefault()
    navigate(to)
  }
  return <a href={to} onClick={handle} {...rest} />
}
