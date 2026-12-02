package chiro.core.init

import chiro.core.vault.CacheDir
import chiro.core.vault.VaultScanner
import java.nio.file.Files
import java.nio.file.Path

/**
 * What the folder chiro is pointed at holds (docs/vault-format.md): a vault, nothing yet, or
 * someone's files. chiro works in a vault, makes one in an empty folder, and writes nothing into
 * the third kind: no `.chiro/`, no notes files, no folder notes, no index.
 */
enum class VaultFolder {
    /**
     * Missing, empty, or holding nothing but chiro's cache `.chiro/` and what file systems and
     * operating systems put into a folder by themselves: a new vault may be made in it.
     */
    BLANK,

    /** A chiro vault: `00-09 …/01 …/policies.yaml`. Its `.chiro/` may be missing; chiro makes it again. */
    VAULT,

    /** Holds files, but no vault: chiro writes nothing into it. */
    FOREIGN,
    ;

    companion object {
        /** The one sentence every part of chiro says about a [FOREIGN] folder, before what to do. */
        const val NOT_A_VAULT = "holds files but is no chiro vault"

        /** Where the marker lies, as the messages name it. */
        const val MARKER = "00-09 …/01 …/policies.yaml"

        /** What a [FOREIGN] folder's messages advise, for the server and the CLI alike. */
        const val ADVICE = "Point chiro at an empty folder, or import this one with chiro import, which only reads it."

        /** How many of a [FOREIGN] folder's names its message shows. */
        private const val SHOWN = 3

        fun of(root: Path): VaultFolder =
            when {
                VaultInitializer.isVault(root) -> VAULT
                VaultInitializer.isBlank(root) -> BLANK
                else -> FOREIGN
            }

        /**
         * Whether [name], at a folder's top level, counts for nothing when chiro asks whether the
         * folder is empty: its cache, `lost+found`, and what the operating system writes by itself
         * (`.DS_Store`, `Thumbs.db`, …).
         */
        fun countsForNothing(name: String): Boolean =
            name == CacheDir.NAME || name == VaultScanner.LOST_AND_FOUND || VaultScanner.isOsMetadata(name)

        /**
         * Why chiro leaves [root] alone, naming a few of what it holds: `/vault holds files but is
         * no chiro vault (no 00-09 …/01 …/policies.yaml; it holds a.pdf, Letters and 3 more)`;
         * null unless it is [FOREIGN]. Callers add what to do.
         */
        fun refusal(root: Path): String? {
            if (of(root) != FOREIGN) return null
            return "$root $NOT_A_VAULT (no $MARKER; it holds ${holds(root)})"
        }

        /** A few of the names in [root] that make it no empty folder. */
        private fun holds(root: Path): String {
            val names =
                runCatching {
                    Files.list(root).use { files ->
                        files
                            .map { it.fileName.toString() }
                            .filter { !countsForNothing(it) }
                            .sorted()
                            .toList()
                    }
                }.getOrDefault(emptyList())
            if (names.isEmpty()) return "files chiro cannot read"
            val shown = names.take(SHOWN).joinToString(", ")
            return if (names.size > SHOWN) "$shown and ${names.size - SHOWN} more" else shown
        }
    }
}

/**
 * A vault's work refused on a folder that is no vault: chiro writes nothing into it.
 * [message] says why and what to do.
 */
class NotAVault(
    val folder: Path,
    message: String,
) : IllegalStateException(message) {
    companion object {
        /** The refusal for [folder], or null when chiro may work there. */
        fun of(folder: Path): NotAVault? =
            VaultFolder.refusal(folder)?.let {
                NotAVault(folder, "$it, so chiro writes nothing into it. ${VaultFolder.ADVICE}")
            }
    }
}
