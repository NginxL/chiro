package chiro.server.web

import chiro.core.owner.Passkey
import chiro.core.owner.Passkeys
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import org.slf4j.LoggerFactory

private val log = LoggerFactory.getLogger("chiro.owner")

@Serializable
data class PasskeyState(
    /** Passkeys work here: chiro is on https (or localhost) with a name, from `CHIRO_PUBLIC_URL`. */
    val ready: Boolean,
    /** Why not, when they do not. */
    val message: String? = null,
    /** The origin the browser must be on to use them. */
    val origin: String? = null,
    /** At least one passkey is enrolled. */
    val enrolled: Boolean,
)

@Serializable
data class CeremonyOptions(
    /** The id of this sign-in step, sent back with the browser's answer. */
    val ceremony: String,
    /** For `navigator.credentials.create()` or `.get()`, binary fields base64url. */
    val publicKey: JsonObject,
    /** For an enrollment: the name its link was made for. */
    val name: String? = null,
)

@Serializable
data class CodeOptionsRequest(
    val code: String,
)

@Serializable
data class CeremonyAnswer(
    val ceremony: String,
    /** The browser's `PublicKeyCredential` as JSON (`toJSON()`), binary fields base64url. */
    val credential: JsonObject,
    /** For an enrollment: its link's code. */
    val code: String? = null,
    /** For a new passkey: what to call it. */
    val name: String? = null,
)

@Serializable
data class LinkRequest(
    val name: String = "",
)

/** A one-time link that enrolls a passkey on another device. */
@Serializable
data class EnrollLink(
    val link: String,
    val name: String,
    /** How long it works. */
    val minutes: Int,
)

@Serializable
data class PasskeyInfo(
    /** The start of its credential id. */
    val id: String,
    val name: String,
    val created: String,
    val lastUsed: String? = null,
    /** The passkey this session signed in with. */
    val current: Boolean,
    /** Synced between the user's devices (backup eligible), as the authenticator said. */
    val synced: Boolean? = null,
)

@Serializable
data class SessionView(
    val id: String,
    val passkey: String,
    val created: String,
    val lastUsed: String,
    val agent: String,
    val current: Boolean,
)

/**
 * The owner's sign-in: passkeys only. The first one is enrolled through a link the
 * server's shell makes (`chiro passkeys enroll`); every further one from a signed-in session. A
 * passkey assertion starts a session; sessions and passkeys are listed and ended here.
 */
internal fun Route.passkeyOpenRoutes(context: OwnerContext) {
    post("/api/passkeys/login/options") {
        call.noStore()
        val rp = ready(context, call)
        if (context.passkeys.all().isEmpty()) {
            throw ApiException(
                HttpStatusCode.Conflict,
                "No passkey is enrolled yet. In the container, run: " +
                    "chiro passkeys enroll /vault --name <this device> (install guide, step 5).",
            )
        }
        val (ceremony, options) = context.webAuthn.requestOptions(rp)
        call.respond(CeremonyOptions(ceremony, options))
    }
    post("/api/passkeys/login") {
        call.noStore()
        val rp = ready(context, call)
        val answer = call.receive<CeremonyAnswer>()
        val passkey = context.webAuthn.authenticate(rp, answer.ceremony, answer.credential)
        signIn(call, context, rp, passkey)
        log.info("Signed in with passkey \"{}\"", passkey.name)
        call.respond(Done(message = "Signed in."))
    }
    // The first passkey: a link from the server's shell, once, within ten minutes, or the setup
    // code a new instance logs. Wrong codes count against the sender's address.
    post("/api/passkeys/enroll/options") {
        call.noStore()
        context.setup.guard(call.from())
        val rp = ready(context, call)
        val code = call.receive<CodeOptionsRequest>().code
        val name = if (context.setup.isCode(code)) null else enrollment(context, call, code)
        val (ceremony, options) = context.webAuthn.creationOptions(rp, WebAuthn.Kind.ENROLL, code)
        call.respond(CeremonyOptions(ceremony, options, name))
    }
    post("/api/passkeys/enroll") {
        call.noStore()
        context.setup.guard(call.from())
        val rp = ready(context, call)
        val answer = call.receive<CeremonyAnswer>()
        val code = answer.code.orEmpty()

        fun register(name: String) =
            context.webAuthn.register(rp, answer.ceremony, WebAuthn.Kind.ENROLL, code, answer.credential, name)
        val passkey =
            if (context.setup.isCode(code)) {
                val name =
                    answer.name
                        ?.trim()
                        ?.take(60)
                        ?.ifEmpty { null } ?: "Passkey"
                context.setup.claim(code) { register(name) }.also {
                    log.info("Enrolled the owner's first passkey \"{}\" with the setup code; setup is closed", it.name)
                }
            } else {
                val name = enrollment(context, call, code)
                register(answer.name ?: name).also {
                    context.passkeys.spend(code)
                    log.info("Enrolled passkey \"{}\" through a link from the server", it.name)
                }
            }
        signIn(call, context, rp, passkey)
        call.respond(Done(message = "Passkey “${passkey.name}” enrolled; you are signed in."))
    }
}

/** The name a link from `chiro passkeys enroll` was made for; a wrong code counts against the sender. */
private fun enrollment(
    context: OwnerContext,
    call: ApplicationCall,
    code: String,
): String =
    context.passkeys.enrollment(code) ?: run {
        context.setup.failed(call.from())
        throw ApiException(
            HttpStatusCode.Gone,
            "This link was used or has expired. Make a new one on the server: chiro passkeys enroll.",
        )
    }

/** What a signed-in owner does with passkeys and sessions. */
internal fun Route.sessionRoutes(context: OwnerContext) {
    get("/passkeys") {
        val me =
            context.passkeys
                .sessions()
                .firstOrNull { it.id == call.owner.device }
                ?.passkey
        call.respond(
            context.passkeys.all().map {
                PasskeyInfo(it.id.take(12), it.name, it.created, it.lastUsed, it.id == me, it.backupEligible)
            },
        )
    }
    post("/passkeys/register/options") {
        val rp = ready(context, call)
        val (ceremony, options) = context.webAuthn.creationOptions(rp, WebAuthn.Kind.REGISTER, call.owner.device)
        call.respond(CeremonyOptions(ceremony, options))
    }
    post("/passkeys/register") {
        val rp = ready(context, call)
        val answer = call.receive<CeremonyAnswer>()
        val passkey =
            context.webAuthn.register(
                rp,
                answer.ceremony,
                WebAuthn.Kind.REGISTER,
                call.owner.device,
                answer.credential,
                answer.name.orEmpty(),
            )
        log.info("Session {} ({}) added passkey \"{}\"", call.owner.device, call.owner.name, passkey.name)
        call.respond(Done(message = "Passkey “${passkey.name}” added."))
    }
    // A one-time link for another device, as `chiro passkeys enroll` makes one: the setup
    // shows it as a QR code for the phone. It enrolls one passkey, once, within ten minutes.
    post("/passkeys/link") {
        val rp = ready(context, call)
        val name =
            call
                .receive<LinkRequest>()
                .name
                .trim()
                .replace(Regex("\\s+"), " ")
                .take(60)
                .ifEmpty { "Phone" }
        val code = context.passkeys.enrollCode(name)
        log.info("Session {} ({}) made a one-time link for a passkey \"{}\"", call.owner.device, call.owner.name, name)
        call.respond(EnrollLink("${rp.origin}/enroll?code=$code", name, Passkeys.ENROLL_TTL.toMinutes().toInt()))
    }
    delete("/passkeys/{id}") {
        val id = call.parameters["id"].orEmpty()
        val all = context.passkeys.all()
        val target =
            all.filter { it.id.startsWith(id) && id.length >= 8 }.singleOrNull()
                ?: throw ApiException(HttpStatusCode.NotFound, "This passkey is gone.")
        // The app keeps one: without any, only the server's shell lets the owner in again.
        if (all.size ==
            1
        ) {
            throw ApiException(HttpStatusCode.Conflict, "This is your last passkey. Enroll another first.")
        }
        context.passkeys.remove(target.id)
        log.info(
            "Session {} ({}) removed passkey \"{}\" and its sessions",
            call.owner.device,
            call.owner.name,
            target.name,
        )
        call.respond(Done(message = "Removed “${target.name}”; its sessions are signed out."))
    }
    get("/sessions") {
        val me = call.owner.device
        call.respond(
            context.passkeys.sessions().map {
                SessionView(
                    it.id,
                    it.passkeyName,
                    it.created,
                    it.lastUsed,
                    it.agent,
                    it.id == me,
                )
            },
        )
    }
    delete("/sessions/{id}") {
        val id = call.parameters["id"].orEmpty()
        if (!context.passkeys.endSessionById(id)) throw ApiException(HttpStatusCode.NotFound, "This session has ended.")
        if (id ==
            call.owner.device
        ) {
            (context.relyingParty(call) as? RelyingParty.Ready)?.let { call.endSessionCookie(it) }
        }
        call.respond(Done(message = "Signed out."))
    }
    post("/session/sign-out") {
        val me = call.owner
        context.auth.signOut(me)
        (context.relyingParty(call) as? RelyingParty.Ready)?.let { call.endSessionCookie(it) }
        call.respond(Done(message = "Signed out."))
    }
}

/** The relying party, or a 409 that says why passkeys do not work here. */
private fun ready(
    context: OwnerContext,
    call: ApplicationCall,
): RelyingParty.Ready =
    when (val rp = context.relyingParty(call)) {
        is RelyingParty.Ready -> rp
        is RelyingParty.Refused -> throw ApiException(HttpStatusCode.Conflict, rp.message)
    }

private fun signIn(
    call: ApplicationCall,
    context: OwnerContext,
    rp: RelyingParty.Ready,
    passkey: Passkey,
) {
    val agent =
        call.request
            .header(HttpHeaders.UserAgent)
            .orEmpty()
            .let(::shortAgent)
    call.startSession(rp, context.passkeys.startSession(passkey, agent))
}

/** "Firefox on macOS": enough to tell sessions apart, nothing more kept. */
private fun shortAgent(ua: String): String {
    val browser =
        listOf("Edg/" to "Edge", "Firefox/" to "Firefox", "Chrome/" to "Chrome", "Safari/" to "Safari")
            .firstOrNull {
                ua.contains(it.first)
            }?.second
    val os =
        listOf(
            "Android" to "Android",
            "iPhone" to "iOS",
            "iPad" to "iPadOS",
            "Mac OS X" to "macOS",
            "Windows" to "Windows",
            "Linux" to "Linux",
        ).firstOrNull { ua.contains(it.first) }
            ?.second
    return listOfNotNull(browser, os).joinToString(" on ").ifEmpty { "a browser" }
}

/** The address browsers reach chiro by: `CHIRO_PUBLIC_URL`, else the one this request came to. */
internal fun base(
    call: ApplicationCall,
    context: OwnerContext,
): String {
    context.publicUrl?.let { return it.trimEnd('/') }
    val host = call.request.header("Host") ?: "localhost"
    return "${call.request.local.scheme}://$host"
}
