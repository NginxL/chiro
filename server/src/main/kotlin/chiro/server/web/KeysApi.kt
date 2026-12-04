package chiro.server.web

import chiro.core.backup.BackupConfig
import chiro.core.backup.Rclone
import chiro.core.config.SecretChange
import chiro.core.config.SecretNames
import chiro.core.config.SecretSource
import chiro.core.config.SecretState
import chiro.core.config.SecretsUnavailable
import chiro.core.config.StoreStatus
import chiro.core.journal.AuditRecord
import chiro.core.util.Ulid
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory

/** A secret as the pages show it: where it comes from and when it changed, never its value. */
@Serializable
data class KeyView(
    val name: String,
    /** `environment`, `app`, or null while nothing sets it. */
    val source: String? = null,
    /** `NAME` or `NAME_FILE`, for one from the environment. */
    val via: String? = null,
    /** When it was last set, for one from the web app (an ISO instant). */
    val changed: String? = null,
    /** Why the environment's variable cannot be used. */
    val problem: String? = null,
    /** The web app holds a value too, which waits until the environment no longer sets it. */
    val shadowed: Boolean = false,
) {
    companion object {
        fun of(state: SecretState): KeyView =
            KeyView(
                name = state.name,
                source =
                    when (state.source) {
                        SecretSource.ENVIRONMENT -> "environment"
                        SecretSource.APP -> "app"
                        null -> null
                    },
                via = state.via,
                changed = state.changed?.toString(),
                problem = state.problem,
                shadowed = state.shadowed,
            )
    }
}

/** Whether keys and passwords can be set in the web app, and what to do when they cannot. */
@Serializable
data class StoreView(
    /** `ready`, `no_key`, `locked` or `no_data_folder`. */
    val state: String,
    val message: String? = null,
    /** The file, for the Server page. */
    val file: String? = null,
) {
    companion object {
        fun of(status: StoreStatus): StoreView = StoreView(status.state, status.message, status.file?.toString())
    }
}

/** The store, the master key, and the keys and passwords that are set. */
@Serializable
data class KeysView(
    val store: StoreView,
    /** The master key, which only the environment sets. */
    val masterKey: KeyView,
    /** Those set, in the environment or the web app, and those the environment sets in a way chiro cannot use. */
    val secrets: List<KeyView>,
)

/** A value to set. It is never sent back. */
@Serializable
data class SecretValue(
    val value: String = "",
) {
    override fun toString() = "SecretValue(***)"
}

internal fun Route.keysRoutes(context: OwnerContext) {
    get("/keys") { call.respond(keysView(context)) }
    post("/keys/{name}") {
        val name = call.parameters["name"].orEmpty()
        val body = call.receive<SecretValue>()
        val change = changeSecret(context, name, body.value)
        val state = context.secretResolver.state(name)
        val said =
            buildString {
                append(if (change == SecretChange.REPLACED) "$name is replaced." else "$name is set.")
                if (state.shadowed) {
                    append(" The environment sets it too, and its value is used until $name is gone from there.")
                }
            }
        call.respond(Done(message = said))
    }
    delete("/keys/{name}") {
        val name = call.parameters["name"].orEmpty()
        val cleared = changeSecret(context, name, null) != null
        val after = context.secretResolver.state(name)
        val said =
            when {
                !cleared -> "Nothing was set for $name in the web app."
                after.source == SecretSource.ENVIRONMENT -> "$name is cleared here; the environment's value is used."
                else -> "$name is cleared."
            }
        call.respond(Done(message = said))
    }
}

/**
 * The page's view: the store, the master key, and the secrets that are set or have a problem. One
 * nothing sets is left out: each is set where it is used (a provider's card, the Backups page, a
 * mail account's card, the setup's phone step), and a list of every name chiro could read is
 * mostly ones nobody needs.
 */
internal fun keysView(context: OwnerContext): KeysView {
    val resolver = context.secretResolver
    val env = resolver.environment()
    val names =
        (env.secrets.filter { it != SecretNames.MASTER_KEY } + remoteVariables(context) + resolver.stored().keys)
            .filter { SecretNames.storable(it) }
            .distinct()
    return KeysView(
        store = StoreView.of(resolver.status()),
        masterKey = KeyView.of(env.state(SecretNames.MASTER_KEY)),
        secrets =
            names
                .map { env.state(it) }
                .filter { it.source != null || it.problem != null }
                .map { KeyView.of(it) },
    )
}

/** Every variable of the rclone remotes chiro knows of: its type and each option, set or not. */
private fun remoteVariables(context: OwnerContext): List<String> =
    context.backups?.remotes().orEmpty().flatMap { r ->
        listOf(Rclone.typeVariable(r.name)) + r.options.keys +
            Rclone.KNOWN[r.type].orEmpty().map { Rclone.prefix(r.name) + it.option }
    }

/**
 * Sets [name] to [value] in the web app, or clears it when [value] is null; the change, if any. A
 * backup's secret changes while no backup runs, and the schedules take it at once. Every change is
 * a record in the audit log and a push to the owner's phone, both without the value.
 */
internal fun changeSecret(
    context: OwnerContext,
    name: String,
    value: String?,
): SecretChange? {
    if (!SecretNames.storable(name)) {
        throw ApiException(HttpStatusCode.BadRequest, "$name is not a secret chiro keeps in the web app.")
    }
    if (value != null && name.endsWith("_TYPE") && name.startsWith(Rclone.REMOTE_PREFIX)) {
        if (!BACKEND_NAME.matches(value.trim())) {
            throw ApiException(
                HttpStatusCode.BadRequest,
                "An rclone remote's type is the name of one of rclone's backends, such as pcloud or drive.",
            )
        }
    }
    val resolver = context.secretResolver
    val apply = {
        if (value == null) {
            if (resolver.clear(name)) SecretChange.CLEARED else null
        } else {
            resolver.set(name, if (name.endsWith("_TYPE")) value.trim() else value)
        }
    }
    val change =
        try {
            val backups = context.backups
            if (backups != null && backupSecret(name)) backups.secretsChanged(apply) else apply()
        } catch (e: SecretsUnavailable) {
            throw ApiException(HttpStatusCode.Conflict, e.message ?: "Keys and passwords cannot be set here now.")
        } catch (e: IllegalStateException) {
            throw ApiException(
                HttpStatusCode.Conflict,
                sentence(
                    e.message ?: "A backup runs; try again when it is done.",
                ),
            )
        } ?: return null
    audit(context, name, change)
    context.notifier?.notice(
        "chiro: $name ${change.wire}",
        "$name was ${change.wire} in the web app. If you did not do this, sign out every browser and check " +
            "the Server page.",
        urgent = change != SecretChange.SET,
    )
    return change
}

/** Whether a backup reads [name]: the password, a target kind's account, or an rclone remote's variable. */
private fun backupSecret(name: String): Boolean =
    name in BackupConfig.VARIABLES || name.startsWith(Rclone.REMOTE_PREFIX)

private fun audit(
    context: OwnerContext,
    name: String,
    change: SecretChange,
) {
    runCatching {
        context.vault.audit()?.append(
            AuditRecord(
                by = "user",
                request = Ulid.next(),
                tool = "secret",
                decision = change.wire,
                target = name,
            ),
        )
    }.onFailure { LoggerFactory.getLogger("chiro.secrets").warn("The audit log was not written: {}", it.message) }
}

/** One of rclone's backends: lowercase letters and digits, as `pcloud`, `drive` or `s3`. */
private val BACKEND_NAME = Regex("^[a-z][a-z0-9]{0,31}$")
