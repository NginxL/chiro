package chiro.core.init

import chiro.core.backup.BackupExcludes
import chiro.core.clients.ClientAdmin
import chiro.core.clients.ClientRegistry
import chiro.core.mirror.Mirror
import chiro.core.mirror.MirrorRegistry
import chiro.core.mirror.MirrorsFile
import chiro.core.ocr.OcrCheck
import chiro.core.policy.Policies
import chiro.core.policy.TierResolver
import chiro.core.search.SearchIndex
import chiro.core.service.VaultService
import chiro.core.vault.SchemaCheck
import chiro.core.vault.VaultScanner
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VaultInitializerTest {
    private val parent: Path = createTempDirectory("chiro-init")

    @AfterTest
    fun cleanUp() {
        parent.toFile().deleteRecursively()
    }

    @Test
    fun `creates a vault doctor finds nothing wrong with, in both languages`() {
        for (lang in listOf("de", "en")) {
            val root = parent.resolve(lang)
            val result = VaultInitializer(StarterScheme.bundled(lang)).init(root)
            assertEquals(42, result.folders) // 9 areas + 33 categories, System included
            val snapshot = VaultScanner(root).scan()
            assertEquals(emptyList(), snapshot.problems, "$lang: ${snapshot.problems}")
            assertEquals(4, snapshot.systemFiles.size)
            assertTrue(
                root
                    .resolve(
                        ".chiro/CACHEDIR.TAG",
                    ).readText()
                    .startsWith("Signature: 8a477f597d28d172789f06886806bc55"),
            )

            val policies = Policies.load(root.resolve("00-09 System/01 Chiro/policies.yaml"))
            assertEquals(listOf("open", "redacted", "ask", "sealed"), policies.tiers.map { it.id })
            assertEquals(2, policies.rules.size)
            val resolver = TierResolver(policies, snapshot.folderNotes)
            assertEquals(emptyList(), resolver.problems(snapshot.documents))
        }
        assertTrue(parent.resolve("de/40-49 Gesundheit/41 Krankenversicherung").exists())
        assertTrue(parent.resolve("en/40-49 Health/41 Health insurance").exists())
        assertTrue(parent.resolve("en/50-59 Home/51 Housing").exists())
        assertTrue(parent.resolve("en/50-59 Home/54 Broadcasting fee").exists())
        assertTrue(parent.resolve("de/80-89 Freizeit/83 Hobbys & Vereine").exists())
        assertFalse(parent.resolve("de/30-39 Geschäft").exists())
    }

    /** An English vault got the German tax rule, which never fired there: each language its own tags. */
    @Test
    fun `the starter rules match tags in the vault's own language`() {
        val tags =
            listOf("de", "en").associateWith { lang ->
                val root = parent.resolve(lang)
                VaultInitializer(StarterScheme.bundled(lang)).init(root, areas = false)
                val text = root.resolve("00-09 System/01 Chiro/policies.yaml").readText()
                val policies = Policies.parse(text)
                assertEquals(listOf("payslip"), policies.rules[1].types, lang)
                policies.rules.first().tags to text
            }
        assertEquals(listOf("steuer/*"), tags.getValue("de").first)
        assertEquals(listOf("tax/*"), tags.getValue("en").first)
        assertContains(tags.getValue("de").second, "    match: { tags: [\"steuer/*\"] }\n")
        assertContains(
            tags.getValue("en").second,
            "  - name: \"Tax documents, 10 years\"\n    match: { tags: [\"tax/*\"] }\n",
        )

        // A match given for some languages only is refused for the others.
        val partial =
            "chiro: 0\nlanguages: [de, en]\nareas: []\nrules:\n" +
                "  - name: x\n    match: { de: { tags: [\"steuer/*\"] } }\n    tier: ask\n"
        assertEquals(
            listOf("steuer/*"),
            StarterScheme
                .parse(partial, "de")
                .rules
                .single()
                .match["tags"],
        )
        assertFailsWith<IllegalStateException> { StarterScheme.parse(partial, "en") }
    }

    /** The system files say what they are and who edits them, stay valid, and chiro's own edits keep that. */
    @Test
    fun `the system files are commented, valid, and keep their comments through chiro's own edits`() {
        val root = parent.resolve("files")
        VaultInitializer(StarterScheme.bundled("en")).init(root)
        val chiro = root.resolve("00-09 System/01 Chiro")
        val policies = chiro.resolve("policies.yaml").readText()

        // Every comment starts in one column; no pointers to documents the owner does not have.
        val commented = policies.lines().filter { " # " in it }
        assertEquals(12, commented.size, policies)
        assertEquals(setOf(30), commented.map { it.indexOf(" # ") + 1 }.toSet(), policies)
        assertFalse("ADR" in policies)
        // Every setting that is not a tier's own has its comment.
        for (key in listOf("default_tier", "ask_search_metadata", "ask_search", "retention_days", "reveals")) {
            assertTrue(policies.lines().any { it.trimStart().startsWith("$key:") && " # " in it }, key)
        }

        val schema = SchemaCheck()
        val yaml = Load(LoadSettings.builder().build())
        for ((file, kind) in listOf(
            "policies.yaml" to SchemaCheck.Schema.POLICIES,
            "clients.yaml" to SchemaCheck.Schema.CLIENTS,
            "mirrors.yaml" to SchemaCheck.Schema.MIRRORS,
        )) {
            assertEquals(emptyList(), schema.check(kind, yaml.loadFromString(chiro.resolve(file).readText())), file)
        }
        assertEquals(30, Policies.load(chiro.resolve("policies.yaml")).trashRetentionDays)

        val clients = chiro.resolve("clients.yaml").readText()
        val mirrors = chiro.resolve("mirrors.yaml").readText()
        val ignore = chiro.resolve("backup.ignore").readText()
        assertTrue(clients.startsWith("# AI clients and the cloud classifier."), clients)
        assertTrue(mirrors.startsWith("# Mirrors: folders chiro fills for a sync tool."), mirrors)
        assertEquals(
            "# What backups leave out, one pattern a line, in .gitignore syntax. " +
                "Example: 80-89 Leisure/83 Hobbies & clubs/**/*.mp4\n",
            ignore,
        )
        assertEquals(emptyList(), BackupExcludes.of(VaultScanner(root).scan()).patterns)

        // `chiro clients add` (ClientAdmin) and the Mirrors page (MirrorsFile) keep the first line.
        val service = VaultService(root).also { it.sync() }
        val created = ClientAdmin(service).add("Test agent")
        val afterAdd = chiro.resolve("clients.yaml").readText()
        assertEquals(clients.lines().first(), afterAdd.lines().first())
        assertEquals(listOf(created.client.id), ClientRegistry.parse(afterAdd).clients.map { it.id })

        val mirror = Mirror("laptop", "open", null, active = true, created = "2026-12-01T10:00:00Z")
        var edited = MirrorsFile.add(mirrors, mirror)
        edited =
            MirrorsFile.change(edited, "laptop", "redacted", listOf("10-19"), active = true, syncTool = "syncthing")
        edited = MirrorsFile.revoke(edited, "laptop", "2026-12-02T10:00:00Z")
        assertEquals(mirrors.lines().first(), edited.lines().first())
        assertEquals("redacted", MirrorRegistry.parse(edited).find("laptop")?.tierLimit)
    }

    /** A business's retention rules match its folders by number, in either language. */
    @Test
    fun `a vault with a business gets the retention of its records`() {
        val answers = mapOf("use" to listOf("private", "employee", "business"), "staff" to true)
        for (lang in listOf("de", "en")) {
            val root = parent.resolve("business-$lang")
            val result = VaultInitializer(StarterScheme.bundled(lang, answers)).init(root)
            assertEquals(52, result.folders, lang) // 10 areas + 42 categories
            val snapshot = VaultScanner(root).scan()
            assertEquals(emptyList(), snapshot.problems, lang)
            val file = root.resolve("00-09 System/01 Chiro/policies.yaml")
            val yaml = Load(LoadSettings.builder().build()).loadFromString(file.readText())
            assertEquals(emptyList(), SchemaCheck().check(SchemaCheck.Schema.POLICIES, yaml), lang)
            val policies = Policies.load(file)
            assertEquals(listOf(10, null, 9, 11, 7), policies.rules.map { it.holdYears }, lang)
            val staff = snapshot.folderNotes.keys.single { it.startsWith("30-39 ") && it.contains("/39 ") }
            assertEquals("sealed", snapshot.folderNotes.getValue(staff).tier, lang)
            val invoices = snapshot.folderNotes.keys.single { it.startsWith("30-39 ") && it.contains("/32 ") }
            assertTrue(
                policies.rules[2].paths.any {
                    chiro.core.policy
                        .Glob(it)
                        .matches("$invoices/32.01 2026/a.pdf")
                },
                lang,
            )
        }
        assertTrue(parent.resolve("business-de/30-39 Geschäft/32 Ausgangsrechnungen").exists())
        assertTrue(parent.resolve("business-en/30-39 Business/32 Sales invoices").exists())
    }

    @Test
    fun `refuses to touch a folder that is not empty`() {
        val root = parent.resolve("existing").also { it.toFile().mkdirs() }
        root.resolve("brief.pdf").writeText("x")
        assertFailsWith<IllegalArgumentException> { VaultInitializer(StarterScheme.bundled("de")).init(root) }
        assertFalse(VaultInitializer.isBlank(root))
        // A hidden file is a file too: only chiro's own cache and what the system writes by itself
        // (.DS_Store and the like) may be there.
        val hidden = parent.resolve("hidden").also { it.toFile().mkdirs() }
        hidden.resolve(".DS_Store").writeText("x")
        assertTrue(VaultInitializer.isBlank(hidden))
        hidden.resolve(".env").writeText("x")
        assertFalse(VaultInitializer.isBlank(hidden))
    }

    @Test
    fun `makes a vault in a folder that holds only the cache a server wrote before there was a vault`() {
        // A server watching an empty folder writes .chiro/ at once.
        val root = parent.resolve("watched").also { it.resolve(".chiro/index").createDirectories() }
        root.resolve(".chiro/state.json").writeText("{}")
        assertTrue(VaultInitializer.isBlank(root))
        assertTrue(VaultInitializer.isBlank(parent.resolve("missing")))
        VaultInitializer(StarterScheme.bundled("en")).init(root)
        assertTrue(VaultInitializer.isVault(root))
        assertFalse(VaultInitializer.isBlank(root))
        assertTrue(root.resolve(".chiro/state.json").exists())
    }

    @Test
    fun `makes only the System area when asked to`() {
        val root = parent.resolve("system")
        val result = VaultInitializer(StarterScheme.bundled("en")).init(root, areas = false)
        assertEquals(3, result.folders) // the area and its two categories
        val snapshot = VaultScanner(root).scan()
        assertEquals(emptyList(), snapshot.problems)
        assertTrue(VaultInitializer.isVault(root))
        assertEquals(listOf("00-09 System"), root.toFile().list()!!.filter { !it.startsWith(".") })
        assertTrue(root.resolve("00-09 System/02 Inbox").exists())
    }

    @Test
    fun `init from an existing tree takes its numbers and names, folders only`() {
        val old = parent.resolve("old")
        for (dir in listOf(
            "10 Finanzen/12 Bank/12.01 Consors",
            "10 Finanzen/11 Rechnungen/Voltwerk",
            "40 Gesundheit/41 Kasse",
            "Unsortiert",
        )) {
            old.resolve(dir).createDirectories()
        }
        old.resolve("10 Finanzen/12 Bank/12.01 Consors/auszug.pdf").writeText("x")
        val root = parent.resolve("from")
        VaultInitializer(StarterScheme.bundled("de")).initFrom(root, old)
        assertTrue(root.resolve("10-19 Finanzen/12 Bank/12.01 Consors").exists())
        assertTrue(root.resolve("40-49 Gesundheit/41 Kasse").exists())
        // Not Johnny.Decimal: map it when importing.
        assertFalse(root.resolve("10-19 Finanzen/11 Rechnungen/Voltwerk").exists())
        assertFalse(root.resolve("Unsortiert").exists())
        // Folders only, never files.
        assertFalse(root.resolve("10-19 Finanzen/12 Bank/12.01 Consors/auszug.pdf").exists())
        assertEquals(emptyList(), VaultScanner(root).scan().problems)
    }

    /**
     * A source folder note's `ocr: off` and `search: metadata` reach the new
     * vault, so the import and search honour them.
     */
    @Test
    fun `init from an existing tree passes ocr off and search metadata on from the source's folder notes`() {
        val old = parent.resolve("old")
        old.resolve("70 Bildung/73 Lesestoff/73.01 Fachbuecher").createDirectories()
        old.resolve("70 Bildung/71 Zeugnisse").createDirectories()
        old.resolve("70 Bildung/73 Lesestoff/73 Lesestoff.md").writeText("---\nocr: off\n---\n# Lesestoff\n")
        old.resolve("70 Bildung/73 Lesestoff/73.01 Fachbuecher/73.01 Fachbuecher.md").writeText(
            "---\nsearch: metadata\n---\n# Fachbücher\n",
        )
        val root = parent.resolve("from")
        VaultInitializer(StarterScheme.bundled("de")).initFrom(root, old)

        val snapshot = VaultScanner(root).scan()
        val notes = snapshot.folderNotes
        assertTrue(notes.getValue("70-79 Bildung/73 Lesestoff").ocrOff)
        assertFalse(notes.getValue("70-79 Bildung/73 Lesestoff/73.01 Fachbuecher").ocrOff)
        assertFalse(notes.getValue("70-79 Bildung/71 Zeugnisse").ocrOff)
        assertEquals(
            "70-79 Bildung/73 Lesestoff",
            OcrCheck.offBy("70-79 Bildung/73 Lesestoff/73.01 Fachbuecher", notes),
        )
        assertNull(OcrCheck.offBy("70-79 Bildung/71 Zeugnisse", notes))
        assertTrue(notes.getValue("70-79 Bildung/73 Lesestoff/73.01 Fachbuecher").searchMetadata)
        assertFalse(notes.getValue("70-79 Bildung/73 Lesestoff").searchMetadata)
        assertEquals(
            "70-79 Bildung/73 Lesestoff/73.01 Fachbuecher",
            SearchIndex.metadataOnlyBy("70-79 Bildung/73 Lesestoff/73.01 Fachbuecher", notes),
        )
        assertEquals(emptyList(), snapshot.problems)
    }
}
