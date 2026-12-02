package chiro.server.web

import chiro.core.clients.Tokens
import chiro.core.owner.Passkey
import chiro.core.owner.Passkeys
import com.webauthn4j.WebAuthnManager
import com.webauthn4j.converter.AttestedCredentialDataConverter
import com.webauthn4j.converter.util.ObjectConverter
import com.webauthn4j.credential.CredentialRecordImpl
import com.webauthn4j.data.AuthenticationParameters
import com.webauthn4j.data.PublicKeyCredentialParameters
import com.webauthn4j.data.PublicKeyCredentialType
import com.webauthn4j.data.RegistrationParameters
import com.webauthn4j.data.attestation.authenticator.AuthenticatorData
import com.webauthn4j.data.attestation.statement.COSEAlgorithmIdentifier
import com.webauthn4j.data.attestation.statement.NoneAttestationStatement
import com.webauthn4j.data.client.Origin
import com.webauthn4j.data.client.challenge.DefaultChallenge
import com.webauthn4j.server.ServerProperty
import com.webauthn4j.verifier.exception.VerificationException
import io.ktor.http.Cookie
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.slf4j.LoggerFactory
import java.net.URI
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64

private val log = LoggerFactory.getLogger("chiro.owner")

/** A browser answer webauthn4j cannot read as a passkey; what it says goes to the log. */
private const val NOT_A_PASSKEY = "The browser's answer was not a passkey. Try again in a current browser."

/**
 * Where passkeys work for this instance: the RP ID and origin come from
 * `CHIRO_PUBLIC_URL`. WebAuthn needs a secure context and a domain, so only an https address
 * counts, or `localhost` for local runs and tests; without one, chiro refuses passkeys and says why.
 */
sealed interface RelyingParty {
    data class Ready(
        /** The RP ID: the host, never a port. */
        val id: String,
        /** `https://host:port`, exactly as the browser reports it. */
        val origin: String,
        val secure: Boolean,
        /** The session cookie's name: instances on one host (dev and prod) keep theirs apart by port. */
        val cookie: String,
    ) : RelyingParty

    data class Refused(
        val message: String,
    ) : RelyingParty

    companion object {
        /** From [publicUrl] (`CHIRO_PUBLIC_URL`), or for a request to `localhost` without one, from its address. */
        fun of(
            publicUrl: String?,
            call: ApplicationCall?,
        ): RelyingParty {
            val url =
                publicUrl?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() }
                    ?: call?.let { local(it) }
                    ?: return Refused(NO_ADDRESS)
            val uri = runCatching { URI(url) }.getOrNull() ?: return Refused("CHIRO_PUBLIC_URL is not an address: $url")
            val scheme = uri.scheme?.lowercase()
            val host = uri.host?.lowercase() ?: return Refused("CHIRO_PUBLIC_URL has no host name: $url")
            val secure = scheme == "https"
            if (!secure && !(scheme == "http" && host == "localhost")) {
                return Refused("CHIRO_PUBLIC_URL is $url, not an https address")
            }
            if (host.matches(Regex("^[0-9.]+$")) || host.contains(':')) {
                return Refused("CHIRO_PUBLIC_URL is $url, an IP address, not a name")
            }
            val port =
                if (uri.port > 0) {
                    uri.port
                } else if (secure) {
                    443
                } else {
                    80
                }
            val default = (secure && port == 443) || (!secure && port == 80)
            val origin = "$scheme://$host" + if (default) "" else ":$port"
            val cookie = if (secure) "__Host-chiro_session_$port" else "chiro_session_$port"
            return Ready(host, origin, secure, cookie)
        }

        /** `http://localhost:port` for a request that came to localhost, else null. */
        private fun local(call: ApplicationCall): String? {
            val host =
                call.request.header(HttpHeaders.Host)
                    ?: "${call.request.local.serverHost}:${call.request.local.serverPort}"
            val name = host.substringBefore(':').lowercase()
            return if (name == "localhost") "${call.request.local.scheme}://$host" else null
        }

        /** Why passkeys fail without an address; the web app's page and the install guide say how to get one. */
        const val NO_ADDRESS = "CHIRO_PUBLIC_URL is not set, and this is not localhost"

        /** The install guide's section on an https address, for the log and the web app's help. */
        const val HTTPS_GUIDE = "https://github.com/verbindolai/chiro/blob/main/docs/install.md#4-an-https-address"
    }
}

/** The owner's sign-in: a session that a passkey assertion started, in an HttpOnly cookie. */
class PasskeySessions(
    private val passkeys: Passkeys,
    private val publicUrl: String?,
) : OwnerAuth {
    override fun session(call: ApplicationCall): OwnerSession? {
        val rp = RelyingParty.of(publicUrl, call) as? RelyingParty.Ready ?: return null
        val token = call.request.cookies[rp.cookie] ?: return null
        val record = passkeys.session(token) ?: return null
        return OwnerSession(record.id, record.passkeyName, csrf(token), token)
    }

    override fun signOut(session: OwnerSession): Boolean {
        passkeys.endSession(session.token)
        return true
    }

    companion object {
        /** Ties the app's changes to this session's cookie. */
        fun csrf(token: String): String = Tokens.sha256("csrf:$token:app")
    }
}

/** Sets the session cookie: HttpOnly, SameSite=Strict, Secure on https, for the session's whole life. */
internal fun ApplicationCall.startSession(
    rp: RelyingParty.Ready,
    token: String,
) {
    response.cookies.append(
        Cookie(
            rp.cookie,
            token,
            maxAge = Passkeys.MAX_AGE.seconds.toInt(),
            path = "/",
            httpOnly = true,
            secure = rp.secure,
            extensions = mapOf("SameSite" to "Strict"),
        ),
    )
}

internal fun ApplicationCall.endSessionCookie(rp: RelyingParty.Ready) {
    response.cookies.append(
        Cookie(
            rp.cookie,
            "",
            maxAge = 0,
            path = "/",
            httpOnly = true,
            secure = rp.secure,
            extensions =
                mapOf(
                    "SameSite" to "Strict",
                ),
        ),
    )
}

/**
 * The WebAuthn ceremonies (W3C WebAuthn Level 3) through webauthn4j: options for the browser, and
 * the check of what it returns. Challenges live in memory for five minutes and are used once;
 * every passkey must verify the user (biometrics or PIN) and be discoverable.
 */
class WebAuthn(
    private val passkeys: Passkeys,
    private val clock: Clock = Clock.systemUTC(),
) {
    enum class Kind { ENROLL, REGISTER, LOGIN }

    private class Pending(
        val challenge: ByteArray,
        val kind: Kind,
        val expires: Instant,
        /** For ENROLL: the code; for REGISTER: the session that asked. */
        val bound: String,
    )

    private val pending = LinkedHashMap<String, Pending>()
    private val objects = ObjectConverter()
    private val manager = WebAuthnManager.createNonStrictWebAuthnManager(objects)
    private val converter = AttestedCredentialDataConverter(objects)

    /** Options for `navigator.credentials.create()`, and the id of this ceremony. */
    @Synchronized
    fun creationOptions(
        rp: RelyingParty.Ready,
        kind: Kind,
        bound: String,
    ): Pair<String, JsonObject> {
        val (id, challenge) = remember(kind, bound)
        val options =
            buildJsonObject {
                putJsonObject("rp") {
                    put("id", rp.id)
                    put("name", "chiro")
                }
                putJsonObject("user") {
                    put("id", B64E.encodeToString(passkeys.userHandle()))
                    put("name", "owner@" + rp.origin.substringAfter("://"))
                    put("displayName", "chiro owner (" + rp.origin.substringAfter("://") + ")")
                }
                put("challenge", B64E.encodeToString(challenge))
                putJsonArray("pubKeyCredParams") {
                    for (alg in ALGORITHMS) {
                        add(
                            buildJsonObject {
                                put("type", "public-key")
                                put("alg", alg.value)
                            },
                        )
                    }
                }
                put("timeout", TIMEOUT.toMillis())
                put("attestation", "none")
                putJsonObject("authenticatorSelection") {
                    put("residentKey", "required")
                    put("requireResidentKey", true)
                    put("userVerification", "required")
                }
                putJsonArray("excludeCredentials") {
                    passkeys.all().forEach { p ->
                        add(
                            buildJsonObject {
                                put("type", "public-key")
                                put("id", p.id)
                            },
                        )
                    }
                }
            }
        return id to options
    }

    /** Options for `navigator.credentials.get()`: this instance's passkeys only. */
    @Synchronized
    fun requestOptions(rp: RelyingParty.Ready): Pair<String, JsonObject> {
        val (id, challenge) = remember(Kind.LOGIN, "")
        val options =
            buildJsonObject {
                put("challenge", B64E.encodeToString(challenge))
                put("rpId", rp.id)
                put("timeout", TIMEOUT.toMillis())
                put("userVerification", "required")
                // Its own passkeys only: dev and prod share an RP ID on one host.
                putJsonArray("allowCredentials") {
                    passkeys.all().forEach { p ->
                        add(
                            buildJsonObject {
                                put("type", "public-key")
                                put("id", p.id)
                            },
                        )
                    }
                }
            }
        return id to options
    }

    /** Checks a new credential from `create()` and stores it as a passkey named [name]. */
    fun register(
        rp: RelyingParty.Ready,
        ceremony: String,
        kind: Kind,
        bound: String,
        credential: JsonObject,
        name: String,
    ): Passkey {
        val p = take(ceremony, kind, bound)
        val data =
            try {
                manager.verifyRegistrationResponseJSON(
                    credential.toString(),
                    RegistrationParameters(
                        ServerProperty(Origin(rp.origin), rp.id, DefaultChallenge(p.challenge)),
                        PARAMETERS,
                        true,
                        true,
                    ),
                )
            } catch (e: VerificationException) {
                log.warn("A new passkey did not verify: {}", e.message)
                throw ApiException(HttpStatusCode.BadRequest, "The new passkey could not be checked. Try again.")
            } catch (e: Exception) {
                log.warn("A new passkey could not be read", e)
                throw ApiException(HttpStatusCode.BadRequest, NOT_A_PASSKEY)
            }
        val authData = data.attestationObject!!.authenticatorData
        val attested =
            authData.attestedCredentialData
                ?: throw ApiException(HttpStatusCode.BadRequest, NOT_A_PASSKEY)
        val flags = authData.flags
        val passkey =
            Passkey(
                id = B64E.encodeToString(attested.credentialId),
                name =
                    name
                        .trim()
                        .replace(Regex("\\s+"), " ")
                        .take(60)
                        .ifEmpty { "Passkey" },
                credential = B64E.encodeToString(converter.convert(attested)),
                counter = authData.signCount,
                uvInitialized = AuthenticatorData.checkFlagUV(flags),
                backupEligible = AuthenticatorData.checkFlagBE(flags),
                backupState = AuthenticatorData.checkFlagBS(flags),
                created = clock.instant().toString(),
            )
        try {
            passkeys.add(passkey)
        } catch (e: IllegalArgumentException) {
            throw ApiException(HttpStatusCode.Conflict, e.message ?: "This passkey is enrolled already.")
        }
        return passkey
    }

    /** Checks an assertion from `get()` against the stored passkey; the passkey that signed in. */
    fun authenticate(
        rp: RelyingParty.Ready,
        ceremony: String,
        credential: JsonObject,
    ): Passkey {
        val p = take(ceremony, Kind.LOGIN, "")
        val id =
            runCatching { credential["id"]!!.jsonPrimitive.content }.getOrNull()
                ?: throw ApiException(HttpStatusCode.BadRequest, NOT_A_PASSKEY)
        val passkey =
            passkeys.get(id)
                ?: throw ApiException(
                    HttpStatusCode.Unauthorized,
                    "This passkey is not one of this chiro's: it was removed, or it belongs to another chiro on the " +
                        "same host. Pick another passkey.",
                )
        val userHandle =
            runCatching { credential["response"]!!.jsonObject["userHandle"]?.jsonPrimitive?.content }
                .getOrNull()
        if (userHandle != null && userHandle.isNotEmpty() && userHandle != B64E.encodeToString(passkeys.userHandle())) {
            throw ApiException(
                HttpStatusCode.Unauthorized,
                "This passkey belongs to another owner. Pick another passkey.",
            )
        }
        val record =
            CredentialRecordImpl(
                NoneAttestationStatement(),
                passkey.uvInitialized,
                passkey.backupEligible,
                passkey.backupState,
                passkey.counter,
                converter.convert(B64.decode(passkey.credential)),
                null,
                null,
                null,
                null,
            )
        val data =
            try {
                manager.verifyAuthenticationResponseJSON(
                    credential.toString(),
                    AuthenticationParameters(
                        ServerProperty(Origin(rp.origin), rp.id, DefaultChallenge(p.challenge)),
                        record,
                        listOf(B64.decode(passkey.id)),
                        true,
                        true,
                    ),
                )
            } catch (e: VerificationException) {
                log.warn("Passkey \"{}\" did not verify: {}", passkey.name, e.message)
                throw ApiException(
                    HttpStatusCode.Unauthorized,
                    "The passkey could not be checked. Try again; if it keeps failing, remove this passkey " +
                        "and enroll it anew.",
                )
            } catch (e: Exception) {
                log.warn("A sign-in could not be read", e)
                throw ApiException(HttpStatusCode.BadRequest, NOT_A_PASSKEY)
            }
        passkeys.used(passkey.id, data.authenticatorData?.signCount ?: passkey.counter)
        return passkey
    }

    private fun remember(
        kind: Kind,
        bound: String,
    ): Pair<String, ByteArray> {
        val now = clock.instant()
        pending.values.removeIf { !it.expires.isAfter(now) }
        while (pending.size >= MAX_PENDING) pending.remove(pending.keys.first())
        val challenge = ByteArray(32).also { RANDOM.nextBytes(it) }
        val id = B64E.encodeToString(ByteArray(16).also { RANDOM.nextBytes(it) })
        pending[id] = Pending(challenge, kind, now.plus(TIMEOUT), bound)
        return id to challenge
    }

    @Synchronized
    private fun take(
        ceremony: String,
        kind: Kind,
        bound: String,
    ): Pending {
        val p = pending.remove(ceremony)
        if (p == null || p.kind != kind || p.bound != bound || !p.expires.isAfter(clock.instant())) {
            throw ApiException(HttpStatusCode.Conflict, "This sign-in step is old or was used. Start again.")
        }
        return p
    }

    companion object {
        private val TIMEOUT: Duration = Duration.ofMinutes(5)
        private const val MAX_PENDING = 100
        private val RANDOM = SecureRandom()
        private val B64 = Base64.getUrlDecoder()
        private val B64E = Base64.getUrlEncoder().withoutPadding()

        /** ES256 first (every platform), then EdDSA and RS256 (Windows Hello). */
        private val ALGORITHMS =
            listOf(COSEAlgorithmIdentifier.ES256, COSEAlgorithmIdentifier.EdDSA, COSEAlgorithmIdentifier.RS256)
        private val PARAMETERS =
            ALGORITHMS.map {
                PublicKeyCredentialParameters(
                    PublicKeyCredentialType.PUBLIC_KEY,
                    it,
                )
            }
    }
}
