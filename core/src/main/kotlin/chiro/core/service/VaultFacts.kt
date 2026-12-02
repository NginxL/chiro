package chiro.core.service

import chiro.core.ocr.OcrCheck
import chiro.core.ocr.OcrNeeds
import chiro.core.vault.Document
import chiro.core.vault.Location
import chiro.core.vault.VaultSnapshot
import kotlinx.serialization.Serializable

/**
 * A few facts about the vault for its owner, from the snapshot the server holds and the
 * OCR page's cache: nothing is read from disk for them. The AI gateway's `vault_info` gives a
 * client only what it may see, worked out there.
 */
@Serializable
data class VaultFacts(
    val areas: Int,
    val categories: Int,
    val ids: Int,
    val filed: Int,
    val inbox: Int,
    val trash: Int,
    /** Bytes of the documents with their notes files, per zone. */
    val filedBytes: Long,
    val inboxBytes: Long,
    val trashBytes: Long,
    /** Every file of the vault, `.chiro/` aside. */
    val totalBytes: Long,
    /** Filed documents by kind: `pdf`, `image`, `markdown`, `other`. */
    val kinds: Map<String, Int>,
    /** How many document types the filed documents have. */
    val types: Int,
    /** The oldest and newest `date` of a filed document. */
    val oldest: String? = null,
    val newest: String? = null,
    /** Text of filed scans and images. */
    val text: TextCoverage,
    /** The vault format and the `chiro` versions its notes files carry, with their counts. */
    val format: String = FORMAT,
    val notesVersions: Map<String, Int> = emptyMap(),
) {
    /** Filed PDFs and images by what they have for text. */
    @Serializable
    data class TextCoverage(
        /** Filed PDFs and images. */
        val files: Int,
        /** With a text layer of their own. */
        val withText: Int,
        /** Text from chiro's OCR (`ocr: true`). */
        val ocr: Int,
        /** OCR ran and found none (`ocr: false`). */
        val noText: Int,
        /** Scans and images without text yet: the OCR page lists them. */
        val needOcr: Int,
        /** Not looked at yet: the OCR page's check reads them in the background. */
        val unchecked: Int,
    )

    companion object {
        /** The vault format this chiro writes: `docs/vault-format.md`. */
        const val FORMAT = "v0"

        fun of(
            snapshot: VaultSnapshot,
            needs: OcrNeeds? = null,
        ): VaultFacts {
            val byZone = snapshot.documents.groupBy { it.location.zone }
            val filed = byZone[Location.Zone.VAULT].orEmpty()
            val folders =
                (snapshot.folderNotes.keys + snapshot.documents.flatMap { it.location.chain })
                    .filter { Location.of(it).zone == Location.Zone.VAULT }
                    .toSet()
                    .groupingBy { Location.of(it).level }
                    .eachCount()

            fun bytes(documents: List<Document>): Long =
                documents.sumOf { d ->
                    (snapshot.sizes[d.path] ?: 0L) +
                        (d.notesPath?.takeIf { it != d.path }?.let { snapshot.sizes[it] } ?: 0L)
                }
            val files = filed.filter { it.kind == Document.Kind.FILE && (isPdf(it) || OcrCheck.isImage(it.fileName)) }
            val dates = filed.mapNotNull { it.meta.date }
            return VaultFacts(
                areas = folders["area"] ?: 0,
                categories = folders["category"] ?: 0,
                ids = folders["id"] ?: 0,
                filed = filed.size,
                inbox = byZone[Location.Zone.INBOX].orEmpty().size,
                trash = byZone[Location.Zone.TRASH].orEmpty().size,
                filedBytes = bytes(filed),
                inboxBytes = bytes(byZone[Location.Zone.INBOX].orEmpty()),
                trashBytes = bytes(byZone[Location.Zone.TRASH].orEmpty()),
                totalBytes = snapshot.sizes.values.sum(),
                kinds = filed.groupingBy { kindOf(it) }.eachCount().toSortedMap(),
                types = filed.mapNotNull { it.meta.type }.toSet().size,
                oldest = dates.minOrNull()?.toString(),
                newest = dates.maxOrNull()?.toString(),
                text = text(files, snapshot, needs),
                notesVersions =
                    snapshot.documents
                        .filter { it.kind == Document.Kind.FILE }
                        .mapNotNull { it.meta.version?.toString() }
                        .groupingBy { it }
                        .eachCount()
                        .toSortedMap(),
            )
        }

        private fun text(
            files: List<Document>,
            snapshot: VaultSnapshot,
            needs: OcrNeeds?,
        ): TextCoverage {
            var withText = 0
            var ocr = 0
            var noText = 0
            var needOcr = 0
            var unchecked = 0
            for (d in files) {
                when (d.meta.ocr) {
                    true -> ocr++
                    false -> noText++
                    null -> {
                        val entry = snapshot.hashes[d.path]?.let { needs?.get(it) }
                        when {
                            entry == null -> unchecked++
                            entry.need == null -> withText++
                            else -> needOcr++
                        }
                    }
                }
            }
            return TextCoverage(files.size, withText, ocr, noText, needOcr, unchecked)
        }

        private fun isPdf(d: Document) = d.fileName.endsWith(".pdf", ignoreCase = true)

        private fun kindOf(d: Document): String =
            when {
                d.kind == Document.Kind.MARKDOWN -> "markdown"
                isPdf(d) -> "pdf"
                OcrCheck.isImage(d.fileName) -> "image"
                else -> "other"
            }
    }
}
