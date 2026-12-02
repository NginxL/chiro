package chiro.core.intake

import chiro.core.text.TextExtractor
import chiro.core.vault.Document
import chiro.core.vault.VaultSnapshot
import java.nio.file.Path
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * The suggester's examples: the vault's filed documents, each with the head of its text
 * ([Suggester.TEXT] characters), kept in memory and brought up to date one document at a time.
 * A document's text is read again only when its bytes, its notes file or its folder's
 * `search` setting changed; its metadata is always the snapshot's. Below a folder note with
 * `search: metadata` a document teaches by its metadata alone, and its text is never
 * read.
 *
 * A PDF's text comes from the search index's text cache ([texts], `.chiro/text/`), found by the hash
 * the scan already has: a filed PDF is not opened at all. A PDF the cache lacks is read and cached
 * at once when there is no [background]: a `chiro` command waits for it anyway. With a [background]
 * (the server), its example goes without text for now, and the background reads it, so an upload
 * never waits for the vault's PDFs.
 */
class ExampleStore(
    root: Path,
    texts: Path,
    private val background: Executor? = null,
) {
    private val logger = System.getLogger("chiro.intake")
    private val extractor = TextExtractor(root, texts)

    /** What a document's text depends on, besides its path: when it changes, the text is read again. */
    private data class Key(
        val hash: String?,
        val notesSize: Long?,
        val metadataOnly: Boolean,
    )

    private class Entry(
        val key: Key,
        val text: String,
        /** False for a PDF the cache did not have yet: it is looked up again until the background read it. */
        val complete: Boolean,
    )

    /** By the document's path. */
    private val entries = HashMap<String, Entry>()

    /** The examples [of] made last, and the snapshot they are for: a second call with it costs nothing. */
    private var last: Pair<VaultSnapshot, List<Example>>? = null

    /** The newest snapshot the background should complete; requests fold into one round. */
    private val wanted = AtomicReference<VaultSnapshot?>(null)

    private val reads = AtomicInteger()

    /** How many texts the store has read so far, from the cache or the file: tests check reuse with it. */
    val read: Int get() = reads.get()

    /** How many PDFs the store has parsed because the cache lacked their text. */
    val parsed: Int get() = extractor.parsed

    /**
     * The examples for [snapshot]: those of the last call, with the texts of new and changed
     * documents read now. Without a [background] the PDFs the cache lacks are read and cached here
     * and the examples are complete; with one, they have no text until the background has read
     * them.
     */
    fun of(snapshot: VaultSnapshot): List<Example> = build(snapshot, schedule = true)

    @Synchronized
    private fun build(
        snapshot: VaultSnapshot,
        schedule: Boolean,
    ): List<Example> {
        last?.let { (seen, examples) -> if (seen === snapshot) return examples }
        val filed = Suggester.filed(snapshot)
        var incomplete = false
        val examples =
            filed.map { document ->
                val key = keyOf(document, snapshot)
                val entry =
                    entries[document.path]?.takeIf { it.key == key && it.complete }
                        ?: read(document, key, parse = background == null).also { entries[document.path] = it }
                if (!entry.complete) incomplete = true
                Suggester.example(document, entry.text)
            }
        entries.keys.retainAll(filed.mapTo(HashSet()) { it.path })
        last = snapshot to examples
        if (incomplete && schedule) refreshLater(snapshot)
        return examples
    }

    /**
     * Brings the examples up to [snapshot] and reads the PDFs the cache lacked, outside the lock: a
     * request meanwhile gets the examples as they are. The server calls it on a thread of its own
     * ([refreshLater]).
     */
    fun refresh(snapshot: VaultSnapshot) {
        build(snapshot, schedule = false)
        val missing =
            synchronized(this) {
                Suggester.filed(snapshot).mapNotNull { d ->
                    entries[d.path]?.takeIf { !it.complete }?.let { d to it.key }
                }
            }
        if (missing.isEmpty()) return
        for ((document, key) in missing) {
            val entry = read(document, key, parse = true)
            synchronized(this) {
                if (entries[document.path]?.key == key) entries[document.path] = entry
                last = null
            }
        }
        build(snapshot, schedule = false)
    }

    /** [refresh] on the [background], for the newest snapshot asked for; nothing without one. */
    fun refreshLater(snapshot: VaultSnapshot) {
        val pool = background ?: return
        if (wanted.getAndSet(snapshot) != null) return
        try {
            pool.execute {
                val newest = wanted.getAndSet(null) ?: return@execute
                runCatching { refresh(newest) }.onFailure {
                    logger.log(
                        System.Logger.Level.WARNING,
                        "suggester examples not refreshed; the next change tries again",
                        it,
                    )
                }
            }
        } catch (_: RejectedExecutionException) {
            wanted.set(null)
        }
    }

    private fun keyOf(
        document: Document,
        snapshot: VaultSnapshot,
    ) = Key(
        hash = snapshot.hashes[document.path],
        // A Markdown document's notes are the document itself: its hash covers them.
        notesSize = document.notesPath?.takeIf { it != document.path }?.let { snapshot.sizes[it] },
        metadataOnly = Suggester.metadataOnly(document, snapshot),
    )

    private fun read(
        document: Document,
        key: Key,
        parse: Boolean,
    ): Entry {
        if (key.metadataOnly) return Entry(key, "", complete = true)
        reads.incrementAndGet()
        val text = extractor.head(document, Suggester.TEXT, key.hash, parse)
        return Entry(key, text.orEmpty(), complete = text != null)
    }
}
