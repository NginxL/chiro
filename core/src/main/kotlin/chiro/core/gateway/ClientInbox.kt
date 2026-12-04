package chiro.core.gateway

import chiro.core.approval.Notifier
import chiro.core.clients.ApiClient
import chiro.core.clients.ClientRegistry
import chiro.core.clients.Tokens
import chiro.core.intake.Capture
import chiro.core.intake.Importer
import chiro.core.journal.AuditRecord
import chiro.core.plan.PlanRejected
import chiro.core.service.VaultService
import chiro.core.text.InjectionScanner
import chiro.core.text.NoteText
import chiro.core.util.Ulid
import chiro.core.vault.FileNames
import chiro.core.vault.Filed
import chiro.core.vault.Flags
import chiro.core.vault.Frontmatter
import chiro.core.vault.FrontmatterException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.Path
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * How a client adds documents to the inbox (`add_to_inbox`, for a client whose `add_to_inbox` is
 * on): a text it has, or a file it sends to a one-time upload link. Either goes the way of the web
 * app's capture ([Capture]), so it gets the same checks, flags and suggestion; its notes say
 * `source: client:<id>`. A client never files what it adds: that stays the owner's.
 *
 * At most [perDay] documents per client and day, over both forms. A link is
 * [LINK_TOKEN_BYTES] random bytes, kept only as its SHA-256 and only in memory, bound to its
 * client, good for one request within [linkLife]; whether its client may still add is read from
 * `clients.yaml` when it is used, so revoking the client or turning its switch off ends its open
 * links. The owner gets one push for what came in within [batch].
 */
class ClientInbox(
    private val service: VaultService,
    val capture: Capture,
    private val notifier: Notifier? = null,
    private val clock: Clock = Clock.systemUTC(),
    private val batch: Duration = Duration.ofMinutes(2),
    val perDay: Int = PER_DAY,
    val linkLife: Duration = Duration.ofMinutes(10),
) : AutoCloseable {
    /** Why chiro took nothing: [reason] for the audit log, the message for the client. */
    class Refused(
        val reason: String,
        message: String,
    ) : Exception(message)

    /** A token no open link has: unknown, or forgotten an hour after it expired. Nobody to audit it for. */
    class UnknownLink : Exception("This upload link is not chiro's, or it expired long ago.")

    /** A link just made: [token] is shown once, in the answer to the client. */
    data class Given(
        val token: String,
        val name: String,
        val expires: Instant,
    )

    /** A link a request has used: who may send what. */
    class Claim(
        val client: ApiClient,
        val name: String,
    )

    private class Link(
        val client: String,
        val name: String,
        val expires: Instant,
    ) {
        var used = false
    }

    private class Pending(
        val name: String,
    ) {
        var added = 0
        var capped = 0
    }

    /** Open and recently used links, by their token's SHA-256. */
    private val links = ConcurrentHashMap<String, Link>()

    /** One lock per client: its count and its add go together, so two adds at once never pass the cap. */
    private val locks = ConcurrentHashMap<String, Any>()
    private val pending = LinkedHashMap<String, Pending>()
    private val notices: ScheduledExecutorService? =
        notifier?.let {
            Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "chiro-inbox-notices").apply { isDaemon = true }
            }
        }

    /**
     * [text] under [title] into the inbox, as a Markdown document from [client]: its formatting
     * kept, every other sign that starts markup a character ([NoteText.formatted]).
     */
    fun addText(
        client: ApiClient,
        title: String,
        text: String,
    ): Capture.Captured {
        mayAdd(client)
        val heading = title.trim().replace(Regex("\\s+"), " ")
        if (heading.isEmpty() || heading.length > MAX_TITLE) {
            throw Refused("title", "A title needs 1 to $MAX_TITLE characters.")
        }
        if (text.isBlank()) throw Refused("empty", "The text is empty.")
        if (PlanTools.PLACEHOLDER.containsMatchIn(heading + "\n" + text)) {
            throw Refused(
                "placeholder",
                "The text holds a placeholder such as <PERSON_1>: placeholders stand for data you never saw, and " +
                    "chiro writes none into the archive. Write the text without them.",
            )
        }
        // A heading first, so a client's own frontmatter is text, never chiro's keys.
        val markdown = "# $heading\n\n${text.trim()}\n"
        if (markdown.toByteArray(Charsets.UTF_8).size > MAX_TEXT) {
            throw Refused(
                "too large",
                "A text may have at most ${MAX_TEXT / 1_000_000} MB; for more, send it as a file.",
            )
        }
        val name = Capture.name(fileName(heading) + ".md")
        return locked(client) {
            capped(client, open(client))
            capture.staged { staging ->
                Files.writeString(staging.resolve(name), NoteText.formatted(markdown))
                take(client, staging, name, checked(markdown))
            }
        }
    }

    /** A one-time link for [client] to send the file [name] (of [size] bytes, if it said). */
    fun link(
        client: ApiClient,
        name: String,
        size: Long?,
    ): Given {
        mayAdd(client)
        val file =
            try {
                Capture.name(name)
            } catch (e: Capture.Refused) {
                throw refused(e)
            }
        if (size != null && size > Capture.MAX) throw refused(Capture.tooLarge())
        if (size != null && size <= 0) throw Refused("empty", "The file is empty.")
        prune()
        return locked(client) {
            capped(client, open(client))
            val token = Base64.getUrlEncoder().withoutPadding().encodeToString(random(LINK_TOKEN_BYTES))
            val expires = clock.instant().plus(linkLife)
            links[Tokens.sha256(token)] = Link(client.id, file, expires)
            Given(token, file, expires)
        }
    }

    /**
     * The link [token] used now, by whichever request comes first: it works once, before it
     * expires, and only while its client may add. Every refusal of a link chiro knows is in the
     * audit log as its client's.
     */
    fun claim(token: String): Claim {
        prune()
        val link = links[Tokens.sha256(token)] ?: throw UnknownLink()
        val first =
            synchronized(link) {
                val unused = !link.used
                link.used = true
                unused
            }
        val known = clientOf(link.client)
        val client = known ?: throw UnknownLink()
        val args = args(link.name)
        if (!first) throw audited(client, "link used", USED_MESSAGE, args)
        if (!clock.instant().isBefore(link.expires)) throw audited(client, "link expired", EXPIRED_MESSAGE, args)
        if (!client.connects) throw audited(client, "client revoked", REVOKED_MESSAGE, args)
        if (!client.addToInbox) throw audited(client, "inbox off", OFF_MESSAGE, args)
        return Claim(client, link.name)
    }

    /** The file of [claim], received into [staging], into the inbox; the add or its refusal audited. */
    fun finish(
        claim: Claim,
        staging: Path,
    ): Capture.Captured {
        val args = args(claim.name, Files.size(staging.resolve(claim.name)))
        val captured =
            try {
                locked(claim.client) {
                    capped(claim.client)
                    // A Markdown file is a client's text as much as one it adds as text.
                    val file = staging.resolve(claim.name)
                    val markdown = claim.name.endsWith(".md", ignoreCase = true)
                    take(claim.client, staging, claim.name, if (markdown) kept(file) else null)
                }
            } catch (e: Refused) {
                throw audited(claim.client, e.reason, e.message!!, args)
            }
        audit(claim.client, ADDED, args, doc = captured.id)
        return captured
    }

    /** [claim]'s file was refused while it came in (too large): audited as the client's. */
    fun refused(
        claim: Claim,
        refusal: Capture.Refused,
    ): Refused = refused(refusal).let { audited(claim.client, it.reason, it.message!!, args(claim.name)) }

    /** How many documents [client] added today, in the vault's time zone: what the cap counts. */
    fun addedToday(client: ApiClient): Int {
        val snapshot = service.snapshot ?: return 0
        val today = LocalDate.ofInstant(clock.instant(), service.zone)
        return snapshot.documents.count { d ->
            d.meta.source == client.by && Filed.added(d.meta)?.let { LocalDate.ofInstant(it, service.zone) } == today
        }
    }

    /** How many more [client] may add today: what the cap leaves, less its links not used yet. */
    fun left(client: ApiClient): Int = (perDay - addedToday(client) - open(client)).coerceAtLeast(0)

    /** Pushes what is waiting now, one notice per client. */
    fun flush() {
        val due = synchronized(pending) { pending.values.toList().also { pending.clear() } }
        val notifier = notifier ?: return
        for (p in due) notifier.notice("chiro: inbox", notice(p), urgent = false)
    }

    override fun close() {
        notices?.shutdownNow()
    }

    private fun take(
        client: ApiClient,
        staging: Path,
        name: String,
        given: Importer.Given?,
    ): Capture.Captured {
        val captured =
            try {
                // chiro's own import, as for a mirror's inbox: a client is not let into import plans.
                capture.take(staging, name, by = "chiro", origin = client.by, given = given)
            } catch (e: Capture.Refused) {
                throw refused(e)
            } catch (e: PlanRejected) {
                throw Refused("not taken", "chiro does not take this file: ${e.reasons.joinToString("; ")}")
            }
        noted(client) { it.added++ }
        return captured
    }

    /** Refuses a client whose switch is off: the tool's own check, the same as the link's. */
    private fun mayAdd(client: ApiClient) {
        if (!client.addToInbox) throw Refused("inbox off", OFF_MESSAGE)
    }

    /**
     * [client]'s links not used yet: each holds a place under the cap until it is used or expires,
     * so twenty links at once cannot pass it. Using one needs no place more.
     */
    private fun open(client: ApiClient): Int {
        val now = clock.instant()
        return links.values.count { it.client == client.id && !it.used && it.expires.isAfter(now) }
    }

    /** Refuses when [client] has added [perDay] documents today, counting [open] links it has not used. */
    private fun capped(
        client: ApiClient,
        open: Int = 0,
    ) {
        if (addedToday(client) + open < perDay) return
        noted(client) { it.capped++ }
        throw Refused(
            "daily cap",
            "This client has added $perDay documents to the inbox today, as many as chiro takes from one " +
                "client in a day. Tell the user: they can add more in chiro's web app, or you can try again tomorrow.",
        )
    }

    private fun <T> locked(
        client: ApiClient,
        block: () -> T,
    ): T = synchronized(locks.computeIfAbsent(client.id) { Any() }) { block() }

    private fun clientOf(id: String): ApiClient? {
        val snapshot = service.snapshot ?: return null
        return runCatching { ClientRegistry.of(snapshot) }.getOrNull()?.clients?.firstOrNull { it.id == id }
    }

    /** Forgets links an hour past their end: until then, a second use is told the link was used. */
    private fun prune() {
        val before = clock.instant().minus(Duration.ofHours(1))
        links.entries.removeIf { it.value.expires.isBefore(before) }
    }

    private fun noted(
        client: ApiClient,
        change: (Pending) -> Unit,
    ) {
        val notices = notices ?: return
        synchronized(pending) {
            val first = pending.isEmpty()
            change(pending.getOrPut(client.id) { Pending(client.name) })
            if (first) notices.schedule({ runCatching { flush() } }, batch.toMillis(), TimeUnit.MILLISECONDS)
        }
    }

    private fun audited(
        client: ApiClient,
        reason: String,
        message: String,
        args: JsonObject,
    ): Refused {
        audit(client, Gateway.REFUSED, args, error = reason)
        return Refused(reason, message)
    }

    private fun audit(
        client: ApiClient,
        decision: String,
        args: JsonObject,
        doc: String? = null,
        error: String? = null,
    ) {
        val log = service.audit() ?: throw IllegalStateException("no audit log")
        log.append(
            AuditRecord(
                by = client.by,
                request = Ulid.next(clock.instant()),
                tool = UPLOAD,
                decision = decision,
                doc = doc,
                error = error,
                args = args,
            ),
        )
    }

    private fun args(
        name: String,
        size: Long? = null,
    ) = buildJsonObject {
        put("name", name)
        size?.let { put("size", it) }
    }

    companion object {
        /** What a client may add in a day, both forms together. */
        const val PER_DAY = 20

        /** The most a text may have, as UTF-8: about 1 MB. */
        const val MAX_TEXT = 1_000_000
        const val MAX_TITLE = 200
        const val LINK_TOKEN_BYTES = 32

        /** The audit log's name for a request to an upload link; not an MCP tool. */
        const val UPLOAD = "inbox_upload"
        const val ADDED = "added"

        internal const val OFF_MESSAGE =
            "This client may not add documents to the inbox. The user can allow it on the Clients page of chiro's web app."
        internal const val USED_MESSAGE =
            "This upload link was used already: each link takes one file. Ask add_to_inbox for a new one."
        internal const val EXPIRED_MESSAGE = "This upload link expired. Ask add_to_inbox for a new one."
        internal const val REVOKED_MESSAGE = "The client this link was made for was revoked."

        private val RANDOM = SecureRandom()

        private fun random(n: Int): ByteArray = ByteArray(n).also { RANDOM.nextBytes(it) }

        /** A file name for a text's title: what file names cannot take replaced, at most 100 characters. */
        internal fun fileName(title: String): String {
            val name =
                FileNames
                    .nfc(title)
                    .map { if (it in FileNames.FORBIDDEN || it.code < 32) '-' else it }
                    .joinToString("")
                    .trim(' ', '.', '-')
                    .take(FileNames.MAX)
                    .trimEnd(' ', '.', '-')
            return name.ifEmpty { "Text" }
        }

        /**
         * The Markdown file [file] a client sent, rewritten as chiro keeps a client's text: its
         * head as written (the import takes no `<%` and no key that is not a plain word from it),
         * its text [NoteText.formatted]. What the checks find in it as it was sent, for the import.
         */
        internal fun kept(file: Path): Importer.Given? {
            val text =
                try {
                    Charsets.UTF_8
                        .newDecoder()
                        .decode(ByteBuffer.wrap(Files.readAllBytes(file)))
                        .toString()
                } catch (e: CharacterCodingException) {
                    throw Refused("not taken", "chiro does not take this file: it is not UTF-8 text.")
                }
            val normalized = text.removePrefix("\uFEFF").replace("\r\n", "\n")
            val note =
                try {
                    Frontmatter.parse(normalized)
                } catch (e: FrontmatterException) {
                    throw Refused("not taken", "chiro does not take this file: its frontmatter is not valid YAML.")
                }
            val body = note?.body ?: normalized
            Files.writeString(file, normalized.dropLast(body.length) + NoteText.formatted(body))
            return checked(text)
        }

        /**
         * What the checks find in a client's Markdown as it was sent, for the import to flag. They
         * read it before chiro escaped it: a backslash keeps a picture that carries data out from
         * being one, and from being what the checks look for, while a model that reads the text
         * may take the backslash out again.
         */
        internal fun checked(text: String): Importer.Given? {
            val found = InjectionScanner.scan(text)
            if (found.isEmpty()) return null
            return Importer.Given(
                flags = listOf(Flags.INJECTION_SUSPECT),
                why = "the client's text reads like an attack on a model (${found.joinToString(", ")})",
            )
        }

        /** [refusal] of [Capture], in this class's words. */
        internal fun refused(refusal: Capture.Refused): Refused =
            Refused(
                when (refusal.reason) {
                    Capture.Reason.NAME -> "name"
                    Capture.Reason.TYPE -> "type"
                    Capture.Reason.EMPTY -> "empty"
                    Capture.Reason.TOO_LARGE -> "too large"
                    Capture.Reason.DUPLICATE -> "duplicate"
                    Capture.Reason.NOT_TAKEN -> "not taken"
                },
                refusal.message ?: "chiro does not take this file.",
            )

        private fun notice(p: Pending): String {
            val added =
                if (p.added >
                    0
                ) {
                    "${p.name} added ${p.added} document${if (p.added == 1) "" else "s"} to the inbox."
                } else {
                    null
                }
            val capped =
                if (p.capped > 0) {
                    "${if (added == null) p.name else "It"} reached its limit for today; chiro refused " +
                        "${p.capped} more."
                } else {
                    null
                }
            return listOfNotNull(added, capped).joinToString(" ")
        }
    }
}
