package chiro.core.gateway

import kotlinx.serialization.Serializable

/**
 * Something in the archive the owner points a client at, as a message of the Chat page does with
 * what is attached to it: a document, or a folder. It names the thing and releases nothing of it.
 */
@Serializable
data class Reference(
    /** [DOCUMENT] or [FOLDER]. */
    val kind: String,
    /** A document's id, or a folder's path in the vault. */
    val target: String,
) {
    companion object {
        const val DOCUMENT = "document"
        const val FOLDER = "folder"
    }
}

/** What one client may have of a [Reference], as the gate decides it now. */
data class Referred(
    val reference: Reference,
    /** [FULL], [REDACTED], [APPROVAL] or [HIDDEN]. A folder the client may browse is [FULL]. */
    val access: String,
    /**
     * How the client is told of it: a document's id, a folder's Johnny.Decimal number, or without
     * one its path as the client reads it. Null when the client may not see it: then it learns
     * neither an id nor a name.
     */
    val handle: String? = null,
    /** For a folder the client may browse: how many documents in and below it the client sees. */
    val documents: Int? = null,
) {
    companion object {
        /** Its text is released as it is. */
        const val FULL = "full"

        /** Its text is released with personal data replaced. */
        const val REDACTED = "redacted"

        /** Its text waits for the owner's approval. */
        const val APPROVAL = "approval"

        /** The client does not see it, or the archive has it no more: the two look the same. */
        const val HIDDEN = "hidden"
    }
}
