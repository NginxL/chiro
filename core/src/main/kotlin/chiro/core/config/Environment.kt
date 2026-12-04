package chiro.core.config

import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import kotlin.io.path.readText

/**
 * chiro's environment as it reads it. A secret comes as `NAME`, or as `NAME_FILE`, a file that
 * holds it (Docker and Kubernetes secrets); both at once is a mistake chiro does not guess about:
 * neither is used, and [problems] says why. A secret the environment does not set may come from the
 * web app ([withStored], through [SecretResolver]); the environment's always wins. The companions
 * named in `CHIRO_COMPANIONS` (the compose file's profiles) give their addresses in the compose
 * network, unless the variable names another.
 */
class Environment private constructor(
    private val values: Map<String, String>,
    /** What could not be used, by variable: never a value, only which file and why. */
    val problems: Map<String, String>,
    /** The companions in use, each with the address chiro takes for it. */
    val companions: Map<String, String>,
    /** The secrets read from a file, by name: the file `NAME_FILE` named. */
    private val files: Map<String, Path>,
    /** The variables a companion gave their value, with the companion's name. */
    private val fromCompanion: Map<String, String>,
    /** The secrets by pattern that are named in this environment (`CHIRO_AI_<ID>_KEY`, `CHIRO_MAIL_<ID>_PASSWORD`). */
    val providerKeys: List<String> = emptyList(),
    /** The secrets the web app gave their value, with when each last changed: those the environment does not set. */
    private val fromApp: Map<String, Instant> = emptyMap(),
    /** The names the web app holds a value for that the environment sets too: the environment's is used. */
    private val shadowed: Set<String> = emptySet(),
) {
    /** The variable's value, trimmed; null when unset, blank, or a secret with a problem. */
    operator fun get(name: String): String? = values[name]?.trim()?.ifEmpty { null }

    /** The file a secret was read from; null when it came as `NAME`, or not at all. */
    fun file(name: String): Path? = files[name]

    /**
     * Which variable gave a secret its value, `NAME` or `NAME_FILE`; null when it has none, or its
     * value was set in the web app.
     */
    fun via(name: String): String? =
        when {
            get(name) == null || name in fromApp -> null
            name in files -> "${name}_FILE"
            else -> name
        }

    /** Whether [name]'s value was set in the web app, not in the environment. */
    fun fromApp(name: String): Boolean = name in fromApp

    /**
     * Where a variable's value comes from, for the Server page: [via] (`NAME` or `NAME_FILE`), the
     * web app, or the companion that gave it (`the pii companion`); null when it is unset.
     */
    fun source(name: String): String? =
        when {
            get(name) == null -> null
            name in fromApp -> "the web app"
            name in fromCompanion -> "the ${fromCompanion.getValue(name)} companion"
            else -> via(name)
        }

    /** Where the secret [name] stands, for the pages: never its value. */
    fun state(name: String): SecretState =
        when {
            name in fromApp -> SecretState(name, SecretSource.APP, changed = fromApp[name])
            name in problems ->
                SecretState(name, SecretSource.ENVIRONMENT, problem = problems[name], shadowed = name in shadowed)
            get(name) != null -> SecretState(name, SecretSource.ENVIRONMENT, via(name), shadowed = name in shadowed)
            else -> SecretState(name)
        }

    /**
     * This environment with the values the web app holds for secrets it does not set: a name the
     * environment sets, or has a problem with, keeps the environment's value (or none), and the
     * app's waits behind it. Names that may not be stored are left out.
     */
    fun withStored(stored: Map<String, StoredSecret>): Environment {
        if (stored.isEmpty()) return this
        val merged = values.toMutableMap()
        val app = linkedMapOf<String, Instant>()
        val behind = mutableSetOf<String>()
        for ((name, secret) in stored) {
            if (!SecretNames.storable(name) || secret.value.isBlank()) continue
            if (get(name) != null || name in problems) {
                behind += name
                continue
            }
            merged[name] = secret.value
            app[name] = secret.changedAt
        }
        return Environment(merged, problems, companions, files, fromCompanion, providerKeys, app, behind)
    }

    /** Every variable as chiro reads it, the `_FILE` ones of secrets read into their names, the web app's in theirs. */
    val asMap: Map<String, String> get() = values

    /**
     * Every secret this environment could hold: the fixed ones, those by pattern named in it, and
     * those the web app holds.
     */
    val secrets: List<String> get() = (SECRETS + providerKeys + fromApp.keys + shadowed).distinct()

    /** The secrets that are set, by name: what the app may show of them. */
    val secretsSet: List<String> get() = secrets.filter { get(it) != null }

    companion object {
        /**
         * Every variable that holds a secret, each also read as `NAME_FILE`. restic reads its own
         * (`RESTIC_REST_*`, `AWS_*`); chiro reads their files for it. An rclone remote's
         * variables (`RCLONE_CONFIG_<NAME>_…`) are rclone's alone, without a `_FILE` form.
         */
        val SECRETS =
            listOf(
                "CHIRO_SECRETS_KEY",
                "CHIRO_NTFY_TOKEN",
                "ANTHROPIC_API_KEY",
                "ANTHROPIC_AUTH_TOKEN",
                "CHIRO_BACKUP_PASSWORD",
                "RESTIC_REST_USERNAME",
                "RESTIC_REST_PASSWORD",
                "AWS_ACCESS_KEY_ID",
                "AWS_SECRET_ACCESS_KEY",
            )

        /**
         * An AI provider's key: `CHIRO_AI_<ID>_KEY`, the provider's id in capitals with `_` for `-`.
         * A secret like the fixed ones, so also read as `CHIRO_AI_<ID>_KEY_FILE`.
         */
        val PROVIDER_KEY = Regex("CHIRO_AI_[A-Z0-9]+(?:_[A-Z0-9]+)*_KEY")

        /**
         * A mail account's password: `CHIRO_MAIL_<ID>_PASSWORD`, the account's id in capitals with
         * `_` for `-`. A secret like the fixed ones, so also read as `_FILE`.
         */
        val MAIL_PASSWORD = Regex("CHIRO_MAIL_[A-Z0-9]+(?:_[A-Z0-9]+)*_PASSWORD")

        /** Whether [name] is a secret by its pattern: an AI provider's key, a mail account's password. */
        private fun patterned(name: String): Boolean = PROVIDER_KEY.matches(name) || MAIL_PASSWORD.matches(name)

        /** Whether [name] holds a secret: a fixed one, one by pattern, or either's `_FILE`. */
        fun isSecret(name: String): Boolean {
            val base = name.removeSuffix("_FILE")
            return base in SECRETS || patterned(base)
        }

        /** A companion's variable and its address in the reference compose file's network. */
        val COMPANIONS =
            mapOf(
                "ollama" to ("CHIRO_OLLAMA_URL" to "http://ollama:11434"),
                "pii" to ("CHIRO_PII_URL" to "http://pii:3000"),
                "ntfy" to ("CHIRO_NTFY_URL" to "http://ntfy/chiro"),
            )

        /** The process's environment, read once: a change needs a restart, as with any variable. */
        val current: Environment by lazy { of(System.getenv()) }

        fun of(
            raw: Map<String, String>,
            read: (Path) -> String = { it.readText() },
        ): Environment {
            val values = raw.toMutableMap()
            val problems = linkedMapOf<String, String>()
            val files = linkedMapOf<String, Path>()
            val providerKeys =
                raw.keys
                    .map { it.removeSuffix("_FILE") }
                    .filter { patterned(it) }
                    .distinct()
                    .sorted()
            for (name in SECRETS + providerKeys) {
                val file = raw["${name}_FILE"]?.trim()?.ifEmpty { null } ?: continue
                values.remove("${name}_FILE")
                if (!raw[name].isNullOrBlank()) {
                    values.remove(name)
                    problems[name] = "$name and ${name}_FILE are both set; set one of them, until then neither is used"
                    continue
                }
                val text =
                    try {
                        read(Path.of(file)).trimEnd('\n', '\r')
                    } catch (e: Exception) {
                        val why =
                            when (e) {
                                is java.nio.file.NoSuchFileException -> "there is no such file"
                                is java.nio.file.AccessDeniedException -> "chiro's user may not read it"
                                else -> "missing, or not readable for chiro's user"
                            }
                        problems[name] = "${name}_FILE: $file cannot be read ($why)"
                        continue
                    }
                if (text.isBlank()) {
                    problems[name] = "${name}_FILE: $file is empty"
                    continue
                }
                values[name] = text
                files[name] = Path.of(file)
            }
            val companions = linkedMapOf<String, String>()
            val fromCompanion = mutableMapOf<String, String>()
            val named =
                raw["CHIRO_COMPANIONS"]
                    .orEmpty()
                    .split(',', ' ')
                    .map { it.trim().lowercase() }
                    .filter { it.isNotEmpty() }
            for (companion in named) {
                val (variable, address) = COMPANIONS[companion] ?: continue
                val own = values[variable]?.trim()?.ifEmpty { null }
                if (own == null) {
                    values[variable] = address
                    fromCompanion[variable] = companion
                }
                companions[companion] = own ?: address
            }
            return Environment(values, problems, companions, files, fromCompanion, providerKeys)
        }

        /**
         * Why chiro cannot write [folder], with the `chown` that fixes it; null when it can, or the
         * folder does not exist. The owner and chiro's own user come from the file system, on Linux.
         */
        fun unwritable(
            folder: Path,
            what: String,
        ): String? {
            if (!Files.isDirectory(folder) || Files.isWritable(folder)) return null

            fun ids(path: Path): String? =
                runCatching {
                    "${Files.getAttribute(path, "unix:uid")}:${Files.getAttribute(path, "unix:gid")}"
                }.getOrNull()
            val owner = ids(folder)
            // /proc/self belongs to the process's own user and group.
            val self = ids(Path.of("/proc/self"))
            return buildString {
                append("chiro cannot write $what $folder")
                if (owner != null && self != null) {
                    append(": it belongs to $owner, and chiro runs as $self. ")
                    append("On the host, chown -R $self the folder mounted there")
                    append(", or run chiro as $owner (compose: CHIRO_UID and CHIRO_GID)")
                } else {
                    append("; give chiro's user the folder")
                }
            }
        }
    }
}
