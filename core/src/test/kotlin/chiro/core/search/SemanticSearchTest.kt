package chiro.core.search

import chiro.core.service.VaultService
import chiro.core.text.TextExtractor
import chiro.core.vault.VaultScanner
import org.apache.lucene.index.DirectoryReader
import org.apache.lucene.search.IndexSearcher
import org.apache.lucene.store.FSDirectory
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A lexical stand-in for a model: hashed word counts, so shared words mean similar vectors. */
private class HashingEmbedder(
    override val model: String = "hashing",
    override val minSimilarity: Float = 0.5f,
) : Embedder {
    var embedded = 0
    val seen = mutableListOf<String>()

    override fun embedDocuments(texts: List<String>) =
        texts.map { vector(it) }.also {
            embedded += texts.size
            seen += texts
        }

    override fun embedQuery(text: String) = vector(text)

    private fun vector(text: String): FloatArray {
        val v = FloatArray(1024)
        v[0] = 0.01f // never the zero vector
        WORD.findAll(text.lowercase()).forEach { v[1 + Math.floorMod(it.value.hashCode(), 1023)] += 1f }
        return v.normalized()
    }

    companion object {
        val WORD = Regex("""\p{L}{3,}""")
    }
}

/** Works for [budget] texts, then fails: Ollama going away in the middle of a first embedding. */
private class FailingAfter(
    private val inner: HashingEmbedder,
    private var budget: Int,
) : Embedder {
    override val model = inner.model
    override val minSimilarity = inner.minSimilarity

    override fun embedDocuments(texts: List<String>): List<FloatArray> {
        if (budget <= 0) throw EmbeddingException("Ollama went away")
        budget -= texts.size
        return inner.embedDocuments(texts)
    }

    override fun embedQuery(text: String) = inner.embedQuery(text)
}

/** Embeds only once [release] is counted down: a slow first embedding on the server. */
private class GatedEmbedder(
    private val inner: HashingEmbedder = HashingEmbedder(),
) : Embedder {
    val release = CountDownLatch(1)
    override val model = inner.model
    override val minSimilarity = inner.minSimilarity

    override fun embedDocuments(texts: List<String>): List<FloatArray> {
        release.await(30, TimeUnit.SECONDS)
        return inner.embedDocuments(texts)
    }

    override fun embedQuery(text: String) = inner.embedQuery(text)
}

private object BrokenEmbedder : Embedder {
    override val model = "broken"
    override val minSimilarity = 0.3f

    override fun embedDocuments(texts: List<String>): List<FloatArray> = throw EmbeddingException("Ollama is down")

    override fun embedQuery(text: String): FloatArray = throw EmbeddingException("Ollama is down")
}

class SemanticSearchTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val questions = Path.of(System.getProperty("chiro.searchQuestions") ?: "../evals/search-questions.yaml")

    private val vault: Path =
        createTempDirectory("chiro-semantic").resolve("vault").also {
            sample.toFile().copyRecursively(it.toFile())
            it.resolve(".chiro").toFile().deleteRecursively()
        }

    @AfterTest
    fun cleanUp() {
        vault.parent.toFile().deleteRecursively()
    }

    private fun scan() = VaultScanner(vault).scan()

    /** Puts `search: metadata` into the folder note of [folder]. */
    private fun searchMetadata(folder: String) {
        val note = vault.resolve(folder).resolve("${folder.substringAfterLast('/')}.md")
        note.writeText(note.readText().replaceFirst("chiro: 0\n", "chiro: 0\nsearch: metadata\n"))
    }

    /** How many entries the index holds for the document [path]: one for full text, one per vector. */
    private fun entriesOf(path: String): Int =
        FSDirectory.open(vault.resolve(".chiro/index")).use { directory ->
            DirectoryReader.open(directory).use { reader ->
                val stored = IndexSearcher(reader).storedFields()
                (0 until reader.maxDoc()).count { stored.document(it).get("path") == path }
            }
        }

    private val enrolment =
        "70-79 Bildung/71 Zeugnisse & Abschlüsse/71.01 Universität Musterstadt/" +
            "2017-04-01 Universität Musterstadt - Immatrikulationsbescheinigung Sommersemester 2017.pdf"

    @Test
    fun `a vector match alone counts only above the threshold`() {
        val probe = SearchIndex(vault, HashingEmbedder(minSimilarity = -1f))
        probe.rebuild(scan())
        assertTrue(probe.hasVectors)
        // Nothing in the sample vault is about a dog licence, so full text finds nothing, and the
        // nearest chunk decides alone: just above its similarity nothing comes back, just below it does.
        val best = probe.similar("Hundesteuer", 1).single().score
        assertEquals(
            emptyList(),
            SearchIndex(vault, HashingEmbedder(minSimilarity = best + 0.01f)).search("Hundesteuer"),
        )
        assertTrue(SearchIndex(vault, HashingEmbedder(minSimilarity = best - 0.01f)).search("Hundesteuer").isNotEmpty())
    }

    @Test
    fun `hybrid search still puts the obvious document first`() {
        val index = SearchIndex(vault, HashingEmbedder())
        index.rebuild(scan())
        assertEquals("Betriebskostenabrechnung 2025", index.search("Nachzahlung Nebenkosten 2025").first().title)
        val similar = index.similar("Kontoauszug März 2026", 5)
        assertEquals(similar.map { it.key }.distinct(), similar.map { it.key }) // one hit per document
        assertEquals(similar.sortedByDescending { it.score }, similar) // best cosine first
    }

    @Test
    fun `a reindex embeds only text it has not seen`() {
        val embedder = HashingEmbedder()
        SearchIndex(vault, embedder).rebuild(scan())
        val first = embedder.embedded
        assertTrue(first > 54) // a description and text chunks per document
        SearchIndex(vault, embedder).rebuild(scan())
        assertEquals(first, embedder.embedded)
    }

    @Test
    fun `a rebuild that does not embed is full text and counts what is missing`() {
        val embedder = HashingEmbedder()
        val index = SearchIndex(vault, embedder)
        index.rebuild(scan(), embedMissing = false)
        assertEquals(0, embedder.embedded)
        assertFalse(index.hasVectors)
        assertTrue(index.pendingChunks > 54)
        val plain = SearchIndex(vault, cacheDir = vault.parent.resolve("plain")).also { it.rebuild(scan()) }
        assertEquals(
            plain.search("Kündigungsfrist im Arbeitsvertrag"),
            index.search("Kündigungsfrist im Arbeitsvertrag"),
        )

        assertEquals(index.pendingChunks, index.embedMissing(scan()))
        index.rebuild(scan(), embedMissing = false) // every vector is cached now
        assertTrue(index.hasVectors)
        assertEquals(0, index.pendingChunks)
    }

    /** Below `search: metadata` only the description, which is metadata, gets a vector. */
    @Test
    fun `below search metadata only the description is embedded`() {
        val embedder = HashingEmbedder()
        val index = SearchIndex(vault, embedder)
        index.rebuild(scan(), embedMissing = false)
        val all = index.pendingChunks

        searchMetadata("70-79 Bildung")
        index.rebuild(scan(), embedMissing = false)
        val extractor = TextExtractor(vault)
        val left =
            scan().documents.filter { it.path.startsWith("70-79 Bildung/") }.sumOf {
                SearchIndex.chunks("t", "d", extractor.extract(it)).size - 1
            }
        assertTrue(left >= 2) // a chunk of text at least, for each of the two
        assertEquals(all - left, index.pendingChunks) // what the server's status counts
        assertEquals(index.pendingChunks, index.embedMissing(scan())) // and what it embeds
        assertTrue(embedder.seen.none { "2817734" in it }) // the enrolment's student number, in its text only
        index.rebuild(scan(), embedMissing = false)
        assertTrue(index.hasVectors)
        assertEquals(2, entriesOf(enrolment)) // full text (metadata only) and the description's vector
        assertEquals("Immatrikulationsbescheinigung Sommersemester 2017", index.search("Immatrikulation").first().title)
    }

    @Test
    fun `a folder note saying search metadata drops the chunks already in the index`() {
        val service = VaultService(vault, embedder = HashingEmbedder(), embedInBackground = true)
        service.sync()
        val deadline = System.currentTimeMillis() + 20_000
        while (service.semanticSearch != "ready" && System.currentTimeMillis() < deadline) Thread.sleep(50)
        assertEquals("ready", service.semanticSearch)
        assertTrue(entriesOf(enrolment) > 2)

        searchMetadata("70-79 Bildung/71 Zeugnisse & Abschlüsse")
        service.sync() // the folder note changed: a rebuild, from vectors all in the cache
        assertEquals("ready", service.semanticSearch)
        assertEquals(2, entriesOf(enrolment))
        assertEquals(0, service.index.pendingChunks)
    }

    @Test
    fun `the server indexes at once and adds the vectors in the background`() {
        val embedder = GatedEmbedder()
        val service = VaultService(vault, embedder = embedder, embedInBackground = true)
        service.sync() // returns while the embedder still waits
        assertTrue(service.index.exists)
        assertFalse(service.index.hasVectors)
        assertTrue(
            service.semanticSearch in
                setOf(
                    "queued",
                    "building 0/0",
                ) ||
                service.semanticSearch!!.startsWith("building"),
        )
        assertEquals(
            "Betriebskostenabrechnung 2025",
            service.index
                .search("Nachzahlung Nebenkosten 2025")
                .first()
                .title,
        )

        embedder.release.countDown()
        val deadline = System.currentTimeMillis() + 20_000
        while (service.semanticSearch != "ready" && System.currentTimeMillis() < deadline) Thread.sleep(50)
        assertEquals("ready", service.semanticSearch)
        assertTrue(service.index.hasVectors)
    }

    @Test
    fun `when the embedder fails the server stays on full text and waits to retry`() {
        val service = VaultService(vault, embedder = BrokenEmbedder, embedInBackground = true)
        service.sync()
        val deadline = System.currentTimeMillis() + 20_000
        while (service.semanticSearch?.startsWith("waiting") != true && System.currentTimeMillis() < deadline) {
            Thread.sleep(50)
        }
        assertEquals("waiting: Ollama is down", service.semanticSearch)
        assertFalse(service.index.hasVectors)
    }

    @Test
    fun `a first embedding cut short resumes where it stopped`() {
        val all =
            HashingEmbedder().also {
                SearchIndex(
                    vault,
                    it,
                    cacheDir = vault.parent.resolve("other"),
                ).rebuild(scan())
            }
        val cut = SearchIndex(vault, FailingAfter(HashingEmbedder(), 64))
        cut.rebuild(scan())
        assertFalse(cut.hasVectors) // all vectors or none
        val rest = HashingEmbedder()
        val resumed = SearchIndex(vault, rest)
        resumed.rebuild(scan())
        assertTrue(resumed.hasVectors)
        assertEquals(all.embedded - 64, rest.embedded) // the first batch came from the cache
    }

    @Test
    fun `a rebuild from the folder gives identical results, vectors included`() {
        val index = SearchIndex(vault, HashingEmbedder())
        index.rebuild(scan())
        val first = SearchEval.run(questions, index, scan()).results.map { it.found }
        vault.resolve(".chiro").toFile().deleteRecursively()
        index.rebuild(scan())
        assertEquals(first, SearchEval.run(questions, index, scan()).results.map { it.found })
    }

    @Test
    fun `without a working embedder search falls back to full text`() {
        val plain = SearchIndex(vault).also { it.rebuild(scan()) }.search("Kündigungsfrist im Arbeitsvertrag")

        val broken = SearchIndex(vault, BrokenEmbedder)
        broken.rebuild(scan())
        assertFalse(broken.hasVectors)
        assertNotNull(broken.warning)
        assertEquals(plain, broken.search("Kündigungsfrist im Arbeitsvertrag"))

        // Vectors from one model are not mixed with queries from another.
        SearchIndex(vault, HashingEmbedder("model-a")).rebuild(scan())
        val other = SearchIndex(vault, HashingEmbedder("model-b"))
        assertEquals(plain, other.search("Kündigungsfrist im Arbeitsvertrag"))
        assertTrue(other.warning!!.contains("chiro reindex"))
        val same = SearchIndex(vault, HashingEmbedder("model-a"))
        same.search("Kündigungsfrist im Arbeitsvertrag")
        assertNull(same.warning)
    }

    @Test
    fun `a document is embedded as its description and titled chunks of its text`() {
        val text = (1..400).joinToString(" ") { "wort$it" }
        val chunks = SearchIndex.chunks("Titel", "Titel\nAbsender", text)
        assertEquals("Titel\nAbsender", chunks.first())
        assertTrue(chunks.drop(1).all { it.startsWith("Titel\n\n") && it.length <= SearchIndex.CHUNK_CHARS + 7 })
        assertEquals(text, chunks.drop(1).joinToString(" ") { it.removePrefix("Titel\n\n") })
        val long = (1..20_000).joinToString(" ") { "w$it" }
        assertEquals(1 + SearchIndex.MAX_CHUNKS, SearchIndex.chunks("T", "T", long).size)
        assertEquals(listOf("T"), SearchIndex.chunks("T", "T", "")) // an image without text: its description only
    }
}
