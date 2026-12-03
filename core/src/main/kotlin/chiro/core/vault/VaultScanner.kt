package chiro.core.vault

import java.io.IOException
import java.nio.file.DirectoryIteratorException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SecureDirectoryStream
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.text.Normalizer
import kotlin.io.path.inputStream
import kotlin.io.path.readText

/** Everything the vault says, read straight from the folder; nothing cached. */
data class VaultSnapshot(
    val root: Path,
    val documents: List<Document>,
    /** Folder notes by vault-relative folder. */
    val folderNotes: Map<String, FolderNote>,
    /** Vault-relative paths of chiro's own files in `00-09 System/01 …`. */
    val systemFiles: List<String>,
    val problems: List<Problem>,
    /** SHA-256 of each document file's bytes, by vault-relative path; empty when hashing was off. */
    val hashes: Map<String, String> = emptyMap(),
    /** Notes files whose document is not beside them, with what they say. */
    val orphans: List<OrphanNotes> = emptyList(),
    /**
     * Document files whose bytes a full scan found changed while their size and modification time
     * stayed: damage (bit rot) more likely than an edit, so chiro does not accept them.
     */
    val rot: Set<String> = emptySet(),
    /** Folder notes of folders chiro removed, in the trash; neither documents nor [folderNotes]. */
    val trashedFolderNotes: List<TrashedFolderNote> = emptyList(),
    /** The size in bytes of every file the scan saw, `.chiro/` aside, by vault-relative path. */
    val sizes: Map<String, Long> = emptyMap(),
) {
    fun document(id: String): Document? = documents.firstOrNull { it.meta.id == id }

    /**
     * [folderNotes], and for each folder that is gone the note it left in the trash, the latest when
     * it left several: documents trashed from there keep their days in the trash and
     * their hold by it.
     */
    fun folderNotesWithTrashed(): Map<String, FolderNote> {
        if (trashedFolderNotes.isEmpty()) return folderNotes
        val notes = folderNotes.toMutableMap()
        for (trashed in trashedFolderNotes.sortedBy { it.trashedAt }) {
            if (trashed.folder in folderNotes || Files.isDirectory(root.resolve(trashed.folder))) continue
            notes[trashed.folder] = trashed.note
        }
        return notes
    }
}

/** A notes file at [path] whose document (`file:`) is not beside it. */
data class OrphanNotes(
    val path: String,
    val meta: NotesMeta,
) {
    val location: Location get() = Location.of(path.substringBeforeLast('/', ""))
}

/**
 * Reads a vault as `docs/vault-format.md` describes it: classifies every file, pairs documents with
 * their notes files and reports what breaks the format.
 */
class VaultScanner(
    private val root: Path,
    private val verifyHashes: Boolean = true,
    /**
     * Where hashes are remembered between scans; null keeps nothing. The scan only reads it: the
     * caller saves it ([FingerprintCache.save] with the snapshot's hashes) once it may write.
     */
    private val cache: FingerprintCache? = null,
    /** Reuse a cached hash when size and modification time are unchanged; false re-hashes every file. */
    private val trustCache: Boolean = true,
    /**
     * Markdown files read by earlier scans; with [trustCache], an unchanged one is not
     * read again. Null reads every file.
     */
    private val notes: NotesCache? = null,
    /** Whether the walk reads folders relative to each other where it can; false only in tests. */
    private val secureWalk: Boolean = true,
) {
    private val problems = mutableListOf<Problem>()
    private val rot = mutableSetOf<String>()

    /** Each file's attributes from the walk, by vault-relative path: one stat per file and scan. */
    private val attributes = HashMap<String, BasicFileAttributes>()

    private fun attributesOf(path: String): BasicFileAttributes =
        attributes[path] ?: Files.readAttributes(root.resolve(path), BasicFileAttributes::class.java)

    private fun hashOf(path: String): String {
        val file = root.resolve(path)
        val attributes = attributesOf(path)
        val size = attributes.size()
        val modified = attributes.lastModifiedTime().toMillis()
        val cached = cache?.entry(path, size, modified)
        if (trustCache && cached != null) {
            if (cached.rot) rot += path
            return cached.sha256
        }
        val hash = sha256(file)
        // Other bytes under the same size and time: nothing wrote the file, so it is damage.
        val damaged = cached != null && (cached.sha256 != hash || cached.rot)
        if (damaged) rot += path
        cache?.put(path, size, modified, hash, damaged)
        return hash
    }

    fun scan(): VaultSnapshot {
        problems.clear()
        rot.clear()
        attributes.clear()
        val filesByFolder = walk()
        val documents = mutableListOf<Document>()
        val folderNotes = mutableMapOf<String, FolderNote>()
        val systemFiles = mutableListOf<String>()
        val orphans = mutableListOf<Pair<String, NotesMeta>>()
        val trashedNotes = mutableListOf<TrashedFolderNote>()
        val unpaired = mutableListOf<Document>()
        val hashes = mutableMapOf<String, String>()

        for ((folder, names) in filesByFolder.toSortedMap()) {
            val location = locate(folder)
            val folderName = folder.substringAfterLast('/')
            val lost = lostFolderNote(folder, location, names)
            for (name in names.sorted()) {
                val path = join(folder, name)
                when {
                    folder.isNotEmpty() && name == "$folderName.md" ->
                        frontmatterOf(path)?.let {
                            folderNotes[folder] = FolderNote(folder, it.data)
                            checkObsidian(path, it, embed = null)
                        }

                    name == lost ->
                        frontmatterOf(path)?.let {
                            folderNotes[folder] = FolderNote(folder, it.data, lostName = name)
                            checkObsidian(path, it, embed = null)
                            problems +=
                                Problem(
                                    Problem.Code.LOST_FOLDER_NOTE,
                                    path,
                                    "the folder note of an earlier name of this folder; it counts, its tier only " +
                                        "tightening, until it is named \"${FolderNote.fileName(folder)}\"",
                                )
                        }

                    location.zone == Location.Zone.SYSTEM -> {
                        systemFiles += path
                        if (!isKnownSystemFile(path)) {
                            problems +=
                                Problem(Problem.Code.UNEXPECTED_SYSTEM_FILE, path, "not a file chiro keeps here")
                        }
                    }

                    // A notes file: read together with its document below.
                    name.endsWith(".md") && name.removeSuffix(".md") in names -> Unit

                    name.endsWith(".md") -> {
                        val fm = readFrontmatter(path)
                        val meta = NotesMeta(fm?.data ?: emptyMap())
                        if (location.zone == Location.Zone.TRASH &&
                            fm != null &&
                            TrashedFolderNote.matches(name, fm.data)
                        ) {
                            val from = (fm.data[NotesMeta.TRASHED_FROM] as String).trim('/')
                            trashedNotes += TrashedFolderNote(path, FolderNote(from, fm.data))
                        } else if (meta.file != null && meta.sha256 != null) {
                            orphans += path to meta
                        } else {
                            if (fm ==
                                null
                            ) {
                                problems +=
                                    Problem(Problem.Code.NO_FRONTMATTER, path, "Markdown without chiro frontmatter")
                            }
                            if (fm != null) checkObsidian(path, fm, embed = null)
                            documents +=
                                Document(path, path, location, meta, Document.Kind.MARKDOWN).also { checkPlacement(it) }
                        }
                    }

                    else -> {
                        val notesPath = "$path.md"
                        val hasNotes = "$name.md" in names
                        val notes = if (hasNotes) frontmatterOf(notesPath) else null
                        val meta = NotesMeta(notes?.data ?: emptyMap())
                        if (notes != null) checkObsidian(notesPath, notes, embed = name)
                        val document = Document(path, notesPath.takeIf { hasNotes }, location, meta, Document.Kind.FILE)
                        checkPlacement(document)
                        if (verifyHashes) hashes[path] = hashOf(path)
                        if (hasNotes) {
                            if (meta.file != null && meta.file != name) {
                                problems +=
                                    Problem(
                                        Problem.Code.FILE_MISMATCH,
                                        notesPath,
                                        "says file \"${meta.file}\", sits beside \"$name\"",
                                    )
                            }
                            if (verifyHashes && meta.sha256 != hashes[path]) {
                                problems +=
                                    Problem(
                                        Problem.Code.HASH_MISMATCH,
                                        path,
                                        "content differs from the sha256 in its notes file",
                                    )
                            }
                        } else {
                            problems += Problem(Problem.Code.MISSING_NOTES_FILE, path, "no notes file")
                            unpaired += document
                        }
                        documents += document
                    }
                }
            }
            checkCaseCollisions(folder, names)
        }

        reportOrphans(orphans, unpaired, hashes)
        reportDuplicates(documents, hashes)
        notes?.retain(attributes.keys.filterTo(HashSet()) { it.endsWith(".md") })
        return VaultSnapshot(
            root,
            documents,
            folderNotes,
            systemFiles,
            problems.toList(),
            hashes.toMap(),
            orphans.map { (path, meta) -> OrphanNotes(path, meta) },
            rot.toSet(),
            trashedNotes.toList(),
            attributes.mapValues { it.value.size() },
        )
    }

    /** Collects regular files by vault-relative folder, checking folder names on the way. */
    private fun walk(): Map<String, MutableSet<String>> {
        val files = mutableMapOf<String, MutableSet<String>>()
        val stream = runCatching { Files.newDirectoryStream(root) }.getOrNull() ?: return files
        stream.use {
            if (it is SecureDirectoryStream<Path> && secureWalk) walkSecure(it, "", files) else walkTree(files)
        }
        return files
    }

    /**
     * Whether the walk goes into the folder at vault-relative [rel] named [name]: dot folders are
     * not part of the vault, except the trash and what is in it, and neither is the `lost+found` a
     * new file system keeps at its root.
     */
    private fun enter(
        rel: String,
        name: String,
    ): Boolean {
        if (name.startsWith(".") && rel != ".trash") return rel.startsWith(".trash/")
        if (rel == LOST_AND_FOUND) return false
        checkName(rel, name)
        return true
    }

    private fun found(
        folder: String,
        name: String,
        attrs: BasicFileAttributes,
        files: MutableMap<String, MutableSet<String>>,
    ) {
        if (!attrs.isRegularFile || isIgnored(name)) return
        files.getOrPut(folder) { mutableSetOf() } += name
        attributes[join(folder, name)] = attrs
    }

    /**
     * Lists the folder of [dir] (vault-relative [rel]) and reads each entry's attributes relative to
     * it, never by its full path, nor following links: behind a NAS's FUSE layer, half the time of
     * [walkTree].
     */
    private fun walkSecure(
        dir: SecureDirectoryStream<Path>,
        rel: String,
        files: MutableMap<String, MutableSet<String>>,
    ) {
        val entries =
            try {
                dir.map { it.fileName }
            } catch (_: DirectoryIteratorException) {
                return
            }
        for (entry in entries) {
            val name = entry.toString()
            val attrs =
                try {
                    dir.getFileAttributeView(entry, BasicFileAttributeView::class.java, NOFOLLOW_LINKS).readAttributes()
                } catch (_: IOException) {
                    continue
                }
            if (!attrs.isDirectory) {
                found(rel, name, attrs, files)
                continue
            }
            val path = join(rel, name)
            if (!enter(path, name)) continue
            val sub =
                try {
                    dir.newDirectoryStream(entry, NOFOLLOW_LINKS)
                } catch (_: IOException) {
                    continue
                }
            sub.use { walkSecure(it, path, files) }
        }
    }

    /** The walk where folders cannot be read relative to each other (Windows). */
    private fun walkTree(files: MutableMap<String, MutableSet<String>>) {
        Files.walkFileTree(
            root,
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(
                    dir: Path,
                    attrs: BasicFileAttributes,
                ): FileVisitResult {
                    if (dir == root) return FileVisitResult.CONTINUE
                    return if (enter(relative(dir), dir.fileName.toString())) {
                        FileVisitResult.CONTINUE
                    } else {
                        FileVisitResult.SKIP_SUBTREE
                    }
                }

                override fun visitFile(
                    file: Path,
                    attrs: BasicFileAttributes,
                ): FileVisitResult {
                    found(relative(file.parent), file.fileName.toString(), attrs, files)
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(
                    file: Path,
                    exc: IOException,
                ): FileVisitResult = FileVisitResult.CONTINUE
            },
        )
    }

    private fun locate(folder: String): Location = Location.of(folder)

    /**
     * The name of the folder note [folder] kept when it was renamed outside chiro:
     * in a vault folder without a folder note, the one Markdown file at its top whose
     * frontmatter is a folder note's. Null when there is none; with several, chiro cannot tell
     * which is the folder's, counts none and reports them all.
     */
    private fun lostFolderNote(
        folder: String,
        location: Location,
        names: Set<String>,
    ): String? {
        if (folder.isEmpty() ||
            location.zone != Location.Zone.VAULT ||
            FolderNote.fileName(folder) in names
        ) {
            return null
        }
        val candidates =
            names.sorted().filter { name ->
                name.endsWith(".md") &&
                    name.removeSuffix(".md") !in names &&
                    runCatching { parse(join(folder, name))?.data }
                        .getOrNull()
                        ?.let { FolderNote.isFolderNoteFrontmatter(it) } == true
            }
        if (candidates.size > 1) {
            candidates.forEach {
                problems +=
                    Problem(
                        Problem.Code.LOST_FOLDER_NOTE,
                        join(folder, it),
                        "one of ${candidates.size} files with a folder note's frontmatter in a folder without a " +
                            "folder note; chiro cannot tell which is the folder's: name it " +
                            "\"${FolderNote.fileName(folder)}\"",
                    )
            }
        }
        return candidates.singleOrNull()
    }

    private fun checkName(
        folder: String,
        name: String,
    ) {
        if (Normalizer.normalize(name, Normalizer.Form.NFC) != name) {
            problems += Problem(Problem.Code.NAME_NOT_NFC, folder, "folder name is not Unicode NFC")
        }
        val segments = folder.split('/')
        if (segments[0] == ".trash") return
        val area = JohnnyDecimal.area(segments[0])
        val ok =
            when (segments.size) {
                1 -> area != null
                2 -> area == null || area.digit == 0 || JohnnyDecimal.category(name, area) != null
                3 -> {
                    if (area == null || area.digit == 0) {
                        true
                    } else {
                        val category = JohnnyDecimal.category(segments[1], area)
                        category == null || JohnnyDecimal.id(name, category) != null
                    }
                }
                else -> true
            }
        if (!ok) {
            problems +=
                Problem(Problem.Code.FOLDER_NAME, folder, "not a Johnny.Decimal ${levelName(segments.size)} name")
        }
        if (segments.size == 1 && area != null && !area.canonical) {
            problems +=
                Problem(
                    Problem.Code.FOLDER_NAME,
                    folder,
                    "short area form; canonical is \"${area.number} ${area.name}\"",
                )
        }
    }

    private fun checkPlacement(document: Document) {
        val location = document.location
        if (location.zone == Location.Zone.VAULT && location.id == null) {
            problems += Problem(Problem.Code.OUTSIDE_ID, document.path, "document outside an ID folder")
        }
        if (location.zone != Location.Zone.VAULT) return
        val name = document.fileName
        val stem = name.substringBeforeLast('.')
        if (Normalizer.normalize(name, Normalizer.Form.NFC) != name) {
            problems += Problem(Problem.Code.NAME_NOT_NFC, document.path, "file name is not Unicode NFC")
        }
        if (stem.length > MAX_NAME) {
            problems +=
                Problem(
                    Problem.Code.NAME_TOO_LONG,
                    document.path,
                    "name is ${stem.length} characters; at most $MAX_NAME",
                )
        }
        if (name.any { it in FORBIDDEN || it.code < 32 }) {
            problems +=
                Problem(
                    Problem.Code.NAME_FORBIDDEN_CHARACTER,
                    document.path,
                    "name contains one of ${FORBIDDEN.toList()}",
                )
        }
    }

    /** What the Obsidian exit needs: the document embedded, every property showable. */
    private fun checkObsidian(
        path: String,
        frontmatter: Frontmatter,
        embed: String?,
    ) {
        if (embed != null && frontmatter.body.lineSequence().none { it.trim() == "![[$embed]]" }) {
            problems +=
                Problem(
                    Problem.Code.MISSING_EMBED,
                    path,
                    "does not embed ![[$embed]], so Obsidian does not show the document",
                )
        }
        frontmatter.data.filterValues { !isObsidianProperty(it) }.keys.forEach { key ->
            problems +=
                Problem(
                    Problem.Code.PROPERTY_NOT_OBSIDIAN,
                    path,
                    "property \"$key\" is nested; Obsidian cannot show it",
                )
        }
    }

    private fun checkCaseCollisions(
        folder: String,
        names: Set<String>,
    ) {
        caseCollisions(names).forEach { group ->
            problems +=
                Problem(
                    Problem.Code.NAME_CASE_COLLISION,
                    join(folder, group.first()),
                    "differs only in case from ${group.drop(1)}",
                )
        }
    }

    private fun reportOrphans(
        orphans: List<Pair<String, NotesMeta>>,
        unpaired: List<Document>,
        hashes: Map<String, String>,
    ) {
        for ((path, meta) in orphans) {
            val match = unpaired.firstOrNull { hashes[it.path] == meta.sha256 }
            val hint = match?.let { "; its document is at ${it.path}" } ?: ""
            problems +=
                Problem(
                    Problem.Code.ORPHANED_NOTES_FILE,
                    path,
                    "notes file for \"${meta.file}\", which is not beside it$hint",
                )
        }
    }

    private fun reportDuplicates(
        documents: List<Document>,
        hashes: Map<String, String>,
    ) {
        documents.filter { it.meta.id != null }.groupBy { it.meta.id }.values.filter { it.size > 1 }.forEach { group ->
            problems +=
                Problem(Problem.Code.DUPLICATE_ID, group[1].notesPath ?: group[1].path, "same id as ${group[0].path}")
        }
        documents
            .filter { it.location.zone == Location.Zone.VAULT && hashes[it.path] != null }
            .groupBy { hashes[it.path] }
            .values
            .filter { it.size > 1 }
            .forEach { group ->
                problems += Problem(Problem.Code.DUPLICATE_CONTENT, group[1].path, "same content as ${group[0].path}")
            }
    }

    /** The frontmatter of the Markdown file at [path], from [notes] when it is unchanged. */
    private fun parse(path: String): Frontmatter? {
        val cache = notes ?: return Frontmatter.parse(root.resolve(path).readText())
        val attrs = attributesOf(path)
        return cache.frontmatter(path, root.resolve(path), attrs.size(), attrs.lastModifiedTime(), reuse = trustCache)
    }

    private fun readFrontmatter(path: String): Frontmatter? =
        try {
            parse(path)
        } catch (e: FrontmatterException) {
            problems += Problem(Problem.Code.BAD_FRONTMATTER, path, e.message ?: "unreadable frontmatter")
            null
        }

    private fun frontmatterOf(path: String): Frontmatter? =
        readFrontmatter(path).also {
            if (it == null && problems.none { p -> p.path == path }) {
                problems += Problem(Problem.Code.BAD_FRONTMATTER, path, "no frontmatter")
            }
        }

    private fun relative(path: Path): String = root.relativize(path).joinToString("/")

    private fun join(
        folder: String,
        name: String,
    ) = if (folder.isEmpty()) name else "$folder/$name"

    private fun levelName(depth: Int) =
        when (depth) {
            1 -> "area"
            2 -> "category"
            else -> "ID"
        }

    /** Files chiro keeps in `00-09 System/01 …`; the folder names may be localised. */
    private fun isKnownSystemFile(path: String): Boolean {
        val segments = path.split('/')
        if (segments.size < 3 || !segments[1].startsWith("01 ")) return false
        val inChiro = segments.drop(2).joinToString("/")
        return inChiro in setOf("policies.yaml", "mirrors.yaml", "clients.yaml", "backup.ignore") ||
            Regex("""^(journal|undo|audit)/\d{4}-\d{2}\.jsonl$""").matches(inChiro) ||
            Regex("""^audit/released/[0-9A-HJKMNP-TV-Z]{26}\.txt$""").matches(inChiro)
    }

    companion object {
        const val MAX_NAME = 100

        /** Not allowed on Windows, plus what breaks Obsidian's `![[…]]` links. */
        private const val FORBIDDEN = "\\/:*?\"<>|#^[]"

        /** Obsidian shows a property only when it is a value or a list of values. */
        fun isObsidianProperty(value: Any?): Boolean =
            when (value) {
                null, is String, is Number, is Boolean -> true
                is List<*> -> value.all { it == null || it is String || it is Number || it is Boolean }
                else -> false
            }

        private val IGNORED_NAMES = setOf("Thumbs.db", "desktop.ini")

        /** What a new file system keeps at its root; at a vault's root it is not part of the vault. */
        const val LOST_AND_FOUND = "lost+found"

        /** Files no tool should treat as documents. */
        fun isIgnored(name: String): Boolean =
            name.startsWith(".") ||
                name in IGNORED_NAMES ||
                name.startsWith("~$") ||
                name.contains(".sync-conflict-") ||
                name.endsWith(".tmp") ||
                name.endsWith(".partial")

        /**
         * What the operating system writes into a folder by itself (Finder, Explorer): no one's
         * data, made again when needed. Removing an empty folder deletes it.
         */
        fun isOsMetadata(name: String): Boolean =
            name == ".DS_Store" || name.startsWith("._") || name == ".localized" || name in IGNORED_NAMES

        fun sha256(file: Path): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        /** Names that differ only in case: one file on Windows and macOS, so a mirror would lose one. */
        fun caseCollisions(names: Collection<String>): List<List<String>> =
            names
                .groupBy { it.lowercase() }
                .values
                .filter { it.size > 1 }
                .map { it.sorted() }

        fun sha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
