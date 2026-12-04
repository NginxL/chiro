import { useEffect, useId, useState } from 'react'
import { api, message } from '../api.ts'
import { MAIL_GUIDE } from '../docs.ts'
import { count, formatDate, relative } from '../format.ts'
import { useFlight, useLoad } from '../hooks.ts'
import { Icon } from '../icons.tsx'
import { KeyField, KeySource, StoreNotice } from '../keys.tsx'
import type { Done, MailAccountView, MailFolderRule, MailPageView, MailTestView, StoreView } from '../types.ts'
import { ActionBar, ConfirmButton, Empty, ErrorBox, Loading, Notice, PageHeader } from '../ui.tsx'

/** A name as an id: small letters, digits and single dashes, a letter first. */
function slug(name: string) {
  return name
    .toLowerCase()
    .replace(/[^a-z0-9]+/g, '-')
    .replace(/^[^a-z]+|-+$/g, '')
    .slice(0, 32)
    .replace(/-+$/, '')
}

/** The password's variable for an account id, as the server makes it. */
function passwordVariable(id: string) {
  return `CHIRO_MAIL_${id.toUpperCase().replace(/-/g, '_')}_PASSWORD`
}

const TAKES: Record<MailFolderRule['take'], string> = {
  attachments: 'The attachments',
  markdown: 'The attachments and the mail, with its text',
  pdf: 'The attachments and the mail, as a PDF',
}

const AFTERS: Record<MailFolderRule['after'], string> = {
  leave: 'Leave it as it is',
  read: 'Mark it read',
  move: 'Move it to a folder',
}

/** The mail accounts chiro reads: what a mail brings waits in the inbox, like an upload. */
export default function Mail() {
  const mail = useLoad(() => api.get<MailPageView>('/api/mail'), [])
  const [notice, setNotice] = useState<string | null>(null)
  const [open, setOpen] = useState<string | null>(null)
  const [adding, setAdding] = useState(false)
  const accounts = mail.data?.accounts
  // While chiro looks at an account, the page follows: what the look found shows without a reload.
  const looking = accounts?.some((a) => a.running) ?? false
  const reload = mail.reload
  useEffect(() => {
    if (!looking) return
    const timer = window.setTimeout(reload, 2000)
    return () => window.clearTimeout(timer)
    // Each answer that still shows a look starts the next wait.
  }, [looking, mail.data]) // oxlint-disable-line react-hooks/exhaustive-deps -- reload is a new function on every render

  return (
    <>
      <PageHeader
        title="Mail"
        description="Mail accounts chiro reads. What a mail brings waits in the inbox, like an upload: nothing is filed by itself."
        moreLabel="How chiro treats mail"
        more={
          <>
            <p>
              chiro signs in to each account over IMAP, with TLS, and looks at the folders you name. It takes a mail’s
              attachments into the inbox, and the mail itself where a folder’s rule says so. Every document gets the same
              checks as an upload, and a plan you approve before it is filed.
            </p>
            <p>
              Anyone can send you mail, so chiro treats each one as written by a stranger: it follows no link, loads no
              picture, opens no archive, and holds back what exceeds an account’s daily limit. It never deletes a mail.{' '}
              <a href={MAIL_GUIDE} target="_blank" rel="noopener">
                The operations guide
              </a>{' '}
              has the details.
            </p>
          </>
        }
      >
        {!adding && mail.data?.editable && (
          <button type="button" className="primary" onClick={() => setAdding(true)}>
            <Icon name="plus" size={16} />
            Add an account
          </button>
        )}
      </PageHeader>
      {notice && <Notice kind="ok">{notice}</Notice>}
      {adding && (
        <AddAccount
          taken={accounts?.map((a) => a.id) ?? []}
          onAdded={(id, msg) => {
            setAdding(false)
            setNotice(msg)
            setOpen(id)
            mail.reload()
          }}
          onCancel={() => setAdding(false)}
        />
      )}
      {mail.error && <ErrorBox error={mail.error} onRetry={mail.reload} />}
      {!mail.data && !mail.error && <Loading />}
      <StoreNotice store={mail.data?.store} />
      {accounts?.length === 0 && !adding && (
        <Empty icon="mail">
          No mail account yet. Add one, and the invoices and letters that reach it by mail wait in the inbox without a
          forward or a download.
        </Empty>
      )}
      {accounts?.map((a) => (
        <AccountCard
          // A saved account starts its form anew from what chiro now holds.
          key={`${a.id}:${JSON.stringify([a.name, a.host, a.port, a.security, a.user, a.enabled, a.folders, a.dailyLimit, a.senders, a.authserv])}`}
          a={a}
          store={mail.data?.store}
          maxMegabytes={mail.data?.maxMegabytes ?? 25}
          open={open === a.id}
          onToggle={() => setOpen(open === a.id ? null : a.id)}
          onChanged={(msg) => {
            setNotice(msg)
            mail.reload()
          }}
          onReload={mail.reload}
        />
      ))}
      {mail.data && mail.data.accounts.length > 0 && mail.data.editable && (
        <Rhythm
          key={mail.data.everyMinutes}
          everyMinutes={mail.data.everyMinutes}
          onChanged={(msg) => {
            setNotice(msg)
            mail.reload()
          }}
        />
      )}
    </>
  )
}

/** How an account stands, in a line: on or off, when chiro last looked, what it took today. */
function Standing({ a }: { a: MailAccountView }) {
  if (!a.enabled) return <>off</>
  if (a.running) return <>chiro looks at it now</>
  if (!a.lastLook) return <>not looked at yet</>
  return (
    <>
      <span title={a.lastLook}>looked {relative(a.lastLook)}</span>
      {' · '}
      today {a.taken} of {count(a.allowed, 'document')}
    </>
  )
}

function AccountCard({
  a,
  store,
  maxMegabytes,
  open,
  onToggle,
  onChanged,
  onReload,
}: {
  a: MailAccountView
  store?: StoreView | null
  maxMegabytes: number
  open: boolean
  onToggle: () => void
  onChanged: (message: string) => void
  onReload: () => void
}) {
  const [name, setName] = useState(a.name)
  const [host, setHost] = useState(a.host)
  const [port, setPort] = useState(a.port ? String(a.port) : '')
  const [security, setSecurity] = useState<string>(a.security)
  const [user, setUser] = useState(a.user)
  const [enabled, setEnabled] = useState(a.enabled)
  const [folders, setFolders] = useState<MailFolderRule[]>(a.folders)
  const [dailyLimit, setDailyLimit] = useState(String(a.dailyLimit))
  const [senders, setSenders] = useState(a.senders.join('\n'))
  const [authserv, setAuthserv] = useState(a.authserv ?? '')
  const [error, setError] = useState<string | null>(null)
  const [test, setTest] = useState<MailTestView | null>(null)
  const [busy, run] = useFlight()
  const foldersId = useId()

  const senderList = senders
    .split(/[\n,;]+/)
    .map((s) => s.trim())
    .filter(Boolean)
  const body = {
    name,
    host,
    port: port.trim() ? Number(port) : null,
    security,
    user,
    enabled,
    folders,
    dailyLimit: Number(dailyLimit),
    senders: senderList,
    authserv: authserv.trim() || null,
  }
  const before = {
    name: a.name,
    host: a.host,
    port: a.port ?? null,
    security: a.security,
    user: a.user,
    enabled: a.enabled,
    folders: a.folders,
    dailyLimit: a.dailyLimit,
    senders: a.senders,
    authserv: a.authserv ?? null,
  }
  const changed = JSON.stringify(body) !== JSON.stringify(before)
  const moved = host.trim() !== a.host || user.trim() !== a.user
  const numbers = Number.isInteger(body.dailyLimit) && (body.port === null || Number.isInteger(body.port))
  const savable = changed && numbers && name.trim() !== '' && host.trim() !== '' && user.trim() !== '' && folders.length > 0

  async function post(path: string, payload: unknown = {}) {
    setError(null)
    await run(async () => {
      try {
        const done = await api.post<Done>(path, payload)
        onChanged(done.message ?? 'Saved.')
      } catch (e) {
        setError(message(e))
      }
    })
  }

  async function runTest() {
    setError(null)
    setTest(null)
    await run(async () => {
      try {
        setTest(await api.post<MailTestView>(`/api/mail/accounts/${a.id}/test`, {}))
      } catch (e) {
        setError(message(e))
      }
    })
  }

  function setFolder(index: number, change: Partial<MailFolderRule>) {
    setFolders(folders.map((f, i) => (i === index ? { ...f, ...change } : f)))
  }

  return (
    <article className={a.enabled ? 'panel client' : 'panel client inactive'}>
      <header className="plan-head">
        <div>
          <strong>{a.name}</strong> {!a.enabled && <span className="flag">off</span>}
          <div className="muted">
            <Icon name="mail" size={15} /> {a.user} at <code>{a.host}</code> · password <KeySource secret={a.password} />
          </div>
          <div className="muted provider-month">
            <Standing a={a} />
            {a.lastTaken && <span title={a.lastTaken}> · last document {relative(a.lastTaken)}</span>}
          </div>
        </div>
        <button type="button" className="ghost" onClick={onToggle} aria-expanded={open}>
          {open ? 'Close' : 'Manage'}
        </button>
      </header>
      {a.enabled && a.failure && !a.running && <Notice kind="error">{a.failure}</Notice>}
      {a.held && (
        <Notice kind="warn">
          <span>
            {a.name} brought {count(a.taken, 'document')} today, which is its daily limit.{' '}
            {a.waiting > 0 && <>{count(a.waiting, 'more mail waits', 'more mails wait')} in the mailbox, untouched. </>}
            If this is mail you expect, let more in; if not, look at the inbox first.
          </span>
          <ConfirmButton
            label={`Let ${a.dailyLimit} more in today`}
            title={`Let ${a.name} bring ${a.dailyLimit} more today?`}
            confirm="Let them in"
            danger={false}
            className="small"
            onConfirm={() => post(`/api/mail/accounts/${a.id}/lift`)}
          >
            <p>
              chiro takes up to {count(a.dailyLimit, 'more document')} from this account today. They wait in the inbox like
              the others: nothing is filed by itself.
            </p>
          </ConfirmButton>
        </Notice>
      )}
      {a.notes.map((n) => (
        <Notice key={n}>{n}</Notice>
      ))}
      {open && (
        <div className="client-body">
          <KeyField
            secret={a.password}
            store={store}
            label="Password"
            help="An app password, where your provider offers them: one made for chiro alone, which you can take back without changing your own."
            warning="chiro reads no mail from this account until it has a password again."
            onChanged={(msg) => {
              onChanged(msg)
              // With a password, the account can be looked at right away.
              void api.post<Done>(`/api/mail/accounts/${a.id}/check`, {}).then(onReload, () => undefined)
            }}
          />
          <div className="form-grid hinted">
            <label>
              Name
              <input value={name} onChange={(e) => setName(e.target.value)} maxLength={80} />
            </label>
            <label>
              Server
              <input value={host} onChange={(e) => setHost(e.target.value)} spellCheck={false} placeholder="imap.example.net" />
              <span className="setting-help">Its IMAP server, as your provider names it.</span>
            </label>
            <label>
              Port
              <input
                value={port}
                onChange={(e) => setPort(e.target.value)}
                inputMode="numeric"
                placeholder={security === 'starttls' ? '143' : '993'}
              />
            </label>
            <label>
              Encryption
              <select value={security} onChange={(e) => setSecurity(e.target.value)}>
                <option value="tls">TLS from the first byte</option>
                <option value="starttls">STARTTLS</option>
              </select>
              <span className="setting-help">chiro never signs in without one of them, and checks the certificate.</span>
            </label>
            <label>
              Login name
              <input value={user} onChange={(e) => setUser(e.target.value)} spellCheck={false} autoCapitalize="off" />
              <span className="setting-help">Usually your address.</span>
            </label>
            <label>
              Daily limit
              <input value={dailyLimit} onChange={(e) => setDailyLimit(e.target.value)} inputMode="numeric" />
              <span className="setting-help">
                Documents a day. What comes after waits in the mailbox until you let it in: a flood of mail cannot fill your
                inbox.
              </span>
            </label>
          </div>
          {moved && a.password.source === 'app' && (
            <p className="setting-help warn">
              Its password was set here for {a.user} at {a.host}: saving another login clears it, and you set it again.
            </p>
          )}

          <fieldset className="mail-folders">
            <legend>Folders</legend>
            <datalist id={foldersId}>
              {(test?.folders ?? []).map((f) => (
                <option key={f} value={f} />
              ))}
            </datalist>
            {folders.map((f, i) => (
              <div className="form-grid hinted mail-folder" key={i}>
                <label>
                  Folder
                  <input
                    value={f.folder}
                    list={foldersId}
                    onChange={(e) => setFolder(i, { folder: e.target.value })}
                    spellCheck={false}
                    placeholder="INBOX"
                  />
                </label>
                <label>
                  chiro takes
                  <select value={f.take} onChange={(e) => setFolder(i, { take: e.target.value as MailFolderRule['take'] })}>
                    {Object.entries(TAKES).map(([value, label]) => (
                      <option key={value} value={value}>
                        {label}
                      </option>
                    ))}
                  </select>
                </label>
                <label>
                  Then
                  <select value={f.after} onChange={(e) => setFolder(i, { after: e.target.value as MailFolderRule['after'] })}>
                    {Object.entries(AFTERS).map(([value, label]) => (
                      <option key={value} value={value}>
                        {label}
                      </option>
                    ))}
                  </select>
                </label>
                {f.after === 'move' && (
                  <label>
                    Move it to
                    <input
                      value={f.moveTo ?? ''}
                      list={foldersId}
                      onChange={(e) => setFolder(i, { moveTo: e.target.value })}
                      spellCheck={false}
                      placeholder="chiro"
                    />
                    <span className="setting-help">chiro makes the folder if the account has none of that name.</span>
                  </label>
                )}
                <div className="mail-folder-end">
                  <label className="check">
                    <input type="checkbox" checked={f.existing} onChange={(e) => setFolder(i, { existing: e.target.checked })} />{' '}
                    Also the mail already in it
                  </label>
                  {folders.length > 1 && (
                    <button type="button" className="ghost small" onClick={() => setFolders(folders.filter((_, x) => x !== i))}>
                      Remove this folder
                    </button>
                  )}
                </div>
              </div>
            ))}
            <p className="setting-help">
              A mail is the sender’s text: with the mail itself, that text becomes a document. “Also the mail already in it”
              counts when chiro reads a folder for the first time; later it goes on where it stopped. Mails over{' '}
              {maxMegabytes} MiB stay where they are.
            </p>
            <button
              type="button"
              className="small"
              onClick={() => setFolders([...folders, { folder: '', take: 'attachments', after: 'leave', moveTo: null, existing: false }])}
            >
              <Icon name="plus" size={14} /> Add a folder
            </button>
          </fieldset>

          <fieldset className="mail-folders">
            <legend>Senders</legend>
            <div className="form-grid hinted">
              <label>
                Only mail from
                <textarea
                  rows={Math.min(8, Math.max(3, senderList.length + 1))}
                  value={senders}
                  onChange={(e) => setSenders(e.target.value)}
                  spellCheck={false}
                  placeholder={'rechnung@stadtwerke.example\n@musterbank.example'}
                />
                <span className="setting-help">
                  One a line: an address, or <code>@domain</code> for everyone at it. Empty: mail from everyone.
                </span>
              </label>
              <label>
                Your provider’s name in its checks
                <input
                  value={authserv}
                  onChange={(e) => setAuthserv(e.target.value)}
                  spellCheck={false}
                  autoCapitalize="off"
                  placeholder="mx.example.net"
                />
                <span className="setting-help">
                  An address in a mail is only a claim. chiro takes a listed sender’s mail when your provider confirmed the
                  address, and reads that from the <code>Authentication-Results</code> line your provider writes into each
                  mail. This is the name in front of that line; a test of the connection proposes it.
                </span>
              </label>
            </div>
            {a.senders.length > 0 && a.unlisted > 0 && (
              <p className="setting-help">
                Today chiro passed over {count(a.unlisted, 'mail')} from other senders. They are in the mailbox, untouched.
              </p>
            )}
          </fieldset>

          <label className="check">
            <input type="checkbox" checked={enabled} onChange={(e) => setEnabled(e.target.checked)} /> chiro reads this account
          </label>

          {test && (
            <Notice kind={test.ok ? 'ok' : 'error'}>
              <span>{test.message}</span>
              {test.authserv && (test.authserv !== authserv.trim().toLowerCase() || (test.authservOthers ?? []).length > 0) && (
                <span>
                  {' '}
                  Of its {count(test.sampled ?? 0, 'newest mail')}, {test.authservIn ?? 0}{' '}
                  {test.authservIn === 1 ? 'names' : 'name'} <code>{test.authserv}</code> in front of their checks.{' '}
                  {(test.authservOthers ?? []).length > 0 && (
                    <>
                      Others name{' '}
                      {(test.authservOthers ?? []).map((name, i) => (
                        <span key={name}>
                          {i > 0 && ', '}
                          <code>{name}</code>
                        </span>
                      ))}
                      . A mail can bring such a line of its own making: use a name only when you know it is your
                      provider’s.{' '}
                    </>
                  )}
                  {test.authserv !== authserv.trim().toLowerCase() && (
                    <button type="button" className="small" onClick={() => setAuthserv(test.authserv ?? '')}>
                      Use it
                    </button>
                  )}
                </span>
              )}
              {test.folders.length > 0 && (
                <details className="setup">
                  <summary>Its folders</summary>
                  <p className="muted small-print">{test.folders.join(', ')}</p>
                </details>
              )}
            </Notice>
          )}

          {a.left.length > 0 && (
            <details className="setup">
              <summary>Mail chiro left where it was ({a.left.length})</summary>
              <p className="muted small-print">
                Newest first. Who a mail is from and what it is about are the mail’s own words, which nobody checked.
              </p>
              <table className="list compact phone-cards">
                <tbody>
                  {a.left.map((l, i) => (
                    <tr key={i}>
                      <td title={l.time}>{formatDate(l.time)}</td>
                      <td>
                        {l.name ? <span className="break">{l.name}</span> : <span className="break">{l.subject ?? 'No subject'}</span>}
                        <div className="muted break">
                          {l.from ?? 'no sender'} · {l.folder}
                          {l.name && l.subject && <> · in “{l.subject}”</>}
                        </div>
                      </td>
                      <td>{l.reason}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </details>
          )}

          {error && <ErrorBox error={error} />}
          <ActionBar
            start={
              <ConfirmButton
                label="Remove"
                title={`Remove ${a.name}?`}
                confirm="Remove it"
                onConfirm={() => post(`/api/mail/accounts/${a.id}/remove`)}
              >
                <p>
                  chiro stops reading it and forgets its password, if it was set here. The documents it brought stay, and so
                  does every mail in the mailbox.
                </p>
              </ConfirmButton>
            }
          >
            <button type="button" disabled={busy || changed} title={changed ? 'Save first' : undefined} onClick={() => void runTest()}>
              Test the connection
            </button>
            <button
              type="button"
              disabled={busy || changed || !a.enabled}
              title={changed ? 'Save first' : undefined}
              onClick={() => void post(`/api/mail/accounts/${a.id}/check`)}
            >
              Check now
            </button>
            <button type="button" className="primary" disabled={busy || !savable} onClick={() => void post(`/api/mail/accounts/${a.id}`, body)}>
              Save
            </button>
          </ActionBar>
        </div>
      )}
    </article>
  )
}

function AddAccount({
  taken,
  onAdded,
  onCancel,
}: {
  taken: string[]
  onAdded: (id: string, message: string) => void
  onCancel: () => void
}) {
  const [name, setName] = useState('')
  const [id, setId] = useState<string | null>(null)
  const [host, setHost] = useState('')
  const [user, setUser] = useState('')
  const [security, setSecurity] = useState('tls')
  const [error, setError] = useState<string | null>(null)
  const [busy, run] = useFlight()
  // The id follows the name until you write your own.
  const shownId = id ?? slug(name)
  const idTaken = taken.includes(shownId)

  return (
    <section className="surface client-add" aria-labelledby="mail-add-title">
      <h2 id="mail-add-title">Add a mail account</h2>
      <p className="muted">
        An account chiro may read over IMAP. It starts with the inbox, the attachments of new mail, and leaves every mail as
        it is; you set its password and its folders once it is added.
      </p>
      <form
        onSubmit={(e) => {
          e.preventDefault()
          setError(null)
          void run(async () => {
            try {
              const done = await api.post<Done>('/api/mail/accounts', { id: shownId, name, host, user, security })
              onAdded(shownId, done.message ?? 'Added.')
            } catch (e) {
              setError(message(e))
            }
          })
        }}
      >
        <div className="form-grid hinted">
          <label>
            Name
            <input value={name} onChange={(e) => setName(e.target.value)} placeholder="Invoices" maxLength={80} required autoFocus />
          </label>
          <label>
            Id
            <input
              value={shownId}
              onChange={(e) => setId(e.target.value.toLowerCase())}
              spellCheck={false}
              maxLength={32}
              pattern="[a-z][a-z0-9]*(-[a-z0-9]+)*"
              required
            />
            <span className={idTaken ? 'setting-help warn' : 'setting-help'}>
              {idTaken ? (
                'An account with this id exists already.'
              ) : (
                <>
                  Its documents say they came by <code>mail:{shownId || 'id'}</code>; in chiro’s environment its password
                  would be <code>{passwordVariable(shownId || 'id')}</code>.
                </>
              )}
            </span>
          </label>
          <label>
            Server
            <input
              value={host}
              onChange={(e) => setHost(e.target.value)}
              spellCheck={false}
              autoCapitalize="off"
              placeholder="imap.example.net"
              required
            />
            <span className="setting-help">Its IMAP server, as your provider names it.</span>
          </label>
          <label>
            Encryption
            <select value={security} onChange={(e) => setSecurity(e.target.value)}>
              <option value="tls">TLS from the first byte (port 993)</option>
              <option value="starttls">STARTTLS (port 143)</option>
            </select>
          </label>
          <label>
            Login name
            <input value={user} onChange={(e) => setUser(e.target.value)} spellCheck={false} autoCapitalize="off" required />
            <span className="setting-help">Usually your address.</span>
          </label>
        </div>
        <ActionBar>
          <button type="button" onClick={onCancel}>
            Cancel
          </button>
          <button className="primary" type="submit" disabled={busy || !name.trim() || !shownId || idTaken || !host.trim() || !user.trim()}>
            Add account
          </button>
        </ActionBar>
      </form>
      {error && <ErrorBox error={error} />}
    </section>
  )
}

/** How often chiro looks at every account. */
function Rhythm({ everyMinutes, onChanged }: { everyMinutes: number; onChanged: (message: string) => void }) {
  const [value, setValue] = useState(String(everyMinutes))
  const [error, setError] = useState<string | null>(null)
  const [busy, run] = useFlight()
  const minutes = Number(value)

  return (
    <form
      className="inline-form mail-rhythm"
      onSubmit={(e) => {
        e.preventDefault()
        setError(null)
        void run(async () => {
          try {
            const done = await api.post<Done>('/api/mail/rhythm', { everyMinutes: minutes })
            onChanged(done.message ?? 'Saved.')
          } catch (e) {
            setError(message(e))
          }
        })
      }}
    >
      <label>
        chiro looks for mail every
        <input value={value} onChange={(e) => setValue(e.target.value)} inputMode="numeric" size={4} aria-label="Minutes between two looks" />
        minutes
      </label>
      <button type="submit" disabled={busy || !Number.isInteger(minutes) || minutes === everyMinutes}>
        Save
      </button>
      {error && <ErrorBox error={error} />}
    </form>
  )
}
