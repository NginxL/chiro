package chiro.core.backup

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * The kinds of backup target the Backups page offers, each with the variables it
 * needs from chiro's environment under restic's own names. There is at most one
 * target of each remote kind, so one account each; folders need none, and an rclone target's
 * variables are its remote's, one target for each remote.
 */
@Serializable
enum class TargetKind(
    val label: String,
    val remote: Boolean,
    /** The secrets a target of this kind needs, by restic's names; each also as `NAME_FILE`. */
    val variables: List<String>,
    /** Why a target of this kind cannot be added yet; null when it can. */
    val unavailable: String? = null,
) {
    @SerialName("folder")
    FOLDER("Folder", false, emptyList()),

    @SerialName("rest")
    REST("REST server", true, listOf("RESTIC_REST_USERNAME", "RESTIC_REST_PASSWORD")),

    @SerialName("s3")
    S3("S3", true, listOf("AWS_ACCESS_KEY_ID", "AWS_SECRET_ACCESS_KEY")),

    @SerialName("sftp")
    SFTP(
        "SFTP",
        true,
        emptyList(),
        "needs ssh, which chiro's image does not have; an rclone remote of type sftp works",
    ),

    /**
     * One of rclone's remotes, such as pCloud: defined in chiro's environment as rclone
     * reads it, `RCLONE_CONFIG_<NAME>_…`, so its variables are the remote's, not the kind's. Remotes
     * have names, so there may be several targets of this kind, each a different remote.
     */
    @SerialName("rclone")
    RCLONE("rclone", true, emptyList()),
    ;

    /** The name in the settings and the API: `folder`, `rest`, `s3` … */
    val id: String get() = name.lowercase()
}

/**
 * One place the backups go: its own restic repository, built from its kind's fields.
 * No secret is ever in it; the accounts come from chiro's environment.
 */
@Serializable
data class BackupTarget(
    /** Given by chiro when the target is added: `folder`, `folder-2`, `rest`, `s3`, `rclone`, `rclone-2`. */
    val id: String = "",
    val kind: TargetKind,
    val enabled: Boolean = true,
    /** A folder: where the repository goes, a full path such as `/backup/chiro`. */
    val folder: String = "",
    /** A REST server: its URL, `https://backup.example:8000/chiro`, without an account. */
    val url: String = "",
    /** S3: the endpoint, `https://s3.example:9000` or a host; empty for Amazon S3. */
    val endpoint: String = "",
    /** S3: the bucket. */
    val bucket: String = "",
    /** S3: the path inside the bucket; may be empty. rclone: the folder in the remote. */
    val path: String = "",
    /** S3: the region, which restic reads as `AWS_DEFAULT_REGION`; empty leaves restic's default. */
    val region: String = "",
    /** rclone: the remote's name, `pcloud` for one defined as `RCLONE_CONFIG_PCLOUD_…`. */
    val remote: String = "",
) {
    /** The same target with its fields trimmed, and only its kind's fields kept. */
    fun normalized(): BackupTarget =
        when (kind) {
            TargetKind.FOLDER -> BackupTarget(id, kind, enabled, folder = folder.trim().removePrefix("local:"))
            TargetKind.REST -> BackupTarget(id, kind, enabled, url = url.trim())
            TargetKind.S3 ->
                BackupTarget(
                    id,
                    kind,
                    enabled,
                    endpoint = endpoint.trim().trimEnd('/'),
                    bucket = bucket.trim(),
                    path = path.trim().trim('/'),
                    region = region.trim(),
                )
            // A leading / stays: rclone's sftp remote, for one, reads the path from the home folder without it.
            TargetKind.RCLONE ->
                BackupTarget(
                    id,
                    kind,
                    enabled,
                    path = path.trim().let { if (it.length > 1) it.trimEnd('/') else it },
                    remote = remote.trim().removeSuffix(":").lowercase(),
                )
            TargetKind.SFTP -> BackupTarget(id, kind, enabled)
        }

    /** restic's repository for this target: a folder, `rest:…`, `s3:…` or `rclone:<remote>:…`. */
    val repository: String
        get() =
            when (kind) {
                TargetKind.FOLDER -> folder
                TargetKind.REST -> "rest:$url"
                TargetKind.S3 -> "s3:${endpoint.ifEmpty { AMAZON_S3 }}/$bucket" + (if (path.isEmpty()) "" else "/$path")
                TargetKind.RCLONE -> "rclone:$remote:$path"
                TargetKind.SFTP -> ""
            }

    /**
     * How the page, the pushes and the log name it: the folder, the rclone remote, or its kind, as
     * there is one of each.
     */
    val label: String
        get() =
            when (kind) {
                TargetKind.FOLDER -> folder
                TargetKind.RCLONE -> "$remote (rclone)"
                else -> kind.label
            }

    /** What is wrong in the fields, each as a sentence; empty when they fit. Where a folder lies is [BackupConfig]'s. */
    fun problems(): List<String> {
        val problems = mutableListOf<String>()
        kind.unavailable?.let { problems += "${kind.label} $it" }
        when (kind) {
            TargetKind.FOLDER ->
                if (folder.isBlank()) {
                    problems += "pick a folder for the repository"
                } else if (SCHEME.containsMatchIn(folder.trim().removePrefix("local:"))) {
                    problems += "a folder is a full path such as /backup/chiro; pick another kind for a server"
                }
            TargetKind.REST -> {
                val u = url.trim()
                if (!u.startsWith("https://") && !u.startsWith("http://")) {
                    problems += "give the REST server's address, such as https://backup.example:8000/chiro"
                } else if (USERINFO.containsMatchIn(u)) {
                    problems += ACCOUNT_IN_ADDRESS
                }
            }
            TargetKind.S3 -> {
                if (USERINFO.containsMatchIn(endpoint) || endpoint.contains('@')) problems += ACCOUNT_IN_ADDRESS
                if (!BUCKET_S3.matches(bucket.trim())) {
                    problems += "a bucket's name has 3 to 63 lowercase letters, digits, dots and hyphens"
                }
            }
            TargetKind.RCLONE -> {
                val name = remote.trim().removeSuffix(":").lowercase()
                if (name.isEmpty()) {
                    problems += "pick the rclone remote"
                } else if (!Rclone.NAME.matches(name)) {
                    problems += "an rclone remote's name has letters, digits and _, as in RCLONE_CONFIG_<NAME>_TYPE"
                }
                val folder = path.trim().trim('/')
                if (folder.isEmpty()) {
                    problems += "give the folder in the remote for the repository, such as Backups/chiro"
                } else if (folder.split('/').any { it == "." || it == ".." } || path.any { it.isISOControl() }) {
                    problems += "the folder in the remote is a path such as Backups/chiro, without . or .."
                }
            }
            TargetKind.SFTP -> Unit
        }
        return problems
    }

    companion object {
        /** Amazon's endpoint, for an S3 target without one. */
        const val AMAZON_S3 = "s3.amazonaws.com"

        private const val ACCOUNT_IN_ADDRESS =
            "the address holds an account; set it with the target's account on the Backups page, and give the " +
                "address without it"

        /**
         * The target an older single address becomes: a folder, or `rest:` and `s3:`
         * with their fields read from it; null for a kind no longer offered (`b2:` too).
         */
        fun fromAddress(
            address: String,
            enabled: Boolean,
        ): BackupTarget? {
            val a = address.trim()
            return when {
                a.isEmpty() -> null
                a.startsWith(
                    "rest:",
                ) -> BackupTarget(TargetKind.REST.id, TargetKind.REST, enabled, url = a.removePrefix("rest:"))
                a.startsWith("s3:") -> s3(a.removePrefix("s3:"), enabled)
                a.startsWith(
                    "local:",
                ) -> BackupTarget("folder", TargetKind.FOLDER, enabled, folder = a.removePrefix("local:"))
                BackupConfig.isRemote(a) -> null
                else -> BackupTarget("folder", TargetKind.FOLDER, enabled, folder = a)
            }
        }

        /** `s3:host/bucket/path` or `s3:https://host:port/bucket/path`, as restic reads them. */
        private fun s3(
            rest: String,
            enabled: Boolean,
        ): BackupTarget {
            val scheme = Regex("^(https?://)").find(rest)?.value ?: ""
            val afterScheme = rest.removePrefix(scheme)
            val host = afterScheme.substringBefore('/')
            val tail = afterScheme.substringAfter('/', "")
            val endpoint = if (scheme.isEmpty() && host == AMAZON_S3) "" else scheme + host
            return BackupTarget(
                TargetKind.S3.id,
                TargetKind.S3,
                enabled,
                endpoint = endpoint,
                bucket = tail.substringBefore('/'),
                path = tail.substringAfter('/', "").trim('/'),
            )
        }

        /** An id for a new target of [kind] among [taken]: the kind's, and `folder-2` … for more folders. */
        fun newId(
            kind: TargetKind,
            taken: Collection<String>,
        ): String =
            generateSequence(1) { it + 1 }
                .map { n -> if (n == 1) kind.id else "${kind.id}-$n" }
                .first { it !in taken }
    }
}

/** A `scheme:` in front of a path: not a folder. */
private val SCHEME = Regex("^[A-Za-z][A-Za-z0-9+.-]+:")

/** An account in a URL's authority (`://user@`, `://user:password@`): it belongs with the secrets. */
private val USERINFO = Regex("://[^/\\s]*@")

private val BUCKET_S3 = Regex("^[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]$")
