package chiro.core.init

import chiro.core.clients.ClientsFile
import chiro.core.mirror.MirrorsFile
import chiro.core.vault.CacheDir
import chiro.core.vault.FileNames
import chiro.core.vault.FolderNote
import chiro.core.vault.Frontmatter
import chiro.core.vault.JohnnyDecimal
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** Creates an empty vault from a starter scheme (`chiro init`). */
class VaultInitializer(
    private val scheme: StarterScheme,
) {
    data class Result(
        val folders: Int,
        val files: Int,
    )

    private var folders = 0
    private var files = 0

    /**
     * Like [init], but the areas, categories and IDs come from an existing Johnny.Decimal tree
     * ([from]): its numbers and names, area folders in the canonical `10-19 Name` form. Only
     * folders are created, never files; folders that are not Johnny.Decimal are left out (map them
     * when importing). The System area and the rules come from the starter scheme. A source
     * folder note that says `ocr: off` or `search: metadata` passes it
     * on to the new folder's note, so the import that creates the vault leaves those scans alone
     * too, and search never reads those texts.
     */
    fun initFrom(
        root: Path,
        from: Path,
    ): Result {
        start(root)
        system(root)

        // The vault's names are NFC, whatever form the source keeps them in.
        fun name(dir: Path) = FileNames.nfc(dir.fileName.toString())
        for (areaDir in subfolders(from)) {
            val area = JohnnyDecimal.area(name(areaDir))?.takeIf { it.digit != 0 } ?: continue
            val areaPath = "${area.number} ${area.name}"
            folderNote(root, areaPath, null, null, sourceNote(areaDir))
            for (categoryDir in subfolders(areaDir)) {
                val category = JohnnyDecimal.category(name(categoryDir), area) ?: continue
                val categoryPath = "$areaPath/${name(categoryDir)}"
                folderNote(root, categoryPath, null, null, sourceNote(categoryDir))
                subfolders(categoryDir)
                    .filter { JohnnyDecimal.id(name(it), category) != null }
                    .forEach { folderNote(root, "$categoryPath/${name(it)}", null, null, sourceNote(it)) }
            }
        }
        CacheDir.ensure(root.resolve(CacheDir.NAME))
        files++
        return Result(folders, files)
    }

    /** The source folder [dir]'s own folder note, if it has one with frontmatter. */
    private fun sourceNote(dir: Path): FolderNote? {
        val note = dir.resolve("${dir.fileName}.md")
        if (!note.isRegularFile()) return null
        val data = runCatching { Frontmatter.parse(note.readText())?.data }.getOrNull() ?: return null
        return FolderNote(FileNames.nfc(dir.fileName.toString()), data)
    }

    private fun subfolders(dir: Path): List<Path> =
        Files
            .list(dir)
            .use { stream ->
                stream.toList()
            }.filter { it.isDirectory() }
            .sortedBy { it.fileName.toString() }

    private fun start(root: Path) {
        require(isBlank(root)) { "$root is not empty; chiro init only creates new vaults" }
        folders = 0
        files = 0
        root.createDirectories()
    }

    private fun system(root: Path) {
        val system =
            scheme.areas.firstOrNull { it.folder.number == "00-09" }
                ?: error("the starter scheme has no 00-09 System area")
        folderNote(root, system.folder.dir, null, system.folder.about)
        for (category in system.categories) {
            val path = "${system.folder.dir}/${category.dir}"
            folderNote(root, path, if (category.number == "01") "sealed" else null, category.about)
        }
        val chiro = "${system.folder.dir}/${system.categories.first { it.number == "01" }.dir}"
        write(root, "$chiro/policies.yaml", policies())
        write(root, "$chiro/mirrors.yaml", "# $MIRRORS_NOTE\n${MirrorsFile.EMPTY}")
        write(root, "$chiro/clients.yaml", "# $CLIENTS_NOTE\n${ClientsFile.EMPTY}")
        write(root, "$chiro/backup.ignore", "# $BACKUP_NOTE Example: ${backupExample()}\n")
    }

    /** A folder of the starter structure in a pattern, so the example in `backup.ignore` names one the vault has. */
    private fun backupExample(): String {
        val area = scheme.areas.firstOrNull { it.folder.number == "80-89" }
        val category = area?.categories?.firstOrNull { it.number == "83" } ?: return "**/*.mp4"
        return "${area.folder.dir}/${category.dir}/**/*.mp4"
    }

    /**
     * A new vault from the starter scheme; with [areas] false only its System area (the policies,
     * clients and inbox), for an owner who makes the areas themselves.
     */
    fun init(
        root: Path,
        areas: Boolean = true,
    ): Result {
        start(root)
        system(root)
        for (area in scheme.areas.filter { areas && it.folder.number != "00-09" }) {
            folderNote(root, area.folder.dir, area.folder.tier, area.folder.about)
            for (category in area.categories) {
                val about =
                    listOfNotNull(
                        category.about,
                        category.ids?.let { "IDs: $it." },
                    ).joinToString("\n\n").ifEmpty { null }
                folderNote(root, "${area.folder.dir}/${category.dir}", category.tier, about)
            }
        }
        CacheDir.ensure(root.resolve(CacheDir.NAME))
        files++
        return Result(folders, files)
    }

    /** `policies.yaml` with every setting explained in a comment, the comments in one column. */
    private fun policies(): String {
        val lines = mutableListOf<String>()

        fun line(
            text: String,
            comment: String? = null,
        ) {
            lines += if (comment == null) text else text.padEnd(COMMENT_COLUMN - 1) + " # " + comment
        }
        line("chiro: 0")
        line("default_tier: redacted", "the tier of a folder when neither it nor a folder above it sets one")
        line("")
        line("tiers:", "most open first; local / cloud: what a client of that trust gets")
        for ((id, name, local, cloud) in DEFAULT_TIERS) {
            line("  - id: $id")
            line("    name: $name")
            line("    local: $local")
            line("    cloud: $cloud")
            // Off until the owner turns it on: single values behind placeholders, each after approval.
            if ("redacted" in cloud) {
                val explained = if (id == "redacted") ": a client may ask you to show single values in clear" else ""
                line("    reveal: none", "none | approve$explained")
            }
        }
        // No comment inside the rules: the web app's form writes them anew and would drop it.
        if (scheme.rules.isNotEmpty()) {
            line("")
            line(
                "rules:",
                "each match tightens; all conditions in a match must hold; hold_years count from the document's date",
            )
            for (rule in scheme.rules) {
                line("  - name: \"${rule.name.replace("\\", "\\\\").replace("\"", "\\\"")}\"")
                line("    match: { " + rule.match.entries.joinToString(", ") { (k, v) -> "$k: ${flow(v)}" } + " }")
                rule.tier?.let { line("    tier: $it") }
                rule.holdYears?.let { line("    hold_years: $it") }
            }
        }
        line("")
        line(
            "ask_search_metadata: title",
            "what a client sees of a document that waits for approval: minimal (id, type, date, folder) | title | full",
        )
        line("ask_search: text", "text: search finds such documents by their text | none")
        line("")
        line("trash:")
        line("  retention_days: 30", "days in the trash before the daily purge deletes a document")
        line("")
        line("bulk_brake:", "per client per hour; beyond it every document needs approval, Open too")
        line("  documents: 50", "documents whose text a client reads")
        line("  kilobytes: 2048", "of text in its answers")
        line("  reveals: 10", "requests to show redacted values in clear; 0: none")
        return lines.joinToString("\n", postfix = "\n")
    }

    private fun flow(value: Any?): String =
        when (value) {
            is List<*> -> value.joinToString(", ", "[", "]") { "\"$it\"" }
            else -> value.toString()
        }

    private fun folderNote(
        root: Path,
        path: String,
        tier: String?,
        about: String?,
        /** A source folder note whose `ocr: off` and `search: metadata` the new note takes over. */
        source: FolderNote? = null,
    ) {
        val name = path.substringAfterLast('/')
        val frontmatter =
            "---\nchiro: 0\n" + (tier?.let { "tier: $it\n" } ?: "") +
                (if (source?.ocrOff == true) "ocr: off\n" else "") +
                (if (source?.searchMetadata == true) "search: metadata\n" else "") + "---\n"
        write(root, "$path/$name.md", frontmatter + "# $name\n" + (about?.let { "\n$it\n" } ?: ""))
        folders++
    }

    private fun write(
        root: Path,
        path: String,
        content: String,
    ) {
        val target = root.resolve(path)
        target.parent.createDirectories()
        target.writeText(content)
        files++
    }

    companion object {
        /** How many categories [initFrom] would take from [from]; zero means it has no Johnny.Decimal tree. */
        fun categoriesIn(from: Path): Int =
            directories(from).sumOf { areaDir ->
                val area =
                    JohnnyDecimal.area(areaDir.fileName.toString())?.takeIf { it.digit != 0 } ?: return@sumOf 0
                directories(areaDir).count { JohnnyDecimal.category(it.fileName.toString(), area) != null }
            }

        /**
         * A folder a new vault may be made in: missing, empty, or holding nothing but chiro's cache
         * `.chiro/`, which a server watching the folder writes before there is a vault, `lost+found`
         * and what the operating system writes by itself.
         */
        fun isBlank(root: Path): Boolean =
            !root.exists() ||
                (
                    root.isDirectory() &&
                        Files.list(root).use { files ->
                            files.allMatch { VaultFolder.countsForNothing(it.fileName.toString()) }
                        }
                )

        /**
         * A chiro vault: `00-09 …/01 …/policies.yaml`, whatever the folders are called. Nothing
         * else marks one: a vault without `.chiro/` is still a vault.
         */
        fun isVault(root: Path): Boolean =
            root.isDirectory() &&
                directories(root)
                    .filter { it.fileName.toString().startsWith("00-09 ") }
                    .any { system ->
                        directories(system).any {
                            it.fileName.toString().startsWith("01 ") && it.resolve("policies.yaml").exists()
                        }
                    }

        private fun directories(dir: Path): List<Path> = Files.list(dir).use { it.toList() }.filter { it.isDirectory() }

        /** Where the comments in the generated `policies.yaml` start (0-based). */
        private const val COMMENT_COLUMN = 30

        /** The first lines of the files `chiro init` writes: who edits them, and how. */
        private const val CLIENTS_NOTE =
            "AI clients and the cloud classifier. Edit it on the web app's Clients page or with chiro clients; " +
                "tokens are kept as SHA-256 only."
        private const val MIRRORS_NOTE =
            "Mirrors: folders chiro fills for a sync tool. Edit it on the web app's Mirrors page."
        private const val BACKUP_NOTE = "What backups leave out, one pattern a line, in .gitignore syntax."

        private val DEFAULT_TIERS =
            listOf(
                listOf("open", "Open", "full", "full"),
                listOf("redacted", "Redacted", "full", "redacted"),
                listOf("ask", "Ask", "approve", "approve_redacted"),
                listOf("sealed", "Sealed", "deny", "deny"),
            )
    }
}
