package chiro.server.web

import chiro.core.clients.Tokens
import chiro.core.journal.JournalEvent
import chiro.core.mirror.LeftInInbox
import chiro.core.mirror.MirrorPause
import chiro.core.mirror.MirrorRegistry
import chiro.core.mirror.MirrorsFile
import chiro.core.mirror.Refusal
import chiro.core.policy.Policies
import chiro.core.vault.SchemaCheck
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings
import org.snakeyaml.engine.v2.exceptions.MarkedYamlEngineException

private val log = LoggerFactory.getLogger("chiro.mirrors")

/** One mirror for the Mirrors page. */
@Serializable
data class MirrorInfo(
    val name: String,
    val tierLimit: String?,
    /** null for every area. */
    val areas: List<String>?,
    val active: Boolean,
    val revoked: String? = null,
    val syncTool: String? = null,
    /** The folder on the server, as the sync tool is to be pointed at it (inside the container). */
    val folder: String,
    /** What it should hold now, and what chiro put there. */
    val documents: Int,
    val bytes: Long,
    val files: Int,
    val lastSync: String? = null,
    val pause: MirrorPause? = null,
    val error: String? = null,
    val foreign: Int = 0,
    val edited: Int = 0,
    /** Markdown a device changed, waiting in `Changed/`. */
    val changed: Int = 0,
    /** Sync tools' conflict copies of chiro's files in the folder now. */
    val conflicts: Int = 0,
    /** The mirror's inbox: files taken into chiro's since the start, the last time, what stays. */
    val inboxTaken: Int = 0,
    val inboxKnown: Int = 0,
    val inboxLast: String? = null,
    val inboxLeft: List<LeftInInbox> = emptyList(),
    val inboxWaiting: Int = 0,
    /** Write-back: whether a device's changes come back as plans. */
    val writeBack: Boolean = false,
    /** A device's changes waiting: for your review as plans, or for your word on the device brake. */
    val waiting: List<WaitingChange> = emptyList(),
    /** The device brake: many changes at once, no plan until you answer. */
    val devicePause: MirrorPause? = null,
    /** The last changes chiro made no plan of, and why. */
    val refused: List<Refusal> = emptyList(),
)

/** A device's change waiting: its path in the mirror, and its plan while it has one. */
@Serializable
data class WaitingChange(
    val path: String,
    /** `edit`, `move`, `delete` or `conflict`. */
    val kind: String,
    /** A move's new path in the mirror; a conflict copy's original. */
    val to: String? = null,
    val doc: String? = null,
    val plan: String? = null,
    val since: String,
)

/** Your answer to a mirror's device brake: make plans of what it held, or put the vault's back. */
@Serializable
data class DeviceAnswer(
    val plans: Boolean,
)

@Serializable
data class MirrorsView(
    /** Whether this instance has a place for mirrors (`CHIRO_MIRRORS`, or `/data`). */
    val available: Boolean,
    val root: String? = null,
    val mirrors: List<MirrorInfo> = emptyList(),
    val problems: List<String> = emptyList(),
    /** `mirrors.yaml` as it is, and the hash a change must name. */
    val text: String? = null,
    val sha256: String? = null,
    /** For the form: the tiers a mirror may take, most open first, and the vault's areas. */
    val tiers: List<TierChoice> = emptyList(),
    val areas: List<AreaChoice> = emptyList(),
)

@Serializable
data class TierChoice(
    val id: String,
    val name: String,
)

@Serializable
data class AreaChoice(
    /** `10-19`. */
    val number: String,
    /** `10-19 Finanzen`. */
    val folder: String,
)

/** One mirror as the form sends it. */
@Serializable
data class MirrorForm(
    val name: String = "",
    val tierLimit: String,
    /** null for every area. */
    val areas: List<String>? = null,
    val active: Boolean = true,
    val syncTool: String? = null,
    /** Write-back; null leaves it as it was, and a new mirror without it is one way. */
    val writeBack: Boolean? = null,
    /** The owner confirmed that the mirror gets more than before. */
    val confirm: Boolean = false,
)

@Serializable
data class MirrorsChange(
    val text: String,
    /** The hash of the text the change was made on. */
    val expected: String,
    /** The owner confirmed that a mirror gets more than before. */
    val confirm: Boolean = false,
)

internal fun mirrorsView(context: OwnerContext): MirrorsView {
    val snapshot = context.snapshot()
    val file = MirrorRegistry.file(snapshot)
    val text =
        file
            ?.takeIf {
                java.nio.file.Files
                    .isRegularFile(it)
            }?.let {
                java.nio.file.Files
                    .readString(it)
            }
    val mirrors = context.mirrors
    if (mirrors == null) {
        val registry = MirrorRegistry.of(snapshot)
        return MirrorsView(
            available = false,
            problems = registry.problems,
            text = text,
            sha256 = Tokens.sha256(text ?: ""),
        )
    }
    val (views, problems) = mirrors.views()
    return MirrorsView(
        available = true,
        root = mirrors.root.toString(),
        mirrors =
            views.map { v ->
                MirrorInfo(
                    name = v.mirror.name,
                    tierLimit = v.mirror.tierLimit,
                    areas = v.mirror.areas,
                    active = v.mirror.active,
                    revoked = v.mirror.revoked,
                    syncTool = v.mirror.syncTool,
                    folder = v.folder.toString(),
                    documents = v.documents,
                    bytes = v.bytes,
                    files = v.state.files.size,
                    lastSync = v.state.lastSync,
                    pause = v.state.pause,
                    error = v.state.error,
                    foreign = v.state.foreign,
                    edited = v.state.edited,
                    changed = v.state.changed,
                    conflicts = v.state.conflicts,
                    writeBack = v.mirror.writeBack,
                    waiting =
                        v.waiting.map { (path, c) ->
                            WaitingChange(path, c.kind, c.moved[path] ?: c.of, c.doc, c.plan, c.since)
                        },
                    devicePause = v.state.devicePause,
                    refused = v.state.refused,
                ).let { info ->
                    val inbox = mirrors.inboxStatus(v.mirror.name)
                    info.copy(
                        inboxTaken = inbox.taken,
                        inboxKnown = inbox.known,
                        inboxLast = inbox.last,
                        inboxLeft = inbox.left,
                        inboxWaiting = inbox.waiting,
                    )
                }
            },
        problems = problems,
        tiers = tierChoices(context, snapshot),
        areas = areaChoices(snapshot),
        text = text,
        sha256 = Tokens.sha256(text ?: ""),
    )
}

/** The Mirrors page's routes: how each stands, lifting a pause, and `mirrors.yaml` as text. */
internal fun Route.mirrorRoutes(context: OwnerContext) {
    get("/mirrors") { call.respond(mirrorsView(context)) }
    post("/mirrors/{name}/resume") {
        val mirrors = context.mirrors ?: throw ApiException(HttpStatusCode.Conflict, NO_MIRRORS)
        val name = call.parameters["name"].orEmpty()
        if (!mirrors.resume(name)) throw ApiException(HttpStatusCode.Conflict, "Mirror $name is not paused.")
        log.info("Session {} ({}) lifted the pause of mirror {}", call.owner.device, call.owner.name, name)
        call.respond(Done(message = "Mirror $name goes on with its next run."))
    }
    // The device brake: plans of what it held, or the vault's version back.
    post("/mirrors/{name}/device") {
        val mirrors = context.mirrors ?: throw ApiException(HttpStatusCode.Conflict, NO_MIRRORS)
        val name = call.parameters["name"].orEmpty()
        val answer = call.receive<DeviceAnswer>()
        if (!mirrors.answerDevice(name, answer.plans)) {
            throw ApiException(HttpStatusCode.Conflict, "Mirror $name holds no device's changes.")
        }
        log.info(
            "Session {} ({}) answered the device brake of mirror {}: {}",
            call.owner.device,
            call.owner.name,
            name,
            if (answer.plans) "plans" else "put back",
        )
        call.respond(
            Done(
                message =
                    if (answer.plans) {
                        "Mirror $name makes a plan of each change with its next run; they wait under Plans."
                    } else {
                        "Mirror $name puts the vault's version back with its next run; the device's wait in Changed/."
                    },
            ),
        )
    }
    // The form: add, change, retire; each a line edit of mirrors.yaml.
    post("/mirrors/entries") {
        val form = checkedForm(context, call.receive<MirrorForm>())
        val name = form.name.trim()
        if (!Regex("^[a-z0-9][a-z0-9-]{0,39}$").matches(name)) {
            throw ApiException(
                HttpStatusCode.BadRequest,
                "A mirror's name has small letters, digits and dashes, like laptop or phone-pcloud.",
            )
        }
        val mirror =
            chiro.core.mirror.Mirror(
                name = name,
                tierLimit = form.tierLimit,
                areas = form.areas,
                active = form.active,
                syncTool = form.syncTool,
                writeBack = form.writeBack == true,
                created =
                    java.time.OffsetDateTime
                        .now(java.time.ZoneOffset.UTC)
                        .withNano(0)
                        .toString(),
            )
        changeMirrors(context, form.confirm, "added $name") { MirrorsFile.add(it, mirror) }
        log.info("Session {} ({}) added mirror {}", call.owner.device, call.owner.name, name)
        call.respond(mirrorsView(context))
    }
    put("/mirrors/entries/{name}") {
        val name = call.parameters["name"].orEmpty()
        val form = checkedForm(context, call.receive<MirrorForm>())
        val old =
            MirrorRegistry.of(context.snapshot()).find(name)
                ?: throw ApiException(HttpStatusCode.NotFound, "There is no mirror $name in mirrors.yaml.")
        val change =
            listOfNotNull(
                "tier_limit ${old.tierLimit} -> ${form.tierLimit}".takeIf { old.tierLimit != form.tierLimit },
                "areas ${MirrorsFile.flowAreas(old.areas)} -> ${MirrorsFile.flowAreas(form.areas)}".takeIf {
                    old.areas !=
                        form.areas
                },
                "active ${old.active} -> ${form.active}".takeIf { old.active != form.active },
                "sync_tool ${old.syncTool} -> ${form.syncTool}".takeIf {
                    form.syncTool != null &&
                        old.syncTool != form.syncTool
                },
                "write_back ${old.writeBack} -> ${form.writeBack}".takeIf {
                    form.writeBack != null &&
                        old.writeBack != form.writeBack
                },
            ).joinToString(", ")
        if (change.isNotEmpty()) {
            changeMirrors(context, form.confirm, "$name: $change") {
                MirrorsFile.change(it, name, form.tierLimit, form.areas, form.active, form.syncTool, form.writeBack)
            }
            log.info("Session {} ({}) changed mirror {}: {}", call.owner.device, call.owner.name, name, change)
        }
        call.respond(mirrorsView(context))
    }
    post("/mirrors/entries/{name}/retire") {
        val name = call.parameters["name"].orEmpty()
        val at =
            java.time.OffsetDateTime
                .now(java.time.ZoneOffset.UTC)
                .withNano(0)
                .toString()
        changeMirrors(context, true, "retired $name") { MirrorsFile.revoke(it, name, at) }
        log.info("Session {} ({}) retired mirror {}", call.owner.device, call.owner.name, name)
        call.respond(mirrorsView(context))
    }
    put("/mirrors") {
        val change = call.receive<MirrorsChange>()
        val snapshot = context.snapshot()
        val policies = context.policies(snapshot)
        val data =
            try {
                Load(LoadSettings.builder().build()).loadFromString(change.text)
            } catch (e: Exception) {
                // The parser's own words go to the log; the owner gets the line to fix.
                log.info("mirrors.yaml from session {} is not YAML: {}", call.owner.device, e.message)
                val line =
                    (e as? MarkedYamlEngineException)
                        ?.problemMark
                        ?.orElse(null)
                        ?.line
                        ?.plus(1)
                throw ApiException(
                    HttpStatusCode.BadRequest,
                    if (line != null) {
                        "mirrors.yaml is not valid YAML (line $line). Fix that line and save again."
                    } else {
                        "mirrors.yaml is not valid YAML. Fix it and save again."
                    },
                )
            }
        val errors = SchemaCheck().check(SchemaCheck.Schema.MIRRORS, data)
        if (errors.isNotEmpty()) throw ApiException(HttpStatusCode.BadRequest, sentences(errors.take(3)))
        val after = MirrorRegistry.parse(change.text, policies)
        val before = MirrorRegistry.of(snapshot)
        val more = more(policies, before, after)
        if (more.isNotEmpty() && !change.confirm) throw ApiException(HttpStatusCode.Conflict, carriesMore(more))
        var unchanged = false
        context.vault.changeSystemFile(MirrorRegistry.FILE) { current, s ->
            if (!Tokens.sameHash(Tokens.sha256(current ?: ""), change.expected)) {
                throw ApiException(HttpStatusCode.Conflict, "mirrors.yaml changed meanwhile. Load it again.")
            }
            unchanged = current == change.text
            val path = MirrorRegistry.file(s)!!.let { s.root.relativize(it).joinToString("/") }
            change.text to
                if (unchanged) {
                    emptyList()
                } else {
                    listOf(
                        JournalEvent(
                            type = JournalEvent.MIRROR_CHANGED,
                            by = "user",
                            path = path,
                            change = if (current == null) "created" else "edited",
                        ),
                    )
                }
        }
        if (!unchanged) {
            log.info("Session {} ({}) changed mirrors.yaml", call.owner.device, call.owner.name)
            context.mirrors?.wake()
        }
        call.respond(mirrorsView(context))
    }
}

/** The tiers a mirror may take: every one but the server-only. */
private fun tierChoices(
    context: OwnerContext,
    snapshot: chiro.core.vault.VaultSnapshot,
): List<TierChoice> {
    val policies = runCatching { context.policies(snapshot) }.getOrNull() ?: return emptyList()
    return policies.tiers.dropLast(1).map { TierChoice(it.id, it.name) }
}

/** The vault's areas, `00-09 System` left out: it is never mirrored. */
private fun areaChoices(snapshot: chiro.core.vault.VaultSnapshot): List<AreaChoice> {
    val area = Regex("^([1-9]0-[1-9]9)( .*)?$")
    return java.nio.file.Files.list(snapshot.root).use { s ->
        s
            .map { it.fileName.toString() }
            .toList()
            .mapNotNull { name -> area.find(name)?.let { AreaChoice(it.groupValues[1], name) } }
            .sortedBy { it.number }
    }
}

/**
 * Changes `mirrors.yaml` with [edit] under the vault lock, journalled as `mirror.changed` by the
 * owner with what changed, and wakes the mirrors. [more] names a mirror that would carry
 * more than before; that needs [confirm].
 */
private fun changeMirrors(
    context: OwnerContext,
    confirm: Boolean,
    change: String,
    edit: (String) -> String,
) {
    val snapshot = context.snapshot()
    val policies = context.policies(snapshot)
    context.vault.changeSystemFile(MirrorRegistry.FILE) { current, s ->
        val before = current ?: MirrorsFile.EMPTY
        val after =
            try {
                edit(before)
            } catch (e: IllegalArgumentException) {
                throw ApiException(HttpStatusCode.BadRequest, e.message ?: CANNOT_HOLD)
            } catch (e: IllegalStateException) {
                throw ApiException(HttpStatusCode.Conflict, e.message ?: CANNOT_HOLD)
            }
        val more = more(policies, MirrorRegistry.parse(before, policies), MirrorRegistry.parse(after, policies))
        if (more.isNotEmpty() && !confirm) throw ApiException(HttpStatusCode.Conflict, carriesMore(more))
        val path = MirrorRegistry.file(s)!!.let { s.root.relativize(it).joinToString("/") }
        after to listOf(JournalEvent(type = JournalEvent.MIRROR_CHANGED, by = "user", path = path, change = change))
    }
    context.mirrors?.wake()
}

/** A form's mirror, checked: a slug, a tier a mirror may take, areas the vault has. */
private fun checkedForm(
    context: OwnerContext,
    form: MirrorForm,
): MirrorForm {
    val snapshot = context.snapshot()
    val tiers = tierChoices(context, snapshot).map { it.id }
    if (form.tierLimit !in
        tiers
    ) {
        throw ApiException(HttpStatusCode.BadRequest, "A mirror's tier limit is one of ${tiers.joinToString()}.")
    }
    val areas = areaChoices(snapshot).map { it.number }
    val wanted = form.areas?.distinct()?.sorted()
    if (wanted != null && (wanted.isEmpty() || wanted.any { it !in areas })) {
        throw ApiException(HttpStatusCode.BadRequest, "Pick areas the vault has, or all of them.")
    }
    return form.copy(areas = wanted, syncTool = form.syncTool?.trim()?.ifEmpty { null })
}

private const val NO_MIRRORS = "Mirrors are off on this chiro. Its log says why."
private const val CANNOT_HOLD = "mirrors.yaml cannot hold this change. Edit the file as text instead."

/** The answer when [more] mirrors would carry more than before: the owner confirms it first. */
private fun carriesMore(more: List<String>): String =
    "${if (more.size == 1) "Mirror" else "Mirrors"} ${more.joinToString()} would carry more than before. " +
        "This needs your confirmation."

/**
 * The mirrors that would carry more after a change: new or newly active ones, a looser limit,
 * more areas. Each needs the owner's confirmation, as raising a client's limit does.
 */
internal fun more(
    policies: Policies,
    before: MirrorRegistry,
    after: MirrorRegistry,
): List<String> =
    after.mirrors.filter { it.syncs }.mapNotNull { m ->
        val old = before.find(m.name)?.takeIf { it.syncs } ?: return@mapNotNull m.name
        val looser =
            (m.tierLimit?.let { policies.rank(it) } ?: -1) > (old.tierLimit?.let { policies.rank(it) } ?: -1)
        val wider = old.areas != null && (m.areas == null || !old.areas!!.containsAll(m.areas!!))
        if (looser || wider) m.name else null
    }
