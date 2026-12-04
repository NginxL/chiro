package chiro.server

import chiro.core.service.VaultService
import chiro.server.web.NO_VAULT
import chiro.server.web.sentence
import chiro.server.web.sentences
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class ApplicationTest {
    @Test
    fun `health reports ok`() =
        testApplication {
            application { chiroModule() }

            val response = client.get("/health")

            assertEquals(HttpStatusCode.OK, response.status)
            assertContains(response.bodyAsText(), "\"status\":\"ok\"")
        }

    @Test
    fun `version reports a version and a commit`() =
        testApplication {
            application { chiroModule() }

            val body = client.get("/version").bodyAsText()

            assertContains(body, "\"version\":")
            assertContains(body, "\"commit\":")
        }

    @Test
    fun `status without a vault says so`() =
        testApplication {
            application { chiroModule() }
            assertContains(client.get("/api/status").bodyAsText(), "\"vault\":false")
        }

    @Test
    fun `without a vault the API and the gateway say which variable to set, never with the web app's page`() =
        testApplication {
            application { chiroModule() }
            val plans = client.get("/api/plans")
            assertEquals(HttpStatusCode.ServiceUnavailable, plans.status)
            assertEquals(
                ContentType.Application.Json,
                plans.contentType()?.withoutParameters(),
            )
            assertContains(plans.bodyAsText(), "Set CHIRO_VAULT to the vault's folder")
            val mcp = client.post("/mcp")
            assertEquals(HttpStatusCode.ServiceUnavailable, mcp.status)
            assertEquals(NO_VAULT, mcp.bodyAsText())
            // The two the web app asks first still answer.
            assertEquals(HttpStatusCode.OK, client.get("/api/status").status)
            assertContains(client.get("/api/session").bodyAsText(), "\"vault\":\"none\"")
        }

    @Test
    fun `a share that reaches the server is not read, and leads to the page that asks for it again`() =
        testApplication {
            application { chiroModule() }
            val response =
                createClient { followRedirects = false }.post("/inbox/shared") {
                    setBody(
                        MultiPartFormDataContent(
                            formData {
                                append(
                                    "files",
                                    "%PDF-1.4 a scan".toByteArray(),
                                    Headers.build {
                                        append(HttpHeaders.ContentType, "application/pdf")
                                        append(HttpHeaders.ContentDisposition, "filename=\"Scan.pdf\"")
                                    },
                                )
                            },
                        ),
                    )
                }
            assertEquals(HttpStatusCode.SeeOther, response.status)
            assertEquals("/inbox/shared?missed=1", response.headers[HttpHeaders.Location])
        }

    @Test
    fun `something chiro did not expect is logged, and the answer says where the reason is`() =
        testApplication {
            application {
                chiroModule()
                routing {
                    get("/api/boom") { error("a bug") }
                    get("/boom") { error("a bug") }
                }
            }
            val api = client.get("/api/boom")
            assertEquals(HttpStatusCode.InternalServerError, api.status)
            assertEquals("""{"error":"$UNEXPECTED"}""", api.bodyAsText())
            val page = client.get("/boom")
            assertEquals(HttpStatusCode.InternalServerError, page.status)
            assertEquals(UNEXPECTED, page.bodyAsText())
        }

    @Test
    fun `error texts are sentences, and names keep their small letter`() {
        assertEquals("No such route.", sentence("no such route"))
        assertEquals("Only chiro and you remove folders.", sentence("only chiro and you remove folders"))
        assertEquals("chiro cannot draw this file.", sentence("chiro cannot draw this file"))
        assertEquals("chiro's log has the reason.", sentence("chiro's log has the reason"))
        assertEquals("letter.pdf is in the trash.", sentence("letter.pdf is in the trash"))
        assertEquals("\"12 Bills\" is not an ID folder.", sentence("\"12 Bills\" is not an ID folder"))
        assertEquals("Done already.", sentence("Done already."))
        assertEquals(
            "A is wrong. B is wrong.",
            sentences(listOf("a is wrong", "b is wrong", "a is wrong.")),
        )
    }

    @Test
    fun `status with the sample vault counts documents and names none`() {
        val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
        val vault =
            createTempDirectory(
                "chiro-server",
            ).resolve("vault").also { sample.toFile().copyRecursively(it.toFile()) }
        try {
            testApplication {
                // No OCR here: a background pass would still be writing when the test deletes the vault.
                application { chiroModule(VaultService(vault), ocrTools = null) }
                // The first sync runs in the background: wait until it has counted the documents.
                var body = client.get("/api/status").bodyAsText()
                val deadline = System.currentTimeMillis() + 10_000
                while ("\"lastSync\":null" in body && System.currentTimeMillis() < deadline) {
                    Thread.sleep(100)
                    body = client.get("/api/status").bodyAsText()
                }
                assertContains(body, "\"vault\":true")
                assertContains(body, "\"filedDocuments\":59")
                assertContains(body, "\"inboxDocuments\":4")
                assertFalse(body.contains(".pdf"))
            }
        } finally {
            vault.parent.toFile().deleteRecursively()
        }
    }
}
