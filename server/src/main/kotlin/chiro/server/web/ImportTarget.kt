package chiro.server.web

import chiro.core.init.StarterScheme
import chiro.core.init.VaultInitializer
import chiro.core.service.VaultService
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.Serializable
import java.nio.file.Files
import java.nio.file.Path

/** How an import makes the vault while the folder holds none, as its preview shows it. */
@Serializable
data class NewVaultView(
    /** `source`: the source's Johnny.Decimal folders; `starter`: the starter structure. */
    val from: String,
    /** The source's Johnny.Decimal categories; none means it has no such tree. */
    val categories: Int,
    /** `de` or `en`: the System area's names, and the starter structure's. */
    val language: String,
)

/**
 * The vault an import makes, as `chiro import` makes one in an empty folder: from the
 * source's Johnny.Decimal folders, or from the starter scheme when it has none or the owner asks
 * for it.
 */
internal class NewVault(
    private val source: Path,
    val view: NewVaultView,
) {
    fun make(root: Path) {
        val initializer = VaultInitializer(StarterScheme.bundled(view.language))
        if (view.from == "source") initializer.initFrom(root, source) else initializer.init(root)
    }

    companion object {
        fun of(
            source: Path,
            structure: String?,
            language: String?,
        ): NewVault {
            val lang = language?.ifBlank { null } ?: "de"
            if (lang !in listOf("de", "en")) {
                throw ApiException(HttpStatusCode.BadRequest, "A new vault is in German (de) or English (en).")
            }
            val categories = VaultInitializer.categoriesIn(source)
            val from =
                when (structure?.ifBlank { null }) {
                    null -> if (categories > 0) "source" else "starter"
                    "source" ->
                        if (categories > 0) {
                            "source"
                        } else {
                            throw ApiException(
                                HttpStatusCode.BadRequest,
                                "The folder has no Johnny.Decimal folders to take the vault's structure from.",
                            )
                        }
                    "starter" -> "starter"
                    else ->
                        throw ApiException(
                            HttpStatusCode.BadRequest,
                            "A new vault takes the folder's structure or the starter structure.",
                        )
                }
            return NewVault(source, NewVaultView(from, categories, lang))
        }
    }
}

/**
 * Runs [block] on the vault an import goes into: the vault itself, or, while the folder holds none,
 * a scratch vault made as the import would make it and deleted afterwards, as `chiro import
 * --dry-run` previews. Nothing is written to the vault folder here.
 */
internal fun <T> onTarget(
    context: OwnerContext,
    source: Path,
    request: MappingRequest,
    block: (VaultService, NewVault?) -> T,
): T {
    if (!context.setup.blank) {
        if (!request.structure.isNullOrBlank() || !request.language.isNullOrBlank()) {
            throw ApiException(
                HttpStatusCode.BadRequest,
                "This chiro has a vault: structure and language apply only when an import makes the vault.",
            )
        }
        return block(context.vault, null)
    }
    val newVault = NewVault.of(source, request.structure, request.language)
    val scratch = Files.createTempDirectory("chiro-new-vault")
    try {
        val root = scratch.resolve("vault")
        newVault.make(root)
        val service = VaultService(root, embedder = null, repair = false).also { it.sync() }
        return block(service, newVault)
    } finally {
        scratch.toFile().deleteRecursively()
    }
}
