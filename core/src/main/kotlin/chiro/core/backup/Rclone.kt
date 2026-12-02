package chiro.core.backup

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Backup targets through rclone. restic's `rclone:` backend starts
 * `rclone serve restic --stdio`, which inherits restic's environment. The remote is rclone's own,
 * defined in chiro's environment the way rclone reads it: `RCLONE_CONFIG_<NAME>_TYPE`, and each of
 * its options as `RCLONE_CONFIG_<NAME>_<OPTION>`, such as `RCLONE_CONFIG_PCLOUD_TYPE=pcloud` with
 * `RCLONE_CONFIG_PCLOUD_TOKEN`. A run gets its own remote's variables and no other `RCLONE_` one,
 * and rclone keeps its config in memory: no config file is read or written.
 */
object Rclone {
    /** rclone's config file; [IN_MEMORY] keeps the config in memory, so nothing is read from or written to disk. */
    const val CONFIG = "RCLONE_CONFIG"

    /** rclone keeps its config in memory only when its file is the null device. */
    const val IN_MEMORY = "/dev/null"

    /** Every variable rclone reads starts with this. */
    const val PREFIX = "RCLONE_"

    /** A remote's variables start with this, then its name in capitals and `_`. */
    const val REMOTE_PREFIX = "RCLONE_CONFIG_"

    /** A remote's name as chiro takes it: lowercase letters, digits and `_`, as its variables allow. */
    val NAME = Regex("^[a-z0-9][a-z0-9_]{0,62}$")

    /** `RCLONE_CONFIG_PCLOUD_TYPE` and the like: a remote's type, which defines it. */
    private val TYPE = Regex("^RCLONE_CONFIG_([A-Z0-9][A-Z0-9_]*)_TYPE$")

    /** The variables of the remote [name] start with this: `RCLONE_CONFIG_PCLOUD_`. */
    fun prefix(name: String): String = REMOTE_PREFIX + name.uppercase() + "_"

    /** The variable that defines the remote [name]: `RCLONE_CONFIG_PCLOUD_TYPE`. */
    fun typeVariable(name: String): String = prefix(name) + "TYPE"

    /** An option the page names for a type it knows: whether a remote of that type needs it, and what it is. */
    data class Option(
        /** The option as its variable ends: `TOKEN` for `RCLONE_CONFIG_<NAME>_TOKEN`. */
        val option: String,
        val required: Boolean,
        val help: String,
        /** No secret: its value may show in what rclone says (a host); every option chiro does not know is one. */
        val secret: Boolean = true,
    )

    /**
     * The options of the types the page knows, named even while unset; every other type's
     * are in rclone's docs, and the page links there.
     */
    val KNOWN: Map<String, List<Option>> =
        mapOf(
            "pcloud" to
                listOf(
                    Option("TOKEN", true, "the line rclone authorize \"pcloud\" prints on a computer with a browser"),
                    Option(
                        "HOSTNAME",
                        false,
                        "eapi.pcloud.com for an account in pCloud's EU region, unset for the US region; " +
                            "pCloud's web app tells which: e.pcloud.com is the EU, my.pcloud.com the US",
                        secret = false,
                    ),
                ),
            // The wizard's other cloud services: a token from rclone authorize is all they need.
            "drive" to
                listOf(
                    Option("TOKEN", true, "the line rclone authorize \"drive\" prints on a computer with a browser"),
                ),
            "dropbox" to
                listOf(
                    Option("TOKEN", true, "the line rclone authorize \"dropbox\" prints on a computer with a browser"),
                ),
        )

    /** The options of a type the page knows that are no secret, by variable, for the remote [name] of [type]. */
    fun open(
        name: String,
        type: String,
    ): Set<String> =
        KNOWN[type]
            .orEmpty()
            .filter { !it.secret }
            .map { prefix(name) + it.option }
            .toSet()

    /** The remote and its folder in an rclone target's repository, `rclone:<remote>:<folder>`; null for any other. */
    fun place(repository: String): Pair<String, String>? {
        if (!repository.startsWith("rclone:")) return null
        val rest = repository.removePrefix("rclone:")
        val name = rest.substringBefore(':', "")
        return if (name.isEmpty()) null else name to rest.substringAfter(':')
    }

    /**
     * What to do about what rclone [said] for the remote [name] of [type], for a cause chiro knows;
     * null for any other. [said] is already scrubbed.
     */
    fun hint(
        name: String,
        type: String,
        said: String,
    ): String? {
        val s = said.lowercase()
        val variable = prefix(name)
        return when {
            type == "pcloud" && "invalid 'access_token'" in s ->
                "pCloud did not take the token. Most often the region is wrong: an account in pCloud's EU region " +
                    "needs ${variable}HOSTNAME=eapi.pcloud.com, one in the US region needs it unset. " +
                    "pCloud's web app tells which: e.pcloud.com is the EU, my.pcloud.com the US. " +
                    "Change it and restart chiro; if the " +
                    "region is right, get a new token with rclone authorize \"pcloud\"."
            "didn't find backend called" in s ->
                "rclone knows no backend of the type in ${variable}TYPE; rclone's docs list them at rclone.org/overview."
            "token expired" in s || "invalid_grant" in s || "couldn't fetch token" in s ->
                "The token has run out: get a new one with rclone authorize \"$type\", set ${variable}TOKEN to it, " +
                    "and restart chiro."
            else -> null
        }
    }

    /** A remote the environment defines: its name, its type, and its options' variables. */
    class Remote(
        /** As restic's repository names it: `pcloud` for `RCLONE_CONFIG_PCLOUD_…`. */
        val name: String,
        /** The backend, such as `pcloud`, `drive` or `sftp`; no secret. */
        val type: String,
        /** Its options besides the type, by variable; any may be a secret, so none ever prints. */
        val options: Map<String, Secret>,
    ) {
        /**
         * What is wrong in its variables, by variable, without a value: an OAuth token (rclone's option `token`,
         * for every backend that signs in with a browser) that rclone could not read.
         */
        val problems: Map<String, String>
            get() {
                val token = prefix(name) + "TOKEN"
                val problem = options[token]?.let { tokenProblem(token, it.value) } ?: return emptyMap()
                return mapOf(token to problem)
            }

        /** The options its type needs and the environment does not set, by variable. */
        val missing: List<String>
            get() =
                KNOWN[type].orEmpty().filter { it.required }.map { prefix(name) + it.option }.filter {
                    it !in
                        options
                }

        override fun toString() = "Remote($name, $type, ${options.keys})"
    }

    /**
     * The remotes [env] defines, by their `_TYPE` variables, sorted by name. A `_TYPE` variable
     * that lies inside another remote's names one of its options (a chunker remote's `HASH_TYPE`).
     */
    fun remotes(env: Map<String, String>): List<Remote> {
        val names =
            env
                .filter { it.value.isNotBlank() }
                .keys
                .mapNotNull { TYPE.find(it)?.groupValues?.get(1) }
                .toSortedSet()
        val own = names.filter { name -> names.none { other -> other != name && name.startsWith("${other}_") } }
        return own.map { upper ->
            val name = upper.lowercase()
            val prefix = prefix(name)
            val type = typeVariable(name)
            Remote(
                name,
                env.getValue(type).trim(),
                env
                    .filter { (k, v) -> k.startsWith(prefix) && k != type && v.isNotBlank() }
                    .toSortedMap()
                    .mapValues { Secret(it.value) },
            )
        }
    }

    /**
     * The `RCLONE_` variables the container sets that no run gets, for a warning at start: all but
     * the remotes' own, since a run gets only its remote's (`RCLONE_CONFIG` and rclone's flags too).
     */
    fun ignored(env: Map<String, String>): List<String> {
        val prefixes = remotes(env).map { prefix(it.name) }
        return env
            .filter { (name, value) ->
                name.startsWith(PREFIX) &&
                    value.isNotBlank() &&
                    prefixes.none { name.startsWith(it) }
            }.keys
            .sorted()
    }

    /**
     * Why [value] of the token variable [name] is not the token rclone reads; null when it is. The
     * sentence never holds the value: only that it is not a JSON object with an `access_token`.
     */
    fun tokenProblem(
        name: String,
        value: String,
    ): String? {
        val token = runCatching { Json.parseToJsonElement(value.trim()) as? JsonObject }.getOrNull()
        val access = (token?.get("access_token") as? JsonPrimitive)?.takeIf { it.isString }?.content
        return if (access.isNullOrBlank()) {
            "$name is not the token rclone authorize prints, the JSON line {\"access_token\":…} " +
                "(in .env in single quotes)"
        } else {
            null
        }
    }

    /**
     * The parts of an OAuth token that rclone could print on their own, such as the access token
     * in a URL: blanked from what restic says, besides the whole token.
     */
    fun tokenParts(value: String): List<String> {
        if (!value.trimStart().startsWith("{")) return emptyList()
        val token =
            runCatching { Json.parseToJsonElement(value.trim()) as? JsonObject }.getOrNull() ?: return emptyList()
        return listOf("access_token", "refresh_token").mapNotNull { key ->
            (token[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.length >= 8 }
        }
    }
}
