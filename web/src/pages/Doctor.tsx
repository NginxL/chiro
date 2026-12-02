import { useEffect, useState } from 'react'
import { api, CHANGED, message } from '../api.ts'
import { count, relative } from '../format.ts'
import { useFlight, useLoad } from '../hooks.ts'
import { PlanCard } from '../planview.tsx'
import type { DoctorFinding, DoctorKind, DoctorRunning, DoctorState, PlanView } from '../types.ts'
import { Empty, ErrorBox, Link, Loading, Notice, PageHeader } from '../ui.tsx'

/** How many findings of a kind show before "Show all". */
const SHOWN = 25

/**
 * The doctor: the vault checked against its format, as `chiro doctor` does it. The last
 * check stays until the next; one runs at a time, can be cancelled, and runs by itself once a day.
 */
export default function Doctor() {
  const doctor = useLoad(() => api.get<DoctorState>('/api/doctor'), [])
  const [state, setState] = useState<DoctorState | null>(null)
  const [error, setError] = useState<string | null>(null)
  const current = state ?? doctor.data ?? null
  const running = current?.running ?? null

  // While a check runs, ask how far it is; when it ends, the page shows its report.
  useEffect(() => {
    if (!running) return
    const timer = window.setInterval(() => {
      api.get<DoctorState>('/api/doctor').then((next) => {
        setState(next)
        if (!next.running) window.dispatchEvent(new Event(CHANGED))
      }, () => undefined)
    }, 1500)
    return () => window.clearInterval(timer)
  }, [running])

  const [busy, run] = useFlight()
  async function act(path: string) {
    setError(null)
    await run(async () => {
      try {
        setState(await api.post<DoctorState>(path))
      } catch (e) {
        setError(message(e))
      }
    })
  }

  const last = current?.last ?? null
  const problems = last?.kinds.filter((k) => !k.notice) ?? []
  const notices = last?.kinds.filter((k) => k.notice) ?? []
  return (
    <>
      <PageHeader
        title="Doctor"
        description="chiro checks the vault against its format; it only reads."
        moreLabel="What it checks"
        more={
          <p>
            Folder and file names, notes files and hashes, the schemas, tiers, hidden content in PDFs, and gaps in the numbers.
            {current?.scheduled &&
              ' It also checks by itself once a day after the full scan, and pushes new problems to your phone when pushes are set up.'}
          </p>
        }
      >
        {current && !running && (
          <button type="button" className="primary" disabled={busy} onClick={() => void act('/api/doctor/run')}>
            Check now
          </button>
        )}
      </PageHeader>
      {error && <ErrorBox error={error} />}
      {doctor.error && <ErrorBox error={doctor.error} onRetry={doctor.reload} />}
      {!current && !doctor.error && <Loading />}
      {running && <Progress running={running} onCancel={() => void act('/api/doctor/cancel')} />}
      {current?.failed && !running && <Notice kind="error">The last check failed: {current.failed}</Notice>}
      {current && !last && !running && <Empty icon="doctor">No check yet. “Check now” starts one.</Empty>}
      {last && (
        <>
          <p className="muted" role="status">
            Last checked <span title={last.finished}>{relative(last.finished)}</span>
            {last.trigger === 'schedule' ? ' (daily check)' : ''} in {seconds(last.millis)}:{' '}
            {count(last.documents, 'document')}, {count(last.folderNotes, 'folder note')}.
            {!last.tiers && ' No policies.yaml chiro can read: tiers were not checked.'}
          </p>
          {last.problems === 0 ? (
            <Notice kind="ok">No problems.{last.notices > 0 && ` ${count(last.notices, 'notice')}, valid but worth a look.`}</Notice>
          ) : (
            <Notice kind="warn">
              {count(last.problems, 'problem')}
              {last.notices > 0 && `, ${count(last.notices, 'notice')}`}.
            </Notice>
          )}
          {problems.length > 0 && (
            <section className="panel" aria-labelledby="doctor-problems">
              <h2 id="doctor-problems">Problems</h2>
              {problems.map((k) => (
                <Kind key={k.code} kind={k} />
              ))}
            </section>
          )}
          {notices.length > 0 && (
            <section className="panel" aria-labelledby="doctor-notices">
              <h2 id="doctor-notices">Notices</h2>
              <p className="muted">Valid by the vault format; they do not fail the check.</p>
              {notices.map((k) => (
                <Kind key={k.code} kind={k} />
              ))}
            </section>
          )}
          {last.repairs.length > 0 && (
            <section className="panel" aria-labelledby="doctor-repairs">
              <h2 id="doctor-repairs">chiro repairs these itself</h2>
              <p className="muted">At its next sync, as one plan of its own.</p>
              <ul>
                {last.repairs.map((r) => (
                  <li key={r} className="break">
                    {r}
                  </li>
                ))}
              </ul>
            </section>
          )}
        </>
      )}
    </>
  )
}

function seconds(millis: number): string {
  return millis < 1000 ? `${millis} ms` : `${(millis / 1000).toFixed(millis < 10000 ? 1 : 0)} s`
}

const STEPS: Record<string, string> = {
  queued: 'Waiting to start',
  structure: 'Reading what the last scan found',
  schemas: 'Checking notes, schemas and tiers',
  numbers: 'Looking for gaps in the numbers',
  pdfs: 'Checking PDFs for hidden content',
}

function Progress({ running, onCancel }: { running: DoctorRunning; onCancel: () => void }) {
  const pct = running.total > 0 ? Math.round((100 * running.done) / running.total) : 0
  return (
    <Notice kind="info">
      <strong>
        {running.trigger === 'schedule' ? 'The daily check runs' : 'Checking'}: {STEPS[running.step] ?? running.step}
        {running.total > 0 && ` (${running.done} of ${running.total})`}
      </strong>
      {running.total > 0 && (
        <div className="progress" role="progressbar" aria-valuenow={pct} aria-valuemin={0} aria-valuemax={100}>
          <span style={{ width: `${pct}%` }} />
        </div>
      )}
      <span className="muted">
        Started <span title={running.started}>{relative(running.started)}</span>. PDFs checked before are not opened again.
      </span>
      <span>
        <button disabled={running.cancelling} onClick={onCancel}>
          {running.cancelling ? 'Cancelling…' : 'Cancel'}
        </button>
      </span>
    </Notice>
  )
}

/** One kind of finding: what it means, what to do, and where. */
function Kind({ kind }: { kind: DoctorKind }) {
  const [all, setAll] = useState(false)
  const shown = all ? kind.findings : kind.findings.slice(0, SHOWN)
  return (
    <details className="doctor-kind" open={kind.findings.length <= 5}>
      <summary>
        <strong>{kind.label}</strong> <span className="muted">({kind.findings.length})</span>
      </summary>
      <p>
        <Prose text={kind.meaning} />
      </p>
      <p>
        <span className="muted">What to do: </span>
        <Prose text={kind.action} />
      </p>
      {kind.code === 'flags_missing' && <ProposeFlags />}
      <ul className="doctor-findings">
        {shown.map((f) => (
          <li key={f.path}>
            <Where finding={f} />
            <div className="muted break">{f.message}</div>
          </li>
        ))}
      </ul>
      {kind.findings.length > shown.length && (
        <button type="button" className="link handle" onClick={() => setAll(true)}>
          Show all {kind.findings.length}
        </button>
      )}
    </details>
  )
}

/** Text with `names` in backticks, as code. */
function Prose({ text }: { text: string }) {
  return (
    <>
      {text.split('`').map((part, i) =>
        i % 2 === 1 ? (
          <code key={i}>{part}</code>
        ) : (
          part
        ),
      )}
    </>
  )
}

/** A document's page, a folder in the Vault, or the path as it is. */
function Where({ finding }: { finding: DoctorFinding }) {
  if (finding.document) {
    return (
      <Link to={`/documents/${finding.document}`} className="break">
        {finding.path}
      </Link>
    )
  }
  const folder = folderOf(finding.path)
  if (folder) {
    return (
      <Link to={`/vault?folder=${encodeURIComponent(folder)}`} className="break">
        {finding.path}
      </Link>
    )
  }
  return <code className="break">{finding.path}</code>
}

/** The folder of the Vault a path names: itself when it is a folder of the filed area, else the one it lies in. */
function folderOf(path: string): string | null {
  if (path.startsWith('.') || path.startsWith('00-09') || !/^\d0-\d9 /.test(path)) return null
  const last = path.split('/').pop() ?? ''
  return /\.[a-z0-9]{1,5}$/i.test(last) ? path.split('/').slice(0, -1).join('/') : path
}

/** The missing flags as one plan, shown here for review (what `chiro flags` proposes). */
function ProposeFlags() {
  const [plan, setPlan] = useState<PlanView | null>(null)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const [done, setDone] = useState<string | null>(null)

  async function propose() {
    setBusy(true)
    setError(null)
    try {
      setPlan(await api.post<PlanView>('/api/doctor/flags'))
      window.dispatchEvent(new Event(CHANGED))
    } catch (e) {
      setError(message(e))
    } finally {
      setBusy(false)
    }
  }

  if (done) return <Notice kind="ok">{done} The next check no longer lists them.</Notice>
  if (plan) {
    return (
      <PlanCard
        plan={plan}
        onDone={(outcome) => {
          setPlan(null)
          setDone(outcome === 'applied' ? 'Flags added.' : 'Plan rejected; nothing changed.')
          window.dispatchEvent(new Event(CHANGED))
        }}
      />
    )
  }
  return (
    <p>
      <button disabled={busy} onClick={() => void propose()}>
        Propose the flags as a plan
      </button>
      {error && <ErrorBox error={error} />}
    </p>
  )
}
