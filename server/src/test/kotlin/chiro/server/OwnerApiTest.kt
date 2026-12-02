package chiro.server

import chiro.core.intake.Filing
import chiro.core.intake.Inbox
import chiro.core.knownsecrets.KnownSecretsSource
import chiro.core.policy.Policies
import chiro.core.policy.TierResolver
import chiro.core.service.VaultService
import chiro.core.vault.Filed
import chiro.core.vault.Location
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.readRawBytes
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The web app's owner API over a copy of the sample vault. */
class OwnerApiTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val vault: Path =
        createTempDirectory("chiro-owner").resolve("vault").also { sample.toFile().copyRecursively(it.toFile()) }
    private val service = VaultService(vault).also { it.sync() }

    @AfterTest
    fun cleanUp() {
        vault.parent.toFile().deleteRecursively()
    }

    private fun ApplicationTestBuilder.start() {
        application { chiroModule(service, ocrTools = null, piiDetector = null, secrets = KnownSecretsSource.NONE) }
    }

    /** A browser signed in with a passkey's session; returns it and its CSRF token. */
    private suspend fun ApplicationTestBuilder.signedIn(): Pair<HttpClient, String> =
        signedIn(vault).let {
            it.client to
                it.csrf
        }

    private suspend fun json(response: HttpResponse): JsonObject =
        Json.parseToJsonElement(response.bodyAsText()).jsonObject

    @Test
    fun `nothing but a passkey's session opens the owner API, and a change needs the CSRF token`() =
        testApplication {
            start()
            // No cookie: the session says so, everything else is refused before a route runs.
            assertEquals("false", json(client.get("/api/session"))["signedIn"]!!.jsonPrimitive.content)
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/overview").status)
            assertEquals(
                HttpStatusCode.Unauthorized,
                client
                    .post("/api/passkeys/register/options") {
                        contentType(ContentType.Application.Json)
                        setBody("{}")
                    }.status,
            )
            // An MCP client's token is no way in, nor a cookie of a browser paired before passkeys.
            assertEquals(
                HttpStatusCode.Unauthorized,
                client
                    .get(
                        "/api/overview",
                    ) { header(HttpHeaders.Authorization, "Bearer sample-token-local-agent") }
                    .status,
            )
            assertEquals(
                HttpStatusCode.Unauthorized,
                client.get("/api/overview") { header(HttpHeaders.Cookie, "chiro_device=" + "a".repeat(43)) }.status,
            )
            // A path the API does not have is a JSON 404 for the owner, a 401 for anyone else.
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/devices").status)
            // Counts stay open on /api/status, as before.
            assertEquals(HttpStatusCode.OK, client.get("/api/status").status)

            val (browser, csrf) = signedIn()
            val overview = json(browser.get("/api/overview"))
            assertEquals(service.filedDocuments.toString(), overview["filed"]!!.jsonPrimitive.content)
            assertEquals(HttpStatusCode.NotFound, browser.get("/api/devices").status)

            // A change without the token, with a wrong one, or from another origin is refused.
            suspend fun change(vararg headers: Pair<String, String>) =
                browser
                    .post("/api/passkeys/register/options") {
                        contentType(ContentType.Application.Json)
                        headers.forEach { (k, v) -> header(k, v) }
                        setBody("{}")
                    }.status
            assertEquals(HttpStatusCode.Forbidden, change())
            assertEquals(HttpStatusCode.Forbidden, change("X-Chiro-CSRF" to "0".repeat(64)))
            assertEquals(
                HttpStatusCode.Forbidden,
                change(
                    "X-Chiro-CSRF" to csrf,
                    HttpHeaders.Origin to "http://evil.example",
                ),
            )
            assertEquals(HttpStatusCode.Forbidden, change("X-Chiro-CSRF" to csrf, "Sec-Fetch-Site" to "cross-site"))
            assertEquals(HttpStatusCode.OK, change("X-Chiro-CSRF" to csrf, HttpHeaders.Origin to "http://localhost"))

            // The sessions page knows this one; signing out ends it.
            val sessions = Json.parseToJsonElement(browser.get("/api/sessions").bodyAsText()).jsonArray
            assertEquals(
                "Test browser",
                sessions
                    .single {
                        it.jsonObject["current"]!!.jsonPrimitive.content == "true"
                    }.jsonObject["agent"]!!
                    .jsonPrimitive.content,
            )
            assertEquals(
                HttpStatusCode.OK,
                browser.post("/api/session/sign-out") { header("X-Chiro-CSRF", csrf) }.status,
            )
            assertEquals(HttpStatusCode.Unauthorized, browser.get("/api/overview").status)
        }

    @Test
    fun `the owner searches, browses and reads every tier, and sees what a cloud client would get`() =
        testApplication {
            start()
            val (browser, csrf) = signedIn()
            val snapshot = service.snapshot!!
            val resolver = TierResolver(Policies.of(snapshot)!!, snapshot.folderNotes)
            val sealed =
                snapshot.documents.first {
                    it.location.zone == Location.Zone.VAULT &&
                        it.path.endsWith(".pdf") &&
                        resolver.resolve(it).effective == "sealed"
                }
            val sealedId = sealed.meta.id!!

            val detail = json(browser.get("/api/documents/$sealedId"))
            assertEquals("sealed", detail["tier"]!!.jsonObject["effective"]!!.jsonPrimitive.content)
            assertEquals("pdf", detail["media"]!!.jsonPrimitive.content)

            val file = browser.get("/api/documents/$sealedId/file")
            assertEquals(HttpStatusCode.OK, file.status)
            assertEquals("application/pdf", file.headers[HttpHeaders.ContentType])
            assertEquals("nosniff", file.headers["X-Content-Type-Options"])
            assertEquals("no-store", file.headers[HttpHeaders.CacheControl])

            val text = json(browser.get("/api/documents/$sealedId/text"))
            assertTrue(text["text"]!!.jsonPrimitive.content.isNotBlank())

            // Sealed never leaves: the preview says so and shows nothing.
            val preview = json(browser.get("/api/documents/$sealedId/preview?trust=cloud"))
            assertEquals("never", preview["state"]!!.jsonPrimitive.content)
            assertEquals(null, preview["text"]?.jsonPrimitive?.contentOrNull)

            // A Redacted document without a PII detector: no redacted text goes anywhere.
            val redacted =
                snapshot.documents.first {
                    it.location.zone == Location.Zone.VAULT && resolver.resolve(it).effective == "redacted"
                }
            val redactedPreview = json(browser.get("/api/documents/${redacted.meta.id}/preview"))
            assertEquals("no detector", redactedPreview["state"]!!.jsonPrimitive.content)

            // Search finds by text across tiers; the tree counts every filed document.
            val word =
                sealed.meta.title!!
                    .split(' ')
                    .first { it.length > 4 }
            val hits = json(browser.get("/api/search?q=$word"))["results"]!!.jsonArray
            assertTrue(hits.isNotEmpty())
            // The owner types: the last word may be the start of one.
            val start = java.net.URLEncoder.encode(word.take(4), Charsets.UTF_8)
            val typed = json(browser.get("/api/search?q=$start"))["results"]!!.jsonArray
            assertTrue(
                typed.any {
                    it.jsonObject["doc"]!!
                        .jsonObject["id"]!!
                        .jsonPrimitive.content == sealedId
                },
                word,
            )
            val tree = json(browser.get("/api/tree"))
            assertEquals(service.filedDocuments.toString(), tree["documents"]!!.jsonPrimitive.content)
            val folder = sealed.location.folder
            val browse = json(browser.get("/api/browse?folder=${java.net.URLEncoder.encode(folder, Charsets.UTF_8)}"))
            assertTrue(browse["documents"]!!.jsonArray.any { it.jsonObject["id"]!!.jsonPrimitive.content == sealedId })

            // Unknown ids and paths outside the vault are refused.
            assertTrue(browser.get("/api/documents/..%2F..%2Fetc%2Fpasswd").status.value in setOf(400, 404))
            assertEquals(HttpStatusCode.NotFound, browser.get("/api/documents/01AAAAAAAAAAAAAAAAAAAAAAAA").status)
            assertEquals(HttpStatusCode.NotFound, browser.get("/api/browse?folder=../..").status)
            assertNotNull(csrf)
        }

    /** One import gives every document one `added`; the list goes by when each was filed. */
    @Test
    fun `filed lately lists by when documents were filed, what was filed today first`() =
        testApplication {
            // The stamps below are Berlin's: the test says where "today" is, whatever the host's zone.
            val berlin = ZoneId.of("Europe/Berlin")
            val today =
                VaultService(vault, Clock.fixed(Instant.parse("2026-12-01T09:30:00Z"), ZoneOffset.UTC), zone = berlin)
            today.sync()
            application { chiroModule(today, ocrTools = null, piiDetector = null, secrets = KnownSecretsSource.NONE) }
            val (browser, _) = signedIn()
            val letter = today.snapshot!!.documents.single { it.path == "00-09 System/02 Eingang/Rechnung_8817.pdf" }
            val folder = "10-19 Finanzen/11 Bank & Depot/11.01 Hanse Direktbank"
            today.apply(Inbox(today).file(letter.meta.id!!, Filing(folder, "Rechnung", LocalDate.of(2026, 11, 20))).id)

            val recent =
                Json
                    .parseToJsonElement(
                        browser.get("/api/recent?limit=4").bodyAsText(),
                    ).jsonArray
                    .map { it.jsonObject }
            val expected =
                today.snapshot!!
                    .documents
                    .filter { it.location.zone == Location.Zone.VAULT && it.meta.id != null }
                    .sortedWith(Filed.NEWEST_FIRST)
                    .take(4)
            assertEquals(expected.map { it.meta.id }, recent.map { it["id"]!!.jsonPrimitive.content })
            val bySample = expected.map { it.meta.raw["sample"] }
            assertEquals(listOf("bank-account-opening", "washing-machine-warranty"), bySample.subList(1, 3))
            assertEquals(letter.meta.id, recent[0]["id"]!!.jsonPrimitive.content)
            assertEquals("2026-12-01T10:30:00+01:00", recent[0]["filed"]!!.jsonPrimitive.content)
            assertEquals("2026-11-28T16:47:30+01:00", recent[1]["filed"]!!.jsonPrimitive.content)
            // Filed with the import: `added` is when.
            assertEquals(recent[3]["added"], recent[3]["filed"])
            assertEquals("2026-11-25T20:15:00+01:00", recent[3]["filed"]!!.jsonPrimitive.content)
        }

    @Test
    fun `a search counts its hits per folder, year, type and tier, and the open folder scopes only the list`() =
        testApplication {
            start()
            val (browser, _) = signedIn()
            val area = "10-19 Finanzen"
            val inArea = "&folder=" + java.net.URLEncoder.encode(area, Charsets.UTF_8)

            // The whole vault: the facets count the hits the list shows, each folder those below it.
            val all = json(browser.get("/api/search?q=Rechnung&limit=100&facets=true"))
            val hits = all.docs()
            val facets = all.obj("facets")
            assertTrue(hits.size > 5)
            assertEquals(hits.size, facets.int("everywhere"))
            assertEquals(hits.size, facets.int("total"))
            val hitsInArea = hits.count { it.str("folder").startsWith("$area/") }
            assertTrue(hitsInArea in 1 until hits.size)
            assertEquals(hitsInArea, facets.obj("folders").int(area))
            for (hit in hits) {
                val chain = hit.str("folder").split('/').runningReduce { a, b -> "$a/$b" }
                chain.forEach { assertTrue(facets.obj("folders").int(it) >= 1, it) }
            }
            assertEquals(hits.size, facets.obj("years").values.sumOf { it.jsonPrimitive.int })
            assertEquals(hits.size, facets.obj("types").values.sumOf { it.jsonPrimitive.int })
            for (tier in listOf("open", "redacted", "ask", "sealed")) {
                assertEquals(hits.count { it.str("tier") == tier }, facets.obj("tiers").int(tier), tier)
            }
            assertEquals(100, facets.int("depth"))

            // A folder scopes the list, in the order a search without facets gives; the tree's
            // counts still cover the whole vault.
            val scoped = json(browser.get("/api/search?q=Rechnung&limit=100&facets=true$inArea"))
            val scopedHits = scoped.docs()
            assertEquals(hitsInArea, scopedHits.size)
            assertTrue(scopedHits.all { it.str("folder").startsWith("$area/") })
            assertEquals(hitsInArea, scoped.obj("facets").int("total"))
            assertEquals(hits.size, scoped.obj("facets").int("everywhere"))
            assertEquals(facets.obj("folders"), scoped.obj("facets").obj("folders"))
            val plain = json(browser.get("/api/search?q=Rechnung$inArea"))
            assertEquals(plain.docs().map { it.str("id") }, scopedHits.take(30).map { it.str("id") })
            assertTrue(plain["facets"].let { it == null || it is JsonNull })

            // Every other filter narrows the counts outside the folder as well.
            val invoices = json(browser.get("/api/search?q=Rechnung&limit=100&facets=true&type=invoice$inArea"))
            assertEquals(hits.count { it.str("type") == "invoice" }, invoices.obj("facets").int("everywhere"))
            assertEquals(
                hits.count { it.str("type") == "invoice" && it.str("folder").startsWith("$area/") },
                invoices.obj("facets").obj("folders").int(area),
            )
            assertEquals(mapOf("invoice" to invoices.docs().size), invoices.obj("facets").obj("types").ints())

            // No query: everything below the folder, newest first, counted as the tree counts.
            val below = json(browser.get("/api/search?facets=true$inArea"))
            val tree = json(browser.get("/api/tree"))
            val node = tree["children"]!!.jsonArray.map { it.jsonObject }.first { it.str("path") == area }
            assertEquals(node.int("documents"), below.docs().size)
            assertEquals(node.int("documents"), below.obj("facets").int("total"))
            assertEquals(tree.int("documents"), below.obj("facets").int("everywhere"))
            val dates = below.docs().mapNotNull { it["date"]?.jsonPrimitive?.contentOrNull }
            assertEquals(dates.sortedDescending(), dates)
            // Nothing at all: no list, but the whole vault counted.
            val root = json(browser.get("/api/search?facets=true"))
            assertTrue(root.docs().isEmpty())
            assertEquals(tree.int("documents"), root.obj("facets").obj("folders").int(area) + root.otherAreas(area))
        }

    @Test
    fun `the forms get the vault's correspondents, types and tags, most used first, with a usual folder`() =
        testApplication {
            start()
            val (browser, _) = signedIn()
            val filed = service.snapshot!!.documents.filter { it.location.zone == Location.Zone.VAULT }
            val words = json(browser.get("/api/vocabulary"))

            val types = words["types"]!!.jsonArray.map { it.jsonObject }
            assertEquals(filed.mapNotNull { it.meta.type }.toSet(), types.map { it.str("value") }.toSet())
            assertEquals(types.map { it.int("count") }.sortedDescending(), types.map { it.int("count") })
            val invoices = filed.count { it.meta.type == "invoice" }
            assertEquals(invoices, types.first { it.str("value") == "invoice" }.int("count"))

            val tags = words["tags"]!!.jsonArray.map { it.jsonObject }
            assertEquals(filed.flatMap { it.meta.tags }.toSet(), tags.map { it.str("value") }.toSet())

            // A correspondent comes with the folder most of its documents are in.
            val correspondents = words["correspondents"]!!.jsonArray.map { it.jsonObject }
            val busiest =
                filed
                    .filter {
                        it.meta.correspondent != null
                    }.groupBy { it.meta.correspondent!! }
                    .maxBy { it.value.size }
            val term = correspondents.first { it.str("value") == busiest.key }
            assertEquals(busiest.value.size, term.int("count"))
            assertEquals(
                busiest.value
                    .groupingBy { it.location.folder }
                    .eachCount()
                    .maxBy { it.value }
                    .key,
                term.str("folder"),
            )
            // Nothing from the inbox or the trash.
            val inboxOnly =
                service.snapshot!!
                    .documents
                    .filter { it.location.zone == Location.Zone.INBOX }
                    .mapNotNull { it.meta.correspondent }
                    .filter { c -> filed.none { it.meta.correspondent == c } }
            assertTrue(correspondents.none { it.str("value") in inboxOnly })
        }

    @Test
    fun `documents in quarantine are counted, listed and counted again in a search's facets`() =
        testApplication {
            start()
            val (browser, _) = signedIn()
            // The sample vault's inbox has flagged scans; a filed document gets a flag here.
            val target =
                service.snapshot!!.documents.first {
                    it.location.zone == Location.Zone.VAULT && it.notesPath != null && it.meta.flags.isEmpty()
                }
            val notes = vault.resolve(target.notesPath!!)
            notes.writeText(notes.readText().replaceFirst("\nadded:", "\nflags: [javascript]\nadded:"))
            service.sync()
            val documents = service.snapshot!!.documents
            val filed = documents.filter { it.location.zone == Location.Zone.VAULT && it.meta.flags.isNotEmpty() }
            val inbox = documents.count { it.location.zone == Location.Zone.INBOX && it.meta.flags.isNotEmpty() }
            assertTrue(filed.any { it.meta.id == target.meta.id })
            assertTrue(inbox > 0)

            val overview = json(browser.get("/api/overview"))
            assertEquals(filed.size, overview.int("quarantined"))
            assertEquals(inbox, overview.int("quarantinedInbox"))

            // Filters alone: every filed document in quarantine, and nothing else.
            val listed = json(browser.get("/api/search?quarantine=true&facets=true"))
            assertEquals(filed.mapNotNull { it.meta.id }.toSet(), listed.docs().map { it.str("id") }.toSet())
            assertTrue(listed.docs().all { it["flags"]!!.jsonArray.isNotEmpty() })
            assertEquals(filed.size, listed.obj("facets").int("quarantined"))
            // The whole vault's facets count them too, so the Vault view can offer the filter.
            assertEquals(filed.size, json(browser.get("/api/search?facets=true")).obj("facets").int("quarantined"))
        }

    @Test
    fun `a PDF's pages come as pictures for a browser without a PDF viewer`() =
        testApplication {
            start()
            val (browser, _) = signedIn()
            val snapshot = service.snapshot!!
            val pdf = snapshot.documents.first { it.location.zone == Location.Zone.VAULT && it.path.endsWith(".pdf") }
            val id = pdf.meta.id!!

            val pages = json(browser.get("/api/documents/$id/pages"))["pages"]!!.jsonArray
            assertTrue(pages.isNotEmpty())
            assertTrue(pages[0].jsonObject["width"]!!.jsonPrimitive.int > 0)

            val page = browser.get("/api/documents/$id/pages/1?width=400")
            assertEquals(HttpStatusCode.OK, page.status)
            assertEquals("image/jpeg", page.headers[HttpHeaders.ContentType])
            assertEquals("no-store", page.headers[HttpHeaders.CacheControl])
            val bytes = page.readRawBytes()
            assertEquals(0xFF.toByte(), bytes[0])
            assertEquals(0xD8.toByte(), bytes[1])
            assertEquals(
                400,
                javax.imageio.ImageIO
                    .read(bytes.inputStream())
                    .width,
            )

            assertEquals(HttpStatusCode.NotFound, browser.get("/api/documents/$id/pages/${pages.size + 1}").status)
            val image = snapshot.documents.first { it.meta.id != null && it.path.endsWith(".jpg") }
            assertEquals(HttpStatusCode.BadRequest, browser.get("/api/documents/${image.meta.id}/pages").status)
        }

    @Test
    fun `a document's first page comes small, drawn once and kept in the cache`() =
        testApplication {
            start()
            val (browser, _) = signedIn()
            val snapshot = service.snapshot!!
            val pdf = snapshot.documents.first { it.location.zone == Location.Zone.VAULT && it.path.endsWith(".pdf") }

            val first = browser.get("/api/documents/${pdf.meta.id}/thumbnail?width=300")
            assertEquals(HttpStatusCode.OK, first.status)
            assertEquals("image/jpeg", first.headers[HttpHeaders.ContentType])
            assertEquals("no-store", first.headers[HttpHeaders.CacheControl])
            val bytes = first.readRawBytes()
            // The next width up that chiro draws.
            assertEquals(
                320,
                javax.imageio.ImageIO
                    .read(bytes.inputStream())
                    .width,
            )
            val kept = vault.resolve(".chiro/thumbs/${snapshot.hashes[pdf.path]}-w320.jpg")
            assertTrue(kept.exists())
            assertContentEquals(bytes, browser.get("/api/documents/${pdf.meta.id}/thumbnail?width=300").readRawBytes())

            // A picture is scaled down; a Markdown document has none.
            val image = snapshot.documents.first { it.meta.id != null && it.path.endsWith(".png") }
            val small = browser.get("/api/documents/${image.meta.id}/thumbnail?width=100")
            assertEquals(HttpStatusCode.OK, small.status)
            assertEquals(
                160,
                javax.imageio.ImageIO
                    .read(small.readRawBytes().inputStream())
                    .width,
            )
            val markdown = snapshot.documents.first { it.meta.id != null && it.fileName.endsWith(".md") }
            assertEquals(HttpStatusCode.NotFound, browser.get("/api/documents/${markdown.meta.id}/thumbnail").status)

            // The full scan drops the pictures of bytes no document has.
            val stale = vault.resolve(".chiro/thumbs/${"0".repeat(64)}-w160.jpg").also { it.writeBytes(byteArrayOf(1)) }
            service.sync(full = true)
            assertFalse(stale.exists())
            assertTrue(kept.exists())
        }

    @Test
    fun `the app gets a strict CSP and an approval page keeps its own`() =
        testApplication {
            start()
            val app = client.get("/api/status")
            assertContains(app.headers["Content-Security-Policy"].orEmpty(), "script-src 'self'")
            assertEquals("no-referrer", app.headers["Referrer-Policy"])
            val page = client.get("/approvals/01AAAAAAAAAAAAAAAAAAAAAAAA")
            assertContains(page.headers["Content-Security-Policy"].orEmpty(), "default-src 'none'")
        }
}

private fun JsonObject.obj(key: String): JsonObject = this[key]!!.jsonObject

private fun JsonObject.str(key: String): String = this[key]!!.jsonPrimitive.content

/** A count, 0 when the key is missing (facets leave out what has no hit). */
private fun JsonObject.int(key: String): Int = this[key]?.jsonPrimitive?.int ?: 0

private fun JsonObject.ints(): Map<String, Int> = mapValues { it.value.jsonPrimitive.int }

private fun JsonObject.docs(): List<JsonObject> = this["results"]!!.jsonArray.map { it.jsonObject["doc"]!!.jsonObject }

/** The documents the root's facets count in every area but [area]. */
private fun JsonObject.otherAreas(area: String): Int =
    obj("facets")
        .obj("folders")
        .filterKeys { !it.contains('/') && it != area }
        .values
        .sumOf { it.jsonPrimitive.int }
