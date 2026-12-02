package chiro.core.approval

import chiro.core.clients.Tokens
import chiro.core.util.Ulid
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * One client's request for a document's text that waits for you: what it would get,
 * byte for byte, and why it waits. Bound to the client's token: a grant made for it is void once
 * the token changes.
 */
@Serializable
data class ApprovalRequest(
    val id: String,
    val client: String,
    val clientName: String,
    /** The client's token hash when it asked; a grant holds only while it is the same. */
    val tokenSha256: String?,
    val doc: String,
    val pages: String? = null,
    val tier: String,
    val reasons: List<String>,
    val redacted: Boolean = false,
    /** SHA-256 of exactly the text that would be released. */
    val payloadSha256: String,
    val created: String,
    val expires: String,
    val status: String = PENDING,
    /** `once` or `hour`, once decided. */
    val scope: String? = null,
    val decided: String? = null,
    /** SHA-256 of the key in the push's link: it opens and decides this request alone, and pairs nothing. */
    val keySha256: String,
    /** [READ], a document's text, or [REVEAL], values behind placeholders in clear. */
    val kind: String = READ,
    /** For [REVEAL]: the placeholders whose values it would show. */
    val placeholders: List<String>? = null,
    /** For [REVEAL]: the client's trust, `cloud` or `local`, which the approval page names. */
    val trust: String? = null,
) {
    /** Flags mark documents aimed at a machine: they are approved one request at a time, never for an hour. */
    val flagged: Boolean get() = reasons.any { it.startsWith("flag ") }

    /** Values in clear to a client: approved one request at a time, never for an hour. */
    val reveal: Boolean get() = kind == REVEAL

    /** Whether you may approve its client for an hour with it. */
    val hourAllowed: Boolean get() = !flagged && !reveal

    companion object {
        const val READ = "read"
        const val REVEAL = "reveal"
        const val PENDING = "pending"
        const val APPROVED = "approved"
        const val DENIED = "denied"
        const val USED = "used"
        const val ONCE = "once"
        const val HOUR = "hour"
    }
}

/** An hour in which a client's requests need no approval, flagged documents excepted. */
@Serializable
data class HourGrant(
    val client: String,
    val tokenSha256: String?,
    val until: String,
    val approval: String,
)

/**
 * Approval requests and grants in `.chiro/approvals/` and `.chiro/grants/` (lost the way they would
 * expire when the cache is deleted). The text a request would release sits beside it
 * until it is used, denied or expired. Who decides is the owner, signed in with a passkey,
 * or the push's one-request key.
 */
class Approvals(
    private val root: Path,
    private val clock: Clock = Clock.systemUTC(),
    /** How long a request waits for you, and an approved one for the client to ask again. */
    private val wait: Duration = Duration.ofHours(1),
) {
    private val requests = root.resolve("approvals")
    private val grants = root.resolve("grants")

    /** A new request; returns it and the one-time key for the push's link. */
    @Synchronized
    fun create(
        client: String,
        clientName: String,
        tokenSha256: String?,
        doc: String,
        pages: String?,
        tier: String,
        reasons: List<String>,
        redacted: Boolean,
        payload: String,
        kind: String = ApprovalRequest.READ,
        placeholders: List<String>? = null,
        trust: String? = null,
    ): Pair<ApprovalRequest, String> {
        clean()
        val key = secret()
        val now = clock.instant()
        val request =
            ApprovalRequest(
                id = Ulid.next(now),
                client = client,
                clientName = clientName,
                tokenSha256 = tokenSha256,
                doc = doc,
                pages = pages,
                tier = tier,
                reasons = reasons,
                redacted = redacted,
                payloadSha256 = Tokens.sha256(payload),
                created = now.toString(),
                expires = now.plus(wait).toString(),
                keySha256 = Tokens.sha256(key),
                kind = kind,
                placeholders = placeholders,
                trust = trust,
            )
        Files.createDirectories(requests)
        write(requests.resolve("${request.id}.txt"), payload)
        save(request)
        return request to key
    }

    fun get(id: String): ApprovalRequest? =
        id.takeIf { Ulid.PATTERN.matches(it) }?.let { requests.resolve("$it.json") }?.takeIf { it.exists() }?.let {
            runCatching { JSON.decodeFromString(ApprovalRequest.serializer(), it.readText()) }.getOrNull()
        }

    /** The text the request would release, while it is pending or approved and unused. */
    fun payload(id: String): String? =
        get(id)?.let { requests.resolve("${it.id}.txt") }?.takeIf { it.exists() }?.readText()

    /** Every request that has not expired, decided ones included, newest first. */
    fun recent(): List<ApprovalRequest> = all().filter { live(it) }.sortedByDescending { it.id }

    /** Requests still waiting, newest first. */
    fun pending(): List<ApprovalRequest> =
        all()
            .filter {
                it.status == ApprovalRequest.PENDING && live(it)
            }.sortedByDescending { it.id }

    /** The waiting request for exactly this, if the client asked before. */
    fun waiting(
        client: String,
        doc: String,
        pages: String?,
        payloadSha256: String,
        kind: String = ApprovalRequest.READ,
    ): ApprovalRequest? =
        pending().firstOrNull {
            it.kind == kind &&
                it.client == client &&
                it.doc == doc &&
                it.pages == pages &&
                it.payloadSha256 == payloadSha256
        }

    /** The request for exactly this, approved once and not used yet; null when none. */
    fun approvedOnce(
        client: String,
        tokenSha256: String?,
        doc: String,
        pages: String?,
        payloadSha256: String,
        kind: String = ApprovalRequest.READ,
    ): ApprovalRequest? =
        all().firstOrNull {
            it.status == ApprovalRequest.APPROVED &&
                it.scope == ApprovalRequest.ONCE &&
                it.kind == kind &&
                live(it) &&
                it.client == client &&
                it.tokenSha256 == tokenSha256 &&
                it.doc == doc &&
                it.pages == pages &&
                it.payloadSha256 == payloadSha256
        }

    /** Whether [id] was denied (the client gets no text for it). */
    fun denied(
        client: String,
        doc: String,
        pages: String?,
        payloadSha256: String,
        kind: String = ApprovalRequest.READ,
    ): ApprovalRequest? =
        all().firstOrNull {
            it.status == ApprovalRequest.DENIED &&
                it.kind == kind &&
                live(it) &&
                it.client == client &&
                it.doc == doc &&
                it.pages == pages &&
                it.payloadSha256 == payloadSha256
        }

    /**
     * How many requests of [kind] [client] made since [since], whatever became of them: a request
     * is kept at least an hour after it was made, so this counts the last hour exactly.
     */
    fun asked(
        client: String,
        kind: String,
        since: Instant,
    ): Int = all().count { it.client == client && it.kind == kind && !Instant.parse(it.created).isBefore(since) }

    /** An approved once-request has been released: it is spent, and its text is deleted. */
    @Synchronized
    fun use(id: String) {
        val r = get(id) ?: return
        save(r.copy(status = ApprovalRequest.USED))
        requests.resolve("$id.txt").deleteIfExists()
    }

    /** Your decision on [id]: `once` or `hour` (not for flagged documents), or a denial. */
    @Synchronized
    fun decide(
        id: String,
        approve: Boolean,
        scope: String = ApprovalRequest.ONCE,
    ): ApprovalRequest {
        val r = get(id)?.takeIf { live(it) } ?: throw IllegalArgumentException("no waiting request $id")
        require(r.status == ApprovalRequest.PENDING) { "request $id is ${r.status} already" }
        require(scope in setOf(ApprovalRequest.ONCE, ApprovalRequest.HOUR)) { "scope is once or hour" }
        require(!(approve && scope == ApprovalRequest.HOUR && r.flagged)) {
            "a flagged document is approved one request at a time"
        }
        require(!(approve && scope == ApprovalRequest.HOUR && r.reveal)) {
            "values in clear are approved one request at a time"
        }
        val now = clock.instant()
        val decided =
            r.copy(
                status = if (approve) ApprovalRequest.APPROVED else ApprovalRequest.DENIED,
                scope = if (approve) scope else null,
                decided = now.toString(),
                expires = now.plus(wait).toString(),
            )
        save(decided)
        if (!approve) requests.resolve("$id.txt").deleteIfExists()
        if (approve && scope == ApprovalRequest.HOUR) {
            Files.createDirectories(grants)
            write(
                grants.resolve("${r.client}.json"),
                JSON.encodeToString(
                    HourGrant.serializer(),
                    HourGrant(r.client, r.tokenSha256, now.plus(Duration.ofHours(1)).toString(), r.id),
                ),
            )
        }
        return decided
    }

    /** The hour grant for [client] with this token, while it runs. */
    fun hourGrant(
        client: String,
        tokenSha256: String?,
    ): HourGrant? {
        val file = grants.resolve("$client.json").takeIf { client.matches(SAFE) && it.exists() } ?: return null
        val grant =
            runCatching { JSON.decodeFromString(HourGrant.serializer(), file.readText()) }.getOrNull() ?: return null
        return grant.takeIf { it.tokenSha256 == tokenSha256 && Instant.parse(it.until).isAfter(clock.instant()) }
    }

    /**
     * Whether [key] is the key of request [id] from its push, and the request still waits. The key
     * opens and decides that one request, until it is decided or expires; it pairs nothing.
     */
    fun keyFits(
        id: String,
        key: String,
    ): Boolean {
        if (key.isBlank() || key.length > 200) return false
        val r = get(id) ?: return false
        return live(r) && r.status == ApprovalRequest.PENDING && Tokens.sameHash(Tokens.sha256(key), r.keySha256)
    }

    /** Deletes expired requests' texts and records, and ended grants. */
    @Synchronized
    fun clean() {
        for (r in all()) {
            if (!live(r)) {
                requests.resolve("${r.id}.txt").deleteIfExists()
                requests.resolve("${r.id}.json").deleteIfExists()
            }
        }
    }

    private fun live(r: ApprovalRequest): Boolean = Instant.parse(r.expires).isAfter(clock.instant())

    private fun all(): List<ApprovalRequest> =
        if (!requests.exists()) {
            emptyList()
        } else {
            requests.listDirectoryEntries("*.json").mapNotNull { get(it.name.removeSuffix(".json")) }
        }

    private fun save(r: ApprovalRequest) {
        Files.createDirectories(requests)
        write(requests.resolve("${r.id}.json"), JSON.encodeToString(ApprovalRequest.serializer(), r))
    }

    private fun write(
        file: Path,
        text: String,
    ) {
        val tmp = file.resolveSibling(".${file.name}.tmp")
        tmp.writeText(text)
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    companion object {
        private val JSON = Json { ignoreUnknownKeys = true }
        private val RANDOM = SecureRandom()
        private val SAFE = Regex("^[0-9A-Z]{26}$")

        fun of(
            vault: Path,
            clock: Clock = Clock.systemUTC(),
        ): Approvals = Approvals(vault.resolve(".chiro"), clock)

        private fun secret(): String =
            Base64.getUrlEncoder().withoutPadding().encodeToString(
                ByteArray(32).also {
                    RANDOM.nextBytes(it)
                },
            )
    }
}
