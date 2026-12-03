package chiro.cli

import chiro.core.chat.ChatClient
import chiro.core.clients.ApiClient
import chiro.core.clients.ClientAdmin
import chiro.core.clients.Trust
import chiro.core.clients.WriteMode
import chiro.core.pii.PiiDetector
import chiro.core.policy.Policies
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.required
import com.github.ajalt.clikt.parameters.types.choice

/** `chiro clients`: who may connect to the gateway and what they may see. */
class ClientsCommand : CliktCommand(name = "clients") {
    override fun help(context: Context) =
        "AI clients: add, list, revoke, set what they see.\n\n" +
            "An AI client connects to chiro's MCP gateway with a token, which add shows once. Its tier limit " +
            "says which documents it sees; writes says whether it may propose plans."

    override fun run() = Unit
}

fun clientsCommand() =
    ClientsCommand().subcommands(ClientsList(), ClientsAdd(), ClientsRevoke(), ClientsLimit(), ClientsWrites())

private fun <T> admin(block: () -> T): T =
    try {
        block()
    } catch (e: IllegalArgumentException) {
        throw CliktError(e.message, statusCode = 2)
    } catch (e: IllegalStateException) {
        throw CliktError(e.message, statusCode = 2)
    }

private fun ApiClient.short() = id.takeLast(6)

private fun ApiClient.describe(
    policies: Policies,
    redacts: Boolean,
): String {
    // A chat of the web app's Chat page is a client like the ones that connect; chiro's own
    // classifier never passes the gate.
    val chat = kind == ChatClient.KIND
    if (kind != null && !chat) return "$kind, not an AI client"
    val served = limit(policies, redacts)
    val limit =
        when {
            tierLimit == null -> "limit $served (none set)"
            tierLimit != served -> "limit $tierLimit, but sees up to $served (no PII detector)"
            else -> "limit $served"
        }
    return (if (chat) "chat, " else "") + "${trust.wire}, $limit, writes ${writeMode.wire}"
}

class ClientsList : CliktCommand(name = "list") {
    override fun help(context: Context) = "List the clients in clients.yaml, revoked ones last."

    private val vault by vaultArgument()

    override fun run() =
        admin {
            val admin = ClientAdmin(service(vault), redacts = PiiDetector.fromEnvironment() != null)
            val policies = admin.policies()
            val (active, revoked) = admin.list().partition { it.revoked == null }
            if (active.isEmpty() && revoked.isEmpty()) echo("No clients. Add one with chiro clients add.")
            active.forEach { echo("${it.short()}  ${it.name}  (${it.describe(policies, admin.redacts)})") }
            if (revoked.isNotEmpty()) {
                echo("Revoked:")
                revoked.forEach { echo("${it.short()}  ${it.name}  (revoked ${it.revoked})") }
            }
        }
}

class ClientsAdd : CliktCommand(name = "add") {
    override fun help(context: Context) =
        "Add an AI client and print its token once.\n\n" +
            "A new client sees the most open tier only and proposes nothing; chiro clients limit and chiro " +
            "clients writes change that."

    private val vault by vaultArgument()
    private val name by option(
        "--name",
        help = "What the client is, e.g. \"Claude Desktop (Laptop)\" (required)",
    ).required()
    private val trust by option(
        "--trust",
        help = "cloud (default): a model outside your server; local: one on it. Declared, not checked",
    ).choice("cloud", "local").default("cloud")

    override fun run() =
        admin {
            val admin = ClientAdmin(service(vault), redacts = PiiDetector.fromEnvironment() != null)
            val created = admin.add(name, if (trust == "local") Trust.LOCAL else Trust.CLOUD)
            val client = created.client
            echo("Added ${client.name} (${client.short()}): ${client.describe(admin.policies(), admin.redacts)}.")
            echo("")
            echo("Token, shown only now:")
            echo("")
            echo("    ${created.token}")
            echo("")
            val address =
                System
                    .getenv("CHIRO_PUBLIC_URL")
                    ?.trim()
                    ?.trimEnd('/')
                    ?.ifEmpty { null } ?: "https://<chiro's address>"
            echo("Its MCP address: $address/mcp")
            echo("Send the token as the header \"Authorization: Bearer <token>\".")
            echo(
                "It sees documents up to the tier ${client.tierLimit}. To show it more: " +
                    "chiro clients limit $vault ${client.short()} <tier>",
            )
            echo("chiro keeps only the token's SHA-256. If it is lost, revoke this client and add a new one.")
        }
}

class ClientsRevoke : CliktCommand(name = "revoke") {
    override fun help(context: Context) = "Revoke a client: its token stops working with the next request."

    private val vault by vaultArgument()
    private val id by argument("CLIENT", help = "Its id, or its last characters as chiro clients list shows them")

    override fun run() =
        admin {
            val client = ClientAdmin(service(vault), redacts = PiiDetector.fromEnvironment() != null).revoke(id)
            echo("Revoked ${client.name} (${client.short()}). It keeps its entry, so the logs still name it.")
        }
}

class ClientsLimit : CliktCommand(name = "limit") {
    override fun help(context: Context) =
        "Set a client's tier limit: the most restrictive tier it can see.\n\nRaising it needs --yes."

    private val vault by vaultArgument()
    private val id by argument("CLIENT", help = "Its id, or its last characters as chiro clients list shows them")
    private val tier by argument("TIER", help = "A tier's id from policies.yaml, e.g. open, redacted, ask")
    private val yes by option("--yes", help = "Confirm raising the limit").flag()

    override fun run() =
        admin {
            val admin = ClientAdmin(service(vault), redacts = PiiDetector.fromEnvironment() != null)
            val preview = admin.previewLimit(id, tier)
            val name = preview.client.name
            if (preview.from == preview.to && preview.client.tierLimit == tier) {
                echo("$name already has the limit $tier.")
                return@admin
            }
            val counts =
                preview.documents.entries
                    .joinToString { (t, n) -> "$n $t" }
                    .ifEmpty { "none" }
            if (preview.raises && !yes) {
                echo("$name (${preview.client.trust.wire}) would see more: ${preview.from} -> $tier.")
                echo("Documents it would see in addition: $counts.")
                echo("Nothing changed. Run again with --yes to raise the limit.")
                throw ProgramResult(1)
            }
            admin.setLimit(id, tier)
            if (preview.raises) {
                echo("Raised $name's limit from ${preview.from} to $tier; it sees in addition: $counts.")
            } else {
                echo("Lowered $name's limit from ${preview.from} to $tier; hidden from it now: $counts.")
            }
        }
}

class ClientsWrites : CliktCommand(name = "writes") {
    override fun help(context: Context) =
        "Let a client propose plans, or not.\n\n" +
            "approve: it may propose plans, which wait for you to review and apply or reject them; none: it " +
            "proposes nothing. A client never applies a plan itself."

    private val vault by vaultArgument()
    private val id by argument("CLIENT", help = "Its id, or its last characters as chiro clients list shows them")
    private val mode by argument(
        "MODE",
        help = "approve: it may propose plans that wait for you; none: it proposes nothing",
    ).choice("none", "approve")

    override fun run() =
        admin {
            val client = ClientAdmin(service(vault)).setWriteMode(id, WriteMode.of(mode))
            echo(
                if (mode == "approve") {
                    "${client.name} may propose plans now; they wait for your review (chiro plans)."
                } else {
                    "${client.name} proposes nothing now."
                },
            )
        }
}
