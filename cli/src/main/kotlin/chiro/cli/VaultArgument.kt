package chiro.cli

import chiro.core.init.VaultFolder
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.validate
import com.github.ajalt.clikt.parameters.types.path
import java.nio.file.Path

/**
 * The VAULT argument of a command that works on a vault: a folder that holds one, or an empty one.
 * A folder of someone's files is refused before the command reads or writes anything.
 */
internal fun CliktCommand.vaultArgument() =
    argument("VAULT", help = VAULT_HELP)
        .path(mustExist = true, canBeFile = false)
        .validate { requireVault(it) }

/** Refuses [folder] with exit 2, as wrong usage, when it holds files but no vault: chiro writes nothing into it. */
internal fun requireVault(folder: Path) {
    VaultFolder.refusal(folder)?.let {
        throw CliktError("$it, so chiro writes nothing into it. $WHAT_TO_DO", statusCode = 2)
    }
}

/** What the CLI advises for a folder that is no vault. */
internal const val WHAT_TO_DO =
    "chiro init makes a vault in an empty folder; chiro import <source> <vault> brings this folder's files into " +
        "one and only reads them."
