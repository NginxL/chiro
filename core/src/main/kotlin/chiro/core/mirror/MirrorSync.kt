package chiro.core.mirror

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.time.Clock
import java.util.HexFormat
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** A file chiro put into a mirror, as it left it there. */
@Serializable
data class MirrorFile(
    val sha256: String,
    val size: Long,
    /** Modification time in milliseconds, as the file system kept it after the copy. */
    val modified: Long,
    /** The document it is the file of. */
    val doc: String? = null,
)

/** Why a mirror waits for the owner. */
@Serializable
data class MirrorPause(
    /** `deletes`: more would go than the brake allows; `vanished`: the mirror's folder is gone. */
    val reason: String,
    val since: String,
    /** How many files would go, and the first of them. */
    val count: Int = 0,
    val sample: List<String> = emptyList(),
)

/**
 * A change a device made in a mirror that writes back, on its way to the vault as a plan.
 * While it waits, the run leaves the file as the device left it.
 */
@Serializable
data class DeviceChange(
    /**
     * `edit`: a notes file or a Markdown document a device changed; `move`: a document's file at
     * another path, the same bytes; `delete`: a document's file gone.
     */
    val kind: String,
    /** The document it changes. */
    val doc: String? = null,
    /** The device's bytes (for a delete, what chiro had put there). */
    val sha256: String,
    /** What chiro had put there: the version the device changed. */
    val base: String,
    val since: String,
    /** The plan that carries it; null while the device brake waits for your word. */
    val plan: String? = null,
    /** When [plan] was made: gone after a day it expired, gone before that you rejected it. */
    val planned: String? = null,
    /** A move's paths, from where chiro put each file to where the device has it: the document's file, its notes file. */
    val moved: Map<String, String> = emptyMap(),
    /** A delete's other files gone with it, held with it: its notes file. */
    val also: List<String> = emptyList(),
    /** A conflict copy's original: the file chiro put there that a sync tool kept a second version of. */
    val of: String? = null,
)

/** A device's change chiro made no plan of, and why; the vault's version came back. */
@Serializable
data class Refusal(
    val path: String,
    val reason: String,
    val at: String,
)

/** What chiro keeps of one mirror, beside its folder and never in it. */
@Serializable
data class MirrorState(
    val files: Map<String, MirrorFile> = emptyMap(),
    val lastSync: String? = null,
    val pause: MirrorPause? = null,
    val error: String? = null,
    /** Files in the folder that chiro did not put there, outside `Inbox/`; it leaves them. */
    val foreign: Int = 0,
    /** Files changed on a device, which chiro moved into `Inbox/` before it put the vault's back. */
    val edited: Int = 0,
    /** Markdown (notes files, notes) changed on a device, kept in `Changed/`. */
    val changed: Int = 0,
    /** Sync tools' conflict copies of files chiro put there, in the folder now. */
    val conflicts: Int = 0,
    /** Write-back: a device's changes waiting as plans, or for your word, by path in the mirror. */
    val changes: Map<String, DeviceChange> = emptyMap(),
    /** The device brake: many changes from a device at once wait for your word before any plan. */
    val devicePause: MirrorPause? = null,
    /** The last changes chiro made no plan of, newest first. */
    val refused: List<Refusal> = emptyList(),
)

/** A Markdown file chiro put into a mirror that writes back, as a device left it. */
data class DeviceEdit(
    val path: String,
    val file: Path,
    val doc: String?,
    /** What chiro had put there. */
    val base: String,
    val sha256: String,
)

/**
 * What a device did in a mirror that writes back, read from its folder: the
 * Markdown it changed, the files chiro put there that are gone, and files chiro did not put there
 * whose size one of those had, with their hash: a move's other half.
 */
data class DeviceScan(
    val edits: List<DeviceEdit> = emptyList(),
    val gone: Map<String, MirrorFile> = emptyMap(),
    val arrived: Map<String, String> = emptyMap(),
    /** How many files chiro had put there. */
    val files: Int = 0,
    /** Sync tools' conflict copies of files chiro put there, with their hash. */
    val conflicts: Map<String, String> = emptyMap(),
)

/**
 * What the write-back decided for one run: the changes it holds, as the device
 * left them, for their plans or your word (a held path that is gone is not brought back, a moved
 * one not moved back); the files whose device bytes become chiro's (the vault's version follows
 * when it differs); the files a device moved that go back where they were. Any other file a device
 * changed is moved aside, and any it deleted comes back, as in a one-way mirror.
 */
data class WriteBackRun(
    val held: Map<String, DeviceChange> = emptyMap(),
    val adopt: Map<String, String> = emptyMap(),
    val devicePause: MirrorPause? = null,
    val refused: List<Refusal> = emptyList(),
    /** From where a device moved a file, back to where chiro put it. */
    val moveBack: Map<String, String> = emptyMap(),
    /** Conflict copies whose plan applied, or that changed nothing: they go. */
    val remove: Set<String> = emptySet(),
    /** Conflict copies rejected or not taken: into `Changed/`. */
    val aside: Set<String> = emptySet(),
) {
    /** Every path the run leaves alone: each change's own, and a move's other files. */
    val heldPaths: Set<String> get() = held.flatMap { (path, c) -> listOf(path) + c.moved.keys + c.also }.toSet()
}

/** A document file a mirror should hold. */
data class Wanted(
    /** Vault-relative path, also the path in the mirror. */
    val path: String,
    val source: Path,
    val sha256: String?,
    val doc: String?,
)

/** What one run did. */
data class MirrorRun(
    val copied: List<Wanted> = emptyList(),
    val moved: Int = 0,
    val removed: List<String> = emptyList(),
    /** Files changed on a device and kept in `Inbox/`. */
    val edited: List<String> = emptyList(),
    val pause: MirrorPause? = null,
)

/**
 * Keeps one mirror's folder in step with the vault, one way: copies what it should
 * hold, renames what moved, removes what it no longer holds. It touches only files it put there
 * itself, never `Inbox/` and never a name starting with a dot (a sync tool's own); a file changed on
 * a device goes into `Inbox/` before the vault's comes back. Two things make it wait for the owner
 * instead: a removal of more than [brakeFiles] files and more than [brakePercent] of the mirror at
 * once, and a folder that is gone while chiro had filled it. Nothing here writes to the vault.
 */
class MirrorSync(
    private val root: Path,
    private val clock: Clock = Clock.systemUTC(),
    private val brakeFiles: Int = BRAKE_FILES,
    private val brakePercent: Int = BRAKE_PERCENT,
) {
    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = false
            explicitNulls = false
        }

    fun folder(name: String): Path = root.resolve(name)

    private fun stateFile(name: String): Path = root.resolve(STATE_DIR).resolve("$name.json")

    fun state(name: String): MirrorState =
        stateFile(name).takeIf { it.exists() }?.let {
            runCatching { json.decodeFromString(MirrorState.serializer(), it.readText()) }.getOrNull()
        } ?: MirrorState()

    fun save(
        name: String,
        state: MirrorState,
    ) {
        val file = stateFile(name)
        file.parent.createDirectories()
        val temp = file.resolveSibling(".$name.json.tmp")
        temp.writeText(json.encodeToString(MirrorState.serializer(), state))
        Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    /**
     * One run for the mirror [name], which should hold [wanted]. [allow] lifts the brake and fills a
     * vanished folder again, once: the owner's word on the page. [writeBack], for a mirror that
     * writes back, says which files a device changed stay as they are, and which become
     * chiro's; the Markdown it copies is kept as the base a later edit is compared with.
     */
    fun run(
        name: String,
        wanted: List<Wanted>,
        allow: Boolean = false,
        writeBack: WriteBackRun? = null,
    ): MirrorRun {
        var state = state(name)
        val folder = folder(name)
        val now = clock.instant().toString()
        if (!folder.isDirectory()) {
            if (state.files.isNotEmpty() && !allow) {
                val pause = MirrorPause("vanished", state.pause?.since ?: now, state.files.size)
                save(name, state.copy(pause = pause))
                return MirrorRun(pause = pause)
            }
            folder.createDirectories()
            state = state.copy(files = emptyMap())
        }
        val files = state.files.toMutableMap()
        // A device's move you rejected, or one chiro does not take: back where chiro put it.
        for ((from, to) in writeBack?.moveBack.orEmpty()) {
            val source = folder.resolve(from)
            val target = folder.resolve(to)
            if (!source.isRegularFile() || target.exists() || to !in files) continue
            runCatching {
                target.parent.createDirectories()
                Files.move(source, target, StandardCopyOption.ATOMIC_MOVE)
            }
        }
        // Conflict copies: taken by an applied plan, or set aside where they wait.
        for (path in writeBack?.remove.orEmpty()) {
            if (path !in files) runCatching { Files.deleteIfExists(folder.resolve(path)) }
        }
        for (path in writeBack?.aside.orEmpty()) {
            if (path in files || !folder.resolve(path).isRegularFile()) continue
            runCatching { keepEdited(folder, path, CHANGED) }
        }
        val onDisk = walk(folder)
        val want = wanted.associateBy { it.path }
        val copied = mutableListOf<Wanted>()
        val edited = mutableListOf<String>()
        var moved = 0
        // A device's changes waiting for their plans: left as the device left them.
        val held =
            writeBack
                ?.heldPaths
                .orEmpty()
                .filter { it in files }
                .toSet()

        // Forget what is gone from the folder: one way, a file a device deleted only comes back.
        files.keys.retainAll { it in onDisk || it in held }

        // A file chiro put there that a device changed: into Inbox/, before anything replaces it.
        for ((path, kept) in files.toMap()) {
            if (path in held) continue
            val disk = onDisk.getValue(path)
            if (disk.size == kept.size && disk.modified == kept.modified) continue
            val sha = sha256(folder.resolve(path))
            if (sha == kept.sha256) {
                files[path] = kept.copy(modified = disk.modified)
            } else if (writeBack?.adopt?.get(path) == sha) {
                // Its plan applied, or it changed nothing a device may change: chiro's now, the vault's follows.
                files[path] = record(folder.resolve(path), sha, kept.doc)
                if (markdown(path)) keepBase(folder.resolve(path), sha)
            } else {
                edited += keepEdited(folder, path)
                files.remove(path)
            }
        }
        // A file at a wanted path that chiro did not put there: the same bytes are adopted, others kept.
        for (path in onDisk.keys - files.keys) {
            val w = want[path] ?: continue
            val file = folder.resolve(path)
            if (!file.exists()) continue
            val sha = sha256(file)
            if (w.sha256 != null && sha == w.sha256) {
                files[path] = record(file, sha, w.doc)
            } else if (writeBack?.adopt?.get(path) == sha) {
                // A notes file a device moved along with its document, whose move you applied: the vault's follows.
                files[path] = record(file, sha, w.doc)
            } else {
                edited += keepEdited(folder, path)
            }
        }

        // What goes, and what moved: the same bytes wanted elsewhere are renamed, not copied again.
        val missing =
            want.values.filter { w ->
                w.path !in held &&
                    (
                        files[w.path]?.sha256?.let { it != w.sha256 || w.sha256 == null }
                            ?: true
                    )
            }
        val going = files.keys.filter { it !in want && it !in held }.toMutableList()
        for (w in missing) {
            val from = going.firstOrNull { files[it]?.sha256 == w.sha256 && w.sha256 != null } ?: continue
            val target = folder.resolve(w.path)
            target.parent.createDirectories()
            if (target.exists()) continue
            Files.move(folder.resolve(from), target, StandardCopyOption.ATOMIC_MOVE)
            files[w.path] = files.remove(from)!!.let { record(target, it.sha256, w.doc) }
            going.remove(from)
            moved++
        }

        // The brake: a run that would remove much of the mirror at once waits for the owner.
        val brake = !allow && going.size > brakeFiles && going.size * 100 > files.size * brakePercent
        val removed = mutableListOf<String>()
        if (!brake) {
            for (path in going) {
                Files.deleteIfExists(folder.resolve(path))
                files.remove(path)
                removed += path
            }
        }

        for (w in want.values) {
            if (w.path in held) continue
            val kept = files[w.path]
            if (kept != null && w.sha256 != null && kept.sha256 == w.sha256) {
                if (writeBack != null && markdown(w.path)) keepBase(folder.resolve(w.path), kept.sha256)
                continue
            }
            if (!Files.isRegularFile(w.source)) continue
            val target = folder.resolve(w.path)
            target.parent.createDirectories()
            if (target.exists() && kept == null) continue // kept in Inbox/ above, or not ours: leave it
            val temp = target.resolveSibling(".${target.name}.chiro-tmp")
            Files.copy(w.source, temp, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES)
            val sha = sha256(temp)
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            files[w.path] = record(target, sha, w.doc)
            if (writeBack != null && markdown(w.path)) keepBase(target, sha)
            copied += w
        }
        pruneEmpty(folder, held.map { folder.resolve(it).parent }.toSet())

        val after = walk(folder)
        val pause =
            if (brake) {
                MirrorPause(
                    "deletes",
                    state.pause
                        ?.takeIf {
                            it.reason == "deletes"
                        }?.since ?: now,
                    going.size,
                    going.sorted().take(20),
                )
            } else {
                null
            }
        save(
            name,
            MirrorState(
                files = files.toSortedMap(),
                lastSync = now,
                pause = pause,
                // A device's move waiting for its plan is not a stranger's file, nor a conflict copy.
                foreign =
                    (
                        after.keys - files.keys -
                            writeBack
                                ?.held
                                ?.values
                                ?.flatMap { it.moved.values }
                                .orEmpty()
                                .toSet()
                    ).count { conflictOf(it) !in files },
                conflicts = (after.keys - files.keys).count { conflictOf(it) in files },
                edited = state.edited + edited.count { !markdown(it) },
                changed = state.changed + edited.count { markdown(it) },
                // A conflict copy's change is kept while the copy is there: chiro does not hold a file it did not put there.
                changes =
                    writeBack
                        ?.held
                        ?.filter { (path, c) -> path in held || (c.kind == "conflict" && path in after) }
                        ?.toSortedMap() ?: emptyMap(),
                devicePause = writeBack?.devicePause,
                refused = ((writeBack?.refused.orEmpty()) + state.refused).take(REFUSALS_KEPT),
            ),
        )
        return MirrorRun(copied, moved, removed, edited, pause)
    }

    /**
     * The Markdown files chiro put into [name] that a device changed since: a notes file
     * or a Markdown document, at its path, with what chiro had put there and the device's bytes.
     * Reads the folder and nothing else.
     */
    fun edits(name: String): List<DeviceEdit> {
        val folder = folder(name)
        if (!folder.isDirectory()) return emptyList()
        val files = state(name).files
        val onDisk = walk(folder)
        return files.mapNotNull { (path, kept) ->
            if (!markdown(path)) return@mapNotNull null
            val disk = onDisk[path] ?: return@mapNotNull null
            if (disk.size == kept.size && disk.modified == kept.modified) return@mapNotNull null
            val file = folder.resolve(path)
            val sha = runCatching { sha256(file) }.getOrNull() ?: return@mapNotNull null
            if (sha == kept.sha256) null else DeviceEdit(path, file, kept.doc, kept.sha256, sha)
        }
    }

    /**
     * What a device did in [name]: [edits], the files chiro put there that are
     * gone, and the files it did not put there (outside `Inbox/` and `Changed/`) whose size a gone
     * one had, with their hash. Reads the folder and nothing else.
     */
    fun scan(name: String): DeviceScan {
        val folder = folder(name)
        if (!folder.isDirectory()) return DeviceScan()
        val files = state(name).files
        val onDisk = walk(folder)
        val gone = files.filterKeys { it !in onDisk }
        val sizes = gone.values.map { it.size }.toSet()
        val strangers = onDisk.filterKeys { it !in files }
        val (copies, others) = strangers.entries.partition { (path, _) -> conflictOf(path) in files }
        val arrived =
            others
                .filter { (_, disk) -> disk.size in sizes }
                .mapNotNull { (path, _) -> runCatching { path to sha256(folder.resolve(path)) }.getOrNull() }
                .toMap()
        val conflicts =
            copies.mapNotNull { (path, _) -> runCatching { path to sha256(folder.resolve(path)) }.getOrNull() }.toMap()
        return DeviceScan(edits(name), gone, arrived, files.size, conflicts)
    }

    /** The path of the file [path] is a sync tool's conflict copy of; null when it is none. */
    private fun conflictOf(path: String): String? {
        val copy = ConflictNames.of(path.substringAfterLast('/')) ?: return null
        val folder = path.substringBeforeLast('/', "")
        return if (folder.isEmpty()) copy.original else "$folder/${copy.original}"
    }

    /** Whether a file chiro put into [name] looks changed (size or time) or gone: worth a run soon. */
    fun touched(name: String): Boolean {
        val folder = folder(name)
        if (!folder.isDirectory()) return false
        val state = state(name)
        // A delete settles before it is planned: a run once it has.
        if (state.devicePause == null &&
            state.changes.values.any { it.kind == "delete" && it.plan == null }
        ) {
            return true
        }
        val onDisk = walk(folder)
        val waiting = state.changes.flatMap { (path, c) -> listOf(path) + c.moved.keys + c.also }.toSet()
        // A change waiting for its plan stays changed: not worth a run every minute.
        return state.files.any { (path, kept) ->
            if (path in waiting) return@any false
            val disk = onDisk[path]
            disk == null || disk.size != kept.size || disk.modified != kept.modified
        }
    }

    private fun baseFile(sha: String): Path = root.resolve(STATE_DIR).resolve(BASES).resolve(sha)

    /**
     * The text of a Markdown file chiro put into a mirror that writes back, by its hash: what a
     * device's edit is compared with. Null when chiro did not keep it.
     */
    fun base(sha: String): String? =
        baseFile(sha).takeIf { SHA.matches(sha) && it.exists() }?.let { runCatching { it.readText() }.getOrNull() }

    /** Keeps [file]'s bytes as base [sha], once. */
    private fun keepBase(
        file: Path,
        sha: String,
    ) {
        val target = baseFile(sha)
        if (target.exists()) return
        runCatching {
            target.parent.createDirectories()
            val temp = target.resolveSibling(".$sha.tmp")
            Files.copy(file, temp, StandardCopyOption.REPLACE_EXISTING)
            if (sha256(temp) == sha) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } else {
                Files.deleteIfExists(temp)
            }
        }
    }

    /** Removes the bases no mirror's state names any more: neither a file chiro put there nor a waiting change. */
    fun pruneBases(names: Collection<String>) {
        val dir = root.resolve(STATE_DIR).resolve(BASES)
        if (!dir.isDirectory()) return
        val keep =
            names
                .map { state(it) }
                .flatMap { st ->
                    st.files
                        .filterKeys { markdown(it) }
                        .values
                        .map { it.sha256 } +
                        st.changes.values.map { it.base }
                }.toSet()
        for (file in dir.listDirectoryEntries()) {
            if (file.name !in keep) runCatching { Files.deleteIfExists(file) }
        }
    }

    /** Records a run that could not start: the vault had no policies, the mirror's limit names no tier. */
    fun failed(
        name: String,
        error: String,
    ) {
        save(name, state(name).copy(error = error, lastSync = clock.instant().toString()))
    }

    private data class OnDisk(
        val size: Long,
        val modified: Long,
    )

    /** The files in [folder] chiro may look at: not `Inbox/`, nothing whose name starts with a dot. */
    private fun walk(folder: Path): Map<String, OnDisk> {
        if (!folder.isDirectory()) return emptyMap()
        val found = mutableMapOf<String, OnDisk>()
        Files.walkFileTree(
            folder,
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(
                    dir: Path,
                    attrs: BasicFileAttributes,
                ): FileVisitResult {
                    if (dir == folder) return FileVisitResult.CONTINUE
                    val rel = folder.relativize(dir).toString().replace('\\', '/')
                    return if (dir.name.startsWith(".") ||
                        rel == INBOX ||
                        rel == CHANGED
                    ) {
                        FileVisitResult.SKIP_SUBTREE
                    } else {
                        FileVisitResult.CONTINUE
                    }
                }

                override fun visitFile(
                    file: Path,
                    attrs: BasicFileAttributes,
                ): FileVisitResult {
                    if (!attrs.isRegularFile || file.name.startsWith(".") || file.name in SYSTEM_FILES) {
                        return FileVisitResult.CONTINUE
                    }
                    val rel = folder.relativize(file).joinToString("/")
                    found[rel] = OnDisk(attrs.size(), attrs.lastModifiedTime().toMillis())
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

    /**
     * Moves a device's version of [path] aside, under a name no file there has: a document's file
     * into `Inbox/`, where it comes into chiro's inbox; Markdown, a notes file or a note,
     * into `Changed/`, where it waits, since it would come in as a new note otherwise.
     */
    private fun keepEdited(
        folder: Path,
        path: String,
        into: String = if (markdown(path)) CHANGED else INBOX,
    ): String {
        val inbox = folder.resolve(into).createDirectories()
        val name = path.substringAfterLast('/')
        val stem = name.substringBeforeLast('.', name)
        val ext = name.substringAfterLast('.', "").let { if (it.isEmpty() || it == name) "" else ".$it" }
        var target = inbox.resolve(name)
        var n = 2
        while (target.exists()) target = inbox.resolve("$stem ($n)$ext").also { n++ }
        Files.move(folder.resolve(path), target)
        return path
    }

    private fun record(
        file: Path,
        sha: String,
        doc: String?,
    ): MirrorFile {
        val attrs = Files.readAttributes(file, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        return MirrorFile(sha, attrs.size(), attrs.lastModifiedTime().toMillis(), doc)
    }

    /**
     * Removes folders left empty, bottom up; never the mirror's own, `Inbox/` or a dot folder, nor
     * one in [keep]: the folder of a file a device deleted whose plan waits.
     */
    private fun pruneEmpty(
        folder: Path,
        keep: Set<Path> = emptySet(),
    ) {
        fun prune(dir: Path) {
            for (child in dir.listDirectoryEntries()) {
                if (child.isDirectory() && !child.name.startsWith(".") && !(dir == folder && child.name in KEPT)) {
                    prune(child)
                    if (child !in keep && child.listDirectoryEntries().isEmpty()) Files.deleteIfExists(child)
                }
            }
        }
        if (folder.isDirectory()) prune(folder)
    }

    companion object {
        /** The folder in a mirror for new files; chiro never removes from it. */
        const val INBOX = "Inbox"

        /** Where Markdown a device changed waits; chiro neither takes nor removes it. */
        const val CHANGED = "Changed"

        private val KEPT = setOf(INBOX, CHANGED)

        fun markdown(path: String) = path.endsWith(".md", ignoreCase = true)

        /** Beside the mirrors, where chiro keeps what it knows of each. */
        const val STATE_DIR = ".chiro-mirrors"

        /** In [STATE_DIR]: the Markdown chiro put into mirrors that write back, by hash. */
        private const val BASES = "base"

        private val SHA = Regex("^[0-9a-f]{64}$")

        /** How many of a mirror's refused changes the page shows. */
        const val REFUSALS_KEPT = 20

        /** The brake: a run that would remove more than this many files … */
        const val BRAKE_FILES = 10

        /** … and more than this share of the mirror waits for the owner. */
        const val BRAKE_PERCENT = 10

        /** Files desktops write into folders by themselves. */
        private val SYSTEM_FILES = setOf("desktop.ini", "Thumbs.db", "Icon\r")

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
}
