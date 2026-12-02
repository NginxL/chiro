package chiro.server

import chiro.core.approval.ApprovalRequest
import chiro.core.approval.Approvals
import chiro.core.clients.Tokens
import chiro.core.journal.AuditRecord
import chiro.core.service.VaultService
import chiro.core.util.Ulid
import chiro.core.vault.Document
import chiro.core.vault.Location
import chiro.server.web.OwnerAuth
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveParameters
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.Base64

/**
 * The approval page: small, server-rendered, no script. It shows the owner exactly
 * what a client would get and takes the decision. A push's link carries a key that opens and decides
 * that one request, until it is decided or expires, and sets nothing; the owner signed in to the web
 * app with a passkey opens every request here too. A client's model gets the page's
 * address, never a key, so it cannot approve its own request.
 *
 * It wears the web app's look, phone first, from one stylesheet the page carries inline
 * and its CSP allows by hash ([APPROVAL_CSP]).
 */
fun Route.approvalPages(
    vault: VaultService,
    approvals: Approvals,
    owner: OwnerAuth,
) {
    get("/approvals/{id}") {
        val id = call.parameters["id"].orEmpty()
        // The push's key opens this one request, nothing else, and sets no cookie.
        val key = call.request.queryParameters["key"]
        val session = owner.session(call)
        val form =
            when {
                key != null &&
                    approvals.keyFits(
                        id,
                        key,
                    ) -> "<input type=\"hidden\" name=\"key\" value=\"${esc(key)}\">"
                key != null -> return@get call.page(HttpStatusCode.Forbidden, linkUsed())
                session != null -> "<input type=\"hidden\" name=\"csrf\" value=\"${csrf(session.token, id)}\">"
                else -> return@get call.page(HttpStatusCode.Forbidden, signIn())
            }
        val request = approvals.get(id) ?: return@get call.page(HttpStatusCode.NotFound, noSuchRequest())
        call.page(HttpStatusCode.OK, requestPage(request, vault.current(request.doc), approvals.payload(id), form))
    }
    post("/approvals/{id}") {
        val id = call.parameters["id"].orEmpty()
        val form = call.receiveParameters()
        val session = owner.session(call)
        val byKey = form["key"]?.let { approvals.keyFits(id, it) } == true
        val byOwner = session != null && Tokens.sameHash(form["csrf"].orEmpty(), csrf(session.token, id))
        if (!byKey && !byOwner) return@post call.page(HttpStatusCode.Forbidden, outOfDate(id))
        val (approve, scope) =
            when (form["action"]) {
                "once" -> true to ApprovalRequest.ONCE
                "hour" -> true to ApprovalRequest.HOUR
                "deny" -> false to ApprovalRequest.ONCE
                else -> return@post call.page(HttpStatusCode.BadRequest, unknownAction(id))
            }
        val decided =
            try {
                approvals.decide(id, approve, scope)
            } catch (e: IllegalArgumentException) {
                return@post call.page(HttpStatusCode.Conflict, notDecided(id, approvals.get(id), e, byOwner))
            }
        recordDecision(vault, decided)
        call.page(HttpStatusCode.OK, resultPage(decided, vault.current(decided.doc)))
    }
}

/** Your decision in the audit log: `by: user`, `tool: approve`, from the page or the web app. */
internal fun recordDecision(
    vault: VaultService,
    decided: ApprovalRequest,
) {
    vault.audit()?.append(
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
}

/**
 * What happens next after the decision on [r], in plain text: what its client gets, or that it is
 * told no and gets nothing. The page and the web app (`/api/approvals`) both say it.
 */
internal fun nextStep(r: ApprovalRequest): String {
    val client = r.clientName
    return when {
        r.status == ApprovalRequest.DENIED && r.reveal -> "$client is told no and sees none of these values."
        r.status == ApprovalRequest.DENIED -> "$client is told no and gets nothing of this document."
        r.status == ApprovalRequest.USED && r.reveal -> "$client has had these values, once."
        r.status == ApprovalRequest.USED -> "$client has had this document's text, once."
        r.scope == ApprovalRequest.HOUR ->
            "$client gets this document on its next try. For the next hour its other reads that wait for " +
                "you pass too, without asking; documents in quarantine still ask."
        r.reveal -> "$client gets these values in clear in its next answer, once. For more it asks you again."
        else -> "$client gets this document on its next try, once. A later request asks you again."
    }
}

/**
 * The request's document as chiro sees it now, or null when it is gone. The request keeps only the
 * id; a title or folder renamed since shows as it is now.
 */
private fun VaultService.current(doc: String): Document? = (snapshot ?: sync().let { snapshot })?.document(doc)

/** Ties a form to this session and request. */
private fun csrf(
    session: String,
    id: String,
): String = Tokens.sha256("csrf:$session:$id")

/** A page's title (after "chiro: ") and its main content, as HTML whose every value is escaped. */
private class Page(
    val title: String,
    val body: String,
)

private fun requestPage(
    r: ApprovalRequest,
    doc: Document?,
    payload: String?,
    hidden: String,
): Page =
    Page(
        title = "Approval",
        body =
            buildString {
                val client = esc(r.clientName)
                val count = r.placeholders?.size ?: 0
                if (r.reveal) {
                    // Single values, not redacted, to a client chiro otherwise gives placeholders.
                    append("<h1>$client asks to see ${values(count)} in clear</h1>")
                } else {
                    append("<h1>$client asks for a document</h1>")
                }
                // The heading names the client; the facts say the rest.
                append("<dl class=\"facts\">")
                fact("Document", document(r, doc))
                doc?.let { place(it) }?.let { fact("Folder", "<bdi>${esc(it)}</bdi>") }
                fact("Tier", tier(r.tier))
                if (r.reveal) {
                    fact(
                        "Values",
                        "$count: ${r.placeholders.orEmpty().joinToString(", ") { "<code>${esc(it)}</code>" }}",
                    )
                } else if (r.reasons != listOf("tier ${r.tier}")) {
                    // Only when it says more than the tier above: a flag, the hourly brake.
                    fact("Why it waits", r.reasons.joinToString("; ") { esc(it) })
                }
                val open = r.status == ApprovalRequest.PENDING && !expired(r)
                if (open) fact("Waits", "another ${minutesLeft(r)}")
                append("</dl>")
                if (payload != null && r.reveal) {
                    val to = if (r.trust == "local") "a local client" else "a cloud client"
                    append("<p class=\"notice\"><b>Clear text to $to.</b> Not redacted: exactly these values ")
                    append("would leave, for one answer.</p>")
                    append(payloadBlock(payload))
                } else if (payload != null) {
                    append("<h2>Exactly what it would get${if (r.redacted) ", redacted" else ""}</h2>")
                    append(payloadBlock(payload))
                }
                when {
                    open -> append(choices(r, hidden))
                    r.status == ApprovalRequest.PENDING -> {
                        append("<div class=\"outcome\">")
                        append(state("info", CLOCK, "Expired", heading = "h2"))
                        append("<p>${EXPIRED_TEXT.replace("The client", client)}</p></div>")
                        append(next(link("/requests", "Open requests", primary = true)))
                    }
                    else -> {
                        append("<div class=\"outcome\">")
                        append(outcome(r, heading = "h2"))
                        append("</div>")
                        append(next(link("/requests", "Open requests", primary = true), documentLink(r, doc)))
                    }
                }
            },
    )

/**
 * The document by its title, else its file name, with its id beneath to match the audit log; or that
 * it is gone. A title is anyone's text (an importer's, a sender's file name): escaped and kept apart
 * from the page's own text, also for right-to-left marks.
 */
private fun document(
    r: ApprovalRequest,
    doc: Document?,
): String {
    val name =
        if (doc == null) {
            "<span class=\"muted\">No longer in the vault</span>"
        } else {
            "<bdi>${esc(doc.meta.title?.takeIf { it.isNotBlank() } ?: doc.fileName)}</bdi>"
        }
    val pages = r.pages?.let { ", pages ${esc(it)}" }.orEmpty()
    return "$name$pages<span class=\"sub\"><code>${esc(r.doc)}</code></span>"
}

/** Where [d] is now: its ID folder ("12.02 Example"), else its folder's name; the inbox, the trash. */
private fun place(d: Document): String? =
    when (d.location.zone) {
        Location.Zone.INBOX -> "Inbox"
        Location.Zone.TRASH -> "Trash"
        else ->
            d.location.id?.let { "${it.code} ${it.name}" }
                ?: d.location.folder
                    .substringAfterLast('/')
                    .ifEmpty { null }
    }

/** The three answers, each with what it does. An hour is not offered for values in clear or quarantine. */
private fun choices(
    r: ApprovalRequest,
    hidden: String,
): String =
    buildString {
        append("<form method=\"post\" class=\"choices\">$hidden")
        if (r.reveal) {
            choice(
                "once",
                "primary",
                "Show these values, once",
                "It gets exactly these values in its next answer, once.",
            )
        } else {
            choice("once", "primary", "Allow once", "It gets exactly this text on its next try, once.")
            if (r.hourAllowed) {
                choice(
                    "hour",
                    "",
                    "Allow this client for an hour",
                    "This text, and its other reads that wait for you, pass without asking for the next hour. " +
                        "Documents in quarantine still ask.",
                )
            }
        }
        val nothing = if (r.reveal) "sees none of these values" else "gets nothing of this document"
        choice("deny", "deny", "Deny", "It is told no and $nothing.", apart = true)
        append("</form>")
    }

private fun StringBuilder.choice(
    action: String,
    style: String,
    label: String,
    help: String,
    apart: Boolean = false,
) {
    append("<div class=\"choice${if (apart) " apart" else ""}\">")
    append(
        "<button name=\"action\" value=\"$action\"${if (style.isEmpty()) "" else " class=\"$style\""}>$label</button>",
    )
    append("<p>$help</p></div>")
}

private fun resultPage(
    r: ApprovalRequest,
    doc: Document?,
): Page =
    Page(
        title = if (r.status == ApprovalRequest.DENIED) "Denied" else "Allowed",
        body =
            outcome(r, heading = "h1") +
                next(link("/requests", "Open requests", primary = true), documentLink(r, doc)),
    )

/** The decision on [r] as a shape, a title and what happens next. */
private fun outcome(
    r: ApprovalRequest,
    heading: String,
): String {
    val title =
        when {
            r.status == ApprovalRequest.DENIED -> "Denied"
            r.scope == ApprovalRequest.HOUR -> "Allowed for an hour"
            r.reveal -> "Values shown, once"
            else -> "Allowed once"
        }
    val denied = r.status == ApprovalRequest.DENIED
    return state(if (denied) "no" else "ok", if (denied) CLOSE else CHECK, title, heading) +
        "<p>${esc(nextStep(r))}</p>"
}

private fun signIn(): Page =
    Page(
        title = "Sign in",
        body =
            state("info", INFO, "Sign in to decide") +
                "<p>This page is for the archive's owner. Open it from chiro's push, or sign in to chiro with " +
                "your passkey: the request then waits for you under Requests.</p>" +
                next(link("/requests", "Sign in to chiro", primary = true)),
    )

private fun linkUsed(): Page =
    Page(
        title = "Link used",
        body =
            state("info", CLOCK, "This link no longer opens a request") +
                "<p>A push's link opens its one request until you decide it or it expires, an hour after it " +
                "came. If you decided it already, there is nothing more to do.</p>" +
                "<p class=\"muted\">To see what still waits, open Requests in chiro.</p>" +
                next(link("/requests", "Open requests", primary = true)),
    )

private fun noSuchRequest(): Page =
    Page(
        title = "Not found",
        body =
            state("info", INFO, "No such request") +
                "<p>chiro knows no request at this address. Requests are cleared an hour after they came or " +
                "were decided.</p>" + next(link("/requests", "Open requests", primary = true)),
    )

private fun outOfDate(id: String): Page =
    Page(
        title = "Out of date",
        body =
            state("warn", ALERT, "This form is out of date") +
                "<p>Nothing was decided now. The request was decided or expired in the meantime, or this " +
                "browser is no longer signed in.</p>" +
                next(link("/requests", "Open requests", primary = true), requestLink(id)),
    )

private fun unknownAction(id: String): Page =
    Page(
        title = "Not decided",
        body =
            state("warn", ALERT, "Not decided") +
                "<p>The form sent an answer chiro does not know. Nothing was decided.</p>" +
                next(requestLink(id, primary = true)),
    )

/** [decide] refused: the request expired, was decided already, or does not take this answer. */
private fun notDecided(
    id: String,
    now: ApprovalRequest?,
    refused: IllegalArgumentException,
    byOwner: Boolean,
): Page =
    when {
        now == null || now.status == ApprovalRequest.PENDING && expired(now) ->
            Page(
                title = "Expired",
                body =
                    state("info", CLOCK, "This request expired") +
                        "<p>Nothing was decided now. $EXPIRED_TEXT</p>" +
                        next(link("/requests", "Open requests", primary = true)),
            )
        now.status != ApprovalRequest.PENDING -> {
            // Only the signed-in owner learns how; a push's key opened a request still waiting, no more.
            val how = if (byOwner) " It was ${esc(statusWords(now))}." else ""
            Page(
                title = "Already decided",
                body =
                    state("info", INFO, "Already decided") +
                        "<p>Nothing changed now.$how</p>" +
                        next(link("/requests", "Open requests", primary = true), requestLink(id)),
            )
        }
        else ->
            Page(
                title = "Not decided",
                body =
                    state("warn", ALERT, "Not decided") +
                        "<p>${esc(refused.message.orEmpty().replaceFirstChar { it.uppercase() })}. " +
                        "Nothing was decided; the request still waits.</p>" + next(requestLink(id, primary = true)),
            )
    }

private fun statusWords(r: ApprovalRequest): String =
    when {
        r.status == ApprovalRequest.DENIED -> "denied"
        r.status == ApprovalRequest.USED -> "allowed, and the client has had it"
        r.scope == ApprovalRequest.HOUR -> "allowed for an hour"
        else -> "allowed once"
    }

private const val EXPIRED_TEXT =
    "The client got nothing: no one decided within the hour. If it asks again, a new request comes to you."

private fun StringBuilder.fact(
    label: String,
    html: String,
) {
    append("<dt>$label</dt><dd>$html</dd>")
}

private fun values(count: Int): String = if (count == 1) "1 value" else "$count values"

private fun expired(r: ApprovalRequest): Boolean = !Instant.parse(r.expires).isAfter(Instant.now())

private fun minutesLeft(r: ApprovalRequest): String {
    val minutes = Duration.between(Instant.now(), Instant.parse(r.expires)).toMinutes()
    return when {
        minutes < 1 -> "minute, at most"
        minutes == 1L -> "minute"
        else -> "$minutes minutes"
    }
}

/** What would leave; a long text shows its first lines and opens the rest without a script. */
private fun payloadBlock(text: String): String {
    val lines = text.lines().size
    if (lines <= 12) return "<pre class=\"payload\">${esc(text)}</pre>"
    return "<div class=\"more\"><input type=\"checkbox\" id=\"all\" class=\"more-toggle\">" +
        "<pre class=\"payload clamp\">${esc(text)}</pre><label for=\"all\"><span class=\"closed\">Show all $lines " +
        "lines</span><span class=\"opened\">Show fewer lines</span></label></div>"
}

private fun state(
    kind: String,
    shape: String,
    title: String,
    heading: String = "h1",
): String =
    "<div class=\"state\"><span class=\"mark mark-$kind\">${icon(shape)}</span><$heading>$title</$heading></div>"

private fun next(vararg links: String?): String = "<nav class=\"next\">${links.filterNotNull().joinToString("")}</nav>"

private fun link(
    href: String,
    label: String,
    primary: Boolean = false,
): String = "<a class=\"button${if (primary) " primary" else ""}\" href=\"$href\">$label</a>"

/** To the document in the web app, while it is there. */
private fun documentLink(
    r: ApprovalRequest,
    doc: Document?,
): String? = doc?.let { link("/documents/${esc(r.doc)}", "Open the document") }

/** Back to request [id]'s own page; only for an id of the right shape. */
private fun requestLink(
    id: String,
    primary: Boolean = false,
): String? = id.takeIf { Ulid.PATTERN.matches(it) }?.let { link("/approvals/$it", "Open this request", primary) }

/** A tier as the web app shows it: its shape in its colour, and its name. */
private fun tier(t: String): String {
    val known = TIERS[t] ?: return esc(t)
    return "<span class=\"tier tier-$t\">${icon(known.second)}<span>${known.first}</span></span>"
}

private fun lock(open: Boolean): String {
    val shackle = if (open) "M8 11V7.5a4 4 0 0 1 7.6-1.8" else "M8 11V7.5a4 4 0 0 1 8 0V11"
    return "<rect x=\"5\" y=\"11\" width=\"14\" height=\"10\" rx=\"2\"/>" +
        "<path d=\"$shackle\"/><path d=\"M12 15v2\"/>"
}

/** The tiers' names and shapes, as in the web app (`icon-shapes.ts`). */
private val TIERS =
    mapOf(
        "open" to ("Open" to lock(open = true)),
        "redacted" to (
            "Redacted" to
                "<rect x=\"3.5\" y=\"4.5\" width=\"17\" height=\"15\" rx=\"2\"/>" +
                "<path d=\"M7 9h4M14 9h3M7 12h2M12 12h5M7 15h6\"/>"
        ),
        "ask" to (
            "Ask" to
                "<circle cx=\"12\" cy=\"12\" r=\"9\"/>" +
                "<path d=\"M9.6 9.5a2.5 2.5 0 1 1 3.4 2.3c-.6.3-1 .8-1 1.5v.4\"/><path d=\"M12 16.75h.01\"/>"
        ),
        "sealed" to ("Sealed" to lock(open = false)),
    )

private const val CHECK = "<path d=\"m5 12.5 4.5 4.5L19 7.5\"/>"
private const val CLOSE = "<path d=\"M6 6l12 12M18 6 6 18\"/>"
private const val INFO = "<circle cx=\"12\" cy=\"12\" r=\"9\"/><path d=\"M12 11v5.5M12 7.75h.01\"/>"
private const val CLOCK = "<circle cx=\"12\" cy=\"12\" r=\"9\"/><path d=\"M12 7.5V12l3 2\"/>"
private const val ALERT =
    "<path d=\"M10.3 4.2 2.7 17.5a2 2 0 0 0 1.7 3h15.2a2 2 0 0 0 1.7-3L13.7 4.2a2 2 0 0 0-3.4 0z\"/>" +
        "<path d=\"M12 9.5v4M12 17h.01\"/>"

private fun icon(shapes: String): String =
    "<svg class=\"icon\" viewBox=\"0 0 24 24\" width=\"18\" height=\"18\" fill=\"none\" stroke=\"currentColor\" " +
        "stroke-width=\"1.75\" stroke-linecap=\"round\" stroke-linejoin=\"round\" aria-hidden=\"true\" " +
        "focusable=\"false\">$shapes</svg>"

/** chiro's name: the "i" is the keyhole of the app's icon, as in the web app's header. */
private const val WORDMARK =
    "<a class=\"brand\" href=\"/\"><span class=\"wordmark\" role=\"img\" aria-label=\"chiro\">" +
        "<span aria-hidden=\"true\">ch</span><svg class=\"keyhole\" viewBox=\"0 0 10 24\" aria-hidden=\"true\" " +
        "focusable=\"false\"><circle cx=\"5\" cy=\"5\" r=\"4.3\"/><path d=\"M3.2 8.6h3.6L8.4 24H1.6z\"/></svg>" +
        "<span aria-hidden=\"true\">ro</span></span></a>"

/** The pages' one stylesheet, carried inline. */
private val STYLE: String =
    Page::class.java
        .getResource("/chiro/server/approval-page.css")!!
        .readText()

/**
 * The pages' policy: nothing loads, no script runs, the one inline stylesheet by its hash, forms
 * post only here, and no other site frames the buttons.
 */
internal val APPROVAL_CSP: String =
    "default-src 'none'; style-src 'sha256-" +
        Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(STYLE.toByteArray())) +
        "'; form-action 'self'; base-uri 'none'; frame-ancestors 'none'"

private suspend fun ApplicationCall.page(
    status: HttpStatusCode,
    page: Page,
) {
    response.headers.append("Cache-Control", "no-store")
    response.headers.append("Content-Security-Policy", APPROVAL_CSP)
    response.headers.append("Referrer-Policy", "no-referrer")
    respondText(
        "<!doctype html><html lang=\"en\"><head><meta charset=\"utf-8\">" +
            "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">" +
            "<meta name=\"color-scheme\" content=\"light dark\"><title>chiro: ${page.title}</title>" +
            "<style>$STYLE</style></head><body><header class=\"top\"><div class=\"bar\">$WORDMARK" +
            "<span class=\"where\">Approval</span></div></header><main>${page.body}</main></body></html>",
        ContentType.Text.Html,
        status,
    )
}

private fun esc(s: String): String =
    s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&#39;")
