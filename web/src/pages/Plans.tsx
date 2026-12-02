import { useState } from 'react'
import { api, message } from '../api.ts'
import { byWhom, count, relative } from '../format.ts'
import { useLoad } from '../hooks.ts'
import { NotAnAttackChecklist, PlanCard, type FlaggedFile } from '../planview.tsx'
import { navigate, useLocation } from '../router.ts'
import type { AppliedPlan, PlanView } from '../types.ts'
import { ActionBar, ConfirmButton, Empty, ErrorBox, Loading, Notice, PageHeader } from '../ui.tsx'

/** Plans waiting for review, and the applied ones with their undo. */
export default function Plans() {
  const { query } = useLocation()
  const tab = query.get('tab') === 'applied' ? 'applied' : 'waiting'
  return (
    <>
      <PageHeader title="Plans" description="Nothing changes until you apply a plan; one you do not apply expires after 24 hours." />
      <div className="tabs" role="tablist">
        <button role="tab" aria-selected={tab === 'waiting'} className={tab === 'waiting' ? 'tab active' : 'tab'} onClick={() => navigate('/plans')}>
          Waiting for review
        </button>
        <button
          role="tab"
          aria-selected={tab === 'applied'}
          className={tab === 'applied' ? 'tab active' : 'tab'}
          onClick={() => navigate('/plans?tab=applied')}
        >
          Applied
        </button>
      </div>
      {tab === 'waiting' ? <Waiting /> : <Applied />}
    </>
  )
}

function Waiting() {
  const plans = useLoad(() => api.get<PlanView[]>('/api/plans'), [])
  const [notice, setNotice] = useState<string | null>(null)
  const [error, setError] = useState<string | null>(null)
  // Yours and chiro's: everything but a client's. chiro's flag plans among them quarantine files when applied.
  const mine = plans.data?.filter((p) => !p.byClient) ?? []
  const flagging = mine.filter((p) => p.flagsInjection).length
  // chiro's flag plans, to answer "not an attack" for several at once.
  const flagPlans = plans.data?.filter((p) => p.flagsInjection) ?? []
  const [clearing, setClearing] = useState(false)
  const [busy, setBusy] = useState(false)
  // "Applying 3 of 14…" while the bulk apply runs, one plan per request.
  const [progress, setProgress] = useState<string | null>(null)

  async function notAnAttack(keys: string[]) {
    setError(null)
    setBusy(true)
    try {
      const done = await api.post<{ message?: string }>('/api/not-an-attack', { plans: keys })
      setNotice(done.message ?? 'Cleared.')
      setClearing(false)
    } catch (e) {
      setError(message(e))
    } finally {
      setBusy(false)
      plans.reload()
    }
  }

  // Your plans one at a time, oldest first, as /api/plans/apply-mine would: the page shows how far it got.
  async function applyAll() {
    setError(null)
    setNotice(null)
    setBusy(true)
    const order = [...mine].sort((a, b) => a.created.localeCompare(b.created) || a.id.localeCompare(b.id))
    const failed: string[] = []
    try {
      for (const [i, p] of order.entries()) {
        setProgress(`Applying ${i + 1} of ${order.length}…`)
        try {
          await api.post(`/api/plans/${p.id}/apply`)
        } catch (e) {
          failed.push(`${p.id.slice(-6)}: ${message(e)}`)
        }
      }
      const applied = order.length - failed.length
      const summary = `Applied ${applied} of ${count(order.length, 'plan')}.`
      if (failed.length === 0) setNotice(summary)
      else setError(`${summary} Not applied: ${failed.join('; ')}`)
    } finally {
      setProgress(null)
      setBusy(false)
      plans.reload()
    }
  }

  async function rejectAll() {
    setError(null)
    try {
      const done = await api.post<{ message?: string }>('/api/plans/reject-all')
      setNotice(done.message ?? 'Rejected.')
    } catch (e) {
      setError(message(e))
    } finally {
      plans.reload()
    }
  }

  return (
    <>
      {notice && <Notice kind="ok">{notice}</Notice>}
      {error && <ErrorBox error={error} />}
      {plans.error && <ErrorBox error={plans.error} onRetry={plans.reload} />}
      {!plans.data && !plans.error && <Loading />}
      {plans.data?.length === 0 && <Empty icon="plans">No plans waiting.</Empty>}
      {plans.data && plans.data.length > 1 && (
        <div className="bulk-actions">
          <p className="muted">
            Plans from clients are applied one by one, after you looked at them.
            {progress && (
              <span role="status">
                {' '}
                {progress}
              </span>
            )}
          </p>
          <ActionBar
            start={
              <ConfirmButton
                label="Reject all"
                title={`Reject all ${plans.data.length} plans?`}
                confirm={`Reject ${plans.data.length} plans`}
                disabled={busy}
                onConfirm={() => rejectAll()}
              >
                <p>Nothing changes in the vault.</p>
              </ConfirmButton>
            }
          >
            {flagPlans.length > 1 && (
              <button type="button" aria-expanded={clearing} disabled={busy} onClick={() => setClearing(!clearing)}>
                Not an attack… ({flagPlans.length} flagged)
              </button>
            )}
            {mine.length > 1 && (
              <ConfirmButton
                label={flagging > 0 ? `Apply all ${mine.length}, yours and chiro’s` : `Apply all ${mine.length} of yours`}
                title={`Apply ${mine.length} plans?`}
                confirm={`Apply ${mine.length} plans`}
                className="primary"
                disabled={busy}
                onConfirm={() => void applyAll()}
              >
                {flagging > 0 && (
                  <p>
                    {flagging === 1 ? 'One of them puts a file' : `${flagging} of them put files`} in quarantine.
                  </p>
                )}
              </ConfirmButton>
            )}
          </ActionBar>
        </div>
      )}
      {clearing && flagPlans.length > 0 && (
        <NotAnAttackChecklist
          files={flagPlans.map(flaggedFile)}
          plans
          busy={busy}
          onConfirm={(keys) => void notAnAttack(keys)}
          onCancel={() => setClearing(false)}
        />
      )}
      {plans.data?.map((p) => (
        <PlanCard
          key={p.id}
          plan={p}
          compact
          onDone={(outcome, msg) => {
            setNotice(outcome === 'applied' ? (msg ?? 'Applied.') : 'Plan rejected; nothing changed.')
            plans.reload()
          }}
        />
      ))}
    </>
  )
}

function Applied() {
  const history = useLoad(() => api.get<AppliedPlan[]>('/api/history?limit=60'), [])
  const [undo, setUndo] = useState<PlanView | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [notice, setNotice] = useState<string | null>(null)

  async function propose(id: string) {
    setError(null)
    try {
      setUndo(await api.post<PlanView>(`/api/plans/${id}/undo`))
      window.scrollTo(0, 0)
    } catch (e) {
      setError(message(e))
    }
  }

  return (
    <>
      <p className="lead">Undo proposes the reverse as a new plan, for review like any other.</p>
      {notice && <Notice kind="ok">{notice}</Notice>}
      {error && <ErrorBox error={error} />}
      {undo && (
        <PlanCard
          plan={undo}
          onDone={(outcome, msg) => {
            setUndo(null)
            setNotice(outcome === 'applied' ? (msg ?? 'Undone.') : 'Plan rejected; nothing changed.')
            history.reload()
          }}
        />
      )}
      {history.error && <ErrorBox error={history.error} onRetry={history.reload} />}
      {!history.data && !history.error && <Loading />}
      {history.data?.length === 0 && <Empty icon="history">Nothing applied yet.</Empty>}
      {history.data && history.data.length > 0 && (
        <table className="list phone-cards">
          <thead>
            <tr>
              <th>When</th>
              <th>By</th>
              <th>What</th>
              <th />
            </tr>
          </thead>
          <tbody>
            {history.data.map((h) => (
              <tr key={h.plan}>
                <td title={h.ts}>{relative(h.ts)}</td>
                <td data-label="By">
                  {h.byName ?? byWhom(h.by)}
                </td>
                <td>
                  {h.summary.slice(0, 3).map((s, i) => (
                    <div key={i}>{s}</div>
                  ))}
                  {h.summary.length > 3 && <div className="muted">… {h.summary.length - 3} more</div>}
                </td>
                <td className="actions">
                  {h.undoable ? (
                    <button type="button" className="ghost" onClick={() => void propose(h.plan)}>
                      Undo…
                    </button>
                  ) : (
                    <span className="muted" title="chiro's own repairs are not undone: the next sync would make them again">
                      —
                    </span>
                  )}
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
    </>
  )
}

/** A flag plan as a file to tick: its document, where the classifier looked and how sure it is. */
function flaggedFile(plan: PlanView): FlaggedFile {
  const why = (plan.why ?? [])[0]
  const where = why ? (why.page != null ? `page ${why.page}` : why.notes ? 'its notes' : 'its text') : null
  return {
    key: plan.id,
    title: why?.title ?? plan.title,
    detail: why && where ? `${where} rated ${why.score.toFixed(2)}` : undefined,
  }
}
