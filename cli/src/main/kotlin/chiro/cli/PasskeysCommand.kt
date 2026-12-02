package chiro.cli

import chiro.core.config.DataDir
import chiro.core.owner.Passkeys
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.option
import java.nio.file.Path

/**
 * `chiro passkeys`: the owner's sign-in to the web app, on the server's shell. It makes
 * the link that enrolls the first passkey, and lists and removes passkeys for recovery.
 */
class PasskeysCommand : CliktCommand(name = "passkeys") {
    override fun help(context: Context) =
        "The owner's passkeys for the web app.\n\n" +
            "A link that enrolls one (the first one, or after losing all), list them, remove one, sign every " +
            "browser out."

    override fun run() = Unit
}

/** Where the passkeys of [vault] are kept, and, when that is the vault's own cache, what to do on a server. */
private fun CliktCommand.whereKept(vault: Path) {
    val data = DataDir.locate()
    echo("Passkeys are kept in ${DataDir.state(vault, data).resolve("passkeys")}.")
    if (data == null) {
        echo(
            "There is no data folder here (CHIRO_DATA). If the server has one, run this in its container " +
                "instead: docker exec <container> chiro passkeys …",
        )
    }
}

fun passkeysCommand() =
    PasskeysCommand().subcommands(PasskeysEnroll(), PasskeysList(), PasskeysRemove(), PasskeysSignOut())

class PasskeysEnroll : CliktCommand(name = "enroll") {
    override fun help(context: Context) =
        "Print a link that enrolls one passkey.\n\n" +
            "It works once, within ten minutes, in the browser that opens it. The page needs chiro's https " +
            "address (CHIRO_PUBLIC_URL), or localhost."

    private val vault by vaultArgument()
    private val name by option(
        "--name",
        help = "What the passkey is, e.g. \"Laptop\"; the web app lists it so (default: Passkey)",
    ).default("Passkey")

    override fun run() {
        val base =
            System
                .getenv("CHIRO_PUBLIC_URL")
                ?.trim()
                ?.trimEnd('/')
                ?.ifEmpty { null }
        val code = Passkeys.of(vault).enrollCode(name)
        if (base == null || !(base.startsWith("https://") || base.startsWith("http://localhost"))) {
            echo(
                "CHIRO_PUBLIC_URL is ${base ?: "not set"}: passkeys need chiro's https address (docs/install.md, " +
                    "step 4).",
                err = true,
            )
        }
        echo("Open this in the browser that should hold the passkey (once, within ten minutes):")
        echo("")
        echo("    ${base ?: "https://<chiro's address>"}/enroll?code=$code")
        echo("")
        whereKept(vault)
    }
}

class PasskeysList : CliktCommand(name = "list") {
    override fun help(context: Context) = "List the passkeys, and how many browsers are signed in."

    private val vault by vaultArgument()

    override fun run() {
        val store = Passkeys.of(vault)
        val all = store.all()
        if (all.isEmpty()) echo("No passkeys. Enroll one with: chiro passkeys enroll $vault --name <this device>")
        all.forEach {
            echo(
                "  ${it.id.take(12)}  ${it.name}  enrolled ${it.created}, last used ${it.lastUsed ?: "never"}",
            )
        }
        val sessions = store.sessions()
        echo("${plural(sessions.size, "browser")} signed in.")
        whereKept(vault)
    }
}

class PasskeysRemove : CliktCommand(name = "remove") {
    override fun help(context: Context) = "Remove a passkey and sign out its sessions, e.g. of a lost phone."

    private val vault by vaultArgument()
    private val id by argument(
        "PASSKEY",
        help = "Its id as chiro passkeys list shows it (12 characters), or the first 8 of them",
    )

    override fun run() {
        val removed =
            Passkeys.of(vault).remove(id)
                ?: throw CliktError("No passkey starts with $id, or more than one does.", statusCode = 2)
        echo("Removed ${removed.name}; the browsers it signed in are signed out.")
    }
}

class PasskeysSignOut : CliktCommand(name = "sign-out") {
    override fun help(context: Context) = "Sign every browser out; the passkeys stay."

    private val vault by vaultArgument()

    override fun run() {
        echo("Signed out ${plural(Passkeys.of(vault).endSessions(), "browser")}.")
    }
}
