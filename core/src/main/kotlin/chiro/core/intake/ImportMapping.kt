package chiro.core.intake

import chiro.core.ocr.OcrCheck
import chiro.core.policy.Policies
import chiro.core.policy.TierResolver
import chiro.core.search.SearchIndex
import chiro.core.vault.FileNames
import chiro.core.vault.FolderNote
import chiro.core.vault.Frontmatter
import chiro.core.vault.FrontmatterWriter
import chiro.core.vault.Location
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * Where an existing folder's files go (`chiro import --map`): source folders, relative to the
 * source root, to vault ID folders; source folders to leave out; and settings for the vault
 * folders that source folders become, which `chiro import` writes into their folder notes when
 * it creates the vault, before it plans or OCRs anything.
 *
 * ```yaml
 * map:
 *   "Finance/Broker": "10-19 Finance/11 Banking/11.02 Broker"
 * skip:
 *   - "Study/Slides"
 * folders:
 *   "40 Health": {tier: sealed}
 *   "70 Education/75 Books": {ocr: off, search: metadata}
 * ```
 *
 * Source folders are compared in Unicode NFC, the mapping's and the source's alike: a folder
 * copied from a Mac can keep decomposed names, which Linux tells apart from the composed ones.
 *
 * [load] throws [IllegalArgumentException] for a `folders` entry with an unknown key or value.
 */
data class ImportMapping(
    val map: Map<String, String> = emptyMap(),
    val skip: List<String> = emptyList(),
    /** Source folder to the settings the vault folder it becomes gets. */
    val folders: Map<String, FolderSettings> = emptyMap(),
) {
    private val nfcMap by lazy { map.entries.associate { (from, to) -> FileNames.nfc(from) to FileNames.nfc(to) } }
    private val nfcSkip by lazy { skip.map { FileNames.nfc(it) } }

    /** The `map` target for the source folder [folder] or the closest folder above it that has one. */
    fun targetOf(folder: String): String? {
        val key = FileNames.nfc(folder)
        return nfcMap.entries
            .filter { (from, _) -> key == from || key.startsWith("$from/") }
            .maxByOrNull { it.key.length }
            ?.value
    }

    /** Whether `skip` leaves out the source file or folder [relative]. */
    fun skips(relative: String): Boolean {
        val key = FileNames.nfc(relative)
        return nfcSkip.any { key == it || key.startsWith("$it/") }
    }

    /**
     * The vault folder that the source folder [folder] becomes, among [vaultFolders]: its `map`
     * target, or the area, category or ID with the same number, as the import places its files.
     * Null when it becomes none of its own (a folder inside a mapped one, or one whose files go
     * to the inbox) or the vault has no folder with its number.
     */
    fun vaultFolderOf(
        folder: String,
        vaultFolders: Collection<String>,
    ): String? {
        val key = FileNames.nfc(folder)
        nfcMap[key]?.let { return it.takeIf { target -> target in vaultFolders } }
        if (nfcMap.keys.any { key.startsWith("$it/") }) return null
        val vault = vaultFolders.map { Location.of(it) }.filter { it.zone == Location.Zone.VAULT }
        val segments = key.split('/')
        Importer.ID_CODE.find(segments.last())?.value?.let { code ->
            return vault.firstOrNull { it.id?.code == code }?.folder
        }
        val source = Location.of(key)
        return when {
            segments.size == 2 && source.category != null ->
                vault.firstOrNull { it.id == null && it.category?.number == source.category.number }?.folder
            segments.size == 1 && source.area != null && source.area.digit != 0 ->
                vault.firstOrNull { it.chain.size == 1 && it.area?.digit == source.area.digit }?.folder
            else -> null
        }
    }

    /**
     * [folders] as vault folders, in a vault whose folders are [vaultFolders] and whose tiers
     * [policies] defines. Throws [IllegalArgumentException] naming every entry that is wrong: a
     * source folder missing from [source], one that becomes no vault folder of its own, an
     * unknown tier, two entries that set one vault folder's tier differently.
     */
    fun folderSettings(
        source: Path,
        vaultFolders: Collection<String>,
        policies: Policies?,
    ): Map<String, FolderSettings> {
        val problems = mutableListOf<String>()
        val resolved = linkedMapOf<String, FolderSettings>()
        val sourceFolders by lazy { foldersBelow(source) }
        for ((folder, settings) in folders) {
            if (!Files.isDirectory(source.resolve(folder)) && FileNames.nfc(folder) !in sourceFolders) {
                problems += "\"$folder\" is not a folder in $source"
                continue
            }
            val target = vaultFolderOf(folder, vaultFolders)
            if (target == null) {
                problems += "\"$folder\" becomes no vault folder of its own; name an area, category or ID " +
                    "folder the vault has, or a folder under map whose target exists"
                continue
            }
            settings.tier?.let { tier ->
                if (policies?.isKnown(tier) != true) problems += "\"$folder\": \"$tier\" is not a tier of the vault"
            }
            val earlier = resolved[target]
            if (earlier?.tier != null && settings.tier != null && earlier.tier != settings.tier) {
                problems += "\"$folder\" and another entry set different tiers for $target"
                continue
            }
            resolved[target] =
                FolderSettings(
                    settings.tier ?: earlier?.tier,
                    settings.ocrOff || earlier?.ocrOff == true,
                    settings.searchMetadata || earlier?.searchMetadata == true,
                )
        }
        require(problems.isEmpty()) { "folders in the mapping: " + problems.joinToString("; ") }
        return resolved
    }

    companion object {
        /** Every folder below [source], relative to it, in NFC. */
        private fun foldersBelow(source: Path): Set<String> =
            Files.walk(source).use { paths ->
                paths
                    .filter { it != source && Files.isDirectory(it) }
                    .map { FileNames.nfc(source.relativize(it).joinToString("/")) }
                    .toList()
                    .toSet()
            }

        fun load(file: Path): ImportMapping = parse(file.readText())

        /** A mapping from its YAML text, as [load] reads a file; the web app and the client CLI send it so. */
        @Suppress("UNCHECKED_CAST")
        fun parse(yaml: String): ImportMapping {
            val loaded = if (yaml.isBlank()) null else Load(LoadSettings.builder().build()).loadFromString(yaml)
            val root =
                loaded as? Map<String, Any?>
                    ?: emptyMap()
            val folders = root["folders"]
            require(folders == null || folders is Map<*, *>) {
                "folders in the mapping: map source folders to settings, such as \"70 Education/75 Books\": {ocr: off}"
            }
            return ImportMapping(
                map =
                    (root["map"] as? Map<*, *>)
                        ?.entries
                        ?.associate { (k, v) ->
                            FileNames.nfc(k.toString().trim('/')) to
                                FileNames.nfc(v.toString().trim('/'))
                        }.orEmpty(),
                skip = (root["skip"] as? List<*>)?.map { FileNames.nfc(it.toString().trim('/')) }.orEmpty(),
                folders =
                    (folders as? Map<*, *>)
                        ?.entries
                        ?.associate { (k, v) ->
                            FileNames.nfc(k.toString().trim('/')) to FolderSettings.parse(k.toString(), v)
                        }.orEmpty(),
            )
        }
    }
}

/**
 * What `folders:` in an import mapping sets in a vault folder's note: `tier`,
 * `ocr: off` and `search: metadata`.
 */
data class FolderSettings(
    val tier: String? = null,
    val ocrOff: Boolean = false,
    val searchMetadata: Boolean = false,
) {
    /** "tier: sealed, ocr: off, search: metadata" */
    fun describe() =
        listOfNotNull(
            tier?.let { "tier: $it" },
            if (ocrOff) "ocr: off" else null,
            if (searchMetadata) "search: metadata" else null,
        ).joinToString(", ")

    /**
     * What of these settings the folder notes [notes] do not give the vault folder [folder] yet,
     * itself or from a folder above it; null when they give it all. A tier counts as given when
     * the folder's is at least as strict.
     */
    fun missing(
        folder: String,
        notes: Map<String, FolderNote>,
        policies: Policies?,
    ): FolderSettings? {
        val tierMissing =
            tier != null &&
                (
                    policies == null ||
                        policies.rank(TierResolver(policies, notes).folderTier(folder)) < policies.rank(tier)
                )
        val ocrMissing = ocrOff && OcrCheck.offBy(folder, notes) == null
        val searchMissing = searchMetadata && SearchIndex.metadataOnlyBy(folder, notes) == null
        if (!tierMissing && !ocrMissing && !searchMissing) return null
        return FolderSettings(if (tierMissing) tier else null, ocrMissing, searchMissing)
    }

    /** Sets these in the folder note of [folder] in [vault], keeping its other keys and its text. */
    fun writeTo(
        vault: Path,
        folder: String,
    ) {
        val name = folder.substringAfterLast('/')
        val note = vault.resolve(folder).resolve("$name.md")
        val text = if (note.exists()) note.readText() else "---\nchiro: 0\n---\n# $name\n"
        val data = LinkedHashMap<String, Any?>(Frontmatter.parse(text)?.data ?: mapOf("chiro" to 0))
        tier?.let { data["tier"] = it }
        if (ocrOff) data["ocr"] = "off"
        if (searchMetadata) data["search"] = "metadata"
        note.writeText(FrontmatterWriter.write(text, data))
    }

    companion object {
        private val KEYS = setOf("tier", "ocr", "search")
        private val TIER = Regex("^[a-z0-9][a-z0-9-]*$")

        /** One entry's settings, `{tier: sealed, ocr: off, search: metadata}`; throws for an unknown key or value. */
        fun parse(
            folder: String,
            value: Any?,
        ): FolderSettings {
            val entries =
                value as? Map<*, *>
                    ?: throw IllegalArgumentException(
                        "folders in the mapping: \"$folder\" needs settings, such as {ocr: off} or {tier: sealed}",
                    )
            val unknown = entries.keys.map { it.toString() }.filter { it !in KEYS }
            require(unknown.isEmpty()) {
                "folders in the mapping: \"$folder\" has unknown ${unknown.joinToString { "\"$it\"" }}; " +
                    "it takes tier, ocr and search"
            }
            val tier =
                if ("tier" in entries.keys) {
                    val t = entries["tier"]
                    (t as? String)?.takeIf { TIER.matches(it) }
                        ?: throw IllegalArgumentException("folders in the mapping: \"$folder\": \"$t\" is no tier id")
                } else {
                    null
                }
            val off =
                if ("ocr" in entries.keys) {
                    val o = entries["ocr"]
                    require(FolderNote(folder, mapOf("ocr" to o)).ocrOff) {
                        "folders in the mapping: \"$folder\": ocr can only be off, not \"$o\""
                    }
                    true
                } else {
                    false
                }
            val metadata =
                if ("search" in entries.keys) {
                    val m = entries["search"]
                    require(FolderNote(folder, mapOf("search" to m)).searchMetadata) {
                        "folders in the mapping: \"$folder\": search can only be metadata, not \"$m\""
                    }
                    true
                } else {
                    false
                }
            require(tier != null || off || metadata) { "folders in the mapping: \"$folder\" sets nothing" }
            return FolderSettings(tier, off, metadata)
        }
    }
}
