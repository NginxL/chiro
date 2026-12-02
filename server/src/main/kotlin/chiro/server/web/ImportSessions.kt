package chiro.server.web

import chiro.core.clients.Tokens
import chiro.core.config.DataDir
import chiro.core.util.Ulid
import chiro.core.vault.FileNames
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.HexFormat
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.fileSize
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** One file of an import: where it goes in the source tree, and its bytes by hash. */
@Serializable
data class ManifestFile(
    val path: String,
    val size: Long,
    val sha256: String,
)

/** An import session, as `session.json` keeps it. */
@Serializable
data class ImportSession(
    val id: String,
    val name: String,
    val created: String,
    val updated: String,
    /** Who made it: the owner's session or an import key, by id and name. */
    val by: String,
    val files: List<ManifestFile> = emptyList(),
    /** Files the manifest named that chiro leaves out (hidden ones), with why. */
    val ignored: Map<String, String> = emptyMap(),
    /** SHA-256 of the manifest, so a CLI run again finds its session. */
    val digest: String? = null,
    /** `open`, `running`, `proposed` or `failed`. */
    val state: String = OPEN,
    val job: String? = null,
    val plans: List<String> = emptyList(),
    val message: String? = null,
    /** The source is the server's import folder, not an upload: nothing to stage. */
    val server: Boolean = false,
) {
    companion object {
        const val OPEN = "open"
        const val RUNNING = "running"
        const val PROPOSED = "proposed"
        const val FAILED = "failed"
    }
}

/** How much of a blob the server has. */
@Serializable
data class BlobState(
    val sha256: String,
    val size: Long,
    val received: Long,
)

/** The answers about an import that is under way, the same wherever they come from. */
internal const val STARTED = "The import has started already."
internal const val INCOMPLETE = "The upload is not complete."
internal const val NO_FILES = "The import has no files."

/**
 * The staging area of import sessions, outside the vault: `<root>/<id>/session.json`,
 * `blobs/<sha256>` for complete files, `parts/<sha256>` for uploads under way, and `source/`, the
 * tree the import engine reads, of hard links to the blobs.
 */
class ImportSessions(
    val root: Path,
    /**
     * A folder on the server to import from, without an upload: `/import`, mounted
     * read-only, or `CHIRO_IMPORT_SOURCE`. It comes from the environment only, never from a browser.
     */
    val folder: Path? = null,
    private val clock: Clock = Clock.systemUTC(),
    /** At most this much per session. */
    private val maxBytes: Long = 20L shl 30,
    /** Uploads stop when the disk would have less than this left. */
    private val reserve: Long = 2L shl 30,
) {
    private val json = Json { ignoreUnknownKeys = true }

    @Synchronized
    fun create(
        name: String,
        by: String,
    ): ImportSession {
        val now = clock.instant().toString()
        val session =
            ImportSession(Ulid.next(clock.instant()), name.trim().take(120).ifEmpty { "import" }, now, now, by)
        dir(session.id).resolve("blobs").createDirectories()
        save(session)
        return session
    }

    /** A session that reads the server's import [folder] as it is: no manifest, no upload. */
    @Synchronized
    fun createFromFolder(by: String): ImportSession {
        val source =
            folder ?: throw ApiException(
                HttpStatusCode.NotFound,
                "chiro has no import folder. Mount the folder to import at /import, read-only, and restart chiro.",
            )
        val now = clock.instant().toString()
        val session = ImportSession(Ulid.next(clock.instant()), source.toString(), now, now, by, server = true)
        return save(session)
    }

    fun get(id: String): ImportSession? {
        if (!SESSION_ID.matches(id)) return null
        val file = dir(id).resolve("session.json")
        if (!file.exists()) return null
        return runCatching { json.decodeFromString(ImportSession.serializer(), file.readText()) }.getOrNull()
    }

    fun all(): List<ImportSession> =
        if (!root.exists()) {
            emptyList()
        } else {
            root
                .listDirectoryEntries()
                .filter { it.isDirectory() }
                .mapNotNull { get(it.name) }
                .sortedByDescending { it.created }
        }

    /**
     * Takes the manifest [files]: names in NFC, paths that stay inside the tree, hidden files left
     * out. Throws [ApiException] for a path that is not one, or a session too large.
     */
    @Synchronized
    fun manifest(
        id: String,
        files: List<ManifestFile>,
    ): ImportSession {
        val session = open(id)
        if (files.size >
            MAX_FILES
        ) {
            throw ApiException(HttpStatusCode.PayloadTooLarge, "An import may have at most $MAX_FILES files.")
        }
        val kept = linkedMapOf<String, ManifestFile>()
        val ignored = linkedMapOf<String, String>()
        for (f in files) {
            val path = FileNames.nfc(f.path.replace('\\', '/').trim('/'))
            val segments = path.split('/')
            if (path.isEmpty() ||
                path.length > 1000 ||
                segments.any { it.isEmpty() || it == "." || it == ".." } ||
                path.any { it == '\u0000' }
            ) {
                throw ApiException(HttpStatusCode.BadRequest, "${f.path.take(200)} is not a relative path.")
            }
            if (!SHA.matches(f.sha256) ||
                f.size < 0
            ) {
                throw ApiException(HttpStatusCode.BadRequest, "$path has no SHA-256 or no size.")
            }
            when {
                segments.any { it.startsWith(".") } -> ignored[path] = "hidden"
                path in kept -> throw ApiException(HttpStatusCode.BadRequest, "$path is listed twice.")
                else -> kept[path] = ManifestFile(path, f.size, f.sha256.lowercase())
            }
        }
        val total = kept.values.distinctBy { it.sha256 }.sumOf { it.size }
        if (total >
            maxBytes
        ) {
            throw ApiException(HttpStatusCode.PayloadTooLarge, "An import may have at most ${maxBytes shr 30} GiB.")
        }
        val digest = digestOf(kept.values)
        return save(session.copy(files = kept.values.toList(), ignored = ignored, digest = digest, updated = now()))
    }

    /** Every blob the manifest needs, and how much of each the server has. */
    fun blobs(session: ImportSession): List<BlobState> =
        session.files.distinctBy { it.sha256 }.map { f ->
            val complete = dir(session.id).resolve("blobs").resolve(f.sha256)
            val part = dir(session.id).resolve("parts").resolve(f.sha256)
            BlobState(
                f.sha256,
                f.size,
                when {
                    complete.exists() -> f.size
                    part.exists() -> part.fileSize()
                    else -> 0
                },
            )
        }

    /**
     * Appends [bytes] to blob [sha256] at [offset], which must be where the upload stands; a
     * complete blob is hashed, and kept only when the hash fits. Returns how much the server has.
     */
    @Synchronized
    fun append(
        id: String,
        sha256: String,
        offset: Long,
        bytes: ByteArray,
    ): BlobState {
        val session = open(id)
        val expected =
            session.files.firstOrNull { it.sha256 == sha256 }
                ?: throw ApiException(HttpStatusCode.NotFound, "The manifest names no file with the SHA-256 $sha256.")
        val complete = dir(id).resolve("blobs").resolve(sha256)
        if (complete.exists()) return BlobState(sha256, expected.size, expected.size)
        val parts = dir(id).resolve("parts").createDirectories()
        val part = parts.resolve(sha256)
        val have = if (part.exists()) part.fileSize() else 0
        if (offset != have) {
            throw ApiException(HttpStatusCode.Conflict, "The upload of $sha256 stands at byte $have.")
        }
        if (have + bytes.size >
            expected.size
        ) {
            throw ApiException(HttpStatusCode.BadRequest, "These are more bytes than the manifest says.")
        }
        if (Files.getFileStore(root).usableSpace - bytes.size < reserve) {
            throw ApiException(HttpStatusCode.InsufficientStorage, "The server's disk is nearly full.")
        }
        FileChannel.open(part, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND).use {
            it.write(java.nio.ByteBuffer.wrap(bytes))
        }
        val now = have + bytes.size
        if (now == expected.size) {
            if (sha256(part) != sha256) {
                part.deleteIfExists()
                throw ApiException(
                    HttpStatusCode.UnprocessableEntity,
                    "The bytes of $sha256 do not hash to it. Upload the file again.",
                )
            }
            Files.move(part, complete, StandardCopyOption.ATOMIC_MOVE)
        }
        save(session.copy(updated = now()))
        return BlobState(sha256, expected.size, now)
    }

    /** Whether every blob is there. */
    fun complete(session: ImportSession): Boolean = session.server || blobs(session).all { it.received == it.size }

    /**
     * The tree the import engine reads: the server's import folder as it is, or, for an upload,
     * made anew of hard links to the blobs, named as the manifest says.
     */
    fun assemble(session: ImportSession): Path {
        if (session.server) {
            return folder?.takeIf { it.isDirectory() }
                ?: throw ApiException(HttpStatusCode.Conflict, "The server's import folder is not there any more.")
        }
        val source = dir(session.id).resolve("source")
        if (source.exists()) source.toFile().deleteRecursively()
        source.createDirectories()
        for (f in session.files) {
            val target = source.resolve(f.path).normalize()
            require(target.startsWith(source)) { "outside the tree: ${f.path}" }
            target.parent.createDirectories()
            val blob = dir(session.id).resolve("blobs").resolve(f.sha256)
            try {
                Files.createLink(target, blob)
            } catch (_: Exception) {
                Files.copy(blob, target)
            }
        }
        return source
    }

    @Synchronized
    fun update(
        id: String,
        change: (ImportSession) -> ImportSession,
    ): ImportSession =
        save(
            change(
                get(id) ?: throw ApiException(HttpStatusCode.NotFound, "This import is gone."),
            ).copy(updated = now()),
        )

    @Synchronized
    fun delete(id: String): Boolean {
        if (!SESSION_ID.matches(id)) return false
        val d = dir(id)
        if (!d.exists()) return false
        d.toFile().deleteRecursively()
        return true
    }

    /**
     * Ends sessions whose work is over: proposed ones once none of their plans waits
     * any more (the plans read their sources until then), the rest after a day without a change.
     */
    @Synchronized
    fun clean(pending: Set<String>) {
        val now = clock.instant()
        for (s in all()) {
            val idle = Duration.between(Instant.parse(s.updated), now) > IDLE
            val done = s.state == ImportSession.PROPOSED && s.plans.none { it in pending }
            if (s.state != ImportSession.RUNNING && (done || idle)) delete(s.id)
        }
    }

    private fun open(id: String): ImportSession {
        val session = get(id) ?: throw ApiException(HttpStatusCode.NotFound, "This import is gone.")
        if (session.server) {
            throw ApiException(
                HttpStatusCode.Conflict,
                "This import reads the server's folder: there is nothing to upload.",
            )
        }
        if (session.state !=
            ImportSession.OPEN
        ) {
            throw ApiException(HttpStatusCode.Conflict, STARTED)
        }
        return session
    }

    private fun dir(id: String): Path = root.resolve(id)

    private fun save(session: ImportSession): ImportSession {
        val file = dir(session.id).also { it.createDirectories() }.resolve("session.json")
        val tmp = file.resolveSibling(".session.json.tmp")
        tmp.writeText(json.encodeToString(ImportSession.serializer(), session))
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        return session
    }

    private fun now() = clock.instant().toString()

    companion object {
        const val MAX_FILES = 50_000
        const val MAX_CHUNK = 8 shl 20
        private val IDLE: Duration = Duration.ofDays(1)
        private val SESSION_ID = Regex("^[0-9A-Z]{26}$")
        private val SHA = Regex("^[0-9a-fA-F]{64}$")

        /** The digest a client computes over its manifest the same way, to find its session again. */
        fun digestOf(files: Collection<ManifestFile>): String =
            Tokens.sha256(files.sortedBy { it.path }.joinToString("\n") { "${it.path}\t${it.size}\t${it.sha256}" })

        fun sha256(file: Path): String {
            val digest = MessageDigest.getInstance("SHA-256")
            Files.newInputStream(file).use { input ->
                val buffer = ByteArray(1 shl 16)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
            return HexFormat.of().formatHex(digest.digest())
        }

        /**
         * The server's import folder: `CHIRO_IMPORT_SOURCE`, else `/import` when it is a
         * folder; null without one. Refused (null, with why) when it and the [vault] lie inside each other.
         */
        fun folder(
            vault: Path?,
            env: Map<String, String> = System.getenv(),
            warn: (String) -> Unit = {},
        ): Path? {
            val folder =
                env["CHIRO_IMPORT_SOURCE"]?.trim()?.takeIf { it.isNotEmpty() }?.let { Path.of(it) }
                    ?: Path.of("/import").takeIf { it.isDirectory() }
                    ?: return null
            val source = folder.toAbsolutePath().normalize()
            if (!source.isDirectory()) {
                warn("Import folder: $source is not a folder; the setup and the Import page do without it")
                return null
            }
            val target = vault?.toAbsolutePath()?.normalize()
            if (target != null && (source.startsWith(target) || target.startsWith(source))) {
                warn(
                    "Import folder: $source and the vault lie inside each other; the setup and the Import page do without it",
                )
                return null
            }
            return source
        }

        /**
         * Where sessions wait: `CHIRO_IMPORTS`, else `imports/` in the instance's data folder,
         * else the system's temp folder. Never inside the vault: an import's source must
         * lie outside it.
         */
        fun locate(env: Map<String, String> = System.getenv()): Path {
            env["CHIRO_IMPORTS"]?.trim()?.takeIf { it.isNotEmpty() }?.let { return Path.of(it) }
            DataDir.locate(env)?.let { return it.resolve(DataDir.IMPORTS) }
            return Path.of(System.getProperty("java.io.tmpdir")).resolve("chiro-imports")
        }
    }
}
