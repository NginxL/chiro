package chiro.server

import chiro.core.init.StarterScheme
import chiro.core.init.VaultInitializer
import chiro.core.journal.JournalEvent
import chiro.core.knownsecrets.KnownSecretsSource
import chiro.core.policy.Policies
import chiro.core.policy.Release
import chiro.core.policy.Rule
import chiro.core.policy.Tier
import chiro.core.service.VaultService
import chiro.core.vault.SchemaCheck
import chiro.server.web.PoliciesAnswer
import chiro.server.web.PolicyForm
import chiro.server.web.PolicyFormRequest
import chiro.server.web.RuleForm
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The Policies page as a form: what it writes into policies.yaml, and what it refuses. */
class PolicyFormTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val root = createTempDirectory("chiro-policy-form")
    private val vault: Path = root.resolve("vault").also { sample.toFile().copyRecursively(it.toFile()) }
    private val policiesFile = vault.resolve("00-09 System/01 Chiro/policies.yaml")
    private val json = Json { ignoreUnknownKeys = true }

    @AfterTest
    fun cleanUp() {
        root.toFile().deleteRecursively()
    }

    private fun start(): VaultService = VaultService(vault).also { it.sync() }

    private suspend fun OwnerBrowser.answer(): PoliciesAnswer =
        json.decodeFromString(PoliciesAnswer.serializer(), json("/api/policies").toString())

    /** The form as the page sends it: every part as the server answered it. */
    private fun form(a: PoliciesAnswer) =
        PolicyFormRequest(
            sha256 = a.sha256,
            settings = a.settings,
            tiers = a.tiers,
            rules =
                a.rules.map {
                    RuleForm(
                        it.name,
                        it.tags,
                        it.types,
                        it.correspondents,
                        it.paths,
                        it.tier,
                        it.holdYears,
                    )
                },
        )

    private fun body(r: PolicyFormRequest) = json.encodeToString(PolicyFormRequest.serializer(), r)

    @Test
    fun `a form save keeps the comments outside the rules and on the tiers' lines, and is journalled`() {
        val text =
            policiesFile
                .readText()
                .replaceFirst("chiro: 0\n", "# The test vault's policies\nchiro: 0\n")
                .replace("  - id: ask\n", "  # asks before anything leaves\n  - id: ask\n")
                .replace("rules:\n", "rules:                 # all of them apply\n  # invented for the test\n")
        policiesFile.writeText(text)
        val service = start()
        testApplication {
            application { chiroModule(service, ocrTools = null, piiDetector = null, secrets = KnownSecretsSource.NONE) }
            val browser = signedIn(vault)
            val answer = browser.answer()
            assertTrue(answer.formEditable)
            assertEquals(1, answer.rulesComments)
            assertEquals(listOf("steuer/*"), answer.rules.first().tags)
            assertEquals(listOf("payslip"), answer.rules[1].types)

            val name = "Verträge: alt # \"neu\" 'x' äöüß"
            val r =
                form(answer).let { f ->
                    f.copy(
                        tiers = f.tiers!!.map { if (it.id == "redacted") it.copy(name = "Geschwärzt") else it },
                        rules = f.rules!! + RuleForm(name, types = listOf("contract"), tier = "ask", holdYears = 6),
                    )
                }
            val impact = browser.postJson("/api/policies/form/check", body(r)).obj
            assertEquals(0, impact["errors"]!!.jsonArray.size, impact.toString())
            assertEquals("0", impact["looser"]!!.jsonPrimitive.content)
            browser
                .put(
                    "/api/policies/form",
                    body(r),
                ).let { assertEquals(HttpStatusCode.OK, it.status, it.bodyAsText()) }

            val after = policiesFile.readText()
            assertContains(after, "# The test vault's policies\nchiro: 0\n")
            assertContains(after, "  # asks before anything leaves\n  - id: ask\n")
            assertContains(after, "    name: Geschwärzt\n")
            assertContains(after, "    reveal: none              # approve: a client may ask")
            assertContains(after, "rules:                 # all of them apply\n  - name: ")
            assertFalse("# invented for the test" in after)
            // Before the tiers and after the rules, every line is as it was.
            assertEquals(text.substringBefore("tiers:"), after.substringBefore("tiers:"))
            assertEquals(text.substringAfter("\nask_search_metadata"), after.substringAfter("\nask_search_metadata"))
            assertEquals(
                JournalEvent.POLICY_CHANGED,
                service
                    .journal()!!
                    .read()
                    .last()
                    .type,
            )
            assertEquals(
                "user",
                service
                    .journal()!!
                    .read()
                    .last()
                    .by,
            )

            val back = browser.answer()
            assertEquals("Geschwärzt", back.tiers[1].name)
            assertEquals(name, back.rules.last().name)
            assertEquals(listOf("contract"), back.rules.last().types)
            assertEquals(6, back.rules.last().holdYears)
            assertEquals(0, back.rulesComments)
            // The same form again changes nothing.
            browser
                .put("/api/policies/form", body(form(back)))
                .let { assertContains(it.bodyAsText(), "Nothing changed") }
        }
    }

    /** The commented policies.yaml `chiro init` writes: the page edits it as a form, and its comments stay. */
    @Test
    fun `a vault made by chiro init saves through the settings and the form`() {
        val fresh = root.resolve("fresh")
        VaultInitializer(StarterScheme.bundled("en")).init(fresh)
        val file = fresh.resolve("00-09 System/01 Chiro/policies.yaml")
        val service = VaultService(fresh).also { it.sync() }
        testApplication {
            application { chiroModule(service, ocrTools = null, piiDetector = null, secrets = KnownSecretsSource.NONE) }
            val browser = signedIn(fresh)
            val answer = browser.answer()
            assertTrue(answer.formEditable, answer.formLimits.toString())
            assertEquals(0, answer.rulesComments)
            assertEquals(listOf("tax/*"), answer.rules.first().tags)

            val settings =
                """{"sha256":"${answer.sha256}","trashRetentionDays":45,"askSearchMetadata":"minimal","bulkBrakeReveals":4}"""
            browser
                .put(
                    "/api/policies/settings",
                    settings,
                ).let { assertEquals(HttpStatusCode.OK, it.status, it.bodyAsText()) }
            val afterSettings = file.readText()
            assertContains(afterSettings, "  retention_days: 45          # days in the trash before the daily purge")
            assertContains(afterSettings, "ask_search_metadata: minimal    # what a client sees of a document")
            assertContains(afterSettings, "  reveals: 4                 # requests to show redacted values in clear")

            val form =
                form(browser.answer()).let { f ->
                    f.copy(
                        tiers = f.tiers!!.map { if (it.id == "ask") it.copy(name = "Ask first") else it },
                        rules = f.rules!! + RuleForm("Contracts", types = listOf("contract"), tier = "ask"),
                    )
                }
            browser
                .put(
                    "/api/policies/form",
                    body(form),
                ).let { assertEquals(HttpStatusCode.OK, it.status, it.bodyAsText()) }
            val after = file.readText()
            val policies = Policies.parse(after)
            assertEquals("Ask first", policies.tiers[2].name)
            assertEquals(listOf("Tax documents, 10 years", "Payslips", "Contracts"), policies.rules.map { it.name })
            assertEquals(45, policies.trashRetentionDays)
            // The comments outside the rules, and the one on the rules: line, stay.
            assertContains(after, "rules:                        # each match tightens")
            assertContains(after, "    reveal: none              # none | approve\n")
            assertContains(after, "default_tier: redacted        # the tier of a folder")
            assertEquals(
                emptyList(),
                SchemaCheck().check(
                    SchemaCheck.Schema.POLICIES,
                    Load(LoadSettings.builder().build()).loadFromString(after),
                ),
            )
        }
    }

    @Test
    fun `rules written by the form read back as the same rules, whatever their names and globs hold`() {
        val text = policiesFile.readText()
        val rules =
            listOf(
                RuleForm(
                    "Verträge: alt # \"neu\" 'x' — äöüß",
                    tags = listOf("vertrag/*", "*.alt", "{a,b}", "[x]", "steuer/**"),
                    tier = "ask",
                    holdYears = 7,
                ),
                RuleForm(
                    "true",
                    types = listOf("~", "null", "123", "- x", "1e3", "yes"),
                    correspondents =
                        listOf(
                            "Nordlicht & Söhne: \"Kiel\"",
                            "@home",
                            "%x",
                            "!x",
                            "&x",
                            "|x",
                            ">x",
                            "'q'",
                            "x #y",
                        ),
                    holdYears = 3,
                ),
                RuleForm(
                    "  Pfade  ",
                    paths = listOf(" 10-19 Finanzen/** ", "**/*.pdf", "a: b", "", "**/*.pdf"),
                    tier = "sealed",
                ),
            )
        val built = PolicyForm.build(text, Policies.parse(text), PolicyFormRequest("", rules = rules))
        assertEquals(emptyList(), built.errors)
        val expected =
            listOf(
                Rule("Verträge: alt # \"neu\" 'x' — äöüß", tags = rules[0].tags, tier = "ask", holdYears = 7),
                Rule("true", types = rules[1].types, correspondents = rules[1].correspondents, holdYears = 3),
                Rule("Pfade", paths = listOf("10-19 Finanzen/**", "**/*.pdf", "a: b"), tier = "sealed"),
            )
        assertEquals(expected, Policies.parse(built.text!!).rules)
        // Block style, one value as a text; the tiers and settings are untouched.
        assertContains(built.text!!, "\n  - name: Pfade\n    match:\n      path:\n        - 10-19 Finanzen/**\n")
        assertContains(built.text!!, "\n      type:\n        - '~'\n")
        assertEquals(text.substringBefore("rules:"), built.text!!.substringBefore("rules:"))
        assertEquals(text.substringAfter("\nask_search_metadata"), built.text!!.substringAfter("\nask_search_metadata"))
    }

    @Test
    fun `two requests at once read the same file the same way`() {
        val text = policiesFile.readText()
        val pool =
            java.util.concurrent.Executors
                .newFixedThreadPool(8)
        try {
            val shapes = (1..200).map { pool.submit<Any> { PolicyForm.shape(text) } }.map { it.get() }
            assertEquals(setOf<Any>(PolicyForm.shape(text)), shapes.toSet())
            assertTrue(PolicyForm.shape(text).limits.isEmpty())
        } finally {
            pool.shutdown()
        }
    }

    @Test
    fun `tiers change in their own lines, a missing key is added, and the rules block is found wherever it ends`() {
        val text =
            """
            chiro: 0
            default_tier: b
            tiers:
            - id: a        # the first
              name: A
              local: full
              cloud: full
            - id: b
              name: "B"
              local: full
              cloud: redacted
              reveal:
            - id: z
              name: Z
              local: deny
              cloud: deny
            rules:   # at least
            - name: one
              match: {type: x}
              tier: b
            # about the trash
            trash:
              retention_days: 30
            """.trimIndent()
        val current = Policies.parse(text)
        val tiers =
            listOf(
                current.tiers[0].let { viewOf(it).copy(name = "Ä: b", cloud = "redacted", reveal = true) },
                viewOf(current.tiers[1]).copy(reveal = true),
                viewOf(current.tiers[2]),
            )
        val rules =
            listOf(RuleForm("one", types = listOf("x"), tier = "z"), RuleForm("two", tags = listOf("*"), holdYears = 2))
        val built = PolicyForm.build(text, current, PolicyFormRequest("", tiers = tiers, rules = rules))
        assertEquals(emptyList(), built.errors)
        val after = built.text!!
        assertContains(
            after,
            "- id: a        # the first\n  name: 'Ä: b'\n  local: full\n  cloud: redacted\n  reveal: approve\n- id: b",
        )
        assertContains(after, "  cloud: redacted\n  reveal: approve\n- id: z")
        assertContains(after, "rules:   # at least\n  - name: one\n")
        assertTrue(after.endsWith("    hold_years: 2\n# about the trash\ntrash:\n  retention_days: 30"), after)
        val parsed = Policies.parse(after)
        assertEquals(Tier("a", "Ä: b", Release.FULL, Release.REDACTED, reveal = true), parsed.tiers[0])
        assertTrue(parsed.tiers[1].reveal)
        assertEquals(listOf("z", null), parsed.rules.map { it.tier })

        // No rules: the key line and its comment stay; without a rules key, the form adds one.
        val none = PolicyForm.build(after, parsed, PolicyFormRequest("", rules = emptyList())).text!!
        assertContains(none, "rules: []   # at least\n# about the trash")
        val bare = text.substringBefore("rules:") + text.substringAfter("  tier: b\n")
        val added = PolicyForm.build(bare, Policies.parse(bare), PolicyFormRequest("", rules = rules.take(1))).text!!
        assertTrue(
            added.endsWith("retention_days: 30\n\nrules:\n  - name: one\n    match:\n      type: x\n    tier: z\n"),
            added,
        )
    }

    @Test
    fun `a looser tier, a release that gives more and newly enabled values in clear need the confirmation`() {
        val service = start()
        testApplication {
            application { chiroModule(service, ocrTools = null, piiDetector = null, secrets = KnownSecretsSource.NONE) }
            val browser = signedIn(vault)

            // Redacted gives cloud clients the full text: no document changes its tier, yet it is looser.
            var answer = browser.answer()
            val fuller =
                form(answer).let { f ->
                    f.copy(
                        tiers =
                            f.tiers!!.map {
                                if (it.id ==
                                    "redacted"
                                ) {
                                    it.copy(cloud = "full")
                                } else {
                                    it
                                }
                            },
                    )
                }
            val impact = browser.postJson("/api/policies/form/check", body(fuller)).obj
            val release = impact["releases"]!!.jsonArray.single().jsonObject
            assertEquals("redacted", release["tier"]!!.jsonPrimitive.content)
            assertEquals("cloud", release["client"]!!.jsonPrimitive.content)
            assertEquals("true", release["looser"]!!.jsonPrimitive.content)
            assertEquals(HttpStatusCode.Conflict, browser.put("/api/policies/form", body(fuller)).status)
            assertEquals(HttpStatusCode.OK, browser.put("/api/policies/form", body(fuller.copy(confirm = true))).status)
            assertContains(
                policiesFile.readText(),
                "  - id: redacted\n    name: Redacted\n    local: full\n    cloud: full\n",
            )

            // Values in clear at Ask.
            answer = browser.answer()
            val reveal =
                form(answer).let { f ->
                    f.copy(
                        tiers =
                            f.tiers!!.map {
                                if (it.id ==
                                    "ask"
                                ) {
                                    it.copy(reveal = true)
                                } else {
                                    it
                                }
                            },
                    )
                }
            val revealCheck = browser.postJson("/api/policies/form/check", body(reveal)).obj
            assertEquals(
                "ask",
                revealCheck["revealOn"]!!
                    .jsonArray
                    .single()
                    .jsonPrimitive.content,
            )
            assertEquals(HttpStatusCode.Conflict, browser.put("/api/policies/form", body(reveal)).status)
            assertEquals(HttpStatusCode.OK, browser.put("/api/policies/form", body(reveal.copy(confirm = true))).status)
            assertContains(policiesFile.readText(), "    cloud: approve_redacted\n    reveal: approve\n")

            // Without the rules, the tax documents and payslips get a looser tier.
            answer = browser.answer()
            val noRules = form(answer).copy(rules = emptyList())
            val looser = browser.postJson("/api/policies/form/check", body(noRules)).obj
            assertTrue(looser["looser"]!!.jsonPrimitive.content.toInt() > 0)
            assertEquals(HttpStatusCode.Conflict, browser.put("/api/policies/form", body(noRules)).status)
            // A stricter release needs nothing.
            val stricter =
                form(answer).let { f ->
                    f.copy(
                        tiers =
                            f.tiers!!.map {
                                if (it.id ==
                                    "open"
                                ) {
                                    it.copy(cloud = "redacted")
                                } else {
                                    it
                                }
                            },
                    )
                }
            assertEquals(HttpStatusCode.OK, browser.put("/api/policies/form", body(stricter)).status)
        }
    }

    @Test
    fun `the form refuses a stale hash, the last tier, idle rules and values in clear without redaction`() {
        val service = start()
        testApplication {
            application { chiroModule(service, ocrTools = null, piiDetector = null, secrets = KnownSecretsSource.NONE) }
            val browser = signedIn(vault)
            val before = policiesFile.readText()
            val f = form(browser.answer())

            suspend fun refused(
                r: PolicyFormRequest,
                status: HttpStatusCode,
                why: String,
            ) {
                val response = browser.put("/api/policies/form", body(r.copy(confirm = true)))
                assertEquals(status, response.status, response.bodyAsText())
                assertContains(response.bodyAsText(), why)
            }
            val stale = f.copy(sha256 = "0".repeat(64), settings = f.settings!!.copy(trashRetentionDays = 9))
            refused(stale, HttpStatusCode.Conflict, "changed meanwhile")
            assertContains(
                browser.postJson("/api/policies/form/check", body(stale)).obj["errors"].toString(),
                "changed meanwhile",
            )

            fun tier(
                id: String,
                change: (chiro.server.web.TierView) -> chiro.server.web.TierView,
            ) = f.copy(tiers = f.tiers!!.map { if (it.id == id) change(it) else it })
            refused(
                tier("sealed") { it.copy(name = "Vault only") },
                HttpStatusCode.BadRequest,
                "never leaves the server",
            )
            refused(tier("sealed") { it.copy(local = "full") }, HttpStatusCode.BadRequest, "never leaves the server")
            refused(
                tier("open") { it.copy(reveal = true) },
                HttpStatusCode.BadRequest,
                "no client gets its text redacted",
            )
            refused(tier("open") { it.copy(name = " ") }, HttpStatusCode.BadRequest, "needs a name")
            refused(tier("open") { it.copy(local = "everything") }, HttpStatusCode.BadRequest, "what a client gets")
            refused(
                f.copy(tiers = f.tiers!!.reversed()),
                HttpStatusCode.BadRequest,
                "ids and order stay",
            )

            fun rule(r: RuleForm) = f.copy(rules = f.rules!! + r)
            refused(rule(RuleForm("Leer", tier = "ask")), HttpStatusCode.BadRequest, "applies to nothing")
            refused(
                rule(RuleForm("Leer", tags = listOf(" ", ""), tier = "ask")),
                HttpStatusCode.BadRequest,
                "applies to nothing",
            )
            refused(rule(RuleForm("Nichts", types = listOf("note"))), HttpStatusCode.BadRequest, "does nothing")
            refused(rule(RuleForm("", types = listOf("note"), tier = "ask")), HttpStatusCode.BadRequest, "needs a name")
            refused(
                rule(RuleForm("Lang", types = listOf("note"), holdYears = 101)),
                HttpStatusCode.BadRequest,
                "1 to 100 years",
            )
            refused(
                rule(RuleForm("Kurz", types = listOf("note"), holdYears = 0)),
                HttpStatusCode.BadRequest,
                "1 to 100 years",
            )
            refused(
                rule(RuleForm("Gehaltsabrechnungen", types = listOf("note"), tier = "ask")),
                HttpStatusCode.BadRequest,
                "give each its own name",
            )
            refused(
                rule(RuleForm("Fremd", types = listOf("note"), tier = "secret")),
                HttpStatusCode.BadRequest,
                "names no tier",
            )
            refused(
                rule(RuleForm("Zwei\nZeilen", types = listOf("note"), tier = "ask")),
                HttpStatusCode.BadRequest,
                "no line breaks",
            )
            refused(
                f.copy(settings = f.settings!!.copy(askSearch = "all\nchiro: 1")),
                HttpStatusCode.BadRequest,
                "ask_search is",
            )
            refused(
                f.copy(settings = f.settings!!.copy(defaultTier = "nowhere")),
                HttpStatusCode.BadRequest,
                "names no tier",
            )
            assertEquals(before, policiesFile.readText())
        }
    }

    @Test
    fun `a file the form cannot write back says so, and the form leaves that part alone`() {
        val text =
            policiesFile
                .readText()
                .replace(Regex("(?s)tiers:\n.*?\n\nrules:"), TIERS_IN_ONE_LINE + "\n\nrules:")
        policiesFile.writeText(text)
        val service = start()
        testApplication {
            application { chiroModule(service, ocrTools = null, piiDetector = null, secrets = KnownSecretsSource.NONE) }
            val browser = signedIn(vault)
            val answer = browser.answer()
            assertFalse(answer.formEditable)
            assertNotNull(answer.formLimits["tiers"])
            assertNull(answer.formLimits["rules"])
            val f = form(answer)
            val renamed = f.copy(tiers = f.tiers!!.map { if (it.id == "open") it.copy(name = "Offen") else it })
            val refused = browser.put("/api/policies/form", body(renamed))
            assertEquals(HttpStatusCode.BadRequest, refused.status)
            assertContains(refused.bodyAsText(), "edited as text")
            // The rules and settings still go through the form; the tiers' line stays as written.
            val ok = f.copy(tiers = null, rules = f.rules!!.map { it.copy(holdYears = 12) })
            assertEquals(HttpStatusCode.OK, browser.put("/api/policies/form", body(ok)).status)
            assertContains(policiesFile.readText(), TIERS_IN_ONE_LINE)
            assertEquals(List(f.rules!!.size) { 12 }, Policies.load(policiesFile).rules.map { it.holdYears })

            // A rule that tests something the form does not show keeps the rules to the text editor.
            policiesFile.writeText(
                policiesFile.readText().replace("type: payslip", "type: payslip\n      folder: Gehalt"),
            )
            service.sync()
            val unknown = browser.answer()
            assertContains(unknown.formLimits["rules"]!!, "folder")
            val change = form(unknown).let { it.copy(rules = it.rules!!.dropLast(1)) }
            assertContains(
                browser.put("/api/policies/form", body(change.copy(confirm = true))).bodyAsText(),
                "edited as text",
            )
        }
    }

    private fun viewOf(t: Tier) =
        chiro.server.web.TierView(t.id, t.name, t.local.name.lowercase(), t.cloud.name.lowercase(), t.reveal)

    private companion object {
        const val TIERS_IN_ONE_LINE =
            "tiers: [{id: open, name: Open, local: full, cloud: full}, {id: redacted, name: Redacted, local: full, " +
                "cloud: redacted}, {id: ask, name: Ask, local: approve, cloud: approve_redacted}, " +
                "{id: sealed, name: Sealed, local: deny, cloud: deny}]"
    }
}
