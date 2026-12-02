package chiro.core.policy

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class PoliciesTest {
    private val base =
        """
        chiro: 0
        default_tier: redacted
        tiers:
          - { id: open, name: Open, local: full, cloud: full }
          - { id: redacted, name: Redacted, local: full, cloud: redacted }
          - { id: ask, name: Ask, local: approve, cloud: approve_redacted }
          - { id: sealed, name: Sealed, local: deny, cloud: deny }
        """.trimIndent() + "\n"

    @Test
    fun `ask_search_metadata reads minimal, title and full, and a title when it is not set`() {
        assertEquals(ListedMetadata.TITLE, Policies.parse(base).askSearchMetadata)
        for (level in ListedMetadata.entries) {
            assertEquals(
                level,
                Policies.parse(base + "ask_search_metadata: ${level.wire}   # a comment\n").askSearchMetadata,
            )
        }
        assertFailsWith<IllegalArgumentException> { Policies.parse(base + "ask_search_metadata: everything\n") }
    }

    @Test
    fun `reveal is none unless a tier says approve, and the cap is ten an hour`() {
        val none = Policies.parse(base)
        assertEquals(listOf(false, false, false, false), none.tiers.map { it.reveal })
        assertEquals(10, none.bulkBrake.reveals)
        val on =
            Policies.parse(
                base.replace("cloud: redacted }", "cloud: redacted, reveal: approve }") +
                    "bulk_brake: { reveals: 3 }\n",
            )
        assertEquals(listOf("redacted"), on.tiers.filter { it.reveal }.map { it.id })
        assertEquals(true, on.reveals("redacted"))
        assertEquals(false, on.reveals("ask"))
        assertEquals(3, on.bulkBrake.reveals)
        assertEquals(50, on.bulkBrake.documents)
        val off = Policies.parse(base.replace("cloud: redacted }", "cloud: redacted, reveal: none }"))
        assertEquals(false, off.reveals("redacted"))
        // Anything but approve or none, such as yes or true, is refused, not guessed.
        for (value in listOf("yes", "true", "always")) {
            assertFailsWith<IllegalArgumentException> {
                Policies.parse(base.replace("cloud: redacted }", "cloud: redacted, reveal: $value }"))
            }
        }
    }

    @Test
    fun `a new vault gets the default, a title`() {
        val dir = kotlin.io.path.createTempDirectory("chiro-init")
        try {
            chiro.core.init
                .VaultInitializer(
                    chiro.core.init.StarterScheme
                        .bundled("de"),
                ).init(dir.resolve("vault"))
            val file =
                kotlin.io.path
                    .Path(
                        dir.toString(),
                        "vault",
                    ).toFile()
                    .walk()
                    .first { it.name == "policies.yaml" }
                    .toPath()
            assertEquals(ListedMetadata.TITLE, Policies.load(file).askSearchMetadata)
            // Values in clear are off, the key there to find.
            val written = Policies.load(file)
            assertEquals(emptyList(), written.tiers.filter { it.reveal })
            kotlin.test.assertContains(file.toFile().readText(), "reveal: none")
            assertEquals(
                emptyList(),
                chiro.core.vault
                    .SchemaCheck()
                    .check(
                        chiro.core.vault.SchemaCheck.Schema.POLICIES,
                        org.snakeyaml.engine.v2.api
                            .Load(
                                org.snakeyaml.engine.v2.api.LoadSettings
                                    .builder()
                                    .build(),
                            ).loadFromString(file.toFile().readText()),
                    ),
            )
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
