package chiro.core.vault

import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * When a document was filed: the time it last came into its ID folder,
 * from the inbox, from another ID folder, or straight into it. "Filed lately" lists by it.
 */
object Filed {
    /** The notes file's key. */
    const val KEY = "filed"

    /**
     * Whether a document that moves from folder [from] to folder [to] (vault-relative) is filed by
     * it: it comes into an ID folder it was not in. Not a rename in its folder, not a move between
     * the folders inside one ID folder, and not a folder renamed with its number kept.
     */
    fun isFiling(
        from: String,
        to: String,
    ): Boolean {
        val target = Location.of(to)
        val id = target.id?.code ?: return false
        if (target.zone != Location.Zone.VAULT) return false
        val source = Location.of(from)
        return source.zone != Location.Zone.VAULT || source.id?.code != id
    }

    /** Whether [folder] is an ID folder, or a folder inside one: where a document is filed. */
    fun inIdFolder(folder: String): Boolean =
        Location.of(folder).let { it.zone == Location.Zone.VAULT && it.id != null }

    /**
     * When [meta]'s document was last filed: its `filed`, else `added`, which is the filing time of
     * one that came straight into its ID folder or was filed before chiro wrote `filed`. Null when
     * it has neither.
     */
    fun at(meta: NotesMeta): Instant? = instant(meta.raw[KEY]) ?: added(meta)

    /** When chiro first saw [meta]'s document (`added`); null when it has none chiro can read. */
    fun added(meta: NotesMeta): Instant? = instant(meta.raw["added"])

    /** An RFC 3339 date-time as the notes file has it; null for anything else. */
    fun instant(value: Any?): Instant? =
        (value as? String)?.let {
            runCatching { OffsetDateTime.parse(it).toInstant() }.getOrNull()
                ?: runCatching { Instant.parse(it) }.getOrNull()
        }

    /** [at] as chiro writes `added` and `filed`: to the second, with the offset of [zone]. */
    fun format(
        at: Instant,
        zone: ZoneId,
    ): String = OffsetDateTime.ofInstant(at, zone).withNano(0).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)

    /**
     * Filed most recently first, by [at]. The same time: the newer id first (a ULID begins with its
     * time), then by path. Documents with no time come last.
     */
    val NEWEST_FIRST: Comparator<Document> =
        compareByDescending<Document, Instant?>(nullsFirst()) { at(it.meta) }
            .thenByDescending { it.meta.id.orEmpty() }
            .thenBy { it.path }
}
