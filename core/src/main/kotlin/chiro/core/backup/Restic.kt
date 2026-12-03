package chiro.core.backup

import chiro.core.config.Environment
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlin.io.path.deleteIfExists
import kotlin.io.path.readText

/** Why a restic run failed, in words a push may carry: never a path, never a password. */
enum class BackupFailure(
    val words: String,
) {
    CONFIG("the backup settings are incomplete"),
    NO_RESTIC("restic is not installed"),
    NO_RCLONE("rclone is not installed"),
    REMOTE("rclone cannot reach the remote"),
    NO_REPOSITORY("there is no repository at the target"),
    NOT_ON_DISK("the folder is on no mounted disk"),
    WRONG_PASSWORD("the password does not open the repository"),
    LOCKED("another restic run holds the repository"),
    UNREADABLE("some files could not be read"),
    TIMEOUT("restic took too long"),
    FAILED("restic failed"),
}

class ResticException(
    val failure: BackupFailure,
    /** What restic said, without the password; for the owner's status page and the log. */
    val detail: String,
    /** The exit code, when restic ran to its end. */
    val exit: Int? = null,
    /** What to do about it, for a cause chiro knows (an rclone remote's). */
    val hint: String? = null,
) : Exception("${failure.words}: $detail") {
    /** In words, with the hint: for a check's or a test restore's record. */
    val said: String get() = "${failure.words}: $detail" + (hint?.let { " $it" } ?: "")
}

/** The summary `restic backup --json` ends with. */
@Serializable
data class BackupSummary(
    @SerialName("snapshot_id") val snapshotId: String? = null,
    @SerialName("files_new") val filesNew: Long = 0,
    @SerialName("files_changed") val filesChanged: Long = 0,
    @SerialName("files_unmodified") val filesUnmodified: Long = 0,
    @SerialName("data_added") val dataAdded: Long = 0,
    @SerialName("total_files_processed") val totalFiles: Long = 0,
    @SerialName("total_bytes_processed") val totalBytes: Long = 0,
    @SerialName("total_duration") val seconds: Double = 0.0,
)

/** One snapshot as `restic snapshots --json` lists it. */
@Serializable
data class ResticSnapshot(
    val id: String,
    @SerialName("short_id") val shortId: String = id.take(8),
    val time: String,
    val hostname: String? = null,
    val paths: List<String> = emptyList(),
    val tags: List<String>? = null,
)

/**
 * restic, run with the repository, the password and the target's credentials of [config] in
 * its environment: never in its arguments, never a blank variable, never one of
 * those names as the container set them, only as chiro read them (`NAME` or `NAME_FILE`). chiro
 * blanks each value out of what restic prints, should it ever print one. Runs at low priority.
 * For an rclone target restic starts rclone, which gets restic's environment.
 */
open class Restic(
    private val config: BackupConfig,
    private val timeout: Duration = Duration.ofHours(24),
) {
    data class Result(
        val exit: Int,
        val out: String,
        val err: String,
    )

    /** `restic version`'s line, or null when restic is not there. */
    fun version(): String? =
        runCatching { run(listOf("version"), Duration.ofSeconds(30), repository = false) }
            .getOrNull()
            ?.takeIf { it.exit == 0 }
            ?.out
            ?.lineSequence()
            ?.firstOrNull()
            ?.trim()

    /** Whether the repository exists and the password opens it; throws for anything else, and after [limit]. */
    open fun exists(limit: Duration = Duration.ofMinutes(10)): Boolean {
        val result = run(listOf("cat", "config"), limit)
        return when {
            result.exit == 0 -> true
            failure(result) == BackupFailure.NO_REPOSITORY -> false
            else -> throw error(result)
        }
    }

    /** Makes the repository; restic refuses where one is already. */
    fun init() {
        val result = run(listOf("init"), Duration.ofMinutes(10))
        if (result.exit != 0) throw error(result)
    }

    /**
     * Backs [path] up, skipping caches and what [excludeFile] lists. Exit 3 (files that could not
     * be read) still makes a snapshot: its summary comes back in the exception's detail's stead,
     * through [partial].
     */
    open fun backup(
        path: Path,
        excludeFile: Path,
        tag: String = TAG,
        partial: (BackupSummary, List<String>) -> Unit = { _, _ -> },
    ): BackupSummary {
        val result =
            run(
                listOf(
                    "backup",
                    "--json",
                    "--quiet",
                    "--exclude-caches",
                    "--exclude-file",
                    excludeFile.toString(),
                    "--host",
                    config.host,
                    "--tag",
                    tag,
                    path.toString(),
                ),
                timeout,
            )
        val lines =
            result.out
                .lineSequence()
                .filter { it.startsWith("{") }
                .toList()
        val summary =
            lines
                .lastOrNull { it.contains("\"message_type\":\"summary\"") }
                ?.let { runCatching { JSON.decodeFromString(BackupSummary.serializer(), it) }.getOrNull() }
        val errors =
            lines
                .filter { it.contains("\"message_type\":\"error\"") }
                .mapNotNull { line ->
                    runCatching {
                        val o = JSON.parseToJsonElement(line).jsonObject
                        val item = o["item"]?.jsonPrimitive?.contentOrNull
                        val message =
                            (o["error"] as? JsonObject)?.get("message")?.jsonPrimitive?.contentOrNull
                                ?: o["error"]?.jsonPrimitive?.contentOrNull
                        listOfNotNull(item, message).joinToString(": ")
                    }.getOrNull()
                }.map(::scrub)
        if (result.exit == 0 && summary != null) return summary
        if (result.exit == UNREADABLE_EXIT && summary?.snapshotId != null) {
            partial(summary, errors)
            throw ResticException(BackupFailure.UNREADABLE, errors.take(5).joinToString("; "), result.exit)
        }
        throw error(result, errors)
    }

    /** Forgets what [keep] does not keep, for this host and tag, and prunes when [prune]. */
    fun forget(
        keep: BackupConfig.Keep,
        prune: Boolean,
        tag: String = TAG,
    ) {
        val args =
            listOf("forget", "--quiet", "--host", config.host, "--tag", tag, "--group-by", "host,tags") +
                keep.args + (if (prune) listOf("--prune") else emptyList())
        val result = run(args, timeout)
        if (result.exit != 0) throw error(result)
    }

    /** This host's snapshots with [tag], oldest first. */
    fun snapshots(tag: String = TAG): List<ResticSnapshot> {
        val result = run(listOf("snapshots", "--json", "--host", config.host, "--tag", tag), Duration.ofMinutes(30))
        if (result.exit != 0) throw error(result)
        return JSON.decodeFromString<List<ResticSnapshot>>(result.out.trim().ifEmpty { "[]" }).sortedBy { it.time }
    }

    /** Restores [folder] of [snapshot] into [target], its contents directly there (`<id>:<folder>`). */
    fun restore(
        snapshot: String,
        folder: String,
        target: Path,
    ) {
        val result = run(listOf("restore", "--quiet", "$snapshot:$folder", "--target", target.toString()), timeout)
        if (result.exit != 0) throw error(result)
    }

    /**
     * `restic check`, reading the packs of [subset] (`n/t`) too: the repository's structure and that
     * part of its data. Null when it passed, else what restic said.
     */
    fun check(subset: String): String? {
        val result = run(listOf("check", "--read-data-subset=$subset"), timeout)
        if (result.exit == 0) return null
        val e = error(result)
        if (e.failure != BackupFailure.FAILED) throw e
        return e.detail
    }

    /** Removes stale locks only: a run that died (a restarted container) leaves its lock behind. */
    fun unlock() {
        run(listOf("unlock"), Duration.ofMinutes(10))
    }

    /** Runs restic with [args]; [repository] adds the repository and password to its environment. */
    fun run(
        args: List<String>,
        limit: Duration,
        repository: Boolean = true,
    ): Result {
        // No password: restic refuses an empty one unless told, for every command.
        val insecure = if (repository && config.password == null) listOf("--insecure-no-password") else emptyList()
        // Another rclone than the one on the PATH (CHIRO_RCLONE): restic starts the same one.
        val program =
            if (repository && Rclone.place(config.repository) != null && config.rclone != "rclone") {
                listOf("-o", "rclone.program=${config.rclone}")
            } else {
                emptyList()
            }
        config.cacheDir?.let { runCatching { Files.createDirectories(it) } }
        return execute(listOf(config.restic) + insecure + program + args, limit, repository) { e ->
            ResticException(BackupFailure.NO_RESTIC, "${config.restic}: ${e.message}")
        } ?: throw ResticException(BackupFailure.TIMEOUT, "${args.first()} ran longer than ${took(limit)}")
    }

    /**
     * For an rclone target: rclone, with the environment a restic run gets, looks at the
     * remote's folder once, with one try and short timeouts. restic's rclone backend keeps retrying
     * a remote that refuses it, so a wrong token or host would show only as restic taking too long.
     * A folder that is not there yet is fine (`init` makes it). Throws [BackupFailure.REMOTE] with
     * rclone's own words, scrubbed like restic's, and a hint for a cause chiro knows. Does nothing for
     * any other target.
     */
    open fun probe(limit: Duration = PROBE) {
        val (name, folder) = Rclone.place(config.repository) ?: return
        val args =
            listOf(
                "lsjson",
                "--max-depth",
                "1",
                "--retries",
                "1",
                "--low-level-retries",
                "1",
                "--contimeout",
                "15s",
                "--timeout",
                "30s",
                "$name:$folder",
            )
        val result =
            execute(listOf(config.rclone) + args, limit, repository = true) { e ->
                ResticException(BackupFailure.NO_RCLONE, "${config.rclone}: ${e.message}")
            } ?: throw ResticException(BackupFailure.REMOTE, "rclone got no answer from the remote in ${took(limit)}")
        // 3: the folder is not there yet, which is no failure before init.
        if (result.exit == 0 || result.exit == NO_FOLDER_EXIT) return
        // 127: nice found no rclone to start.
        if (result.exit == NOT_FOUND) throw ResticException(BackupFailure.NO_RCLONE, "${config.rclone}: not found")
        val said =
            result.err
                .lineSequence()
                .map { it.trim().replace(LOG_TIME, "") }
                .filter { it.isNotEmpty() }
                .toList()
                .takeLast(3)
                .joinToString("; ")
                .ifEmpty { "rclone ended with exit ${result.exit}" }
                .take(600)
        val type = config.settings[Rclone.typeVariable(name)].orEmpty()
        throw ResticException(BackupFailure.REMOTE, said, result.exit, Rclone.hint(name, type, said))
    }

    /**
     * Runs [command] at low priority with [repository]'s environment, its output scrubbed; null when it
     * ran longer than [limit] and was stopped. [missing] is the failure when the program is not there.
     */
    private fun execute(
        command: List<String>,
        limit: Duration,
        repository: Boolean,
        missing: (IOException) -> ResticException,
    ): Result? {
        val out = Files.createTempFile("chiro-restic", ".out")
        val err = Files.createTempFile("chiro-restic", ".err")
        try {
            val builder =
                ProcessBuilder((NICE?.let { listOf(it, "-n", "10") } ?: emptyList()) + command)
                    .redirectInput(ProcessBuilder.Redirect.from(NULL_FILE))
                    .redirectOutput(out.toFile())
                    .redirectError(err.toFile())
            val env = builder.environment()
            val wanted = environment(env.toMap(), repository)
            env.clear()
            env.putAll(wanted)
            val process =
                try {
                    builder.start()
                } catch (e: IOException) {
                    throw missing(e)
                }
            try {
                if (!process.waitFor(limit.toMillis(), TimeUnit.MILLISECONDS)) {
                    stop(process)
                    return null
                }
            } catch (e: InterruptedException) {
                stop(process)
                throw e
            }
            return Result(process.exitValue(), scrub(out.readText()), scrub(err.readText()))
        } finally {
            out.deleteIfExists()
            err.deleteIfExists()
        }
    }

    private fun took(limit: Duration): String =
        if (limit.toHours() >
            0
        ) {
            "${limit.toHours()} h"
        } else {
            "${limit.toSeconds()} s"
        }

    /**
     * restic's environment for a run, from [inherited], the one chiro was started with: only what
     * chiro read opens the repository and reaches the target, whatever else the container sets.
     * Every target's credentials, every other secret of chiro's and every `RCLONE_` variable go;
     * with [repository], the run gets its own target's back, and what else its kind needs.
     * rclone, which restic starts for an rclone target, inherits exactly this.
     */
    internal fun environment(
        inherited: Map<String, String>,
        repository: Boolean = true,
    ): Map<String, String> {
        val env = inherited.toMutableMap()
        for (name in listOf(
            "RESTIC_PASSWORD",
            "RESTIC_PASSWORD_FILE",
            "RESTIC_PASSWORD_COMMAND",
            "RESTIC_REPOSITORY_FILE",
        )) {
            env.remove(name)
        }
        val secrets =
            Environment.SECRETS + BackupConfig.CREDENTIALS_NAMES + BackupConfig.DROPPED_B2 + BackupConfig.REGION
        for (name in secrets.distinct()) {
            env.remove(name)
            env.remove("${name}_FILE")
        }
        // The AI providers' keys are no business of a backup tool either.
        env.keys.removeAll { Environment.isSecret(it) }
        // rclone reads every RCLONE_ variable as a remote or a flag: a run gets only what chiro sets for its target.
        env.keys.removeAll { it.startsWith(Rclone.PREFIX) }
        if (repository) {
            env["RESTIC_REPOSITORY"] = config.repository
            config.password?.let { env["RESTIC_PASSWORD"] = it.value }
            config.credentials.forEach { (name, secret) -> if (secret.value.isNotBlank()) env[name] = secret.value }
            config.settings.forEach { (name, value) -> env[name] = value }
        }
        config.cacheDir?.let { env["RESTIC_CACHE_DIR"] = it.toString() }
        return env
    }

    /**
     * What restic printed, with the password and the credentials blanked (a token's access token on
     * its own too), and a URL's password masked.
     */
    internal fun scrub(text: String): String {
        val secrets =
            (listOfNotNull(config.password) + config.credentials.values)
                .map { it.value }
                .flatMap { listOf(it) + Rclone.tokenParts(it) }
                .filter { it.length >= 4 }
                .sortedByDescending { it.length }
        val blanked = secrets.fold(text) { t, secret -> t.replace(secret, "***") }
        return BackupConfig.display(blanked).replace(config.repository, config.target)
    }

    private fun failure(result: Result): BackupFailure {
        val err = result.err.lowercase()
        return when {
            // restic starts rclone for an rclone target: exec: "rclone": executable file not found.
            "\"rclone\": executable file not found" in err -> BackupFailure.NO_RCLONE
            result.exit == 10 || "repository does not exist" in err || "is there a repository at" in err ->
                BackupFailure.NO_REPOSITORY
            result.exit == 12 || "wrong password" in err -> BackupFailure.WRONG_PASSWORD
            result.exit == 11 || "unable to create lock" in err || "already locked" in err -> BackupFailure.LOCKED
            result.exit == UNREADABLE_EXIT -> BackupFailure.UNREADABLE
            else -> BackupFailure.FAILED
        }
    }

    private fun error(
        result: Result,
        errors: List<String> = emptyList(),
    ): ResticException {
        val said =
            result.err
                .lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toList()
                .takeLast(3)
        val detail = (said + errors.take(3)).joinToString("; ").ifEmpty { "exit ${result.exit}" }
        return ResticException(failure(result), detail.take(600), result.exit)
    }

    private fun stop(process: Process) {
        process.descendants().forEach { it.destroy() }
        process.destroy()
        if (!process.waitFor(10, TimeUnit.SECONDS)) {
            process.descendants().forEach { it.destroyForcibly() }
            process.destroyForcibly()
        }
    }

    companion object {
        /** The tag every snapshot chiro makes carries. */
        const val TAG = "chiro"

        /** restic's exit code for a snapshot made while some files could not be read. */
        const val UNREADABLE_EXIT = 3

        /** How long rclone's look at an rclone target's remote may take. */
        val PROBE: Duration = Duration.ofSeconds(60)

        /** rclone's exit code for a folder that is not there. */
        private const val NO_FOLDER_EXIT = 3

        /** A shell's (and nice's) exit code for a program it did not find. */
        private const val NOT_FOUND = 127

        /** The time rclone puts in front of each line it logs. */
        private val LOG_TIME = Regex("^\\d{4}/\\d{2}/\\d{2} \\d{2}:\\d{2}:\\d{2} ")

        private val JSON = Json { ignoreUnknownKeys = true }

        private val NULL_FILE =
            java.io.File(if (System.getProperty("os.name").startsWith("Windows")) "NUL" else "/dev/null")

        private val NICE: String? =
            listOf("/usr/bin/nice", "/bin/nice").firstOrNull { Files.isExecutable(Path.of(it)) }
    }
}
