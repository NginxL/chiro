package chiro.core.intake

import chiro.core.service.VaultService
import chiro.core.text.TestPdfs
import chiro.core.text.TextExtractor
import chiro.core.util.Ulid
import chiro.core.vault.Document
import chiro.core.vault.VaultSnapshot
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.io.path.appendText
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The suggester's examples come from the text cache, are kept, and an upload reads no filed PDF. */
class ExampleStoreTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val temp: Path = createTempDirectory("chiro-examples")
    private val vault: Path = temp.resolve("vault").also { sample.toFile().copyRecursively(it.toFile()) }
    private val upload: Path = temp.resolve("upload")
    private val statement = "01KGFPEXE07GSQHK4SM3304TMS" // a bank statement of the sample, a PDF

    @AfterTest
    fun cleanUp() {
        temp.toFile().deleteRecursively()
    }

    private fun uploaded() =
        TestPdfs.letter(
            upload.resolve("brief.pdf"),
            listOf("Hanse Direktbank", "Musterstadt, 30.04.2026", "Kontoauszug April 2026", "Saldo 1.204,17 EUR"),
        )

    /** The filed PDFs' distinct bytes outside `search: metadata`: each is parsed once (the sample files one twice). */
    private fun filedPdfs(snapshot: VaultSnapshot) =
        Suggester
            .filed(snapshot)
            .filter { it.path.endsWith(".pdf") && !Suggester.metadataOnly(it, snapshot) }
            .mapTo(HashSet()) { snapshot.hashes.getValue(it.path) }
            .size

    private fun textOf(
        service: VaultService,
        id: String,
    ) = service.examples
        .of(service.snapshot!!)
        .single { it.id == id }
        .text

    @Test
    fun `an upload's preview parses no filed PDF whose text the cache has`() {
        // The sync builds the search index, which reads every filed PDF into `.chiro/text/`.
        val service = VaultService(vault, embedder = null).also { it.sync() }
        uploaded()
        val preview = Importer(service, upload, ImportMapping()).preview()

        assertEquals(
            "10-19 Finanzen/11 Bank & Depot/11.01 Hanse Direktbank",
            preview.items
                .single()
                .suggestion
                ?.folder,
        )
        assertEquals(0, service.examples.parsed, "every filed PDF's text came from the cache")
        assertContains(textOf(service, statement), "Kontoauszug")
    }

    @Test
    fun `a PDF the cache lacks is read once, then cached for the next`() {
        VaultService(vault, embedder = null).sync()
        vault.resolve(".chiro/text").toFile().deleteRecursively()
        uploaded()
        val service = VaultService(vault, embedder = null).also { it.sync() }
        Importer(service, upload, ImportMapping()).preview()
        val pdfs = filedPdfs(service.snapshot!!)
        assertTrue(pdfs > 30)
        assertEquals(pdfs, service.examples.parsed, "each read once")
        Importer(service, upload, ImportMapping()).preview()
        assertEquals(pdfs, service.examples.parsed, "the second preview reads none")

        val restarted = VaultService(vault, embedder = null).also { it.sync() }
        Importer(restarted, upload, ImportMapping()).preview()
        assertEquals(0, restarted.examples.parsed, "the texts are in the cache")
        assertContains(textOf(restarted, statement), "Kontoauszug")
    }

    @Test
    fun `below search metadata a document teaches by its metadata alone`() {
        // The sample's 72 Weiterbildung says `search: metadata`: long course books.
        val book = vault.resolve("70-79 Bildung/72 Weiterbildung/72.01 Fachbücher/Lehrbuch der Gartenpflege.pdf")
        TestPdfs.letter(book, listOf("Lehrbuch der Gartenpflege", "Kapitel 1: Der Boden"))
        val id = Ulid.next()
        book.resolveSibling("${book.fileName}.md").writeText(
            """
            |---
            |chiro: 0
            |id: $id
            |file: "${book.fileName}"
            |title: Lehrbuch der Gartenpflege
            |date: 2026-03-01
            |date_source: document
            |---
            |![[${book.fileName}]]
            |
            """.trimMargin(),
        )
        val service = VaultService(vault, embedder = null).also { it.sync() }
        val snapshot = service.snapshot!!
        val example = service.examples.of(snapshot).single { it.id == id }

        assertEquals("", example.text)
        assertEquals("Lehrbuch der Gartenpflege", example.title)
        assertEquals("70-79 Bildung/72 Weiterbildung/72.01 Fachbücher", example.folder)
        val hash = snapshot.hashes.getValue("70-79 Bildung/72 Weiterbildung/72.01 Fachbücher/${book.fileName}")
        assertNull(TextExtractor.cached(vault.resolve(".chiro/text"), hash), "the book was never opened")
        assertContains(textOf(service, statement), "Kontoauszug")
        // The same for the examples read afresh, for measuring on a vault.
        assertEquals("", Suggester.examples(vault, snapshot).single { it.id == id }.text)
    }

    @Test
    fun `examples are kept between previews and read again where the vault changed`() {
        val service = VaultService(vault, embedder = null).also { it.sync() }
        uploaded()
        Importer(service, upload, ImportMapping()).preview()
        val read = service.examples.read
        assertTrue(read > 40)
        Importer(service, upload, ImportMapping()).preview()
        assertEquals(read, service.examples.read, "the second preview reads no text")

        // Someone adds a line to the statement's notes, outside chiro.
        val notes =
            service.snapshot!!
                .document(statement)!!
                .notesPath!!
        vault.resolve(notes).appendText("Zebrafinkenquittung beigelegt.\n")
        service.sync()
        Importer(service, upload, ImportMapping()).preview()
        assertEquals(read + 1, service.examples.read, "only the changed document is read again")
        assertContains(textOf(service, statement), "Zebrafinkenquittung")
    }

    @Test
    fun `uploads at the same time share one build of the examples`() {
        val service = VaultService(vault, embedder = null).also { it.sync() }
        uploaded()
        val snapshot = service.snapshot!!
        val threads = Executors.newFixedThreadPool(UPLOADS)
        val start = CountDownLatch(1)
        try {
            val previews =
                List(UPLOADS) {
                    threads.submit<ImportPreview> {
                        start.await()
                        Importer(service, upload, ImportMapping()).preview()
                    }
                }
            start.countDown()
            previews.forEach { assertEquals(1, it.get(30, TimeUnit.SECONDS).items.size) }
        } finally {
            threads.shutdownNow()
        }
        val texts = Suggester.filed(snapshot).count { !Suggester.metadataOnly(it, snapshot) }
        assertEquals(texts, service.examples.read, "each text read once, by one build")
        assertTrue(service.examples.of(snapshot) === service.examples.of(snapshot))
    }

    @Test
    fun `with a background a request never waits for a PDF the cache lacks`() {
        val snapshot = VaultService(vault, embedder = null).also { it.sync() }.snapshot!!
        vault.resolve(".chiro/text").toFile().deleteRecursively()
        val queued = mutableListOf<Runnable>()
        val store = ExampleStore(vault, vault.resolve(".chiro/text")) { queued += it }

        val first = store.of(snapshot)
        assertEquals(0, store.parsed, "the request reads no PDF")
        assertEquals("", first.single { it.id == statement }.text)
        assertEquals(1, queued.size, "the background is asked to")
        val pdfs = filedPdfs(snapshot)
        assertTrue(first.count { it.title != null } >= pdfs, "the metadata is there at once")

        queued.removeFirst().run()
        assertEquals(pdfs, store.parsed)
        assertContains(store.of(snapshot).single { it.id == statement }.text, "Kontoauszug")
        assertTrue(queued.isEmpty())
    }

    @Test
    fun `on the server the sync completes the examples on the indexer's thread`() {
        VaultService(vault, embedder = null).sync()
        vault.resolve(".chiro/text").toFile().deleteRecursively()
        val service = VaultService(vault, embedder = null, indexInBackground = true).also { it.sync() }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (service.examples.parsed < filedPdfs(service.snapshot!!) && System.nanoTime() < deadline) {
            Thread.sleep(50)
        }
        assertContains(textOf(service, statement), "Kontoauszug")
    }

    private companion object {
        const val UPLOADS = 4
    }

    @Test
    fun `a long text teaches by its head`() {
        val document = Suggester.filed(VaultService(vault, embedder = null).also { it.sync() }.snapshot!!).first()
        val example = Suggester.example(document, "Kopf ".repeat(Suggester.TEXT))
        assertEquals(Suggester.TEXT, example.text.length)
        assertEquals(Document.Kind.FILE, document.kind)
    }
}
