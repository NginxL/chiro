import { HTTPS_GUIDE } from './docs.ts'
import { Notice } from './ui.tsx'

/**
 * What a browser sees where passkeys cannot work: chiro opened by an IP address or on
 * plain http, which is what most people try first. Why, the three usual ways to an https address,
 * and where the steps are. For the sign-in and the first setup.
 */
export function HttpsHelp({ reason, setup = false }: { reason?: string | null; setup?: boolean }) {
  const port = window.location.port || (window.location.protocol === 'https:' ? '443' : '80')
  return (
    <div className="https-help">
      <p className="lead">chiro needs an https address.</p>
      <p>
        You sign in to chiro with a passkey, and browsers keep passkeys only for an https address with a name, such as{' '}
        <code>https://chiro.example.org</code>, or for <code>localhost</code>. This address is neither.
      </p>
      {reason && <Notice kind="warn">{reason.endsWith('.') ? reason : `${reason}.`}</Notice>}
      <h2>Three ways to one</h2>
      <ul className="setup-how">
        <li>
          <strong>A reverse proxy</strong> you already run, such as Caddy, Traefik or nginx: give chiro a name there and
          point it at port {port} of this server.
        </li>
        <li>
          <strong>Tailscale</strong>, for the devices in your tailnet: on the server,{' '}
          <code>tailscale serve --bg --https=8443 http://127.0.0.1:{port}</code>.
        </li>
        <li>
          <strong>A certificate of your own</strong> for a name in your network, made with mkcert for instance, in a
          proxy in front of chiro; each device has to trust it.
        </li>
      </ul>
      <p>
        Then set <code>CHIRO_PUBLIC_URL</code> to that address in chiro’s environment and restart chiro.
        {setup ? ' Its log then shows the whole setup link; every start makes a new one.' : ' Sign in there.'}
      </p>
      <p>
        <a href={HTTPS_GUIDE} target="_blank" rel="noopener">
          The install guide, “An https address”
        </a>
      </p>
      <p className="muted">
        A passkey made on <code>localhost</code>, through an SSH tunnel for instance, works only there, not later on the
        https address.
      </p>
    </div>
  )
}
