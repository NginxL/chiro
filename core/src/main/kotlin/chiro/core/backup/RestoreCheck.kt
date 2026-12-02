package chiro.core.backup

import chiro.core.vault.Document
import chiro.core.vault.VaultScanner
import kotlinx.serialization.Serializable
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import kotlin.io.path.exists
import kotlin.io.path.isRegularFile

/** A test restore: what came back, and what did not come back as its notes file says. */
@Serializable
data class RestoreRecord(
    val time: String,
    val snapshot: String,
    val passed: Boolean,
    /** Documents whose restored file was compared with the `sha256` in its restored notes file. */
    val documents: Int = 0,
    /** Every file the restore brought back, and their bytes. */
    val files: Int = 0,
    val bytes: Long = 0,
    /** Documents whose restored bytes match neither their notes file nor the vault's file: damage. */
    val damaged: List<String> = emptyList(),
    val damagedCount: Int = 0,
    /** Notes files whose document did not come back, though the vault has it. */
    val missing: List<String> = emptyList(),
    val missingCount: Int = 0,
    /** Documents that disagree with their notes file in the vault itself (`chiro doctor` lists them); not the backup's fault. */
    val unsettled: Int = 0,
    val seconds: Double = 0.0,
    /** Why the restore could not be made or read; then nothing was compared. */
    val error: String? = null,
)

/** A repository check: restic's own, with a part of the data read. */
@Serializable
data class CheckRecord(
    val time: String,
    val passed: Boolean,
    /** The part of the packs read, `n/12`. */
    val subset: String,
    val detail: String? = null,
)

/**
 * Compares a restored vault at [restored] with what its notes files say: every document
 * file's SHA-256 against the `sha256` of its notes file, both as they came back. Where they differ,
 * the live vault at [vault] tells a damaged backup (the restored bytes are not the vault's) from a
 * vault that disagrees with its own notes file (an edit not yet accepted: `chiro doctor`'s business).
 */
object RestoreCompare {
    /** How many paths a record names; the counts say how many there were. */
    private const val SHOWN = 20

    fun compare(
        restored: Path,
        vault: Path,
        time: String,
        snapshot: String,
        seconds: () -> Double,
    ): RestoreRecord {
        val scanned = VaultScanner(restored, verifyHashes = true).scan()
        var documents = 0
        var unsettled = 0
        val damaged = mutableListOf<String>()
        for (doc in scanned.documents.filter { it.kind == Document.Kind.FILE }) {
            val notes = doc.meta.sha256 ?: continue
            val back = scanned.hashes[doc.path] ?: sha256(restored.resolve(doc.path))
            documents++
            if (back.equals(notes, ignoreCase = true)) continue
            val live = vault.resolve(doc.path).takeIf { it.isRegularFile() }?.let(::sha256)
            if (live != null && live == back) unsettled++ else damaged += doc.path
        }
        val missing = mutableListOf<String>()
        for (orphan in scanned.orphans) {
            // The vault without that document beside its notes file too: the backup is faithful.
            val file = orphan.meta.raw["file"]?.toString() ?: continue
            val beside = orphan.path.substringBeforeLast('/', "").let { if (it.isEmpty()) file else "$it/$file" }
            if (vault.resolve(beside).exists()) missing += beside else unsettled++
        }
        var files = 0
        var bytes = 0L
        Files.walk(restored).use { s ->
            s.filter { it.isRegularFile() }.forEach {
                files++
                bytes += Files.size(it)
            }
        }
        return RestoreRecord(
            time = time,
            snapshot = snapshot,
            passed = damaged.isEmpty() && missing.isEmpty() && documents > 0,
            documents = documents,
            files = files,
            bytes = bytes,
            damaged = damaged.sorted().take(SHOWN),
            damagedCount = damaged.size,
            missing = missing.sorted().take(SHOWN),
            missingCount = missing.size,
            unsettled = unsettled,
            seconds = seconds(),
            error = if (documents == 0) "the restore holds no document with a sha256 to compare" else null,
        )
    }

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
}
