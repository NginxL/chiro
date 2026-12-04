package chiro.core.backup

import chiro.core.config.DataDir
import chiro.core.config.Environment
import java.nio.file.Path
import java.time.Duration
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeParseException

/**
 * How chiro backs the vault up to one target: one restic
 * repository, set on the Backups page. Its secrets come from the environment (`NAME` or
 * `NAME_FILE`), or else from the web app: the repositories' password (`CHIRO_BACKUP_PASSWORD`; none:
 * restic's `--insecure-no-password`) and the target's credentials under restic's own names. chiro
 * hands them to restic in its environment and never shows them: [Secret] prints `***`.
 */
data class BackupConfig(
    /** restic's repository: a folder, or `rest:…`, `s3:…`, `rclone:<remote>:…` without credentials. */
    val repository: String,
    /** The repository's password (`CHIRO_BACKUP_PASSWORD[_FILE]`); null: none. */
    val password: Secret? = null,
    /** The target's credentials, by restic's or rclone's names (`RESTIC_REST_PASSWORD` …), as set. */
    val credentials: Map<String, Secret> = emptyMap(),
    /** The target's id in the settings and in `backup.json`. */
    val id: String = "folder",
    /** How pushes and the log name the target: its folder, or its kind (`S3`). */
    val label: String = display(repository),
    /**
     * What else restic gets in its environment, no secret: an S3 target's region; an rclone remote's
     * type, and rclone's config in memory.
     */
    val settings: Map<String, String> = emptyMap(),
    /** When backups run, each day, in [zone] (default 03:00). */
    val times: List<LocalTime> = listOf(LocalTime.of(3, 0)),
    val zone: ZoneId = ZoneId.systemDefault(),
    /** Which snapshots stay; null keeps all. */
    val keep: Keep? = Keep(),
    /** The restic program (`CHIRO_RESTIC`). */
    val restic: String = "restic",
    /** The rclone program (`CHIRO_RCLONE`), for an rclone target's look at its remote and for restic. */
    val rclone: String = "rclone",
    /** restic's cache (`RESTIC_CACHE_DIR`), outside the vault; null leaves restic's default. */
    val cacheDir: Path? = null,
    /** The host name snapshots carry, so a new container finds its parent snapshot (`CHIRO_BACKUP_HOST`). */
    val host: String = "chiro",
    /** What the settings or the environment got wrong, for the status; null when they read fine. */
    val problem: String? = null,
    /** How often `restic check` reads a twelfth of the data; null: never. */
    val checkEvery: Duration? = Duration.ofDays(7),
    /** How often a test restore runs; null: never. */
    val restoreEvery: Duration? = Duration.ofDays(30),
    /** Where a test restore is made, and removed again (`CHIRO_RESTORE_CHECK_DIR`). */
    val restoreDir: Path = Path.of(System.getProperty("java.io.tmpdir")).resolve("chiro-restore-check"),
) {
    /** The repository as the web app, the log and the audit log show it: no password from a URL. */
    val target: String get() = display(repository)

    /** Whether the repository is one of restic's remote backends, not a folder on this server. */
    val remote: Boolean get() = isRemote(repository)

    /** A remote repository without a password: the vault leaves the server readable by whoever reaches it. */
    val unencryptedRemote: Boolean get() = remote && password == null

    /**
     * How long backups may fail before they count as overdue: the longest gap between two runs
     * of the schedule, plus 12 hours.
     */
    val overdueAfter: Duration
        get() {
            val sorted = times.sorted()
            val gaps =
                sorted.zipWithNext { a, b -> Duration.between(a, b) } +
                    Duration.ofDays(1).minus(Duration.between(sorted.first(), sorted.last()))
            return gaps.max().plusHours(12)
        }

    /** What restic's `forget` keeps; every count is of the newest snapshots in its span. */
    data class Keep(
        val daily: Int = 7,
        val weekly: Int = 5,
        val monthly: Int = 12,
        val yearly: Int = 5,
    ) {
        val args: List<String>
            get() =
                listOf("daily" to daily, "weekly" to weekly, "monthly" to monthly, "yearly" to yearly)
                    .filter { it.second > 0 }
                    .flatMap { (span, n) -> listOf("--keep-$span", n.toString()) }

        override fun toString() =
            listOf("daily" to daily, "weekly" to weekly, "monthly" to monthly, "yearly" to yearly)
                .filter { it.second > 0 }
                .joinToString(", ") { (span, n) -> "$n $span" }
    }

    companion object {
        /**
         * The remote targets' credentials, by restic's own names. Each is a secret of
         * [Environment.SECRETS], so also read as `NAME_FILE`. An rclone remote's are named
         * after it, and read by [Rclone].
         */
        val CREDENTIALS_NAMES = TargetKind.entries.flatMap { it.variables }

        /** An S3 target's region: a field on the Backups page, passed to restic under this name. */
        const val REGION = "AWS_DEFAULT_REGION"

        /** The repository's password: none for now, the way open. */
        const val PASSWORD = "CHIRO_BACKUP_PASSWORD"

        /** The variables backups read from the environment, for the setup's services step. */
        val VARIABLES = listOf(PASSWORD) + CREDENTIALS_NAMES

        /** What chiro no longer reads: backups are set on the Backups page. */
        val NO_LONGER_READ =
            listOf(
                "CHIRO_BACKUP_REPOSITORY",
                "CHIRO_BACKUP_AT",
                "CHIRO_BACKUP_KEEP",
                "CHIRO_BACKUP_CHECK_DAYS",
                "CHIRO_RESTORE_CHECK_DAYS",
                "CHIRO_BACKUP_SETTINGS",
                REGION,
            )

        /**
         * Backblaze B2's own keys: B2 is reached through an S3 target now. Not read, and
         * kept out of restic's runs, with a warning at start.
         */
        val DROPPED_B2 = listOf("B2_ACCOUNT_ID", "B2_ACCOUNT_KEY")

        /** Those of [DROPPED_B2] the environment still sets, `_FILE` forms too, for a warning at start. */
        fun b2(env: Map<String, String> = System.getenv()): List<String> =
            DROPPED_B2.flatMap { listOf(it, "${it}_FILE") }.filter { !env[it].isNullOrBlank() }

        /** Those of [NO_LONGER_READ] the environment still sets, for a warning at start. */
        fun stale(env: Map<String, String> = System.getenv()): List<String> =
            NO_LONGER_READ.filter { !env[it].isNullOrBlank() }

        /** The password and the credentials as the environment gives them. */
        fun secrets(
            vault: Path,
            env: Map<String, String> = System.getenv(),
        ): List<SecretRead> = secrets(vault, Environment.of(env), VARIABLES)

        /** The password and the credentials as [env] gives them, the web app's values read in. */
        fun secrets(
            vault: Path,
            env: Environment,
        ): List<SecretRead> = secrets(vault, env, VARIABLES)

        /**
         * [Environment] reads `NAME` and `NAME_FILE`; a backup's secret must not come from a file in
         * the vault besides, where every backup and mirror would carry it.
         */
        private fun secrets(
            vault: Path,
            env: Environment,
            names: List<String>,
        ): List<SecretRead> {
            val root = vault.toAbsolutePath().normalize()
            return names.map { name ->
                val problem =
                    env.problems[name]
                        ?: env.file(name)?.takeIf { it.toAbsolutePath().normalize().startsWith(root) }?.let {
                            "${name}_FILE lies inside the vault, so every backup and mirror would carry it"
                        }
                if (problem != null) {
                    SecretRead(name, problem = problem, state = env.state(name).copy(problem = problem))
                } else {
                    SecretRead(name, env[name]?.let(::Secret), env.via(name), state = env.state(name))
                }
            }
        }

        /**
         * Backups to [target] as the owner set it on the Backups page, with the
         * shared [schedule], for the vault at [vault]; [problem] says what keeps it from running. The
         * environment gives what is the server's: restic, its cache, where test restores go, and the
         * secrets of the target's kind.
         */
        fun of(
            target: BackupTarget,
            schedule: BackupSchedule,
            vault: Path,
            env: Map<String, String> = System.getenv(),
        ): BackupConfig = of(target, schedule, vault, Environment.of(env))

        /** As above, with [e] the environment as chiro reads it, the web app's values read in. */
        fun of(
            target: BackupTarget,
            schedule: BackupSchedule,
            vault: Path,
            e: Environment,
        ): BackupConfig {
            val env = e.asMap
            val t = target.normalized()
            val problems = (t.problems() + schedule.problems()).toMutableList()
            val secrets = secrets(vault, e, listOf(PASSWORD) + t.kind.variables)
            problems += secrets.mapNotNull { it.problem }
            val missing = secrets.filter { it.name != PASSWORD && it.secret == null && it.problem == null }
            if (missing.isNotEmpty()) problems += missingSentence(missing.map { it.name })
            // An rclone target's remote is defined by its own variables, in the environment or the web app.
            val remote = Rclone.remotes(env).firstOrNull { t.kind == TargetKind.RCLONE && it.name == t.remote }
            // A known option that is no secret (pCloud's host) may show in what rclone says.
            val open = remote?.let { Rclone.open(it.name, it.type) }.orEmpty()
            if (t.kind == TargetKind.RCLONE && t.remote.isNotEmpty() && Rclone.NAME.matches(t.remote)) {
                when {
                    remote == null -> problems += undefinedRemote(t.remote)
                    remote.missing.isNotEmpty() ->
                        problems += missingSentence(remote.missing)
                    else -> problems += remote.problems.values
                }
            }
            val times =
                runCatching { parseTimes(schedule.times.joinToString(",")) }.getOrNull() ?: listOf(LocalTime.of(3, 0))
            val config =
                BackupConfig(
                    repository = t.repository,
                    password = secrets.first { it.name == PASSWORD }.secret,
                    credentials =
                        secrets
                            .filter { it.name != PASSWORD && it.secret != null }
                            .associate {
                                it.name to it.secret!!
                            } + remote?.options.orEmpty().filterKeys { it !in open },
                    id = t.id,
                    label = t.label,
                    settings =
                        when {
                            t.kind == TargetKind.S3 && t.region.isNotEmpty() -> mapOf(REGION to t.region)
                            remote != null ->
                                mapOf(
                                    Rclone.CONFIG to Rclone.IN_MEMORY,
                                    Rclone.typeVariable(remote.name) to remote.type,
                                ) + remote.options.filterKeys { it in open }.mapValues { it.value.value }
                            else -> emptyMap()
                        },
                    times = times,
                    keep = schedule.keep,
                    restic = e["CHIRO_RESTIC"] ?: "restic",
                    rclone = e["CHIRO_RCLONE"] ?: "rclone",
                    cacheDir = cacheDir(e),
                    host = e["CHIRO_BACKUP_HOST"] ?: "chiro",
                    checkEvery = schedule.checkDays.takeIf { it > 0 }?.let { Duration.ofDays(it.toLong()) },
                    restoreEvery = schedule.restoreDays.takeIf { it > 0 }?.let { Duration.ofDays(it.toLong()) },
                    // Each target restores into a folder of its own.
                    restoreDir = restoreDir(e).resolve(t.id.ifEmpty { t.kind.id }),
                )
            if (t.kind == TargetKind.FOLDER && t.folder.isNotBlank()) problems += config.check(vault)
            return config.copy(problem = problems.distinct().joinToString("; ").ifEmpty { null })
        }

        /** What to do about an rclone remote that nothing defines. */
        fun undefinedRemote(name: String): String =
            "define the rclone remote $name on the Backups page (or in chiro's environment, as " +
                "${Rclone.typeVariable(name)} and its options as ${Rclone.prefix(name)}<OPTION>)"

        /** What to do about secrets a target needs and nothing sets. */
        fun missingSentence(names: List<String>): String =
            "set ${names.joinToString(" and ")} on the Backups page (or in chiro's environment)"

        /** restic's cache: `RESTIC_CACHE_DIR`, else `restic-cache/` in the data folder, else restic's own. */
        private fun cacheDir(env: Environment): Path? =
            env["RESTIC_CACHE_DIR"]?.let { Path.of(it) }
                ?: DataDir.locate(env.asMap)?.resolve(DataDir.CACHE_FOR_RESTIC)

        /** Where test restores go: `CHIRO_RESTORE_CHECK_DIR`, else `restore-check/` in the data folder, else the temporary folder. */
        private fun restoreDir(env: Environment): Path =
            env["CHIRO_RESTORE_CHECK_DIR"]?.let { Path.of(it) }
                ?: DataDir.locate(env.asMap)?.resolve(DataDir.RESTORE_CHECK)
                ?: Path.of(System.getProperty("java.io.tmpdir")).resolve("chiro-restore-check")

        /** `03:00` or `03:00,15:00`: when backups run each day. */
        fun parseTimes(text: String): List<LocalTime> =
            text
                .split(',')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .map {
                    try {
                        LocalTime.parse(if (it.length == 4) "0$it" else it)
                    } catch (_: DateTimeParseException) {
                        throw IllegalArgumentException("'$it' is not a time such as 03:00")
                    }
                }.distinct()
                .sorted()
                .ifEmpty { throw IllegalArgumentException("no time given") }

        /** Whether [repository] names one of restic's remote backends (`rest:`, `sftp:`, `s3:` …). */
        fun isRemote(repository: String): Boolean = BACKEND.containsMatchIn(repository.trim())

        /**
         * [repository] with the password of a URL's `user:password@` replaced by `***`: a safety
         * net, since the page refuses an address with credentials.
         */
        fun display(repository: String): String = CREDENTIALS.replace(repository) { "${it.groupValues[1]}:***@" }

        /**
         * A URL's `user:password@`, the password up to the LAST `@` before the path, as Go's
         * url.Parse (restic) reads it: a raw `@` in a password stays inside the mask.
         */
        private val CREDENTIALS = Regex("(://[^/:\\s]+):[^/\\s]*@")
    }

    /** What keeps restic from running with this repository: where it is, and what is in its address. */
    internal fun check(vault: Path): List<String> {
        val problems = mutableListOf<String>()
        val root = vault.toAbsolutePath().normalize()
        if (USERINFO.containsMatchIn(repository)) {
            problems +=
                "the address holds an account; set it on the Backups page as RESTIC_REST_USERNAME and " +
                "RESTIC_REST_PASSWORD, and give the address without it"
        }
        localPath(repository)?.let { local ->
            when {
                !local.isAbsolute -> problems += "the repository's folder must be a full path, such as /backup/chiro"
                local.toAbsolutePath().normalize().startsWith(root) ->
                    problems += "the repository lies inside the vault; it would back itself up"
                else -> Mounts.notOnDisk(local)?.let { problems += it }
            }
        }
        return problems
    }

    /** The repository's folder on this server; null for one elsewhere. */
    internal fun folder(): Path? = localPath(repository)

    private fun localPath(repository: String): Path? =
        when {
            repository.startsWith("local:") -> Path.of(repository.removePrefix("local:"))
            BACKEND.containsMatchIn(repository) -> null
            else -> runCatching { Path.of(repository) }.getOrNull()
        }
}

/** A restic backend prefix (`sftp:`, `rest:`, `s3:` …), as opposed to a plain path. */
private val BACKEND = Regex("^(sftp|rest|s3|b2|azure|gs|swift|rclone):")

/** An account in a URL's authority (`://user@`, `://user:password@`): it belongs with the secrets. */
private val USERINFO = Regex("://[^/\\s]*@")
