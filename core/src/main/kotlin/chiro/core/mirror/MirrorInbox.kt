package chiro.core.mirror

import chiro.core.classify.CloudClassifier
import chiro.core.intake.ImportMapping
import chiro.core.intake.Importer
import chiro.core.service.VaultService
import chiro.core.util.Ulid
import kotlinx.serialization.Serializable
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.time.Clock
import java.time.Duration
import java.time.Instant
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.name

/** A file in a mirror's `Inbox/` chiro did not take, and why; it stays there. */
@Serializable
data class LeftInInbox(
    val path: String,
    val reason: String,
)

/** What one look at a mirror's inbox did. */
data class InboxRun(
    /** Files now in chiro's inbox, by their name in the mirror's. */
    val taken: List<String> = emptyList(),
    /** Files whose bytes chiro had already; removed from the mirror's inbox, nothing added. */
    val known: List<String> = emptyList(),
    /** Files chiro did not take: too large, not a document it reads. */
    val left: List<LeftInInbox> = emptyList(),
    /** Files still being written (they changed since the last look), taken on a later one. */
    val waiting: Int = 0,
)

/**
 * A mirror's inbox: files a device drops into `<mirror>/Inbox/` come into chiro's inbox,
 * as an upload from the browser does, with `source: mirror:<name>`; the plan is chiro's, as the
 * inbox's intake is, since a mirror counts as a client in plans (write-back). A file is taken once it has not changed for [settle] (a sync tool writes in pieces); it is
 * copied out first, imported through the import engine (suggestion, flags, a plan), and only then
 * removed from the mirror's inbox, so a failure leaves it where it was. Bytes chiro has already are
 * removed without a second copy. This only ever adds to the vault.
 */
class MirrorInbox(
    private val vault: VaultService,
    private val root: Path,
    private val clock: Clock = Clock.systemUTC(),
    private val classifier: () -> CloudClassifier? = { null },
    private val settle: Duration = Duration.ofSeconds(30),
) {
    private data class Seen(
        val size: Long,
        val modified: Long,
        val since: Instant,
    )

    /** What each look saw, so a file is taken only when it held still between two. */
    private val seen = mutableMapOf<Path, Seen>()

    /** Files left once, by path and size, so they are not tried on every look. */
    private val refused = mutableMapOf<Path, Pair<Long, String>>()

    @Synchronized
    fun look(name: String): InboxRun {
        val inbox = root.resolve(name).resolve(MirrorSync.INBOX)
        if (!inbox.isDirectory()) return InboxRun()
        val now = clock.instant()
        val ready = mutableListOf<Path>()
        var waiting = 0
        val left = mutableListOf<LeftInInbox>()
        for ((file, attrs) in files(inbox)) {
            // A sync tool's conflict copy is never a new document: it stays, and the page says why.
            ConflictNames.of(file.name)?.let { copy ->
                left +=
                    LeftInInbox(
                        inbox.relativize(file).joinToString("/"),
                        "a conflict copy from ${copy.tool} of ${copy.original}; chiro does not import it",
                    )
                continue
            }
            val size = attrs.size()
            val modified = attrs.lastModifiedTime().toMillis()
            val refusal = refused[file]
            if (refusal != null && refusal.first == size) {
                left += LeftInInbox(inbox.relativize(file).joinToString("/"), refusal.second)
                continue
            }
            val before = seen[file]
            if (before == null || before.size != size || before.modified != modified) {
                seen[file] = Seen(size, modified, now)
                waiting++
                continue
            }
            if (Duration.between(before.since, now) < settle) {
                waiting++
                continue
            }
            if (size > MAX_BYTES) {
                refused[file] = size to "larger than ${MAX_BYTES shr 20} MB"
                left += LeftInInbox(inbox.relativize(file).joinToString("/"), "larger than ${MAX_BYTES shr 20} MB")
                continue
            }
            if (size == 0L) {
                refused[file] = size to "empty"
                left += LeftInInbox(inbox.relativize(file).joinToString("/"), "empty")
                continue
            }
            ready.add(file)
        }
        seen.keys.retainAll { it.exists() }
        refused.keys.retainAll { it.exists() }
        if (ready.isEmpty()) return InboxRun(left = left, waiting = waiting)
        return take(name, inbox, ready, waiting, left)
    }

    private fun take(
        name: String,
        inbox: Path,
        ready: List<Path>,
        waiting: Int,
        left: MutableList<LeftInInbox>,
    ): InboxRun {
        val staging =
            root
                .resolve(
                    MirrorSync.STATE_DIR,
                ).resolve("inbox-${Ulid.next(clock.instant())}")
                .createDirectories()
        try {
            val snapshot = vault.snapshot ?: run { vault.sync() }.let { vault.snapshot!! }
            val known = snapshot.hashes.values.toSet()
            val staged = mutableMapOf<String, Path>()
            val duplicates = mutableListOf<Path>()
            for (file in ready) {
                val sha = MirrorSync.sha256(file)
                if (sha in known) {
                    duplicates.add(file)
                    continue
                }
                // Flat in the staging folder: a mirror's subfolder never files anything by itself.
                var target = staging.resolve(file.name)
                var n = 2
                while (target.exists()) {
                    val stem = file.name.substringBeforeLast('.', file.name)
                    val ext = file.name.substringAfterLast('.', "").let { if (it == file.name) "" else ".$it" }
                    target = staging.resolve("$stem ($n)$ext")
                    n++
                }
                Files.copy(file, target, StandardCopyOption.COPY_ATTRIBUTES)
                if (MirrorSync.sha256(target) != sha) continue // changed while copied: next look
                staged[target.name] = file
            }
            val taken = mutableListOf<String>()
            if (staged.isNotEmpty()) {
                val importer =
                    Importer(
                        vault,
                        staging,
                        ImportMapping(),
                        classifier = classifier(),
                        // chiro's own job, as the inbox's intake: a mirror is not let into the plans of clients.
                        by = "chiro",
                        origin = "mirror:$name",
                    )
                val preview = importer.preview()
                for ((relative, reason) in preview.skipped) {
                    val original = staged[relative] ?: continue
                    refused[original] = Files.size(original) to reason
                    left += LeftInInbox(inbox.relativize(original).joinToString("/"), reason)
                }
                val plans = importer.propose(preview)
                plans.forEach { vault.apply(it.id) }
                for (item in preview.items) {
                    val original = staged[item.relative] ?: continue
                    Files.deleteIfExists(original)
                    taken += inbox.relativize(original).joinToString("/")
                }
            }
            duplicates.forEach { Files.deleteIfExists(it) }
            pruneEmpty(inbox)
            return InboxRun(taken, duplicates.map { inbox.relativize(it).joinToString("/") }, left, waiting)
        } finally {
            staging.toFile().deleteRecursively()
        }
    }

    /** The files below [inbox], dot files and a sync tool's half-written ones left out. */
    private fun files(inbox: Path): List<Pair<Path, BasicFileAttributes>> {
        val found = mutableListOf<Pair<Path, BasicFileAttributes>>()
        Files.walkFileTree(
            inbox,
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(
                    dir: Path,
                    attrs: BasicFileAttributes,
                ): FileVisitResult =
                    if (dir != inbox &&
                        dir.name.startsWith(".")
                    ) {
                        FileVisitResult.SKIP_SUBTREE
                    } else {
                        FileVisitResult.CONTINUE
                    }

                override fun visitFile(
                    file: Path,
                    attrs: BasicFileAttributes,
                ): FileVisitResult {
                    val n = file.name
                    val partial =
                        n.startsWith(".") || n.startsWith("~$") || PARTIAL.any { n.endsWith(it, ignoreCase = true) }
                    if (attrs.isRegularFile &&
                        !partial &&
                        n !in setOf("desktop.ini", "Thumbs.db")
                    ) {
                        found += file to attrs
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(
                    file: Path,
                    exc: java.io.IOException,
                ): FileVisitResult = FileVisitResult.CONTINUE
            },
        )
        return found
    }

    /** Folders a device made in the inbox, once empty; the inbox itself stays. */
    private fun pruneEmpty(inbox: Path) {
        Files
            .walk(inbox)
            .use { s ->
                s.filter { it != inbox && it.isDirectory() && !it.name.startsWith(".") }.toList()
            }.sortedByDescending { it.nameCount }
            .forEach { dir -> Files.list(dir).use { if (!it.findAny().isPresent) Files.deleteIfExists(dir) } }
    }

    companion object {
        /** As for a capture from the browser. */
        const val MAX_BYTES = 200L shl 20

        /** Names sync tools and browsers give a file while it is still being written. */
        private val PARTIAL = listOf(".part", ".partial", ".tmp", ".crdownload", ".download", ".!sync")
    }
}
