package chiro.cli

import chiro.core.approval.ApprovalRequest
import chiro.core.approval.Approvals
import chiro.core.approval.Notifier
import chiro.core.journal.AuditRecord
import chiro.core.util.Ulid
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option

/** `chiro approvals`: approval requests that wait for you, decided on the server. */
class ApprovalsCommand : CliktCommand(name = "approvals") {
    override fun help(context: Context) =
        "AI clients' requests that wait for your approval.\n\n" +
            "List them, approve or deny one, or send a test push. In a browser, the web app's Approvals page " +
            "does the same once you have signed in with a passkey (chiro passkeys)."

    override fun run() = Unit
}

fun approvalsCommand() =
    ApprovalsCommand().subcommands(
        ApprovalsList(),
        ApprovalsApprove(),
        ApprovalsDeny(),
        ApprovalsTestPush(),
    )

class ApprovalsList : CliktCommand(name = "list") {
    override fun help(context: Context) = "List the approval requests that wait, newest first."

    private val vault by vaultArgument()

    override fun run() {
        val approvals = Approvals.of(vault)
        val waiting = approvals.pending()
        if (waiting.isEmpty()) echo("No approval requests wait.")
        for (r in waiting) {
            val short = r.id.takeLast(6)
            if (r.reveal) {
                // Values in clear: you see exactly which before you approve them here.
                echo("$short  ${r.clientName}: values in clear to a ${r.trust ?: "cloud"} client, from ${r.doc}:")
                approvals.payload(r.id)?.lines()?.forEach { echo("    $it") }
                continue
            }
            echo(
                "$short  ${r.clientName}: ${r.doc}${r.pages?.let {
                    " pages $it"
                }.orEmpty()} (${r.reasons.joinToString()})",
            )
        }
    }
}

/** A waiting request by its id or a unique end of it (listings show the last six characters). */
private fun request(
    approvals: Approvals,
    id: String,
): String {
    val wanted = id.trim().uppercase()
    val matches = approvals.pending().filter { it.id == wanted || it.id.endsWith(wanted) }
    return matches.singleOrNull()?.id
        ?: throw CliktError(
            if (matches.isEmpty()) {
                "No waiting approval request ends with $id. chiro approvals list shows them."
            } else {
                "More than one approval request ends with $id; give more characters."
            },
            statusCode = 2,
        )
}

/** Approve or deny a request, and write the decision to the audit log as the owner's. */
abstract class ApprovalsDecide(
    private val approve: Boolean,
) : CliktCommand(name = if (approve) "approve" else "deny") {
    private val vault by vaultArgument()
    private val id by argument(
        "REQUEST",
        help = "The request's id, or its last characters as chiro approvals list shows them",
    )

    /** Approve every request of the client for an hour; only approve has it. */
    protected open val hour: Boolean = false

    override fun run() {
        val service = service(vault)
        val approvals = Approvals.of(vault)
        val decided =
            try {
                approvals.decide(
                    request(approvals, id),
                    approve,
                    if (hour) ApprovalRequest.HOUR else ApprovalRequest.ONCE,
                )
            } catch (e: IllegalArgumentException) {
                throw CliktError(e.message, statusCode = 2)
            }
        service.audit()?.append(
            AuditRecord(
                by = "user",
                request = Ulid.next(),
                tool = "approve",
                decision = decided.status,
                doc = decided.doc,
                tier = decided.tier,
                approval = decided.id,
                client = decided.client,
                scope = decided.scope,
            ),
        )
        val short = decided.id.takeLast(6)
        echo(
            if (approve) {
                "Approved $short for ${decided.clientName}${if (hour) " for an hour" else ""}; it gets " +
                    "${if (decided.reveal) "the values" else "the text"} when it asks again."
            } else {
                "Denied $short."
            },
        )
    }
}

class ApprovalsApprove : ApprovalsDecide(approve = true) {
    override fun help(context: Context) =
        "Approve a request, or with --hour its client for an hour.\n\n" +
            "--hour approves every request of the request's client for an hour; not for flagged documents, nor " +
            "for values in clear."

    override val hour by option("--hour", help = "Approve every request of its client for an hour").flag()
}

class ApprovalsDeny : ApprovalsDecide(approve = false) {
    override fun help(context: Context) = "Deny a request: the client gets no text for it."
}

class ApprovalsTestPush : CliktCommand(name = "test-push") {
    override fun help(context: Context) =
        "Send a test push, to check that the phone gets it.\n\n" +
            "It goes through the ntfy topic in CHIRO_NTFY_URL (with CHIRO_NTFY_TOKEN, if set)."

    override fun run() {
        val problems = mutableListOf<String>()
        val notifier =
            Notifier.fromEnvironment(
                log = { problems += it },
                secrets = {
                    chiro.core.config.SecretResolver.current
                        .environment()
                },
            )
                ?: throw CliktError(
                    "No push is set up: set CHIRO_NTFY_URL in chiro's environment (and its token there or in the " +
                        "web app), then restart it.",
                    statusCode = 2,
                )
        val instance = System.getenv("HOSTNAME")?.ifBlank { null } ?: "chiro"
        if (!notifier.test(
                instance,
            )
        ) {
            throw CliktError(
                "The push did not go out: ${problems.joinToString().ifEmpty { "unknown" }}",
                statusCode = 1,
            )
        }
        echo("Sent. It should be on your phone within seconds.")
    }
}
