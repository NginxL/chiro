package chiro.server.web

import chiro.core.gateway.ClientInbox
import chiro.core.intake.Capture
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.withCharset
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory

/** Where a client's one-time upload links point; the request log leaves out what follows. */
internal const val UPLOAD_PATH = "/upload/"

private val TOKEN = Regex("^[A-Za-z0-9_-]{22,64}$")
private val log = LoggerFactory.getLogger("chiro.inbox")

/**
 * A client's one-time upload link (`add_to_inbox`): `PUT` or `POST` the file's bytes as the body,
 * as `curl -T` does. The link is the only authorization, so this is the one route outside the
 * owner's sign-in that takes a file: no session, no passkey, no CSRF token, and never a browser.
 * What comes in goes the way of the web app's capture, with the client as its `source`.
 */
internal fun Route.uploadLinkRoutes(inbox: ClientInbox) {
    route("$UPLOAD_PATH{token}") {
        put { upload(inbox, call) }
        post { upload(inbox, call) }
        // Opened in a browser, or fetched: no page here, and the link stays unused.
        get {
            call.noStore()
            call.text(HttpStatusCode.MethodNotAllowed, "Send the file with PUT, as the command add_to_inbox gave does.")
        }
    }
}

private suspend fun upload(
    inbox: ClientInbox,
    call: ApplicationCall,
) {
    call.noStore()
    // A page in a browser has no business here: the link is for a command line.
    if (call.request.headers[HttpHeaders.Origin] != null) {
        return call.text(HttpStatusCode.Forbidden, "Browsers may not use upload links.")
    }
    val token = call.parameters["token"].orEmpty()
    val (status, text) =
        withContext(Dispatchers.IO) {
            try {
                if (!TOKEN.matches(token)) throw ClientInbox.UnknownLink()
                val claim = inbox.claim(token)
                // Reading the file, its check and the plan take seconds for a large PDF: never on the event loop.
                val captured =
                    inbox.capture.staged { staging ->
                        try {
                            receiveFile(call, staging.resolve(claim.name), Capture.MAX)
                        } catch (e: Capture.Refused) {
                            throw inbox.refused(claim, e)
                        }
                        inbox.finish(claim, staging)
                    }
                HttpStatusCode.OK to
                    "In the inbox as ${claim.name}" + (captured.id?.let { " (id $it)" } ?: "") +
                    ". It waits there for the user, who files it."
            } catch (e: ClientInbox.UnknownLink) {
                log.info("Upload link: refused a request with an unknown link")
                HttpStatusCode.NotFound to e.message!!
            } catch (e: ClientInbox.Refused) {
                status(e.reason) to e.message!!
            }
        }
    call.text(status, text)
}

/** The status for a refusal, by its reason in the audit log. */
private fun status(reason: String): HttpStatusCode =
    when (reason) {
        "link used", "link expired" -> HttpStatusCode.Gone
        "client revoked", "inbox off" -> HttpStatusCode.Forbidden
        "daily cap" -> HttpStatusCode.TooManyRequests
        "too large" -> HttpStatusCode.PayloadTooLarge
        "type" -> HttpStatusCode.UnsupportedMediaType
        "duplicate" -> HttpStatusCode.Conflict
        "not taken" -> HttpStatusCode.UnprocessableEntity
        else -> HttpStatusCode.BadRequest
    }

private suspend fun ApplicationCall.text(
    status: HttpStatusCode,
    text: String,
) = respondText("$text\n", ContentType.Text.Plain.withCharset(Charsets.UTF_8), status)
