import { api } from '../api.ts'
import { CONFIGURATION } from '../docs.ts'
import { useLoad } from '../hooks.ts'
import { ServiceList } from '../services.tsx'
import type { ServerView } from '../types.ts'
import { ErrorBox, Loading, Notice, PageHeader } from '../ui.tsx'

/**
 * How this instance is configured, in one place: the services and where each setting comes
 * from, the companions, which secrets are set. Read-only: all of it comes from chiro's environment.
 */
export default function Server() {
  const server = useLoad(() => api.get<ServerView>('/api/server'), [])
  if (server.error) return <ErrorBox error={server.error} onRetry={server.reload} />
  if (!server.data) return <Loading />
  const s = server.data
  const set = s.secrets.filter((x) => x.source)
  const unset = s.secrets.filter((x) => !x.source && !x.problem)
  return (
    <>
      <PageHeader
        title="Server"
        description="How this chiro is set up, from its environment; this page cannot change it."
        moreLabel="Where to change it"
        more={
          <p>
            It all comes from chiro’s environment: <code>.env</code> beside its <code>compose.yaml</code>. Change it there
            and run <code>docker compose up -d</code>.{' '}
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
      <section className="panel" aria-labelledby="server-secrets">
        <h2 id="server-secrets">Secrets</h2>
        <p className="muted">
          Only whether each is set, and from where: chiro never shows a secret’s value. Each can also come from a file,
          as <code>NAME_FILE</code> (Docker secrets).
        </p>
        <dl className="facts">
          <dt>Set</dt>
          <dd>
            {set.length === 0 ? (
              <span className="muted">none</span>
            ) : (
              set.map((x, i) => (
                <span key={x.name}>
                  {i > 0 && ', '}
                  <code>{x.name}</code>
                  {x.source !== x.name && <span className="muted"> from {x.source}</span>}
                </span>
              ))
            )}
          </dd>
          {s.secrets.some((x) => x.problem) && (
            <>
              <dt>Not usable</dt>
              <dd>
                {s.secrets
                  .filter((x) => x.problem)
                  .map((x, i) => (
                    <span key={x.name}>
                      {i > 0 && ', '}
                      <code>{x.name}</code>
                    </span>
                  ))}
              </dd>
            </>
          )}
          <dt>Not set</dt>
          <dd>
            {unset.length === 0 ? (
              <span className="muted">none</span>
            ) : (
              unset.map((x, i) => (
                <span key={x.name}>
                  {i > 0 && ', '}
                  <code>{x.name}</code>
                </span>
              ))
            )}
          </dd>
        </dl>
      </section>
    </>
  )
}
