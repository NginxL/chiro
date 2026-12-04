import { api } from '../api.ts'
import { CONFIGURATION } from '../docs.ts'
import { useLoad } from '../hooks.ts'
import { KeyField, KeySource, StoreNotice } from '../keys.tsx'
import { ServiceList } from '../services.tsx'
import type { ServerView } from '../types.ts'
import { ErrorBox, Link, Loading, Notice, PageHeader } from '../ui.tsx'

/**
 * How this instance is configured, in one place: the services and where each setting comes
 * from, the companions, and the keys and passwords. The settings come from chiro's environment;
 * the keys and passwords may be set here too, under the master key.
 */
export default function Server() {
  const server = useLoad(() => api.get<ServerView>('/api/server'), [])
  if (server.error) return <ErrorBox error={server.error} onRetry={server.reload} />
  if (!server.data) return <Loading />
  const s = server.data
  const k = s.keys
  return (
    <>
      <PageHeader
        title="Server"
        description="How this chiro is set up: its environment, and the keys and passwords set here."
        moreLabel="Where to change it"
        more={
          <p>
            The settings come from chiro’s environment: <code>.env</code> beside its <code>compose.yaml</code>. Change them
            there and run <code>docker compose up -d</code>. Keys and passwords can be set on this page, once chiro has its
            master key.{' '}
            <a href={CONFIGURATION} target="_blank" rel="noopener">
              The configuration guide
            </a>{' '}
            describes every setting.
          </p>
        }
      />
      {s.problems.length > 0 && (
        <Notice kind="error">
          {s.problems.length === 1 ? 'A setting chiro cannot use:' : 'Settings chiro cannot use:'}
          <ul>
            {s.problems.map((p) => (
              <li key={p}>{p}</li>
            ))}
          </ul>
        </Notice>
      )}
      <section className="panel" aria-labelledby="server-this">
        <h2 id="server-this">This instance</h2>
        <dl className="facts">
          <dt>Version</dt>
          <dd>
            {s.version} <span className="muted">({s.commit.slice(0, 7)})</span>
          </dd>
          <dt>Address</dt>
          <dd>{s.publicUrl ? <code>{s.publicUrl}</code> : <span className="muted">not set (CHIRO_PUBLIC_URL)</span>}</dd>
          <dt>Vault</dt>
          <dd>
            <code>{s.vault}</code>
          </dd>
          <dt>Data folder</dt>
          <dd>{s.data ? <code>{s.data}</code> : <span className="muted">none it can write</span>}</dd>
          <dt>Companions</dt>
          <dd>
            {Object.keys(s.companions).length === 0 ? (
              <span className="muted">none (COMPOSE_PROFILES)</span>
            ) : (
              Object.entries(s.companions).map(([name, address], i) => (
                <span key={name}>
                  {i > 0 && ', '}
                  {name} <span className="muted">at</span> <code>{address}</code>
                </span>
              ))
            )}
          </dd>
        </dl>
      </section>
      <section className="panel" aria-labelledby="server-services">
        <h2 id="server-services">Services</h2>
        <ServiceList services={s.services} />
        <p>
          <button onClick={server.reload}>Check again</button>
        </p>
      </section>
      <section className="panel" aria-labelledby="server-keys">
        <h2 id="server-keys">Keys and passwords</h2>
        <p className="muted">
          Those that are set. Each is set where it is used: an AI provider’s key on its card in{' '}
          <Link to="/ai">AI providers</Link>, the backups’ password and accounts in{' '}
          <Link to="/backups">Backups</Link>, a mail account’s password on its card in <Link to="/mail">Mail</Link>, an
          ntfy token in the setup’s <Link to="/setup?step=phone">phone step</Link>.
          Set in the web app, each is kept encrypted with chiro’s master key, never shown again, and every change is in
          the audit log and on your phone. One set in the environment comes first, also as <code>NAME_FILE</code> (Docker
          secrets), and can be moved here.
        </p>
        <dl className="facts">
          <dt>Master key</dt>
          <dd>
            <KeySource secret={k.masterKey} />
            {k.masterKey.source && !k.masterKey.problem && (
              <span className="muted">. Keep a copy offline: what is set here cannot be read without it.</span>
            )}
          </dd>
          {k.store.file && (
            <>
              <dt>Kept in</dt>
              <dd>
                <code>{k.store.file}</code>
              </dd>
            </>
          )}
        </dl>
        <StoreNotice store={k.store} />
        {k.secrets.length === 0 ? (
          <p className="muted">None is set yet.</p>
        ) : (
          <ul className="key-fields server-keys">
            {k.secrets.map((x) => (
              <li key={x.name}>
                <KeyField secret={x} store={k.store} label={<code>{x.name}</code>} onChanged={() => server.reload()} />
              </li>
            ))}
          </ul>
        )}
      </section>
    </>
  )
}
