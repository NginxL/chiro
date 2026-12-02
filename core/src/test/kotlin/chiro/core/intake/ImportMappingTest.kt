package chiro.core.intake

import chiro.core.init.StarterScheme
import chiro.core.init.VaultInitializer
import chiro.core.ocr.OcrCheck
import chiro.core.policy.Policies
import chiro.core.search.SearchIndex
import chiro.core.vault.FolderNote
import chiro.core.vault.VaultScanner
import java.nio.file.Path
import java.text.Normalizer
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `folders:` in an import mapping: settings for the vault folders that source folders become. */
class ImportMappingTest {
    private val temp: Path = createTempDirectory("chiro-mapping")
    private val source: Path = temp.resolve("old")

    @AfterTest
    fun cleanUp() {
        temp.toFile().deleteRecursively()
    }

    private fun mapping(yaml: String): ImportMapping =
        ImportMapping.load(temp.resolve("map.yaml").also { it.writeText(yaml) })

    private fun failure(yaml: String): String = assertFailsWith<IllegalArgumentException> { mapping(yaml) }.message!!

    @Test
    fun `folders are read with tier, ocr and search, and anything else is refused`() {
        val read =
            mapping(
                """
                folders:
                  "40 Health/": {tier: sealed}
                  "70 Education/75 Books": {ocr: off}
                  "80 Misc": {ocr: false, tier: ask}
                  "90 Library": {search: metadata, ocr: off}
                """.trimIndent(),
            )
        assertEquals(
            mapOf(
                "40 Health" to FolderSettings(tier = "sealed"),
                "70 Education/75 Books" to FolderSettings(ocrOff = true),
                "80 Misc" to FolderSettings(tier = "ask", ocrOff = true),
                "90 Library" to FolderSettings(ocrOff = true, searchMetadata = true),
            ),
            read.folders,
        )
        assertEquals("ocr: off, search: metadata", read.folders.getValue("90 Library").describe())
        assertContains(failure("folders:\n  \"40 Health\": {colour: red}\n"), "unknown \"colour\"")
        assertContains(failure("folders:\n  \"40 Health\": {ocr: on}\n"), "ocr can only be off")
        assertContains(failure("folders:\n  \"40 Health\": {search: full}\n"), "search can only be metadata")
        assertContains(failure("folders:\n  \"40 Health\": {tier: Sealed!}\n"), "is no tier id")
        assertContains(failure("folders:\n  \"40 Health\": sealed\n"), "needs settings")
        assertContains(failure("folders:\n  \"40 Health\": {}\n"), "sets nothing")
        assertContains(failure("folders:\n  - \"40 Health\"\n"), "map source folders to settings")
    }

    @Test
    fun `source folders become the vault folders the import puts their files in`() {
        for (dir in listOf(
            "40 Health/41 Insurance/41.01 Fund",
            "70 Education/75 Books/75.01 Textbooks",
            "70 Education/75 Books/Novels",
            "Archive/Broker",
            "Archive/Broker/2024",
        )) {
            source.resolve(dir).createDirectories()
        }
        val vault = temp.resolve("vault")
        VaultInitializer(StarterScheme.bundled("de")).initFrom(vault, source)
        val snapshot = VaultScanner(vault).scan()
        val folders = snapshot.folderNotes.keys
        val policies = Policies.of(snapshot)
        val mapping =
            mapping(
                """
                map:
                  "Archive/Broker": "70-79 Education/75 Books/75.01 Textbooks"
                folders:
                  "40 Health": {tier: sealed}
                  "70 Education/75 Books": {ocr: off}
                  "40 Health/41 Insurance/41.01 Fund": {ocr: off}
                  "Archive/Broker": {tier: ask}
                """.trimIndent(),
            )
        assertEquals(
            mapOf(
                "40-49 Health" to FolderSettings(tier = "sealed"),
                "70-79 Education/75 Books" to FolderSettings(ocrOff = true),
                "40-49 Health/41 Insurance/41.01 Fund" to FolderSettings(ocrOff = true),
                "70-79 Education/75 Books/75.01 Textbooks" to FolderSettings(tier = "ask"),
            ),
            mapping.folderSettings(source, folders, policies),
        )

        val wrong =
            assertFailsWith<IllegalArgumentException> {
                mapping(
                    """
                    map:
                      "Archive/Broker": "70-79 Education/75 Books/75.01 Textbooks"
                    folders:
                      "50 Home": {ocr: off}
                      "70 Education/75 Books/Novels": {ocr: off}
                      "Archive/Broker/2024": {ocr: off}
                      "40 Health": {tier: secret}
                    """.trimIndent(),
                ).folderSettings(source, folders, policies)
            }.message!!
        assertContains(wrong, "\"50 Home\" is not a folder in $source")
        // Its files go to the inbox, which has no settings of its own.
        assertContains(wrong, "\"70 Education/75 Books/Novels\" becomes no vault folder of its own")
        // Inside a mapped folder: its files go where the mapped folder's go.
        assertContains(wrong, "\"Archive/Broker/2024\" becomes no vault folder of its own")
        assertContains(wrong, "\"secret\" is not a tier of the vault")
    }

    @Test
    fun `settings go into a folder note, and an existing vault is checked for them`() {
        val vault = temp.resolve("vault")
        source.resolve("70 Education/75 Books").createDirectories()
        VaultInitializer(StarterScheme.bundled("de")).initFrom(vault, source)
        val folder = "70-79 Education/75 Books"
        val before = VaultScanner(vault).scan()
        val policies = Policies.of(before)
        val wanted = FolderSettings(tier = "sealed", ocrOff = true, searchMetadata = true)
        assertEquals(wanted, wanted.missing(folder, before.folderNotes, policies))

        wanted.writeTo(vault, folder)
        val after = VaultScanner(vault).scan()
        assertNull(wanted.missing(folder, after.folderNotes, policies))
        assertEquals(folder, OcrCheck.offBy("$folder/75.01 Anything", after.folderNotes))
        assertEquals(folder, SearchIndex.metadataOnlyBy("$folder/75.01 Anything", after.folderNotes))
        assertEquals("sealed", after.folderNotes.getValue(folder).tier)
        // The note keeps its heading, and doctor finds nothing wrong.
        assertContains(vault.resolve("$folder/75 Books.md").readText(), "# 75 Books")
        assertEquals(emptyList(), after.problems)
        // Set above it is set for it too; a stricter tier is as good.
        assertNull(
            FolderSettings(tier = "ask", ocrOff = true, searchMetadata = true)
                .missing("$folder/75.01 Anything", after.folderNotes, policies),
        )
        // Only what is missing is asked for.
        val ocrOnly = mapOf(folder to FolderNote(folder, mapOf("chiro" to 0, "ocr" to "off")))
        assertEquals(
            FolderSettings(searchMetadata = true),
            FolderSettings(ocrOff = true, searchMetadata = true).missing(folder, ocrOnly, policies),
        )
    }

    /**
     * A folder copied from a Mac can keep decomposed names: `ü` as `u` and a combining
     * diaeresis. The mapping is typed composed, or pasted decomposed from Finder; both meet in NFC.
     */
    @Test
    fun `the mapping and the source folders are compared in NFC`() {
        fun nfd(text: String) = Normalizer.normalize(text, Normalizer.Form.NFD)
        val composed =
            ImportMapping(
                map = mapOf("50 Zuhause/Gebühren" to "50-59 Zuhause/54 Rundfunkbeitrag/54.01 Beitragskonto"),
                skip = listOf("50 Zuhause/Gebühren alt"),
            )
        assertEquals(
            "50-59 Zuhause/54 Rundfunkbeitrag/54.01 Beitragskonto",
            composed.targetOf(nfd("50 Zuhause/Gebühren/2024")),
        )
        assertTrue(composed.skips(nfd("50 Zuhause/Gebühren alt/brief.pdf")))
        assertEquals(
            "50-59 Zuhause/54 Rundfunkbeitrag/54.01 Beitragskonto",
            composed.vaultFolderOf(
                nfd("50 Zuhause/Gebühren"),
                listOf("50-59 Zuhause/54 Rundfunkbeitrag/54.01 Beitragskonto"),
            ),
        )
        val pasted = mapping("map:\n  \"${nfd("50 Zuhause/Gebühren")}\": \"${nfd("50-59 Zuhause/55 Geräte")}\"\n")
        assertEquals(mapOf("50 Zuhause/Gebühren" to "50-59 Zuhause/55 Geräte"), pasted.map)
        assertEquals("50-59 Zuhause/55 Geräte", pasted.targetOf("50 Zuhause/Gebühren"))

        // On disk decomposed, in the mapping composed: the folder is found, and the vault folder
        // that init --from makes of it is named in NFC.
        source.resolve(nfd("70 Bildung/75 Bücher")).createDirectories()
        val vault = temp.resolve("vault")
        VaultInitializer(StarterScheme.bundled("de")).initFrom(vault, source)
        val snapshot = VaultScanner(vault).scan()
        assertTrue("70-79 Bildung/75 Bücher" in snapshot.folderNotes.keys, snapshot.folderNotes.keys.toString())
        assertEquals(
            mapOf("70-79 Bildung/75 Bücher" to FolderSettings(ocrOff = true)),
            mapping("folders:\n  \"70 Bildung/75 Bücher\": {ocr: off}\n")
                .folderSettings(source, snapshot.folderNotes.keys, Policies.of(snapshot)),
        )
    }
}
