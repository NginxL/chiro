package chiro.core.approval

import chiro.core.config.Environment
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/** Tells you that a client waits for your approval. */
fun interface Notifier {
    /** [link] opens the approval page for this one request; it pairs nothing. Never throws. */
    fun approvalWaiting(
        request: ApprovalRequest,
        link: String,
    )

    /** A test that the pushes reach you (`chiro approvals test-push`); true when the server took it. */
    fun test(instance: String): Boolean = false

    /**
     * Something of chiro's own that needs you: a backup failed, is overdue or works again,
     * a check failed, a mirror paused. [message] names no document and
     * no path; [urgent] raises the push's priority. Never throws.
     */
    fun notice(
        title: String,
        message: String,
        urgent: Boolean,
    ) = Unit

    /** A client proposed [plan]; you review it with `chiro plans`. Never throws. */
    fun planProposed(
        plan: chiro.core.plan.Plan,
        clientName: String,
    ) = Unit

    companion object {
        /**
         * ntfy (https://ntfy.sh, or your own server) when `CHIRO_NTFY_URL` names a topic URL (or the `ntfy` companion
         * runs), with `CHIRO_NTFY_TOKEN` (or `_FILE`) as its access token if
         * the topic needs one; null otherwise. A token that cannot be read means no pushes, said in [log].
         */
        fun fromEnvironment(
            env: Map<String, String> = System.getenv(),
            log: (String) -> Unit = {},
        ): Notifier? {
            val e = Environment.of(env)
            val url = e["CHIRO_NTFY_URL"] ?: return null
            e.problems["CHIRO_NTFY_TOKEN"]?.let {
                log("Pushes: off: $it")
                return null
            }
            return NtfyNotifier(url, e["CHIRO_NTFY_TOKEN"], log)
        }
    }
}

/**
 * A push through ntfy. It says which client waits and why, never which document: no title, no
 * type, no text, so a public ntfy server learns nothing of the archive. The link carries a
 * one-time key; ntfy keeps messages for hours, so the key expires with the request.
 */
class NtfyNotifier(
    private val topicUrl: String,
    private val token: String? = null,
    private val log: (String) -> Unit = {},
) : Notifier {
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

    override fun approvalWaiting(
        request: ApprovalRequest,
        link: String,
    ) {
        val why =
            when {
                request.reasons.any { it.startsWith("bulk brake") } -> "has read a lot this hour"
                // Values in clear: how many, never which.
                request.reveal ->
                    "asks to see ${request.placeholders?.size ?: 0} redacted value(s) in clear, " +
                        "from a document at tier ${request.tier}"
                // Tier ids are the vault's own words: no article in front of one fits them all.
                else -> "asks for a document at tier ${request.tier}"
            }
        val builder =
            HttpRequest
                .newBuilder(URI.create(topicUrl))
                .timeout(Duration.ofSeconds(10))
                .header("Title", "chiro: approval waiting")
                .header("Priority", "high")
                .header("Tags", "lock")
                .header("Click", link)
                .POST(
                    HttpRequest.BodyPublishers.ofString(
                        "${ascii(request.clientName)} $why. Tap to see exactly what it would get.",
                    ),
                )
        token?.let { builder.header("Authorization", "Bearer $it") }
        try {
            val status = http.send(builder.build(), HttpResponse.BodyHandlers.discarding()).statusCode()
            if (status !in
                200..299
            ) {
                log("Approvals: ntfy answered HTTP $status; the request waits in chiro approvals list")
            }
        } catch (e: Exception) {
            if (e is InterruptedException) Thread.currentThread().interrupt()
            log("Approvals: ntfy not reachable (${e.javaClass.simpleName}); the request waits in chiro approvals list")
        }
    }

    override fun planProposed(
        plan: chiro.core.plan.Plan,
        clientName: String,
    ) {
        val builder =
            HttpRequest
                .newBuilder(URI.create(topicUrl))
                .timeout(Duration.ofSeconds(10))
                .header("Title", "chiro: plan to review")
                .header("Tags", "pencil")
                .POST(
                    HttpRequest.BodyPublishers.ofString(
                        "${ascii(clientName)} proposes ${plan.ops.size} change(s). Review: chiro plans",
                    ),
                )
        token?.let { builder.header("Authorization", "Bearer $it") }
        try {
            http.send(builder.build(), HttpResponse.BodyHandlers.discarding())
        } catch (e: Exception) {
            if (e is InterruptedException) Thread.currentThread().interrupt()
            log("Plans: ntfy not reachable (${e.javaClass.simpleName})")
        }
    }

    override fun test(instance: String): Boolean {
        val builder =
            HttpRequest
                .newBuilder(URI.create(topicUrl))
                .timeout(Duration.ofSeconds(10))
                .header("Title", "chiro: test push")
                .header("Tags", "white_check_mark")
                .POST(HttpRequest.BodyPublishers.ofString("Pushes from ${ascii(instance)} reach you."))
        token?.let { builder.header("Authorization", "Bearer $it") }
        return try {
            val status = http.send(builder.build(), HttpResponse.BodyHandlers.discarding()).statusCode()
            if (status !in 200..299) log("ntfy answered HTTP $status")
            status in 200..299
        } catch (e: Exception) {
            if (e is InterruptedException) Thread.currentThread().interrupt()
            log("ntfy not reachable (${e.javaClass.simpleName})")
            false
        }
    }

    override fun notice(
        title: String,
        message: String,
        urgent: Boolean,
    ) {
        val builder =
            HttpRequest
                .newBuilder(URI.create(topicUrl))
                .timeout(Duration.ofSeconds(10))
                .header("Title", ascii(title))
                .header("Priority", if (urgent) "high" else "default")
                .header("Tags", if (urgent) "warning" else "information_source")
                .POST(HttpRequest.BodyPublishers.ofString(message))
        token?.let { builder.header("Authorization", "Bearer $it") }
        try {
            val status = http.send(builder.build(), HttpResponse.BodyHandlers.discarding()).statusCode()
            if (status !in 200..299) log("ntfy answered HTTP $status")
        } catch (e: Exception) {
            if (e is InterruptedException) Thread.currentThread().interrupt()
            log("ntfy not reachable (${e.javaClass.simpleName})")
        }
    }

    /** ntfy's headers are ASCII; a client's name may not be. */
    private fun ascii(s: String) = s.filter { it.code in 32..126 }.take(60)
}
