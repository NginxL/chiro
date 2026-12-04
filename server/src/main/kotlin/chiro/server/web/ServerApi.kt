package chiro.server.web

import chiro.core.BuildInfo
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.serialization.Serializable
import java.nio.file.Path

/** A secret as the app may show it: its name, whether it is set and from where, never its value. */
@Serializable
data class SecretSetting(
    val name: String,
    /** `NAME`, `NAME_FILE` or `the web app`; null while unset. */
    val source: String? = null,
    /** Why it cannot be used: both set, a file that cannot be read or is empty. */
    val problem: String? = null,
)

/** The Server page: how this instance is configured, in one place. */
@Serializable
data class ServerView(
    val version: String,
    val commit: String,
    val publicUrl: String? = null,
    val vault: String,
    /** chiro's data folder, when it has one it can write. */
    val data: String? = null,
    /** The companions beside chiro, each with the address chiro uses. */
    val companions: Map<String, String> = emptyMap(),
    val secrets: List<SecretSetting>,
    /** The keys and passwords: the master key, whether the web app can keep them, and each one's state. */
    val keys: KeysView,
    /** Every setting chiro could not use, in words. */
    val problems: List<String> = emptyList(),
    val services: List<ServiceView>,
)

internal fun serverView(
    context: OwnerContext,
    data: Path? = context.data,
): ServerView {
    val env = context.secretResolver.environment()
    return ServerView(
        version = BuildInfo.version,
        commit = BuildInfo.commit,
        publicUrl = context.publicUrl,
        vault = context.vault.vault.toString(),
        data = data?.toString(),
        companions = env.companions,
        secrets = env.secrets.map { SecretSetting(it, env.source(it), env.problems[it]) },
        keys = keysView(context),
        problems = env.problems.values.toList(),
        services = services(context),
    )
}

internal fun Route.serverRoutes(context: OwnerContext) {
    get("/server") { call.respond(serverView(context)) }
}
