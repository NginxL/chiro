package chiro.core.config

import chiro.core.approval.Notifier
import chiro.core.knownsecrets.Age
import chiro.core.knownsecrets.KnownSecretsSource
import chiro.core.knownsecrets.KnownSecretsStore
import chiro.core.knownsecrets.KnownSecretsUnavailable
import chiro.core.pii.PiiDetector
import chiro.core.search.Embedder
import java.nio.file.Files
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EnvironmentTest {
    private val dir = Files.createTempDirectory("chiro-env")

    private fun secretFile(text: String) = Files.createTempFile(dir, "secret", "").also { it.writeText(text) }

    @Test
    fun `a secret comes from NAME or from the file NAME_FILE names, without its line break`() {
        val file = secretFile("tk_fromafile\n")
        val env = Environment.of(mapOf("CHIRO_NTFY_TOKEN_FILE" to file.toString(), "ANTHROPIC_API_KEY" to " sk-plain "))
        assertEquals("tk_fromafile", env["CHIRO_NTFY_TOKEN"])
        assertEquals("sk-plain", env["ANTHROPIC_API_KEY"])
        assertNull(env["CHIRO_NTFY_TOKEN_FILE"], "the file's name is consumed, so nothing reads it twice")
        assertEquals(emptyMap(), env.problems)
        assertEquals(listOf("CHIRO_NTFY_TOKEN", "ANTHROPIC_API_KEY"), env.secretsSet)
        // Which variable gave it, and from which file: what the Backups page shows, never the value.
        assertEquals("CHIRO_NTFY_TOKEN_FILE", env.via("CHIRO_NTFY_TOKEN"))
        assertEquals(file, env.file("CHIRO_NTFY_TOKEN"))
        assertEquals("ANTHROPIC_API_KEY", env.via("ANTHROPIC_API_KEY"))
        assertNull(env.file("ANTHROPIC_API_KEY"))
        assertNull(env.via("CHIRO_SECRETS_KEY"), "unset")
        // The Server page's source is via for a secret.
        assertEquals("CHIRO_NTFY_TOKEN_FILE", env.source("CHIRO_NTFY_TOKEN"))
        // Blank counts as unset, so a compose file's empty `NAME=` beside a NAME_FILE is fine.
        assertEquals(
            "tk_fromafile",
            Environment.of(mapOf("CHIRO_NTFY_TOKEN" to "", "CHIRO_NTFY_TOKEN_FILE" to "$file"))["CHIRO_NTFY_TOKEN"],
        )
    }

    @Test
    fun `both at once, an unreadable file and an empty one are problems, and the secret stays unset`() {
        val file = secretFile("tk_fromafile")
        val both = Environment.of(mapOf("CHIRO_NTFY_TOKEN" to "tk_plain", "CHIRO_NTFY_TOKEN_FILE" to "$file"))
        assertNull(both["CHIRO_NTFY_TOKEN"])
        assertTrue(both.problems.getValue("CHIRO_NTFY_TOKEN").contains("both set"))

        val missing = Environment.of(mapOf("ANTHROPIC_API_KEY_FILE" to "$dir/nothing-here"))
        assertNull(missing["ANTHROPIC_API_KEY"])
        assertEquals(
            "ANTHROPIC_API_KEY_FILE: $dir/nothing-here cannot be read (there is no such file)",
            missing.problems["ANTHROPIC_API_KEY"],
        )

        val empty = Environment.of(mapOf("CHIRO_SECRETS_KEY_FILE" to "${secretFile("\n")}"))
        assertNull(empty["CHIRO_SECRETS_KEY"])
        assertTrue(empty.problems.getValue("CHIRO_SECRETS_KEY").endsWith("is empty"))
        // A problem names the variable and the file, never what is in it.
        assertFalse((both.problems.values + missing.problems.values).any { "tk_" in it })
    }

    @Test
    fun `companions give their compose addresses unless the variable names another`() {
        val env =
            Environment.of(
                mapOf(
                    "CHIRO_COMPANIONS" to "ollama, PII,unknown",
                    "CHIRO_PII_URL" to "http://shared-pii:3000",
                ),
            )
        assertEquals("http://ollama:11434", env["CHIRO_OLLAMA_URL"])
        assertEquals("http://shared-pii:3000", env["CHIRO_PII_URL"])
        assertNull(env["CHIRO_NTFY_URL"], "ntfy is not among them")
        assertEquals(mapOf("ollama" to "http://ollama:11434", "pii" to "http://shared-pii:3000"), env.companions)
        assertEquals("the ollama companion", env.source("CHIRO_OLLAMA_URL"))
        assertEquals("CHIRO_PII_URL", env.source("CHIRO_PII_URL"))
        assertNull(env.source("CHIRO_NTFY_URL"))

        assertNotNull(Embedder.fromEnvironment(mapOf("CHIRO_COMPANIONS" to "ollama")))
        assertNotNull(PiiDetector.fromEnvironment(mapOf("CHIRO_COMPANIONS" to "pii")))
        assertNull(PiiDetector.fromEnvironment(mapOf("CHIRO_COMPANIONS" to "")))
        assertNotNull(Notifier.fromEnvironment(mapOf("CHIRO_COMPANIONS" to "ntfy")))
    }

    @Test
    fun `a push token that cannot be read means no pushes, said once`() {
        val said = mutableListOf<String>()
        val notifier =
            Notifier.fromEnvironment(
                mapOf("CHIRO_NTFY_URL" to "http://ntfy/chiro", "CHIRO_NTFY_TOKEN_FILE" to "$dir/none"),
                log = { said += it },
            )
        assertNull(notifier)
        assertEquals(1, said.size)
        assertTrue(said.single().startsWith("Pushes: off: CHIRO_NTFY_TOKEN_FILE: "), said.single())
    }

    @Test
    fun `the known-secrets key fails closed when both are set or its file cannot be read`() {
        val identity = Age.generateIdentity()
        val keyFile = secretFile("# created: today\n$identity\n")
        val list = dir.resolve("s.age").toString()
        assertNotNull(
            KnownSecretsStore.fromEnvironment(
                mapOf(
                    "CHIRO_SECRETS_KEY_FILE" to "$keyFile",
                    "CHIRO_SECRETS" to list,
                ),
            ),
        )
        assertFailsWith<KnownSecretsUnavailable> {
            KnownSecretsStore.fromEnvironment(
                mapOf("CHIRO_SECRETS_KEY" to identity, "CHIRO_SECRETS_KEY_FILE" to "$keyFile", "CHIRO_SECRETS" to list),
            )
        }
        // The list then counts as configured but broken: everything that needs it stops, nothing is sent.
        val source = KnownSecretsSource.fromEnvironment(mapOf("CHIRO_SECRETS_KEY_FILE" to "$dir/gone"))
        assertTrue(source.configured)
        assertFailsWith<KnownSecretsUnavailable> { source.current() }
    }

    @Test
    fun `a folder chiro cannot write is named with its owner and the fix`() {
        val folder = Files.createTempDirectory(dir, "vault")
        assertNull(Environment.unwritable(folder, "the vault folder"))
        assertNull(Environment.unwritable(dir.resolve("absent"), "the data folder"))
        folder.toFile().setWritable(false)
        try {
            val said = Environment.unwritable(folder, "the vault folder")
            // Running as root, every folder is writable; the message is checked where it is not.
            if (Files.isWritable(folder)) return
            assertNotNull(said)
            assertTrue(said.startsWith("chiro cannot write the vault folder $folder"))
        } finally {
            folder.toFile().setWritable(true)
        }
    }
}
