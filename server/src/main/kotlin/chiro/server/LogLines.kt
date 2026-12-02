package chiro.server

import chiro.core.BuildInfo
import chiro.core.journal.JournalEvent
import chiro.server.web.RelyingParty
import java.net.BindException
import java.net.InetSocketAddress
import java.net.StandardSocketOptions
import java.net.URI
import java.nio.channels.ServerSocketChannel

/**
 * What the server's log says where a self-hoster reads it: at start, what this chiro is and how to
 * reach it (its version, the address passkeys work at, whether pushes go out, how the owner gets
 * in); later, what the journal took.
 */
internal object LogLines {
    /** A line of the log: a warning when the owner has something to do. */
    data class Line(
        val text: String,
        val warn: Boolean = false,
    )

    private const val STEP_4 = "docs/install.md, step 4"

    /** The port the server listens on: `CHIRO_PORT`, else 8080. */
    fun port(env: Map<String, String> = System.getenv()): Int = env["CHIRO_PORT"]?.trim()?.toIntOrNull() ?: 8080

    /** `chiro 1.2.0 (4bfa591), port 8080`; a local build has no commit. */
    fun version(
        port: Int,
        version: String = BuildInfo.version,
        commit: String = BuildInfo.commit,
    ): String {
        val short = commit.takeUnless { it == "unknown" }?.take(7)
        return "chiro $version${short?.let { " ($it)" } ?: ""}, port $port"
    }

    /**
     * Null when the server can listen on [port], else the line that says why not. The check binds
     * as the server does, before the vault service starts anything (OCR, plans, mirrors).
     */
    fun portProblem(port: Int): String? =
        try {
            ServerSocketChannel.open().use {
                it.setOption(StandardSocketOptions.SO_REUSEADDR, true)
                it.bind(InetSocketAddress("0.0.0.0", port))
            }
            null
        } catch (e: BindException) {
            portProblem(port, e)
        }

    /** The line for a port the server could not listen on. */
    fun portProblem(
        port: Int,
        e: BindException,
    ): String =
        if (e.message?.contains("in use", ignoreCase = true) != false) {
            "Port $port is in use: another program, or another chiro, listens there. " +
                "Stop it, or start chiro on another port (CHIRO_PORT)."
        } else {
            "Port $port cannot be opened (${e.message}). Start chiro on another port (CHIRO_PORT)."
        }

    /** Whether passkeys work at [publicUrl], and what the log says about it. */
    fun address(
        publicUrl: String?,
        port: Int,
    ): Line {
        val url = publicUrl?.trim()?.trimEnd('/')?.ifEmpty { null }
        if (url == null) {
            return Line(
                "Address: CHIRO_PUBLIC_URL is not set. Passkeys work only at http://localhost:$port " +
                    "until it names chiro's https address ($STEP_4)",
                warn = true,
            )
        }
        return when (val rp = RelyingParty.of(url, null)) {
            is RelyingParty.Ready -> Line("Address: $url (CHIRO_PUBLIC_URL)")
            is RelyingParty.Refused ->
                if (runCatching { URI(url).scheme?.lowercase() }.getOrNull() != "https") {
                    Line(
                        "Address: CHIRO_PUBLIC_URL is $url, which is not https. Passkeys do not work there ($STEP_4)",
                        warn = true,
                    )
                } else {
                    Line("Address: ${rp.message}. Passkeys do not work there ($STEP_4)", warn = true)
                }
        }
    }

    /**
     * Whether approval requests and notices are pushed; null when the notifier has said why not
     * already (a token it cannot read). Only the ntfy server's name, never the topic: on a public
     * server the topic is what keeps the pushes private.
     */
    fun pushes(
        on: Boolean,
        ntfyUrl: String?,
    ): Line? =
        when {
            on -> Line("Pushes: on (ntfy topic at ${runCatching { URI(ntfyUrl!!).host }.getOrNull() ?: "?"})")
            ntfyUrl == null ->
                Line("Pushes: off (no CHIRO_NTFY_URL, no ntfy companion); approvals wait on the Approvals page")
            else -> null
        }

    /**
     * The setup link of a new chiro, as a block a new owner finds at the end of the log:
     * the whole address when passkeys work at `CHIRO_PUBLIC_URL`, else localhost's. The first line
     * starts with `Setup:`, which the install guide greps for.
     */
    fun setupLink(
        link: String,
        publicUrl: String?,
        port: Int,
    ): String {
        val url = publicUrl?.trim()?.trimEnd('/')?.ifEmpty { null }
        val usable = url != null && RelyingParty.of(url, null) is RelyingParty.Ready
        val lasts = "The link works until the first passkey and changes with every start."
        return if (usable) {
            "Setup: this chiro has no owner yet. Open this link to make your passkey and the vault:\n\n" +
                "    $url$link\n\n$lasts"
        } else {
            "Setup: this chiro has no owner yet. Passkeys need an https address with a name: set " +
                "CHIRO_PUBLIC_URL to it and restart chiro, and this shows the whole link " +
                "(${RelyingParty.HTTPS_GUIDE}). On the server itself, this works too:\n\n" +
                "    http://localhost:$port$link\n\n" +
                "(in a container, with the port you published in place of $port), but its passkey works only on " +
                "localhost.\n" +
                lasts
        }
    }

    /** How the owner signs in when there is no setup link: the passkeys there are, or how to enroll the first. */
    fun signIn(
        passkeys: Int,
        vault: String,
    ): Line =
        when (passkeys) {
            0 ->
                Line(
                    "Sign-in: no passkey yet. In chiro's container (or on this server), run: chiro passkeys enroll " +
                        "$vault --name <this device>. It prints a link that works once, for ten minutes.",
                    warn = true,
                )
            1 -> Line("Sign-in: 1 passkey.")
            else -> Line("Sign-in: $passkeys passkeys.")
        }

    /** `Journal: 5 change(s): 1 trashed, 1 changed, 3 metadata`, in the order the events came. */
    fun journal(events: List<JournalEvent>): String {
        val counts = events.groupingBy { it.type.removePrefix("document.").replace('.', ' ') }.eachCount()
        return "Journal: ${events.size} change(s): " + counts.entries.joinToString { "${it.value} ${it.key}" }
    }
}
