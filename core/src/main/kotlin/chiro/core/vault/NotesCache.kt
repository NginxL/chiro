package chiro.core.vault

import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.readText

/**
 * What a [VaultScanner] read from each Markdown file, kept in memory between scans: a
 * notes or folder note file whose size and modification time did not change is not read and parsed
 * again. A server scans the vault after every change; on a spinning disk behind a NAS's FUSE
 * layer, reading every notes file took a second or more per scan.
 *
 * A file modified less than [RACY] before the scan that read it is read again next time: within the
 * file system's time resolution, a second edit of the same size would not change its time.
 */
class NotesCache {
    private class Entry(
        val size: Long,
        val modified: FileTime,
        val reusable: Boolean,
        val parsed: Result<Frontmatter?>,
    )

    private val entries = ConcurrentHashMap<String, Entry>()

    /** How many files the scans read since this cache was made; tests check reuse with it. */
    @Volatile
    var reads: Int = 0
        private set

    /**
     * The frontmatter of [file] (vault-relative [path]) with [size] and [modified] from the scan's
     * walk: the cached one when the file is unchanged and [reuse] allows it, else read and parsed
     * now. Throws [FrontmatterException] for a block that is not a YAML map, every time.
     */
    fun frontmatter(
        path: String,
        file: Path,
        size: Long,
        modified: FileTime,
        reuse: Boolean,
        now: Instant = Instant.now(),
    ): Frontmatter? {
        val cached = entries[path]
        if (reuse && cached != null && cached.reusable && cached.size == size && cached.modified == modified) {
            return cached.parsed.getOrThrow()
        }
        reads++
        val parsed =
            try {
                Result.success(Frontmatter.parse(file.readText()))
            } catch (e: FrontmatterException) {
                Result.failure(e)
            }
        val settled = modified.toInstant().isBefore(now.minus(RACY))
        entries[path] = Entry(size, modified, settled, parsed)
        return parsed.getOrThrow()
    }

    /** Forgets the files a scan no longer found. */
    fun retain(paths: Set<String>) {
        entries.keys.retainAll(paths)
    }

    val size: Int get() = entries.size

    companion object {
        val RACY: Duration = Duration.ofSeconds(2)
    }
}
