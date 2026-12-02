import { useState } from 'react'
import { api, message } from '../api.ts'
import { byWhom, formatDate, relative } from '../format.ts'
import { useFlight, useLoad } from '../hooks.ts'
import { PlanCard } from '../planview.tsx'
import type { Done, PlanView, TrashedFolder, TrashItem } from '../types.ts'
import { ConfirmButton, Empty, ErrorBox, FolderName, Link, Loading, Notice, PageHeader, TierBadge } from '../ui.tsx'

/** The trash: what was deleted, when the daily purge takes it, restore or delete for good. */
export default function Trash() {
  const trash = useLoad(() => api.get<TrashItem[]>('/api/trash'), [])
  // The notes of deleted folders, which bring a folder back with its settings.
  const folders = useLoad(() => api.get<TrashedFolder[]>('/api/trash/folders'), [])
  const [plan, setPlan] = useState<PlanView | null>(null)
  const [notice, setNotice] = useState<string | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [today] = useState(() => new Date().toISOString().slice(0, 10))
  const due = trash.data?.filter((t) => !t.held && t.purgeOn && t.purgeOn <= today).length ?? 0

  const [busy, flight] = useFlight()
  async function run(action: () => Promise<Done | PlanView>) {
    setError(null)
    setNotice(null)
    await flight(async () => {
      try {
        const answer = await action()
        if ('ops' in answer) setPlan(answer)
        else setNotice(answer.message ?? 'Done.')
        trash.reload()
        folders.reload()
      } catch (e) {
        setError(message(e))
      }
    })
  }

  return (
    <>
      <PageHeader
        title="Trash"
        description="Trashing only moves a document here; the daily purge deletes it once its days have run out, unless it is on hold."
      >
        {due > 0 && (
          <ConfirmButton
            label={`Delete the ${due} due`}
            title={`Delete the ${due} due now?`}
            confirm={`Delete ${due} for good`}
            onConfirm={() => run(() => api.post<Done>('/api/trash/purge-due'))}
          >
            <p>Their days in the trash have run out; the daily purge would take them anyway. This cannot be undone.</p>
          </ConfirmButton>
        )}
        {((trash.data?.length ?? 0) > 0 || (folders.data?.length ?? 0) > 0) && (
          <ConfirmButton
            label="Empty the trash"
            confirm="Delete all for good"
            onConfirm={() => run(() => api.post<Done>('/api/trash/empty', { confirm: true }))}
          >
            <p>Every document in the trash is deleted for good, whatever its days; documents on hold stay. This cannot be undone.</p>
          </ConfirmButton>
        )}
      </PageHeader>
      {notice && <Notice kind="ok">{notice}</Notice>}
      {error && <ErrorBox error={error} />}
      {plan && (
        <PlanCard
          plan={plan}
          onDone={(outcome, msg) => {
            setPlan(null)
            setNotice(outcome === 'applied' ? (msg ?? 'Restored.') : 'Plan rejected; nothing changed.')
            trash.reload()
            folders.reload()
          }}
        />
      )}
      {trash.error && <ErrorBox error={trash.error} onRetry={trash.reload} />}
      {!trash.data && !trash.error && <Loading />}
      {trash.data?.length === 0 && folders.data?.length === 0 && <Empty icon="trash">The trash is empty.</Empty>}
      {trash.data && trash.data.length > 0 && (
        <table className="list phone-cards">
          <thead>
            <tr>
              <th>Document</th>
              <th>Came from</th>
              <th>Trashed</th>
              <th>Deleted for good on</th>
              <th />
            </tr>
          </thead>
          <tbody>
            {trash.data.map((t) => (
              <tr key={t.doc.id ?? t.doc.path}>
                <td>
                  {t.doc.id ? <Link to={`/documents/${t.doc.id}`}>{t.doc.title}</Link> : t.doc.title}
                  <div className="muted">{t.doc.fileName}</div>
                  {t.replacedBy && <div className="muted">the scan before OCR</div>}
                </td>
                <td className="muted" data-label="From">
                  {t.trashedFrom ? <FolderName path={t.trashedFrom} /> : '—'}
                </td>
                <td title={t.trashedAt ?? ''} data-label="Trashed">
                  {relative(t.trashedAt)}
                  {t.trashedBy && <div className="muted">by {byWhom(t.trashedBy)}</div>}
                </td>
                <td data-label="Deleted for good on">
                  {t.held ? <span className="flag">on hold</span> : t.purgeOn ? formatDate(t.purgeOn) : '—'}
                </td>
                <td className="actions">
                  {t.doc.id && (
                    <>
                      <button type="button" className="ghost" disabled={busy} onClick={() => void run(() => api.post<PlanView>(`/api/documents/${t.doc.id}/restore`))}>
                        Restore…
                      </button>
                      {!t.held && (
                        <ConfirmButton
                          label="Delete now"
                          title={`Delete ${t.doc.title} for good?`}
                          confirm="Delete for good"
                          className="ghost"
                          onConfirm={() => run(() => api.post<Done>(`/api/trash/${t.doc.id}/purge`, { confirm: true }))}
                        >
                          <p>The file and its notes file are gone from the vault. This cannot be undone.</p>
                        </ConfirmButton>
                      )}
                    </>
                  )}
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
      {folders.error && <ErrorBox error={folders.error} onRetry={folders.reload} />}
      {folders.data && folders.data.length > 0 && (
        <>
          <h2 className="section-title">Deleted folders</h2>
          <p className="muted">
            A deleted folder leaves its folder note here, with its tier and settings. Restoring a document from it, or the
            folder itself, brings it back. The purge takes the note after the last document from the folder.
          </p>
          <table className="list phone-cards">
            <thead>
              <tr>
                <th>Folder</th>
                <th>Was in</th>
                <th>Deleted</th>
                <th>Deleted for good on</th>
                <th />
              </tr>
            </thead>
            <tbody>
              {folders.data.map((f) => (
                <tr key={f.entry}>
                  <td>
                    <FolderName path={f.folder} />
                    {f.tier && (
                      <div>
                        <TierBadge tier={f.tier} compact title={`Its folder note sets ${f.tier}`} />
                      </div>
                    )}
                  </td>
                  <td className="muted" data-label="Was in">
                    <FolderName path={f.folder.split('/').slice(0, -1).join('/')} />
                  </td>
                  <td title={f.trashedAt ?? ''} data-label="Deleted">
                    {relative(f.trashedAt)}
                    {f.trashedBy && <div className="muted">by {byWhom(f.trashedBy)}</div>}
                  </td>
                  <td data-label="Deleted for good on">
                    {f.held ? (
                      <span className="flag">on hold</span>
                    ) : f.documents > 0 ? (
                      <span className="muted">after its {f.documents === 1 ? 'document' : `${f.documents} documents`} here</span>
                    ) : f.purgeOn ? (
                      formatDate(f.purgeOn)
                    ) : (
                      '—'
                    )}
                  </td>
                  <td className="actions">
                    <button type="button" className="ghost" disabled={busy} onClick={() => void run(() => api.post<PlanView>(`/api/trash/folders/${f.entry}/restore`))}>
                      Restore…
                    </button>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </>
      )}
      {trash.data?.some((t) => t.doc.tier) && (
        <p className="muted">
          Tiers in the trash: <TierBadge tier="sealed" /> stays sealed there too; no client sees the trash.
        </p>
      )}
    </>
  )
}
