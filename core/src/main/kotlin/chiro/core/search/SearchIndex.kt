package chiro.core.search

import chiro.core.text.TextExtractor
import chiro.core.vault.CacheDir
import chiro.core.vault.Document
import chiro.core.vault.FolderNote
import chiro.core.vault.Location
import chiro.core.vault.VaultSnapshot
import org.apache.lucene.analysis.Analyzer
import org.apache.lucene.analysis.LowerCaseFilter
import org.apache.lucene.analysis.TokenStream
import org.apache.lucene.analysis.de.GermanAnalyzer
import org.apache.lucene.analysis.de.GermanNormalizationFilter
import org.apache.lucene.analysis.en.EnglishAnalyzer
import org.apache.lucene.analysis.miscellaneous.PerFieldAnalyzerWrapper
import org.apache.lucene.analysis.ngram.NGramTokenFilter
import org.apache.lucene.analysis.standard.StandardAnalyzer
import org.apache.lucene.analysis.standard.StandardTokenizer
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute
import org.apache.lucene.document.Field
import org.apache.lucene.document.KnnFloatVectorField
import org.apache.lucene.document.StoredField
import org.apache.lucene.document.StringField
import org.apache.lucene.document.TextField
import org.apache.lucene.index.DirectoryReader
import org.apache.lucene.index.IndexWriter
import org.apache.lucene.index.IndexWriterConfig
import org.apache.lucene.index.Term
import org.apache.lucene.index.VectorSimilarityFunction
import org.apache.lucene.search.BooleanClause.Occur
import org.apache.lucene.search.BooleanQuery
import org.apache.lucene.search.BoostQuery
import org.apache.lucene.search.IndexSearcher
import org.apache.lucene.search.KnnFloatVectorQuery
import org.apache.lucene.search.PhraseQuery
import org.apache.lucene.search.PrefixQuery
import org.apache.lucene.search.Query
import org.apache.lucene.search.TermInSetQuery
import org.apache.lucene.store.FSDirectory
import org.apache.lucene.store.LockObtainFailedException
import org.apache.lucene.util.BytesRef
import org.apache.lucene.util.QueryBuilder
import java.io.IOException
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import org.apache.lucene.document.Document as LuceneDocument

data class SearchHit(
    /** The document's id, or `path:<path>` for a document without a notes file yet. */
    val key: String,
    val path: String,
    val title: String,
    val score: Float,
)

/**
 * Search over the filed documents, kept in `.chiro/index/`: a cache, rebuilt from the vault by
 * [rebuild]. Inbox and trash are never indexed. Tier filtering for clients is the gateway's job:
 * it passes the documents a client may see to [search]; without them the index answers the vault
 * owner.
 *
 * Without an [embedder] it is full-text search. With one, every document also gets vectors for
 * its description and for chunks of its text, and [search] merges the full-text ranking with the
 * nearest chunks by reciprocal rank fusion. A vector match alone counts only above the
 * embedder's [Embedder.minSimilarity], so a question with no answer still finds nothing. When
 * the embedder fails, both fall back to full text and say so in [warning].
 *
 * Below a folder note with `search: metadata` ([metadataOnlyBy]), a document is found by its
 * metadata alone: its text is neither indexed nor embedded, only its description is.
 */
class SearchIndex(
    private val vault: Path,
    private val embedder: Embedder? = null,
    /**
     * Where the index and the embedding cache live: the vault's `.chiro/`, or a folder outside a
     * vault that must stay untouched (measuring on a read-only folder).
     */
    cacheDir: Path = vault.resolve(".chiro"),
) {
    private val dir: Path = cacheDir.resolve("index")
    private val cache = EmbeddingCache(cacheDir.resolve("embeddings"))

    /** Each PDF's visible text, read once per content: the index is rebuilt after every change. */
    private val texts: Path = cacheDir.resolve("text")

    val exists: Boolean get() = dir.exists()

    /** Why the last [rebuild] or [search] fell back to full text; null when it did not. */
    @Volatile
    var warning: String? = null
        private set

    /** Whether the index holds vectors from [embedder], so [search] uses them. */
    val hasVectors: Boolean
        get() = embedder != null && exists && FSDirectory.open(dir).use { signatureOf(it) } == embedder.signature

    /**
     * Chunks the last [rebuild] found without a cached vector and left for [embedMissing]: the index
     * is full text until they are embedded. 0 when it has every vector, or there is no embedder.
     */
    @Volatile
    var pendingChunks: Int = 0
        private set

    /** Documents the last [rebuild] indexed by their metadata alone, below `search: metadata`. */
    @Volatile
    var metadataOnly: Int = 0
        private set

    private class Entry(
        val key: String,
        val path: String,
        val title: String,
        val described: String,
        val text: String,
        val metadataOnly: Boolean,
    )

    /**
     * Rebuilds the index from [snapshot]; returns how many documents it holds. With [embedMissing]
     * it first embeds what the cache lacks, which takes minutes for a large vault. Without, it takes
     * vectors from the cache only: when any is missing, the index is full text alone, and
     * [pendingChunks] says how much [embedMissing] has left to do.
     *
     * It writes a new commit over the old one: a [search] meanwhile reads the last commit, so the
     * server can rebuild on a thread of its own while it answers. One rebuild at a time.
     */
    @Synchronized
    fun rebuild(
        snapshot: VaultSnapshot,
        embedMissing: Boolean = true,
        progress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): Int {
        warning = null
        CacheDir.ensure(dir.parent) // the cache's tag, so backups skip it
        val filed = filed(snapshot)
        val entries = entries(filed, snapshot.folderNotes)
        metadataOnly = entries.count { it.metadataOnly }
        // All vectors or none: an index with vectors for some documents would rank them unfairly.
        val vectors =
            embedder?.let { e ->
                try {
                    vectorsFor(e, entries, embedMissing, progress)
                } catch (ex: EmbeddingException) {
                    warning = "full text only: ${ex.message}"
                    null
                }
            }
        try {
            write(filed, entries, vectors)
        } catch (e: IOException) {
            // A damaged index is a cache: start it afresh. Another writer's lock is not damage.
            if (e is LockObtainFailedException) throw e
            dir.toFile().deleteRecursively()
            write(filed, entries, vectors)
        }
        return filed.size
    }

    private fun write(
        filed: List<Document>,
        entries: List<Entry>,
        vectors: List<List<FloatArray>>?,
    ) {
        dir.createDirectories()
        FSDirectory.open(dir).use { directory ->
            val config = IndexWriterConfig(INDEX_ANALYZER).setOpenMode(IndexWriterConfig.OpenMode.CREATE)
            IndexWriter(directory, config).use { writer ->
                for ((n, entry) in entries.withIndex()) {
                    val meta = filed[n].meta
                    writer.addDocument(
                        LuceneDocument().apply {
                            add(StringField(KEY, entry.key, Field.Store.YES))
                            add(StoredField(PATH, entry.path))
                            add(StoredField(TITLE, entry.title))
                            add(TextField(TITLE_DE, entry.title, Field.Store.NO))
                            add(TextField(TITLE_EN, entry.title, Field.Store.NO))
                            add(TextField(META_DE, entry.described, Field.Store.NO))
                            add(TextField(TEXT_DE, entry.text, Field.Store.NO))
                            add(TextField(TEXT_EN, entry.text, Field.Store.NO))
                            add(TextField(GRAMS, "${entry.described}\n${entry.text}", Field.Store.NO))
                            meta.tags.forEach { add(StringField(TAG, it, Field.Store.NO)) }
                        },
                    )
                    // One document per chunk: full-text queries never match them, they have no text fields.
                    vectors?.get(n)?.forEach { vector ->
                        writer.addDocument(
                            LuceneDocument().apply {
                                add(StringField(KEY, entry.key, Field.Store.YES))
                                add(StoredField(PATH, entry.path))
                                add(StoredField(TITLE, entry.title))
                                add(KnnFloatVectorField(VECTOR, vector, VectorSimilarityFunction.DOT_PRODUCT))
                            },
                        )
                    }
                }
                if (vectors != null) writer.setLiveCommitData(mapOf(SIGNATURE to embedder!!.signature).entries)
                writer.forceMerge(1)
            }
        }
    }

    /**
     * Embeds the chunks of [snapshot] that the cache lacks, without touching the index, and returns
     * how many it embedded. The server runs it in the background, then a [rebuild] that finds every
     * vector cached. Throws [EmbeddingException] when the embedder fails; what it had embedded by
     * then stays cached.
     */
    fun embedMissing(
        snapshot: VaultSnapshot,
        progress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): Int {
        val e = embedder ?: return 0
        val lookup = lookup(e, entries(filed(snapshot), snapshot.folderNotes))
        embedInto(e, lookup, progress)
        return lookup.missing.size
    }

    private fun filed(snapshot: VaultSnapshot): List<Document> =
        snapshot.documents.filter { it.location.zone == Location.Zone.VAULT }.sortedBy { it.path }

    private fun entries(
        filed: List<Document>,
        folderNotes: Map<String, FolderNote>,
    ): List<Entry> {
        val extractor = TextExtractor(vault, texts)
        return filed.map { document ->
            val meta = document.meta
            val title = meta.title ?: document.fileName.substringBeforeLast('.')
            val folders =
                document.location.chain.joinToString(
                    " ",
                ) { it.substringAfterLast('/').replace(NUMBER, "") }
            val described =
                listOfNotNull(
                    title,
                    meta.correspondent,
                    meta.type,
                    folders,
                    meta.tags.joinToString(" "),
                ).joinToString("\n")
            // Below `search: metadata` the text is never read: a book's would only add noise and chunks.
            val metadataOnly = metadataOnlyBy(document.location.folder, folderNotes) != null
            val text = if (metadataOnly) "" else extractor.extract(document)
            Entry(meta.id ?: "path:${document.path}", document.path, title, described, text, metadataOnly)
        }
    }

    /** Every entry's chunk keys, the vectors the cache has for them, and the chunks it lacks. */
    private class Lookup(
        val keys: List<List<String>>,
        val found: MutableMap<String, FloatArray>,
        val missing: LinkedHashMap<String, String>,
    )

    private fun lookup(
        embedder: Embedder,
        entries: List<Entry>,
    ): Lookup {
        val chunks = entries.map { chunks(it.title, it.described, it.text) }
        val keys = chunks.map { list -> list.map { cache.key(embedder.signature, it) } }
        val found = HashMap<String, FloatArray>()
        val missing = LinkedHashMap<String, String>()
        for ((list, keyList) in chunks.zip(keys)) {
            for ((chunk, key) in list.zip(keyList)) {
                if (key in found || key in missing) continue
                val cached = cache.get(key)
                if (cached != null) found[key] = cached else missing[key] = chunk
            }
        }
        return Lookup(keys, found, missing)
    }

    /** Vectors for every entry's chunks, or null when some are missing and [embedMissing] is off. */
    private fun vectorsFor(
        embedder: Embedder,
        entries: List<Entry>,
        embedMissing: Boolean,
        progress: (Int, Int) -> Unit,
    ): List<List<FloatArray>>? {
        val lookup = lookup(embedder, entries)
        pendingChunks = lookup.missing.size
        if (lookup.missing.isNotEmpty()) {
            if (!embedMissing) return null
            embedInto(embedder, lookup, progress)
            pendingChunks = 0
        }
        return lookup.keys.map { keyList -> keyList.map { lookup.found.getValue(it) } }
    }

    /**
     * Embeds the missing chunks in batches of [CACHE_BATCH], each cached as soon as it is back, so
     * an embedding that is cut short (a real vault's first takes about 40 minutes on the server)
     * resumes where it stopped.
     */
    private fun embedInto(
        embedder: Embedder,
        lookup: Lookup,
        progress: (Int, Int) -> Unit,
    ) {
        val total = lookup.missing.size
        var done = 0
        for (batch in lookup.missing.entries.chunked(CACHE_BATCH)) {
            val vectors = embedder.embedDocuments(batch.map { it.value })
            vectors.firstOrNull { it.size > MAX_DIMENSIONS }?.let {
                throw EmbeddingException(
                    "${embedder.model} gives ${it.size} dimensions; the index takes $MAX_DIMENSIONS",
                )
            }
            for ((entry, vector) in batch.zip(vectors)) {
                cache.put(entry.key, vector)
                lookup.found[entry.key] = vector
            }
            done += batch.size
            progress(done, total)
        }
    }

    /**
     * The best [limit] documents for [query]. With [only], just the documents with those keys take
     * part, in the full-text and the vector ranking alike: the gateway passes what a client may
     * see, so nothing else takes a slot or shifts a rank. With [prefix], as the web app
     * searches while the owner types, the query's last word also matches the start of a word.
     */
    fun search(
        query: String,
        limit: Int = 10,
        only: Set<String>? = null,
        prefix: Boolean = false,
    ): List<SearchHit> {
        if (!exists) return emptyList()
        if (only != null && only.isEmpty()) return emptyList()
        val filter = only?.let { keys -> TermInSetQuery(KEY, keys.sorted().map { BytesRef(it) }) }
        val built =
            buildQuery(query, prefix)?.let { q ->
                if (filter == null) {
                    q
                } else {
                    BooleanQuery
                        .Builder()
                        .add(q, Occur.MUST)
                        .add(filter, Occur.FILTER)
                        .build()
                }
            }
        FSDirectory.open(dir).use { directory ->
            val signature = signatureOf(directory)
            DirectoryReader.open(directory).use { reader ->
                val searcher = IndexSearcher(reader)
                val e = embedder
                if (e == null || signature != e.signature) {
                    if (e !=
                        null
                    ) {
                        warning =
                            "full text only: no vectors from ${e.model} in the index yet " +
                            "(the server builds them in the background; chiro reindex builds them now)"
                    }
                    if (built == null) return emptyList()
                    return searcher.search(built, limit).scoreDocs.map { hitOf(searcher, it.doc, it.score) }
                }
                warning = null
                val text =
                    built?.let { q ->
                        searcher.search(q, CANDIDATES).scoreDocs.map { hitOf(searcher, it.doc, it.score) }
                    }
                val similar =
                    try {
                        nearest(
                            searcher,
                            e.embedQuery(query),
                            CANDIDATES,
                            filter,
                        ).filter { it.score >= e.minSimilarity }
                    } catch (ex: EmbeddingException) {
                        warning = "full text only: ${ex.message}"
                        emptyList()
                    }
                return fuse(text.orEmpty(), similar).take(limit)
            }
        }
    }

    /**
     * The documents whose chunks lie nearest to [query], best first, scored by cosine similarity,
     * without the threshold [search] applies. For measuring; empty without vectors.
     */
    fun similar(
        query: String,
        limit: Int = 10,
    ): List<SearchHit> {
        val e = embedder ?: return emptyList()
        if (!hasVectors) return emptyList()
        FSDirectory.open(dir).use { directory ->
            DirectoryReader.open(directory).use { reader ->
                return nearest(IndexSearcher(reader), e.embedQuery(query), limit)
            }
        }
    }

    private fun nearest(
        searcher: IndexSearcher,
        vector: FloatArray,
        limit: Int,
        filter: Query? = null,
    ): List<SearchHit> {
        // Several chunks of one document may come back; it counts once, with its best chunk.
        val best = LinkedHashMap<String, SearchHit>()
        for (hit in searcher.search(KnnFloatVectorQuery(VECTOR, vector, CHUNKS, filter), CHUNKS).scoreDocs) {
            // DOT_PRODUCT scores unit vectors as (1 + cosine) / 2.
            val found = hitOf(searcher, hit.doc, 2 * hit.score - 1)
            best.putIfAbsent(found.key, found)
            if (best.size == limit) break
        }
        return best.values.toList()
    }

    private fun hitOf(
        searcher: IndexSearcher,
        doc: Int,
        score: Float,
    ): SearchHit =
        searcher.storedFields().document(doc).let { SearchHit(it.get(KEY), it.get(PATH), it.get(TITLE), score) }

    private fun signatureOf(directory: FSDirectory): String? =
        runCatching { DirectoryReader.listCommits(directory).last().userData[SIGNATURE] }.getOrNull()

    /**
     * Reciprocal rank fusion: each list adds 1 / (k + rank) for a document. Ties keep the order in
     * which documents first appear, full text first.
     */
    private fun fuse(vararg lists: List<SearchHit>): List<SearchHit> {
        val scores = LinkedHashMap<String, Float>()
        val hits = HashMap<String, SearchHit>()
        for (list in lists) {
            list.forEachIndexed { rank, hit ->
                scores.merge(hit.key, 1f / (RRF_K + rank + 1), Float::plus)
                hits.putIfAbsent(hit.key, hit)
            }
        }
        return scores.entries.sortedByDescending { it.value }.map { (key, score) ->
            hits.getValue(key).copy(score = score)
        }
    }

    private fun buildQuery(
        text: String,
        prefix: Boolean = false,
    ): Query? {
        val clauses = mutableListOf<Query>()

        fun add(
            analyzer: Analyzer,
            field: String,
            boost: Float,
        ) {
            QueryBuilder(
                analyzer,
            ).createBooleanQuery(field, text, Occur.SHOULD)?.let { clauses += BoostQuery(it, boost) }
        }
        add(GERMAN, TITLE_DE, 3f)
        add(ENGLISH, TITLE_EN, 3f)
        add(GERMAN, META_DE, 2f)
        add(GERMAN, TEXT_DE, 1f)
        add(ENGLISH, TEXT_EN, 1f)
        // Parts of compound words: a query word matches a word of the document that holds all its
        // 4-grams, "Steuer" in "Hundesteuerbescheid". A word's grams share its position, so a
        // phrase of them all at one position asks for one word; grams found in different words
        // of a long document do not count.
        for (word in words(text).filter { it.length >= 5 }) {
            val grams = analyze(GRAM_ANALYZER, word).distinct()
            if (grams.isEmpty()) continue
            val inOneWord = PhraseQuery.Builder().apply { grams.forEach { add(Term(GRAMS, it), 0) } }.build()
            clauses += BoostQuery(inOneWord, 0.6f)
        }
        // While typing: the last word, perhaps not finished, also matches the start of a
        // word of the title and the description, "impf" in "Impfbescheinigung". Constant scores,
        // below a whole word's match in the title.
        if (prefix) {
            startOf(text)?.let { start ->
                clauses += BoostQuery(PrefixQuery(Term(TITLE_DE, start)), PREFIX_TITLE)
                clauses += BoostQuery(PrefixQuery(Term(META_DE, start)), PREFIX_META)
            }
        }
        if (clauses.isEmpty()) return null
        return BooleanQuery.Builder().apply { clauses.forEach { add(it, Occur.SHOULD) } }.build()
    }

    /**
     * The query's last word as the German fields hold the start of a word: lower case, umlauts
     * folded (the stemmer only shortens a word's end). Null for a stop word or a word shorter than
     * [MIN_PREFIX], which would match too much.
     */
    private fun startOf(text: String): String? {
        val word = words(text).lastOrNull() ?: return null
        if (word.length < MIN_PREFIX || GermanAnalyzer.getDefaultStopSet().contains(word)) return null
        return analyze(PREFIX_ANALYZER, word).singleOrNull()
    }

    private fun words(text: String) = analyze(StandardAnalyzer(), text)

    private fun analyze(
        analyzer: Analyzer,
        text: String,
    ): List<String> =
        analyzer.tokenStream("q", text).use { stream ->
            val term = stream.addAttribute(CharTermAttribute::class.java)
            stream.reset()
            buildList {
                while (stream.incrementToken()) add(term.toString())
                stream.end()
            }
        }

    companion object {
        /** Characters per text chunk, and how many chunks of one document get a vector. */
        const val CHUNK_CHARS = 1000
        const val MAX_CHUNKS = 24

        /** How deep each ranking goes before fusion, and the usual RRF constant. */
        private const val CANDIDATES = 50
        private const val CHUNKS = 200
        private const val RRF_K = 60

        /**
         * The folder whose note says `search: metadata` for the vault folder [folder]: itself or
         * one above it, the highest if several do; null when its documents' text is searched. Like
         * `tier`, it holds for everything below. The inbox is never metadata-only.
         */
        fun metadataOnlyBy(
            folder: String,
            folderNotes: Map<String, FolderNote>,
        ): String? {
            val location = Location.of(folder)
            if (location.zone != Location.Zone.VAULT) return null
            return location.chain.firstOrNull { folderNotes[it]?.searchMetadata == true }
        }

        /**
         * What a document is embedded as: its description (title, correspondent, type, folders,
         * tags), then its text in chunks of about [CHUNK_CHARS] characters, each led by the title.
         */
        internal fun chunks(
            title: String,
            described: String,
            text: String,
        ): List<String> {
            val pieces = mutableListOf<String>()
            val current = StringBuilder()
            for (word in text.split(WHITESPACE)) {
                if (word.isEmpty()) continue
                if (current.isNotEmpty() && current.length + 1 + word.length > CHUNK_CHARS) {
                    pieces += current.toString()
                    current.clear()
                    if (pieces.size == MAX_CHUNKS) break
                }
                if (current.isNotEmpty()) current.append(' ')
                current.append(word)
            }
            if (current.isNotEmpty() && pieces.size < MAX_CHUNKS) pieces += current.toString()
            return listOf(described) + pieces.map { "$title\n\n$it" }
        }

        /** Lucene's default vector format takes at most this many dimensions. */
        private const val MAX_DIMENSIONS = 1024

        /** Chunks embedded and cached together: about a minute of work on the server. */
        private const val CACHE_BATCH = 64

        private val WHITESPACE = Regex("""\s+""")
        private const val VECTOR = "vector"
        private const val SIGNATURE = "embedder"
        private const val KEY = "key"
        private const val PATH = "path"
        private const val TITLE = "title"
        private const val TITLE_DE = "title_de"
        private const val TITLE_EN = "title_en"
        private const val META_DE = "meta_de"
        private const val TEXT_DE = "text_de"
        private const val TEXT_EN = "text_en"
        private const val GRAMS = "grams"
        private const val TAG = "tag"
        private val NUMBER = Regex("""^[\d.\-]+ """)

        private val GERMAN = GermanAnalyzer()
        private val ENGLISH = EnglishAnalyzer()

        /** The shortest start of a word that matches as one, and its weights. */
        const val MIN_PREFIX = 3
        private const val PREFIX_TITLE = 2f
        private const val PREFIX_META = 1.5f

        /** A word as the German fields hold its start: lower case, German-normalised, not stemmed. */
        private val PREFIX_ANALYZER =
            object : Analyzer() {
                override fun createComponents(fieldName: String): TokenStreamComponents {
                    val source = StandardTokenizer()
                    return TokenStreamComponents(source, GermanNormalizationFilter(LowerCaseFilter(source)))
                }
            }

        /** Lower-cased, German-normalised (ä→a, ß→ss) 4-grams. */
        private val GRAM_ANALYZER =
            object : Analyzer() {
                override fun createComponents(fieldName: String): TokenStreamComponents {
                    val source = StandardTokenizer()
                    var stream: TokenStream = LowerCaseFilter(source)
                    stream = GermanNormalizationFilter(stream)
                    stream = NGramTokenFilter(stream, 4, 4, false)
                    return TokenStreamComponents(source, stream)
                }
            }

        private val INDEX_ANALYZER =
            PerFieldAnalyzerWrapper(
                GERMAN,
                mapOf(TITLE_EN to ENGLISH, TEXT_EN to ENGLISH, GRAMS to GRAM_ANALYZER),
            )
    }
}
