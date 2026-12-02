package chiro.server.web

import chiro.core.clients.Tokens
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
import io.ktor.util.AttributeKey

/** Who a request of the owner API comes from: the owner, in a session a passkey started. */
data class OwnerSession(
    /** The session's id, as the Passkeys page lists it; `key:<id>` for a client CLI's import key. */
    val device: String,
    val name: String,
    /** What every change must carry in `X-Chiro-CSRF`. */
    val csrf: String,
    /** The cookie's value; only to sign this browser out. */
    internal val token: String,
)

/**
 * Decides whether a request is the vault owner's: a session cookie that a passkey
 * assertion started ([PasskeySessions]). Another sign-in can take its place without touching a
 * route. Implementations read nothing but what identifies the owner: never an MCP bearer token.
 */
interface OwnerAuth {
    fun session(call: ApplicationCall): OwnerSession?

    /** Ends this browser's sign-in; false when there was none. */
    fun signOut(session: OwnerSession): Boolean
}

internal val SESSION = AttributeKey<OwnerSession>("chiro.owner.session")

/** The owner's session of a call that passed [ownerCheck]. */
internal val ApplicationCall.owner: OwnerSession get() = attributes[SESSION]

/** Why a request of the owner API is refused, or null when it is the owner's. */
internal sealed interface Refusal {
    val status: Int
    val message: String

    data object NotSignedIn : Refusal {
        override val status = 401
        override val message = "You are not signed in."
    }

    data class Forbidden(
        override val message: String,
    ) : Refusal {
        override val status = 403
    }
}

/**
 * The owner API's gate: a session from [auth], and for anything but GET and HEAD the CSRF token in
 * `X-Chiro-CSRF` and, when the browser sends one, an `Origin` of this server.
 */
internal fun ownerCheck(
    call: ApplicationCall,
    auth: OwnerAuth,
): Refusal? {
    val session = auth.session(call) ?: return Refusal.NotSignedIn
    val method = call.request.httpMethod
    if (method != HttpMethod.Get && method != HttpMethod.Head) {
        val sent = call.request.header(CSRF_HEADER).orEmpty()
        if (sent.isEmpty() ||
            !Tokens.sameHash(sent, session.csrf)
        ) {
            return Refusal.Forbidden("The request's CSRF token is missing or wrong. Reload the page and try again.")
        }
        val origin = call.request.header(HttpHeaders.Origin)
        if (origin != null && !sameOrigin(call, origin)) {
            return Refusal.Forbidden(
                "The request came from another origin. chiro takes changes only from its own pages.",
            )
        }
        // Browsers say where a request comes from; a page of another site never passes here.
        val site = call.request.header("Sec-Fetch-Site")
        if (site != null &&
            site != "same-origin" &&
            site != "none"
        ) {
            return Refusal.Forbidden("The request came from another site. chiro takes changes only from its own pages.")
        }
    }
    call.attributes.put(SESSION, session)
    return null
}

/** Whether [origin] (`http://host:port`) is the server the request reached. */
private fun sameOrigin(
    call: ApplicationCall,
    origin: String,
): Boolean {
    val local = call.request.local
    val host = call.request.header(HttpHeaders.Host) ?: "${local.serverHost}:${local.serverPort}"
    if (hostPort(origin) == hostPort("${local.scheme}://$host")) return true
    // A reverse proxy (tailscale serve) may pass another host on; the public URL is the owner's word for it.
    val public = System.getenv("CHIRO_PUBLIC_URL")?.trim()?.trimEnd('/') ?: return false
    return hostPort(public) == hostPort(origin)
}

/** `host:port` of a URL, the port filled in from its scheme; null for anything else. */
private fun hostPort(url: String): String? {
    val scheme = url.substringBefore("://", "").lowercase()
    val rest = url.substringAfter("://", "").substringBefore('/').lowercase()
    if (scheme.isEmpty() || rest.isEmpty()) return null
    val port = rest.substringAfterLast(':', "").takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
    val name = if (port != null) rest.substringBeforeLast(':') else rest
    return "$name:${port ?: if (scheme == "https") "443" else "80"}"
}

internal const val CSRF_HEADER = "X-Chiro-CSRF"
