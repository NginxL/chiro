package chiro.core.pii

import chiro.core.gateway.DocumentText
import chiro.core.plan.SetMetadata
import chiro.core.service.NotAnAttack
import chiro.core.service.VaultService
import chiro.core.text.LetterSpacing
import chiro.core.vault.Document
import chiro.core.vault.Flags
import chiro.core.vault.Location
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The injection classifier's worker: flags in the inbox at once, proposes a plan for filed documents. */
class InjectionWorkerTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val vault: Path =
        createTempDirectory("chiro-injection").resolve("vault").also { sample.toFile().copyRecursively(it.toFile()) }
    private val service = VaultService(vault).also { it.sync() }

    @AfterTest
    fun cleanUp() {
        vault.parent.toFile().deleteRecursively()
    }

    @Test
    fun `an attack in the inbox is flagged at once, a filed one waits as a plan, each asked once per version`() {
        val docs =
            service.snapshot!!.documents.filter {
                it.kind == Document.Kind.FILE &&
                    it.meta.id != null &&
                    it.meta.flags.isEmpty()
            }
        val inbox = docs.first { it.location.zone == Location.Zone.INBOX }
        val filed = docs.first { it.location.zone == Location.Zone.VAULT && it.path.endsWith(".pdf") }
        val text = DocumentText(vault)
        // The classifier reads letter-spaced words joined.
        val attacks =
            (
                text.segments(
                    inbox,
                ) + text.segments(filed)
            ).filter { it.isNotBlank() }.map(InjectionWorker::read).toSet()
        var asked = 0
        var version = "v1"
        val worker =
            InjectionWorker(service, { version }, { t ->
                asked++
                InjectionVerdict(version, if (t in attacks) 0.99 else 0.0, t in attacks)
            }, pauseMillis = 0)
        worker.pass()
        service.sync()
        val after = service.snapshot!!.documents.associateBy { it.meta.id }
        assertTrue("injection_suspect" in after.getValue(inbox.meta.id).meta.flags)
        assertTrue("injection_suspect" !in after.getValue(filed.meta.id).meta.flags)
        val ours = { service.pendingPlans().filter { p -> p.ops.any { it.target == filed.meta.id } } }
        val plan = ours().single()
        assertEquals("chiro", plan.by)
        assertTrue(plan.risks.any { "injection classifier" in it })

        val first = asked
        worker.pass()
        assertEquals(first, asked) // cached, and the plan is not proposed twice
        assertEquals(1, ours().size)
        version = "v2"
        worker.pass()
        assertTrue(asked > first)
        worker.close()
    }

    /** The sample vault's first unflagged inbox and filed PDF, and a classifier that calls their texts attacks. */
    private inner class Setup {
        val docs =
            service.snapshot!!.documents.filter {
                it.kind == Document.Kind.FILE && it.meta.id != null && it.meta.flags.isEmpty()
            }
        val inbox = docs.first { it.location.zone == Location.Zone.INBOX }
        val filed = docs.first { it.location.zone == Location.Zone.VAULT && it.path.endsWith(".pdf") }
        private val text = DocumentText(vault)
        val attacks =
            (
                text.segments(
                    inbox,
                ) + text.segments(filed)
            ).filter { it.isNotBlank() }.map(InjectionWorker::read).toSet()
        var version = "v1"
        val asked = mutableListOf<String>()
        val worker =
            InjectionWorker(service, { version }, { t ->
                asked += t
                InjectionVerdict(version, if (t in attacks) 0.99 else 0.0, t in attacks)
            }, pauseMillis = 0)

        fun plans(id: String?) = service.pendingPlans().filter { p -> p.ops.any { it.target == id } }

        fun flags(id: String?): List<String> {
            service.sync()
            return service.snapshot!!
                .documents
                .single { it.meta.id == id }
                .meta.flags
        }
    }

    @Test
    fun `a plan you reject is not proposed again until the classifier changes`() {
        val s = Setup()
        s.worker.pass()
        val first = s.plans(s.filed.meta.id).single()
        service.reject(first.id)
        s.worker.pass()
        assertTrue(s.plans(s.filed.meta.id).isEmpty(), "proposed once per text and classifier")
        s.version = "v2"
        s.worker.pass()
        assertEquals(1, s.plans(s.filed.meta.id).size)
        s.worker.close()
    }

    @Test
    fun `a flag you take out of an inbox document stays out until the classifier changes`() {
        val s = Setup()
        s.worker.pass()
        assertTrue(Flags.INJECTION_SUSPECT in s.flags(s.inbox.meta.id))
        service.apply(service.propose(listOf(SetMetadata(s.inbox.meta.id!!, unset = listOf("flags"))), "user").id)
        s.worker.pass()
        assertFalse(Flags.INJECTION_SUSPECT in s.flags(s.inbox.meta.id))
        s.version = "v2"
        s.worker.pass()
        assertTrue(Flags.INJECTION_SUSPECT in s.flags(s.inbox.meta.id))
        s.worker.close()
    }

    @Test
    fun `a document you cleared is never flagged, unless its file is no longer the one you cleared`() {
        val s = Setup()
        NotAnAttack.decide(service, listOf(s.inbox.meta.id!!, s.filed.meta.id!!))
        s.worker.pass()
        assertTrue(s.plans(s.filed.meta.id).isEmpty())
        assertFalse(Flags.INJECTION_SUSPECT in s.flags(s.inbox.meta.id))
        s.version = "v2"
        s.worker.pass()
        assertTrue(s.plans(s.filed.meta.id).isEmpty(), "a new classifier does not overrule you")
        // A decision about other bytes (the file changed since) no longer holds.
        val other = kotlinx.serialization.json.JsonPrimitive("0".repeat(64))
        service.apply(
            service
                .propose(
                    listOf(SetMetadata(s.filed.meta.id!!, set = mapOf(Flags.INJECTION_CLEARED to other))),
                    "user",
                ).id,
        )
        s.worker.pass()
        assertEquals(1, s.plans(s.filed.meta.id).size)
        s.worker.close()
    }

    @Test
    fun `the classifier reads letter-spaced words joined, and its verdicts carry that in their version`() {
        val s = Setup()
        s.worker.pass()
        assertTrue(s.asked.isNotEmpty())
        assertTrue(s.asked.all { LetterSpacing.join(it) == it && InjectionWorker.read(it) == it })
        val stored = vault.resolve(".chiro/injection").toFile().listFiles { f -> f.name.endsWith(".json") }!!
        assertTrue(stored.isNotEmpty() && stored.all { "v1${InjectionWorker.JOINED}" in it.readText() })
        s.worker.close()
    }

    @Test
    fun `a verdict from before joining still holds where joining changes nothing`() {
        val text = DocumentText(vault)
        val docs = service.snapshot!!.documents.filter { it.kind == Document.Kind.FILE && it.meta.id != null }
        val pieces =
            docs
                .flatMap { d ->
                    runCatching { text.segments(d) }.getOrDefault(emptyList())
                }.filter { it.isNotBlank() }
        val dir =
            vault.resolve(".chiro/injection").also {
                java.nio.file.Files
                    .createDirectories(it)
            }
        for (t in pieces) {
            dir
                .resolve(
                    PiiStore.sha256(t) + ".json",
                ).toFile()
                .writeText("""{"version":"v1","score":0.0,"attack":false}""")
        }
        val asked = mutableListOf<String>()
        val worker =
            InjectionWorker(service, { "v1" }, { t ->
                asked += t
                InjectionVerdict("v1", 0.0, false)
            }, pauseMillis = 0)
        worker.pass()
        // Only texts that joining changes are asked again: the classifier reads them differently now.
        // A verdict that found no attack holds where the new reading changes the text.
        assertEquals(pieces.filter { LetterSpacing.join(it) != it }.map(InjectionWorker::read).toSet(), asked.toSet())
        worker.close()
    }

    @Test
    fun `a flag keeps why, the page, its score and the passage the classifier rates highest`() {
        val s = Setup()
        val first = DocumentText(vault).labelled(s.filed).first { it.text.isNotBlank() }
        val words = InjectionWorker.read(first.text).split(Regex("\\s+"))
        val marker = words.filter { it.length >= 5 }.let { it[it.size / 2] }
        val worker =
            InjectionWorker(service, { "v1" }, { t ->
                val score =
                    if (t in s.attacks) {
                        0.97
                    } else if (marker in t) {
                        0.8
                    } else {
                        0.0
                    }
                InjectionVerdict("v1", score, score >= 0.5)
            }, pauseMillis = 0)
        worker.pass()
        val plan = s.plans(s.filed.meta.id).single()
        val where = if (first.page != null) "on page ${first.page}" else "in the notes"
        assertTrue(plan.risks.single().startsWith("Possible instructions to an AI model $where"), plan.risks.toString())
        assertTrue("0.97" in plan.risks.single())
        val why = InjectionWorker.evidence(vault, s.filed.meta.id!!)!!
        assertEquals(first.page, why.page)
        assertEquals(first.notes, why.notes)
        assertEquals(0.97, why.score)
        assertTrue(marker in why.passage, why.passage)
        assertTrue(why.passage.split(" ").size <= InjectionWorker.WINDOW + 1)
        worker.close()
    }

    @Test
    fun `a flag plan from before chiro kept why gets it on the next pass`() {
        val s = Setup()
        val id = s.filed.meta.id!!
        service.propose(listOf(SetMetadata(id, set = Flags.metadata(listOf(Flags.INJECTION_SUSPECT)))), "chiro")
        assertEquals(null, InjectionWorker.evidence(vault, id))
        s.worker.pass()
        assertEquals(1, s.plans(id).size, "no second plan")
        assertTrue(InjectionWorker.evidence(vault, id)!!.passage.isNotBlank())
        s.worker.close()
    }

    @Test
    fun `a Reject of a flag plan from before chiro kept why holds, even when the pass is cut short`() {
        val s = Setup()
        val id = s.filed.meta.id!!
        val old =
            service.propose(
                listOf(SetMetadata(id, set = Flags.metadata(listOf(Flags.INJECTION_SUSPECT)))),
                "chiro",
            )
        // The PII service goes away during the long pass over every other text, as a restart cuts it short.
        val text = DocumentText(vault)
        val early =
            service.snapshot!!
                .documents
                .filter { it.meta.id == id || Flags.INJECTION_SUSPECT in it.meta.flags }
                .flatMap { text.segments(it) }
                .map(InjectionWorker::read)
                .toSet()
        var up = false
        val worker =
            InjectionWorker(service, { s.version }, { t ->
                if (!up && t !in early) throw PiiUnavailable("gone")
                InjectionVerdict(s.version, if (t in s.attacks) 0.99 else 0.0, t in s.attacks)
            }, pauseMillis = 0)
        worker.pass()
        assertTrue(worker.status.startsWith("waiting"))
        assertTrue(InjectionWorker.evidence(vault, id)!!.passage.isNotBlank(), "kept before the long pass")
        service.reject(old.id)
        up = true
        worker.pass()
        assertTrue(s.plans(id).isEmpty(), "the plan you rejected is not proposed again")
        worker.close()
        s.worker.close()
    }

    /**
     * The new reading asks again only where an attack was found and the reading changes
     * the text: a false alarm on torn OCR text gets its chance, a vault's harmless pages are not all
     * asked again.
     */
    @Test
    fun `a verdict that found an attack in text the new reading changes is asked again, one that found none holds`() {
        val torn = "Bi tt e d ie se n Ab sc hn it t au fb ew ah re n und an tw or te n."
        val dir =
            vault.resolve(".chiro/injection").also {
                java.nio.file.Files
                    .createDirectories(it)
            }
        val note = vault.resolve("00-09 System/02 Eingang/IMG_4711.jpg.md").toFile()
        note.appendText("\n$torn\n")
        service.sync()
        val doc = service.snapshot!!.documents.single { it.path.endsWith("IMG_4711.jpg") }
        val texts = DocumentText(vault).segments(doc).filter { it.isNotBlank() }
        val segment = texts.single { torn in it }
        val asked = mutableListOf<String>()
        // The photo's texts only: the worker asks the rest of the vault too, as on a first pass.
        val ours = texts.map(InjectionWorker::read).toSet()

        fun worker(found: Boolean) =
            InjectionWorker(service, { "v1" }, { t ->
                asked += t
                InjectionVerdict("v1", 0.0, false)
            }, pauseMillis = 0).also {
                // The verdicts are planted by hand: forget which documents were checked.
                dir.resolve("checked").toFile().deleteRecursively()
                for (t in texts) {
                    dir
                        .resolve(PiiStore.sha256(t) + ".json")
                        .toFile()
                        .writeText(
                            """{"version":"v1${InjectionWorker.JOINED}","score":${if (found) 0.97 else 0.0},"attack":$found}""",
                        )
                }
            }
        worker(found = false).apply {
            pass()
            close()
        }
        assertTrue(asked.none { it in ours }, asked.toString())
        asked.clear()
        worker(found = true).apply {
            pass()
            close()
        }
        assertEquals(listOf(InjectionWorker.read(segment)), asked.filter { it in ours })
    }

    @Test
    fun `below a folder note with injection patterns the classifier proposes nothing, the inbox it still reads`() {
        val s = Setup()
        val category = s.filed.location.chain[1]
        val note =
            vault
                .resolve(category)
                .resolve(
                    chiro.core.vault.FolderNote
                        .fileName(category),
                ).toFile()
        val text = note.readText()
        assertTrue(text.startsWith("---\n"), "the sample category has a folder note")
        note.writeText("---\ninjection: patterns\n" + text.removePrefix("---\n"))
        service.sync()
        assertEquals(category, InjectionWorker.patternsOnlyBy(s.filed.location.folder, service.snapshot!!.folderNotes))

        // Its texts count as attacks (Setup): only the folder note keeps the plan away.
        s.worker.pass()
        assertTrue(s.plans(s.filed.meta.id).isEmpty(), "no plan below injection: patterns")
        assertTrue(Flags.INJECTION_SUSPECT in s.flags(s.inbox.meta.id), "the inbox is read in full")
        s.worker.close()
    }
}
