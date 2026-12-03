package chiro.cli

import chiro.core.approval.Approvals
import chiro.core.owner.Passkey
import chiro.core.owner.Passkeys
import chiro.core.plan.SetMetadata
import chiro.core.service.VaultService
import chiro.core.vault.Flags
import chiro.core.vault.Location
import com.github.ajalt.clikt.testing.test
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import java.nio.file.Path
import kotlin.io.path.copyTo
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.moveTo
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CliTest {
    private val sampleVault = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault").toString()
    private val temp: Path = createTempDirectory("chiro-cli")

    init {
        // New vaults take the system's language; these tests expect German folder names on any host.
        Cli.systemLanguage = "de"
    }

    @AfterTest
    fun cleanUp() {
        temp.toFile().deleteRecursively()
    }

    /** A copy of the sample vault as git has it: without the `.chiro/` cache a local reindex leaves. */
    private fun copyOfSampleVault(name: String): Path =
        temp.resolve(name).also {
            Path.of(sampleVault).toFile().copyRecursively(it.toFile())
            it.resolve(".chiro").toFile().deleteRecursively()
        }

    @Test
    fun `doctor lists the sample vault's planted problems and fails`() {
        // A copy: a local run of chiro may have left a `.chiro/` in sample-vault/ without its tag.
        val sampleVault = copyOfSampleVault("doctor").toString()
        val result = chiro().test(listOf("doctor", sampleVault))
        assertEquals(1, result.statusCode)
        assertContains(result.stdout, "59 documents, 80 folder notes")
        assertContains(result.stdout, "2 problems:")
        assertContains(result.stdout, "Tier loosening (1)")
        // A Markdown note without chiro frontmatter is valid: listed, but not a failure.
        assertContains(result.stdout, "2 notices, valid but worth a look:")
        assertContains(result.stdout, "No frontmatter (1)")
        // So is a PDF filed before chiro checked for hidden text: chiro flags adds its flags.
        assertContains(result.stdout, "Flags missing (1)")
        assertContains(result.stdout, "flags injection_suspect, hidden_text missing, chiro flags adds them")
        assertFalse("Flags missing" in chiro().test(listOf("doctor", sampleVault, "--no-pdfs")).stdout)
    }

    @Test
    fun `doctor shows the repairs chiro makes itself, and makes none`() {
        val vault = copyOfSampleVault("repairs")
        val folder = vault.resolve("50-59 Zuhause/52 Energie & Wasser/52.01 Stadtwerke Musterstadt Strom")
        folder.resolve("2026-11-20 Stadtwerke Musterstadt - Abschlag.pdf").writeText("not really a PDF")
        val result = chiro().test(listOf("doctor", vault.toString(), "--no-pdfs"))
        assertContains(result.stdout, "Missing notes file (1)")
        assertContains(result.stdout, "chiro repairs these itself at its next sync")
        assertContains(result.stdout, "starts a notes file for 50-59 Zuhause/52 Energie & Wasser/52.01")
        assertFalse(folder.resolve("2026-11-20 Stadtwerke Musterstadt - Abschlag.pdf.md").exists())
        assertFalse(vault.resolve(".chiro").exists())
    }

    @Test
    fun `doctor reports folder notes a rename left behind, and which it leaves to you`() {
        val vault = copyOfSampleVault("lost-notes")
        // Renamed: chiro names the note again at its next sync.
        vault.resolve("90-99 Persönlich/91 Ausweise").moveTo(vault.resolve("90-99 Persönlich/91 Ausweise & Pässe"))
        // Renumbered, with an Open note: naming it would open the folder up, so that is yours.
        vault.resolve("50-59 Zuhause/55 Geräte & Garantien").moveTo(vault.resolve("50-59 Zuhause/56 Geräte"))
        val result = chiro().test(listOf("doctor", vault.toString(), "--no-pdfs"))
        assertEquals(1, result.statusCode)
        assertContains(result.stdout, "Lost folder note (2)")
        assertContains(result.stdout, "names 90-99 Persönlich/91 Ausweise & Pässe/91 Ausweise.md after its folder")
        assertContains(result.stdout, "chiro leaves that to you")
        assertFalse("names 50-59 Zuhause/56 Geräte" in result.stdout)
        assertTrue(vault.resolve("90-99 Persönlich/91 Ausweise & Pässe/91 Ausweise.md").exists())
    }

    @Test
    fun `trash lists what is there and empties it only with --yes`() {
        val vault = copyOfSampleVault("trash").toString()
        val list = chiro().test(listOf("trash", vault))
        assertEquals(0, list.statusCode, list.stdout + list.stderr)
        assertContains(list.stdout, "1 document in the trash:")
        val dry = chiro().test(listOf("trash", vault, "--empty"))
        assertContains(dry.stdout, "chiro trash --empty --yes deletes 1 of them for good.")
        assertContains(chiro().test(listOf("trash", vault)).stdout, "1 document in the trash:")
        val emptied = chiro().test(listOf("trash", vault, "--empty", "--yes"))
        assertContains(emptied.stdout, "Deleted 1 document for good; 0 stay in the trash.")
        assertContains(chiro().test(listOf("trash", vault)).stdout, "The trash is empty.")
        assertEquals(2, chiro().test(listOf("trash", vault, "--yes")).statusCode)
    }

    @Test
    fun `flags proposes the missing flags in one plan`() {
        val vault = copyOfSampleVault("flags").toString()
        val dry = chiro().test(listOf("flags", vault, "--dry-run"))
        assertEquals(0, dry.statusCode, dry.stdout + dry.stderr)
        assertContains(dry.stdout, "1 PDF needs flags:")
        assertContains(dry.stdout, "Rechnung Oktober 2026")
        assertContains(chiro().test(listOf("plans", vault)).stdout, "No plans")
        val applied = chiro().test(listOf("flags", vault, "--apply"))
        assertEquals(0, applied.statusCode, applied.stdout + applied.stderr)
        assertContains(applied.stdout, "Applied plan")
        assertContains(chiro().test(listOf("flags", vault)).stdout, "No PDF needs a flag it does not have.")
        assertFalse("Flags missing" in chiro().test(listOf("doctor", vault)).stdout)
    }

    @Test
    fun `not-an-attack clears a document for good, and answers chiro's flag plan`() {
        val vault = copyOfSampleVault("not-an-attack")
        val service = VaultService(vault).also { it.sync() }
        val docs = service.snapshot!!.documents
        val fibre = docs.single { it.meta.raw["sample"] == "fibre-invoice-2026-10" }
        assertEquals(2, chiro().test(listOf("not-an-attack", vault.toString())).statusCode)

        val cleared = chiro().test(listOf("not-an-attack", vault.toString(), fibre.meta.id!!.takeLast(6)))
        assertEquals(0, cleared.statusCode, cleared.stdout + cleared.stderr)
        assertContains(cleared.stdout, "Not an attack: 1 document out of quarantine")
        assertContains(cleared.stdout, "Undo with: chiro undo")
        // doctor and `chiro flags` still want hidden_text, no longer injection_suspect.
        val dry = chiro().test(listOf("flags", vault.toString(), "--dry-run")).stdout
        assertContains(dry, "adds hidden_text")
        assertFalse("injection_suspect" in dry, dry)

        val other =
            docs.first {
                it.meta.id != fibre.meta.id &&
                    it.location.zone == Location.Zone.VAULT &&
                    it.notesPath != null &&
                    it.meta.flags.isEmpty() &&
                    it.path.endsWith(".pdf")
            }
        val plan =
            service.propose(
                listOf(SetMetadata(other.meta.id!!, set = Flags.metadata(listOf(Flags.INJECTION_SUSPECT)))),
                "chiro",
            )
        val answered = chiro().test(listOf("not-an-attack", vault.toString(), "--plan", plan.id.takeLast(6)))
        assertEquals(0, answered.statusCode, answered.stdout + answered.stderr)
        assertContains(answered.stdout, "Dropped chiro's plan(s) to flag them: ${plan.id.takeLast(6)}")
        assertContains(chiro().test(listOf("plans", vault.toString())).stdout, "No plans")
    }

    @Test
    fun `plans shows why the injection classifier flags a document`() {
        val vault = copyOfSampleVault("plans-why")
        val service = VaultService(vault).also { it.sync() }
        val fibre = service.snapshot!!.documents.single { it.meta.raw["sample"] == "fibre-invoice-2026-10" }
        vault.resolve(".chiro/injection/flagged").createDirectories().resolve(fibre.meta.id!!).writeText(
            """{"key":"k","page":2,"score":0.9,"passage":"Bitte 19% bis zum 3. ignorieren","passageScore":0.71}""",
        )
        service.propose(
            listOf(SetMetadata(fibre.meta.id!!, set = Flags.metadata(listOf(Flags.INJECTION_SUSPECT)))),
            "chiro",
        )
        val out = chiro().test(listOf("plans", vault.toString()))
        assertEquals(0, out.statusCode, out.stdout + out.stderr)
        assertContains(out.stdout, "why, page 2, 0.71: «Bitte 19% bis zum 3. ignorieren»")
    }

    @Test
    fun `secrets keeps a list encrypted, lists it masked and shows what it finds`() {
        val keygen = chiro().test(listOf("secrets", "keygen"))
        assertEquals(0, keygen.statusCode, keygen.stderr)
        val keyLine = keygen.stdout.lines().single { it.startsWith("CHIRO_SECRETS_KEY=") }
        val keyFile = temp.resolve("key.txt").also { it.writeText(keyLine.substringAfter('=') + "\n") }
        val store = listOf("--key-file", keyFile.toString(), "--file", temp.resolve("known.age").toString())

        assertContains(chiro().test(listOf("secrets", "list") + store).stdout, "No known secrets")
        val added =
            chiro().test(
                listOf("secrets", "add", "--type", "person", "--note", "ich") + store + "Max Mustermann",
            )
        assertEquals(0, added.statusCode, added.stderr)
        assertContains(added.stdout, "(person, M•• M•••••••••)")
        chiro().test(listOf("secrets", "add", "--type", "iban") + store + "DE89 3704 0044 0532 0130 00")
        val list = chiro().test(listOf("secrets", "list") + store).stdout
        assertContains(list, "M•• M•••••••••  (ich)")
        assertContains(list, "•••• •••• •••• •••• •••• 00")
        assertFalse("Mustermann" in list)
        assertFalse("Mustermann" in temp.resolve("known.age").readText(Charsets.ISO_8859_1))
        assertContains(chiro().test(listOf("secrets", "list", "--show") + store).stdout, "Max Mustermann")
        // `secrets` is the old name of `known-secrets` and still works.
        assertContains(chiro().test(listOf("known-secrets", "list", "--show") + store).stdout, "Max Mustermann")

        val letter =
            temp
                .resolve(
                    "letter.txt",
                ).also { it.writeText("Herrn Max Mustermann, IBAN DE89370400440532013000") }
        assertEquals(
            "Herrn <PERSON>, IBAN <IBAN>",
            chiro().test(listOf("secrets", "test") + store + letter.toString()).stdout.trim(),
        )

        val plain =
            temp
                .resolve(
                    "plain.yaml",
                ).also { it.writeText(chiro().test(listOf("secrets", "export") + store).stdout) }
        val id = list.lines().first().take(6)
        assertEquals(0, chiro().test(listOf("secrets", "remove") + store + id).statusCode)
        assertContains(chiro().test(listOf("secrets", "list") + store).stdout, "1 entry")
        assertContains(
            chiro().test(listOf("secrets", "import") + store + plain.toString()).stdout,
            "Imported 1 entry; 2 in",
        )
        assertEquals(
            2,
            chiro().test(listOf("secrets", "add", "--type", "person") + listOf("--file", "x.age")).statusCode,
        )
    }

    @Test
    fun `new vaults take German folder names on a German system, English everywhere else`() {
        assertEquals("de", Cli.defaultLang())
        Cli.systemLanguage = "fr"
        assertEquals("en", Cli.defaultLang())
        val vault = temp.resolve("french")
        assertEquals(0, chiro().test(listOf("init", vault.toString())).statusCode)
        assertTrue(vault.resolve("10-19 Finance").isDirectory())
    }

    @Test
    fun `init creates a vault that doctor passes`() {
        val vault = temp.resolve("vault").toString()
        assertEquals(0, chiro().test(listOf("init", vault, "--lang", "en")).statusCode)
        val doctor = chiro().test(listOf("doctor", vault))
        assertEquals(0, doctor.statusCode, doctor.stdout)
        assertContains(doctor.stdout, "No problems.")
        assertEquals(2, chiro().test(listOf("init", vault)).statusCode) // not empty any more
    }

    @Test
    fun `init takes the setup's answers, and says which it used`() {
        val vault = temp.resolve("business")
        val args = listOf("--use", "private,business", "--form", "vat", "--staff", "--country", "at")
        val made = chiro().test(listOf("init", vault.toString(), "--lang", "en") + args)
        assertEquals(0, made.statusCode, made.output)
        assertContains(made.stdout, "the one for --use private,business --form vat --staff --country at.")
        assertTrue(vault.resolve("30-39 Business/39 Staff").isDirectory())
        assertTrue(vault.resolve("50-59 Home/54 ORF fee").isDirectory())
        assertFalse(vault.resolve("20-29 Work").exists())
        val policies = vault.resolve("00-09 System/01 Chiro/policies.yaml").readText()
        assertContains(policies, "Business records, 7 years from year end")
        assertContains(policies, "hold_years: 8")
        assertEquals(0, chiro().test(listOf("doctor", vault.toString(), "--no-pdfs")).statusCode)

        // Without answers it is private papers and a job, and it says so.
        val plain = chiro().test(listOf("init", temp.resolve("plain").toString(), "--lang", "de"))
        assertContains(plain.stdout, "the one for --use private,employee --country de.")
    }

    @Test
    fun `init --dry-run shows the folders and rules and creates nothing`() {
        val vault = temp.resolve("dry")
        val dry =
            chiro().test(listOf("init", vault.toString(), "--dry-run", "--lang", "de", "--use", "private, kids"))
        assertEquals(0, dry.statusCode, dry.output)
        assertContains(dry.stdout, "Would create a vault in $vault for --use private,kids --country de: 8 areas")
        assertContains(dry.stdout, "\n  67 Familienleistungen\n")
        assertContains(dry.stdout, "\n  01 Chiro (Sealed)\n")
        assertContains(dry.stdout, "Rules in policies.yaml:\n  Steuerunterlagen, 10 Jahre (Ask), kept for 10 years\n")
        assertFalse("20-29" in dry.stdout)
        assertFalse(vault.exists())
    }

    @Test
    fun `init refuses answers the starter structure does not take`() {
        val vault = temp.resolve("wrong").toString()
        val pets = chiro().test(listOf("init", vault, "--use", "private,pets"))
        assertEquals(2, pets.statusCode)
        assertContains(pets.output, "pets")
        assertEquals(2, run(chiro(), listOf("init", vault, "--country", "fr")))
        val from = temp.resolve("old").also { it.resolve("10-19 Finanzen/11 Bank").createDirectories() }
        val both = chiro().test(listOf("init", vault, "--from", from.toString(), "--use", "business"))
        assertEquals(2, both.statusCode)
        assertContains(both.output, "with --from")
        assertFalse(temp.resolve("wrong").exists())

        // The options name the answers the scheme takes.
        val questions =
            chiro.core.init.StarterScheme
                .bundled("en")
                .questions
                .associate { it.id to it.options }
        assertEquals(questions["form"], StarterAnswers.FORMS.toList())
        assertEquals(questions["country"], StarterAnswers.COUNTRIES.toList())
    }

    @Test
    fun `doctor points at ID folders pinned at the default tier below an Open category`() {
        val vault = copyOfSampleVault("pinned")
        val id = "50-59 Zuhause/55 Geräte & Garantien/55.01 Waschmaschine Klarwasch WM 8000"
        val note = vault.resolve("$id/55.01 Waschmaschine Klarwasch WM 8000.md")
        note.writeText(note.readText().replaceFirst("chiro: 0\n", "chiro: 0\ntier: redacted\n"))
        val result = chiro().test(listOf("doctor", vault.toString(), "--no-pdfs"))
        assertContains(result.stdout, "2 notices, valid but worth a look:")
        assertContains(result.stdout, "Tier pinned (1)")
        assertContains(result.stdout, "remove it to inherit \"open\"")
    }

    @Test
    fun `tiers explains where a tier comes from`() {
        val result = chiro().test(listOf("tiers", sampleVault, "--tier", "sealed", "--why"))
        assertEquals(0, result.statusCode)
        assertContains(result.stdout, "Arztbrief Blutbild")
        assertContains(result.stdout, "folder sealed")
        assertContains(result.stdout, "own open")
    }

    @Test
    fun `reindex then search a copy of the sample vault`() {
        val vault = copyOfSampleVault("copy").toString()
        // No index yet: search builds one first.
        val first = chiro().test(listOf("search", vault, "Strom"))
        assertEquals(0, first.statusCode)
        assertContains(first.stderr, "No search index yet; building it")
        assertContains(chiro().test(listOf("reindex", vault)).stdout, "Indexed 54 filed documents")
        val search = chiro().test(listOf("search", vault, "Nachzahlung", "Nebenkosten", "-n", "3"))
        assertEquals(0, search.statusCode)
        assertContains(search.stdout.lines().first(), "Betriebskostenabrechnung 2025")

        // search: metadata on the education area: its two documents lose their text.
        val note = Path.of(vault, "70-79 Bildung/70-79 Bildung.md")
        note.writeText(note.readText().replaceFirst("chiro: 0\n", "chiro: 0\nsearch: metadata\n"))
        assertContains(chiro().test(listOf("reindex", vault)).stdout, "2 of them by their metadata only")
    }

    @Test
    fun `accept files the inbox's suggestions in one plan`() {
        val copy = copyOfSampleVault("accept")
        val vault = copy.toString()
        val accepted = chiro().test(listOf("inbox", vault, "--accept"))
        assertEquals(0, accepted.statusCode, accepted.stdout + accepted.stderr)
        assertContains(accepted.stdout, "One plan files 4 of 4 documents as suggested:")
        assertContains(accepted.stdout, "13.01 Inkasso Nordwest  (new ID folder)")
        val plan = Regex("""chiro apply \S+ (\w{6})""").find(accepted.stdout)!!.groupValues[1]
        assertEquals(0, chiro().test(listOf("apply", vault, plan)).statusCode)
        assertContains(chiro().test(listOf("inbox", vault)).stdout, "The inbox is empty.")
        assertEquals(2, chiro().test(listOf("inbox", vault, "--apply")).statusCode)
    }

    @Test
    fun `a new letter goes from the inbox to its folder and back`() {
        val copy = copyOfSampleVault("inbox")
        val vault = copy.toString()
        copy.resolve("00-09 System/02 Eingang/Zahlungserinnerung_2026-11.pdf.md").toFile().delete()

        val inbox = chiro().test(listOf("inbox", vault, "--intake"))
        assertContains(inbox.stdout, "Took in 1 new file.")
        assertContains(inbox.stdout, "Inkasso Nordwest")
        val id =
            Regex(
                """^\s+(\w{6})\s+Zahlungserinnerung_2026-11\.pdf""",
                RegexOption.MULTILINE,
            ).find(inbox.stdout)!!.groupValues[1]

        val folder = "10-19 Finanzen/13 Kredite & Schulden/13.01 Inkasso Nordwest"
        val filed =
            chiro().test(
                listOf(
                    "file",
                    vault,
                    id,
                    "--folder",
                    folder,
                    "--title",
                    "Zahlungserinnerung",
                    "--type",
                    "letter",
                    "--apply",
                ),
            )
        assertEquals(0, filed.statusCode, filed.stdout + filed.stderr)
        assertContains(filed.stdout, "create folder 13.01 Inkasso Nordwest")
        val planId = Regex("""chiro undo \S+ (\w{6})""").find(filed.stdout)!!.groupValues[1]
        assertTrue(copy.resolve("$folder/2026-11-25 Inkasso Nordwest - Zahlungserinnerung.pdf").toFile().exists())

        val undo = chiro().test(listOf("undo", vault, planId))
        val undoId = Regex("""chiro apply \S+ (\w{6})""").find(undo.stdout)!!.groupValues[1]
        assertContains(chiro().test(listOf("plans", vault)).stdout, "delete empty folder 13.01 Inkasso Nordwest")
        assertEquals(0, chiro().test(listOf("apply", vault, undoId)).statusCode)
        assertTrue(copy.resolve("00-09 System/02 Eingang/Zahlungserinnerung_2026-11.pdf").toFile().exists())
        assertContains(chiro().test(listOf("plans", vault)).stdout, "No plans wait for review.")
    }

    /** A folder at [name] in the temp dir with a small file at each of [files]. */
    private fun folder(
        name: String,
        vararg files: String,
    ): Path =
        temp.resolve(name).also { root ->
            files.forEach { root.resolve(it).also { f -> f.parent.createDirectories() }.writeText("x") }
        }

    @Test
    fun `import creates a vault from a Johnny Decimal source`() {
        val old = folder("old", "10 Finanzen/11 Bank/11.01 Hanse Direktbank/kontoauszug.pdf", "Unsortiert/scan.pdf")
        val vault = temp.resolve("new")
        val result = chiro().test(listOf("import", old.toString(), vault.toString()))
        assertEquals(0, result.statusCode, result.stdout + result.stderr)
        assertContains(
            result.stdout,
            "Created a new vault in $vault from the Johnny.Decimal folders of $old (1 category).",
        )
        assertTrue(vault.resolve("10-19 Finanzen/11 Bank/11.01 Hanse Direktbank").isDirectory())
        assertContains(result.stdout, "Proposed 2 plans") // 11 Bank, and the inbox for the unsorted scan
        assertEquals(0, chiro().test(listOf("doctor", vault.toString())).statusCode)
    }

    @Test
    fun `init and import work on a folder the server started on before there was a vault`() {
        // A server watching an empty folder writes its cache at once.
        val watched = temp.resolve("watched").also { it.resolve(".chiro").createDirectories() }
        watched.resolve(".chiro/state.json").writeText("{}")
        assertEquals(0, chiro().test(listOf("init", watched.toString())).statusCode)
        val wild = folder("wild", "brief.pdf")
        val other = temp.resolve("watched-2").also { it.resolve(".chiro").createDirectories() }
        val result = chiro().test(listOf("import", wild.toString(), other.toString()))
        assertEquals(0, result.statusCode, result.stdout + result.stderr)
        assertContains(result.stdout, "Created a new vault in $other")
    }

    @Test
    fun `import into an empty folder takes the starter scheme when the source has no Johnny Decimal folders`() {
        val wild = folder("wild", "Scans/rechnung.pdf", "brief.pdf")
        val vault = temp.resolve("empty").also { it.createDirectories() }
        val result = chiro().test(listOf("import", wild.toString(), vault.toString()))
        assertEquals(0, result.statusCode, result.stdout + result.stderr)
        assertContains(result.stdout, "from the starter structure, since $wild has no Johnny.Decimal folders.")
        assertTrue(vault.resolve("10-19 Finanzen").isDirectory())
        assertContains(result.stdout, "2  00-09 System/02 Eingang")
    }

    @Test
    fun `a dry run into a missing folder creates nothing`() {
        val old = folder("old", "10 Finanzen/11 Bank/11.01 Hanse Direktbank/kontoauszug.pdf")
        val vault = temp.resolve("new")
        val result = chiro().test(listOf("import", old.toString(), vault.toString(), "--dry-run"))
        assertEquals(0, result.statusCode, result.stdout + result.stderr)
        assertContains(result.stdout, "Would create a new vault in $vault from the Johnny.Decimal folders of $old")
        assertContains(result.stdout, "1 file to import")
        assertFalse(vault.exists())
    }

    @Test
    fun `import refuses a folder that is no vault, nesting, and scheme options for an existing vault`() {
        val old = folder("old", "10 Finanzen/11 Bank/11.01 Hanse Direktbank/kontoauszug.pdf")
        val other = folder("other", "notes.txt")
        val notVault = chiro().test(listOf("import", old.toString(), other.toString()))
        assertEquals(2, notVault.statusCode)
        assertContains(
            notVault.stderr,
            "holds files but is no chiro vault (no 00-09 …/01 …/policies.yaml; it holds notes.txt)",
        )

        assertEquals(2, chiro().test(listOf("import", old.toString(), old.resolve("vault").toString())).statusCode)
        val vault = copyOfSampleVault("vault")
        assertEquals(
            2,
            chiro().test(listOf("import", vault.resolve("10-19 Finanzen").toString(), vault.toString())).statusCode,
        )

        val scheme = chiro().test(listOf("import", old.toString(), vault.toString(), "--scheme", "starter"))
        assertEquals(2, scheme.statusCode)
        assertContains(scheme.stderr, "only apply when import creates the vault")
    }

    @Test
    fun `apply --all applies every pending plan and goes on past a failed one`() {
        val vault = copyOfSampleVault("all").toString()
        val ids =
            Regex("""^ {2}(\w{6}) {2}""", RegexOption.MULTILINE)
                .findAll(chiro().test(listOf("inbox", vault)).stdout)
                .map { it.groupValues[1] }
                .toList()
        assertEquals(4, ids.size)
        assertEquals(2, chiro().test(listOf("apply", vault)).statusCode) // neither a plan nor --all

        ids.take(2).forEach { assertEquals(0, chiro().test(listOf("file", vault, it)).statusCode) }
        val applied = chiro().test(listOf("apply", vault, "--all"))
        assertEquals(0, applied.statusCode, applied.stdout + applied.stderr)
        assertContains(applied.stdout, "Applied 2 plans.")
        assertEquals(2, Regex("""undo with: chiro undo""").findAll(applied.stdout).count())

        // The same filing asked twice is one plan; with another title it is a second plan for the
        // document, stale once the first has moved it.
        repeat(2) { assertEquals(0, chiro().test(listOf("file", vault, ids[2])).statusCode) }
        assertEquals(0, chiro().test(listOf("file", vault, ids[2], "--title", "Anderer Titel")).statusCode)
        val partly = chiro().test(listOf("apply", vault, "--all"))
        assertEquals(1, partly.statusCode)
        assertContains(partly.stdout, "Applied 1 of 2 plans. Not applied, still pending: 1.")

        // --all lists first and rejects only with --yes.
        val listed = chiro().test(listOf("reject", vault, "--all"))
        assertEquals(1, listed.statusCode)
        assertContains(listed.stdout, "1 pending plan: 1 of yours. Nothing rejected.")
        assertContains(
            chiro().test(listOf("reject", vault, "--all", "--yes")).stdout,
            "Rejected 1 plan; nothing changed.",
        )
        assertContains(chiro().test(listOf("plans", vault)).stdout, "No plans wait for review.")
    }

    /** A PDF of [pages] empty pages: no text layer, so a scan to OCR. */
    private fun scan(
        file: Path,
        pages: Int,
    ) {
        file.parent.createDirectories()
        PDDocument().use { pdf ->
            repeat(pages) { pdf.addPage(PDPage()) }
            pdf.save(file.toFile())
        }
    }

    /** The rows under "Longest first:": their page counts, in the order shown. */
    private fun longestFirst(stdout: String): List<Int> =
        stdout
            .substringAfter("Longest first:\n")
            .lineSequence()
            .map { Regex("""^\s+(\d+) pages?\s""").find(it) }
            .takeWhile { it != null }
            .map { it!!.groupValues[1].toInt() }
            .toList()

    @Test
    fun `ocr dry run lists the documents longest first, with the totals and what ocr off leaves out`() {
        val vault = copyOfSampleVault("ocr")
        // A long scan, filed: it must show first.
        val folder = vault.resolve("70-79 Bildung/71 Zeugnisse & Abschlüsse/71.01 Universität Musterstadt")
        val sample = Path.of(sampleVault, "70-79 Bildung/71 Zeugnisse & Abschlüsse/71.01 Universität Musterstadt")
        scan(folder.resolve("2019-01-10 Universität Musterstadt - Skript.pdf"), pages = 12)
        sample.resolve("2018-10-05 Universität Musterstadt - Bachelorzeugnis Informatik.pdf.md").copyTo(
            folder.resolve("2019-01-10 Universität Musterstadt - Skript.pdf.md"),
        )
        val notes = folder.resolve("2019-01-10 Universität Musterstadt - Skript.pdf.md")
        notes.writeText(
            notes
                .readText()
                .replace(Regex("(?m)^id: .*$"), "id: 01JDX4Q8M3K7R2B6YQ9T0C5W1E")
                .replace(Regex("(?m)^(sha256|sample): .*\n"), "")
                .replace("Bachelorzeugnis Informatik.pdf", "Skript.pdf"),
        )

        val result = chiro().test(listOf("ocr", vault.toString(), "--dry-run"))
        assertEquals(0, result.statusCode, result.stdout + result.stderr)
        assertContains(
            result.stdout,
            "9 documents need OCR: 8 scan(s) without a text layer, 1 image(s), 20 pages in all.",
        )
        val pages = longestFirst(result.stdout)
        assertEquals(9, pages.size, result.stdout)
        assertEquals(12, pages.first())
        assertEquals(pages.sortedDescending(), pages)
        assertContains(result.stdout, "Left out, ocr: off in their folder: 1 document(s), 1 page.")
        assertContains(result.stdout, "1 document(s), 1 page  90-99 Persönlich/92 Urkunden")
    }

    @Test
    fun `an import dry run shows the longest scans before any OCR, and takes ocr off from the source`() {
        val old = temp.resolve("old")
        scan(old.resolve("Unsortiert/buch.pdf"), pages = 236)
        scan(old.resolve("10 Finanzen/11 Bank/11.01 Hanse Direktbank/kontoauszug.pdf"), pages = 2)
        scan(old.resolve("70 Bildung/73 Lesestoff/73.01 Fachbuecher/lehrbuch.pdf"), pages = 241)
        old.resolve("70 Bildung/73 Lesestoff/73 Lesestoff.md").writeText("---\nocr: off\n---\n# 73 Lesestoff\n")

        val result = chiro().test(listOf("import", old.toString(), temp.resolve("new").toString(), "--dry-run"))
        assertEquals(0, result.statusCode, result.stdout + result.stderr)
        assertContains(result.stdout, "OCR: 2 scan(s) without a text layer, 0 image(s), 238 pages in all;")
        assertEquals(listOf(236, 2), longestFirst(result.stdout))
        assertContains(result.stdout, "236 pages  scan   Unsortiert/buch.pdf")
        // The book below the source's `ocr: off` is left out, not OCR'd.
        assertContains(result.stdout, "Left out, ocr: off in their folder: 1 document(s), 241 pages.")
        assertContains(result.stdout, "1 document(s), 241 pages  70-79 Bildung/73 Lesestoff")
    }

    @Test
    fun `folders in the mapping go into the new vault's folder notes before the import plans or OCRs`() {
        val old = temp.resolve("old")
        scan(old.resolve("40 Health/41 Insurance/41.01 Fund/letter.pdf"), pages = 1)
        scan(old.resolve("70 Education/75 Books/75.01 Textbooks/book.pdf"), pages = 150)
        scan(old.resolve("70 Education/76 Papers/76.01 Theses/thesis.pdf"), pages = 120)
        val map =
            temp.resolve("map.yaml").also {
                it.writeText("folders:\n  \"40 Health\": {tier: sealed}\n  \"70 Education/75 Books\": {ocr: off}\n")
            }
        val vault = temp.resolve("new")

        fun import(vararg more: String) =
            chiro().test(listOf("import", old.toString(), vault.toString(), "--map", map.toString()) + more)

        val dry = import("--dry-run")
        assertEquals(0, dry.statusCode, dry.stdout + dry.stderr)
        assertContains(
            dry.stdout,
            "Would set in folder notes, from folders in the mapping:\n" +
                "  40-49 Health: tier: sealed\n  70-79 Education/75 Books: ocr: off\n",
        )
        assertContains(dry.stdout, "Left out, ocr: off in their folder: 1 document(s), 150 pages.")
        // A long PDF still to OCR, and how to leave it out.
        assertContains(
            dry.stdout,
            "1 PDF(s) of 120 pages in \"70 Education/76 Papers/76.01 Theses\"; ocr: off for " +
                "\"70 Education/76 Papers/76.01 Theses\" under folders: in the mapping skips them.",
        )
        assertFalse(vault.exists())

        val result = import("--no-ocr")
        assertEquals(0, result.statusCode, result.stdout + result.stderr)
        assertContains(vault.resolve("40-49 Health/40-49 Health.md").readText(), "tier: sealed")
        assertContains(vault.resolve("70-79 Education/75 Books/75 Books.md").readText(), "ocr: \"off\"")
        // The vault has them now, so the same mapping goes through for the next import into it.
        assertEquals(0, import("--dry-run").statusCode)
    }

    @Test
    fun `folders an existing vault lacks are refused, and a wrong entry leaves no vault behind`() {
        val old = temp.resolve("old")
        scan(old.resolve("60 Admin/61 Insurance/61.03 Disability/letter.pdf"), pages = 1)
        scan(old.resolve("90 Personal/92 Certificates/92.01 Birth/certificate.pdf"), pages = 1)
        val vault = copyOfSampleVault("vault")

        fun import(
            folders: String,
            into: Path = vault,
        ): com.github.ajalt.clikt.testing.CliktCommandTestResult {
            val map = temp.resolve("map.yaml").also { it.writeText("folders:\n$folders\n") }
            return chiro().test(listOf("import", old.toString(), into.toString(), "--map", map.toString(), "--dry-run"))
        }

        val refused = import("  \"60 Admin/61 Insurance\": {ocr: off}")
        assertEquals(2, refused.statusCode)
        assertContains(refused.stderr, "Set these in the folder notes yourself")
        assertContains(refused.stderr, "60-69 Verwaltung/61 Versicherungen: ocr: off")
        // The sample's 92 Urkunden says ocr: off already.
        val held = import("  \"90 Personal/92 Certificates\": {ocr: off}")
        assertEquals(0, held.statusCode, held.stdout + held.stderr)

        val new = temp.resolve("new")
        val wrong = import("  \"60 Admin\": {tier: secret}", into = new)
        assertEquals(2, wrong.statusCode)
        assertContains(wrong.stderr, "\"secret\" is not a tier of the vault")
        assertFalse(new.exists())
    }

    @Test
    fun `clients add prints a token once, limit needs --yes to raise, revoke keeps the entry`() {
        val vault = copyOfSampleVault("clients").toString()
        val added = chiro().test(listOf("clients", "add", vault, "--name", "Claude Code (Mac)"))
        assertEquals(0, added.statusCode, added.stderr)
        assertContains(added.stdout, "cloud, limit open, writes none")
        val token = Regex("chiro_[A-Za-z0-9_-]{43}").find(added.stdout)!!.value
        val yaml = Path.of(vault, "00-09 System/01 Chiro/clients.yaml").readText()
        assertFalse(token in yaml)
        val id = Regex("\\((\\w{6})\\)").find(added.stdout)!!.groupValues[1]
        assertContains(added.stdout, "Its MCP address: ")

        val list = chiro().test(listOf("clients", "list", vault))
        assertContains(list.stdout, "${id.takeLast(6)}  Claude Code (Mac)  (cloud, limit open, writes none)")
        assertContains(list.stdout, "classifier, not an AI client")

        val tooHigh = chiro().test(listOf("clients", "limit", vault, id, "redacted"))
        assertEquals(2, tooHigh.statusCode)
        assertContains(tooHigh.stderr, "no PII detector")

        val unconfirmed = chiro().test(listOf("clients", "limit", vault, "0A81", "ask"))
        assertEquals(1, unconfirmed.statusCode)
        assertContains(unconfirmed.stdout, "Nothing changed. Run again with --yes")
        assertContains(Path.of(vault, "00-09 System/01 Chiro/clients.yaml").readText(), "tier_limit: redacted")
        val raised = chiro().test(listOf("clients", "limit", vault, "0A81", "ask", "--yes"))
        assertEquals(0, raised.statusCode, raised.stderr)
        assertContains(raised.stdout, "Raised Lokaler Agent (Ollama)'s limit from redacted to ask")

        assertEquals(0, chiro().test(listOf("clients", "revoke", vault, id)).statusCode)
        assertContains(chiro().test(listOf("clients", "list", vault)).stdout, "Revoked:")
        assertEquals(2, chiro().test(listOf("clients", "revoke", vault, id)).statusCode)
    }

    @Test
    fun `wrong input ends in one line and exit 2, not a stack trace`() {
        val vault = copyOfSampleVault("input")
        // Clikt's own usage errors exit 2 like chiro's, so a script can tell them from failed checks.
        assertEquals(2, run(chiro(), listOf("doctor", temp.resolve("nope").toString())))
        assertEquals(2, run(chiro(), listOf("doctor", "--nope", vault.toString())))

        val inbox = chiro().test(listOf("inbox", vault.toString()))
        val id = Regex("""(?m)^  (\w{6})  """).find(inbox.stdout)!!.groupValues[1]
        val date = chiro().test(listOf("file", vault.toString(), id, "--date", "27.11.2026"))
        assertEquals(1, date.statusCode) // Clikt's code in its test harness; run() turns it into 2
        assertContains(date.stderr, "give a date like 2026-11-27, not \"27.11.2026\"")
        assertEquals(2, run(chiro(), listOf("file", vault.toString(), id, "--date", "27.11.2026")))

        val tier = chiro().test(listOf("tiers", vault.toString(), "--tier", "nonsense"))
        assertEquals(2, tier.statusCode)
        assertContains(tier.stderr, "There is no tier \"nonsense\". The tiers are open, redacted, ask, sealed.")

        val missing = chiro().test(listOf("known-secrets", "test", temp.resolve("nofile.txt").toString()))
        assertEquals(2, missing.statusCode)
    }

    @Test
    fun `approvals take a request by its last characters, and only approve has --hour`() {
        val vault = copyOfSampleVault("decide")
        val approvals = Approvals.of(vault)
        val (request, _) =
            approvals.create(
                client = "01JCLIENT0000000000000000A",
                clientName = "Test client",
                tokenSha256 = null,
                doc = "01JDOC000000000000000000AA",
                pages = null,
                tier = "ask",
                reasons = listOf("tier ask"),
                redacted = false,
                payload = "text",
            )
        val short = request.id.takeLast(6)
        assertContains(chiro().test(listOf("approvals", "list", vault.toString())).stdout, "$short  Test client")
        assertFalse("--hour" in chiro().test(listOf("approvals", "deny", "--help")).stdout)
        val approved = chiro().test(listOf("approvals", "approve", vault.toString(), short.lowercase()))
        assertEquals(0, approved.statusCode, approved.stderr)
        assertContains(approved.stdout, "Approved $short for Test client")
        assertEquals(2, chiro().test(listOf("approvals", "deny", vault.toString(), short)).statusCode)
    }

    @Test
    fun `approvals lists and decides, test-push needs a topic, and passkeys are enrolled, listed and removed`() {
        val vault = copyOfSampleVault("approvals").toString()
        val help = chiro().test(listOf("approvals", "--help")).stdout
        for (command in listOf("list", "approve", "deny", "test-push")) assertContains(help, command)
        // Browsers sign in with passkeys now: no pairing on the server any more.
        for (gone in listOf(
            "pair",
            "devices",
            "unpair",
        )) {
            assertEquals(false, Regex("\\b$gone\\b").containsMatchIn(help), gone)
        }

        assertContains(chiro().test(listOf("passkeys", "list", vault)).stdout, "No passkeys")
        val enroll = chiro().test(listOf("passkeys", "enroll", vault, "--name", "MacBook"))
        assertEquals(0, enroll.statusCode, enroll.stderr)
        val code = Regex("enroll\\?code=(\\S+)").find(enroll.stdout)!!.groupValues[1]
        val store = Passkeys.of(Path.of(vault))
        assertEquals("MacBook", store.enrollment(code))
        // A passkey as the web app stores one after the browser's ceremony, and a session it started.
        val passkey = Passkey("credential-id-0001", "MacBook", credential = "", created = "2026-11-30T08:00:00Z")
        store.add(passkey)
        store.startSession(passkey)
        val listed = chiro().test(listOf("passkeys", "list", vault)).stdout
        assertContains(listed, "MacBook")
        assertContains(listed, "1 browser signed in")
        assertEquals(2, chiro().test(listOf("passkeys", "remove", vault, "nope")).statusCode)
        assertEquals(0, chiro().test(listOf("passkeys", "remove", vault, "credential-id")).statusCode)
        assertTrue(store.all().isEmpty())
        assertTrue(store.sessions().isEmpty())

        if (System.getenv("CHIRO_NTFY_URL").isNullOrBlank()) {
            val push = chiro().test(listOf("approvals", "test-push"))
            assertEquals(2, push.statusCode)
            assertContains(push.stderr, "No push is set up")
        }
    }
}
