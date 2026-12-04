package chiro.core.config

import chiro.core.ai.AiSettings
import chiro.core.ai.Provider
import chiro.core.ai.Providers
import chiro.core.backup.BackupConfig
import chiro.core.backup.BackupSchedule
import chiro.core.backup.BackupTarget
import chiro.core.backup.Rclone
import chiro.core.backup.Restic
import chiro.core.backup.TargetKind
import chiro.core.knownsecrets.Age
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The keys and passwords set in the web app: one master key, the environment first, fail closed. */
class SecretResolverTest {
    private val temp: Path = createTempDirectory("chiro-secret-store")
    private val data: Path = temp.resolve("data").createDirectories()
    private val key = Age.generateIdentity()
    private val clock = Clock.fixed(Instant.parse("2031-05-06T07:08:09Z"), ZoneOffset.UTC)

    // Invented values only.
    private val anthropic = "sk-ant-invented-0123456789abcdef"
    private val router = "sk-or-invented-fedcba9876543210"

    @AfterTest
    fun cleanUp() {
        temp.toFile().deleteRecursively()
    }

    private fun resolver(
        env: Map<String, String> = mapOf("CHIRO_SECRETS_KEY" to key),
        store: SecretStore? = SecretStore(data.resolve(DataDir.STORED_SECRETS)),
    ) = SecretResolver(Environment.of(env), store, clock)

    @Test
    fun `a value set in the app is used, encrypted to the master key, owner-only, and opens with age`() {
        val r = resolver()
        assertEquals(StoreStatus.READY, r.status().state)
        assertEquals(SecretChange.SET, r.set("ANTHROPIC_API_KEY", "$anthropic\n"))
        assertEquals(anthropic, r.value("ANTHROPIC_API_KEY"), "the line break of a paste goes")
        val state = r.state("ANTHROPIC_API_KEY")
        assertEquals(SecretSource.APP, state.source)
        assertEquals(Instant.parse("2031-05-06T07:08:09Z"), state.changed)
        assertNull(state.via, "no variable set it")
        assertTrue(state.set)
        assertEquals("the web app", r.environment().source("ANTHROPIC_API_KEY"))

        val file = data.resolve("secrets.age")
        val bytes = file.readBytes()
        assertFalse(String(bytes, Charsets.ISO_8859_1).contains(anthropic), "the file holds no value in clear")
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
        // The age tool opens it with the key: age -d -i key.txt secrets.age.
        val plain = Age.decrypt(bytes, key).toString(Charsets.UTF_8)
        assertContains(plain, "\"v\":1")
        assertContains(plain, "\"ANTHROPIC_API_KEY\"")

        // Another resolver, as after a restart, reads it back.
        assertEquals(anthropic, resolver().value("ANTHROPIC_API_KEY"))
        assertEquals(SecretChange.REPLACED, r.set("ANTHROPIC_API_KEY", "sk-ant-invented-another-one"))
        assertEquals("sk-ant-invented-another-one", resolver().value("ANTHROPIC_API_KEY"))
        assertTrue(r.clear("ANTHROPIC_API_KEY"))
        assertFalse(r.clear("ANTHROPIC_API_KEY"), "nothing left to clear")
        assertNull(r.value("ANTHROPIC_API_KEY"))
    }

    @Test
    fun `the environment comes first, a problem there does not fall back, and the app's value waits`() {
        resolver().set("ANTHROPIC_API_KEY", anthropic)
        val withEnv = resolver(mapOf("CHIRO_SECRETS_KEY" to key, "ANTHROPIC_API_KEY" to "sk-ant-invented-from-env"))
        assertEquals("sk-ant-invented-from-env", withEnv.value("ANTHROPIC_API_KEY"))
        val state = withEnv.state("ANTHROPIC_API_KEY")
        assertEquals(SecretSource.ENVIRONMENT, state.source)
        assertEquals("ANTHROPIC_API_KEY", state.via)
        assertTrue(state.shadowed, "the app's value waits behind it")

        val file = temp.resolve("key.txt").also { it.writeText("sk-ant-invented-from-file") }
        val both =
            resolver(
                mapOf(
                    "CHIRO_SECRETS_KEY" to key,
                    "ANTHROPIC_API_KEY" to "sk-ant-invented-from-env",
                    "ANTHROPIC_API_KEY_FILE" to file.toString(),
                ),
            )
        assertNull(both.value("ANTHROPIC_API_KEY"), "a broken variable is not replaced by the app's value")
        assertNotNull(both.state("ANTHROPIC_API_KEY").problem)
        assertFalse(both.state("ANTHROPIC_API_KEY").set)
    }

    @Test
    fun `without a usable master key or with another one, nothing stored is used and nothing is written`() {
        resolver().set("CHIRO_AI_ROUTER_KEY", router)
        val file = data.resolve("secrets.age")
        val before = file.readBytes()

        val noKey = resolver(emptyMap())
        assertEquals(StoreStatus.LOCKED, noKey.status().state)
        assertContains(noKey.status().message!!, "Put back the key it was made with")
        assertNull(noKey.value("CHIRO_AI_ROUTER_KEY"))
        assertFailsWith<SecretsUnavailable> { noKey.set("CHIRO_AI_ROUTER_KEY", "sk-or-invented-other") }

        val other = resolver(mapOf("CHIRO_SECRETS_KEY" to Age.generateIdentity()))
        assertEquals(StoreStatus.LOCKED, other.status().state)
        assertContains(other.status().message!!, "made with another key")
        assertContains(other.status().message!!, "move the file aside")
        assertNull(other.value("CHIRO_AI_ROUTER_KEY"))
        assertEquals(listOf("CHIRO_SECRETS_KEY"), other.environment().secretsSet)
        assertFailsWith<SecretsUnavailable> { other.clear("CHIRO_AI_ROUTER_KEY") }

        val broken = resolver(mapOf("CHIRO_SECRETS_KEY" to "not-an-age-key"))
        assertEquals(StoreStatus.LOCKED, broken.status().state)
        assertContains(broken.status().message!!, "CHIRO_SECRETS_KEY is not an age key")
        assertNull(broken.value("CHIRO_AI_ROUTER_KEY"))

        // A damaged file: none of it, and it stays as it is.
        file.writeBytes(before.copyOf(before.size - 7))
        val damaged = resolver()
        assertEquals(StoreStatus.LOCKED, damaged.status().state)
        assertNull(damaged.value("CHIRO_AI_ROUTER_KEY"))
        assertFailsWith<SecretsUnavailable> { damaged.set("CHIRO_AI_ROUTER_KEY", router) }
        assertEquals(before.size - 7, file.readBytes().size)
    }

    @Test
    fun `without a key and without a store, the status says how to make the key`() {
        val r = resolver(emptyMap())
        assertEquals(StoreStatus.NO_KEY, r.status().state)
        assertContains(r.status().message!!, "chiro keygen >> .env")
        val e = assertFailsWith<SecretsUnavailable> { r.set("ANTHROPIC_API_KEY", anthropic) }
        assertContains(e.message!!, "master key")
        assertFalse(data.resolve("secrets.age").toFile().exists())

        val none = resolver(store = null)
        assertEquals(StoreStatus.NO_DATA_FOLDER, none.status().state)
        assertFailsWith<SecretsUnavailable> { none.set("ANTHROPIC_API_KEY", anthropic) }
    }

    @Test
    fun `only secrets may be stored, never the master key, and a value has limits`() {
        val r = resolver()
        for (name in listOf(
            "ANTHROPIC_API_KEY",
            "CHIRO_AI_OPEN_ROUTER_KEY",
            "CHIRO_BACKUP_PASSWORD",
            "AWS_SECRET_ACCESS_KEY",
            "CHIRO_NTFY_TOKEN",
            "CHIRO_MAIL_HOME_PASSWORD",
            "RCLONE_CONFIG_PCLOUD_TOKEN",
            "RCLONE_CONFIG_PCLOUD_TYPE",
        )) {
            assertTrue(SecretNames.storable(name), name)
        }
        for (name in listOf(
            "CHIRO_SECRETS_KEY",
            "CHIRO_PUBLIC_URL",
            "CHIRO_NTFY_URL",
            "ANTHROPIC_API_KEY_FILE",
            "RCLONE_CONFIG_PASS",
            "PATH",
        )) {
            assertFalse(SecretNames.storable(name), name)
            assertFailsWith<IllegalArgumentException> { r.set(name, "invented") }
        }
        assertEquals("CHIRO_MAIL_HOME_BOX_PASSWORD", SecretNames.mailPassword("home-box"))
        assertTrue(Environment.isSecret("CHIRO_MAIL_HOME_PASSWORD_FILE"), "a mail password also comes from a file")
        assertFailsWith<IllegalArgumentException> { r.set("ANTHROPIC_API_KEY", "  \n") }
        assertFailsWith<IllegalArgumentException> { r.set("ANTHROPIC_API_KEY", "sk-\u0000-invented") }
        assertFailsWith<IllegalArgumentException> { r.set("ANTHROPIC_API_KEY", "x".repeat(64 * 1024 + 1)) }
        assertEquals(SecretChange.SET, r.set("ANTHROPIC_API_KEY", "x".repeat(64 * 1024)))
    }

    @Test
    fun `no value prints, from the store, the key or a stored entry`() {
        val r = resolver()
        r.set("CHIRO_BACKUP_PASSWORD", "invented-backup-password")
        val stored = r.stored().getValue("CHIRO_BACKUP_PASSWORD")
        assertFalse("invented-backup-password" in stored.toString())
        assertFalse(key in r.key.toString())
        assertFalse(key in r.status().toString())
        assertTrue("invented-backup-password" in r.values(), "what masking blanks")
        assertTrue(key in r.values(), "the master key is masked too")
    }

    @Test
    fun `a provider's key set in the app is found, and a key replaced there is a new state`() {
        val r = resolver()
        val own =
            Provider(id = "router", name = "Router", type = Provider.TYPE_OPENAI, baseUrl = "https://router.example/v1")
        val providers = Providers(settings = { AiSettings(listOf(own)) }, env = { r.environment() })
        assertFalse(providers.key(own).set)
        r.set(Provider.keyVariable("router"), router)
        val key = providers.key(own)
        assertTrue(key.set)
        assertEquals(SecretSource.APP, key.state.source)
        assertNull(providers.keyless(own))
        assertEquals(
            "no key is set (on the AI providers page, or as ANTHROPIC_API_KEY in chiro's environment)",
            providers.keyless(Provider.BUILT_IN),
        )
    }

    @Test
    fun `a backup gets the app's password and account, restic's output masks them, and its runs get no other`() {
        val r = resolver()
        r.set("CHIRO_BACKUP_PASSWORD", "invented-backup-password")
        r.set("AWS_ACCESS_KEY_ID", "INVENTEDACCESSKEY0001")
        r.set("AWS_SECRET_ACCESS_KEY", "invented/secret/access/key/0001")
        r.set("RCLONE_CONFIG_BOX_TYPE", "pcloud")
        r.set("RCLONE_CONFIG_BOX_TOKEN", """{"access_token":"invented-access-token-0001","token_type":"bearer"}""")
        val vault = temp.resolve("vault").createDirectories()
        val s3 = BackupTarget("s3", TargetKind.S3, endpoint = "https://s3.example", bucket = "chiro-backups")
        val config = BackupConfig.of(s3, BackupSchedule(), vault, r.environment())
        assertNull(config.problem)
        assertEquals("invented-backup-password", config.password?.value)
        assertEquals(setOf("AWS_ACCESS_KEY_ID", "AWS_SECRET_ACCESS_KEY"), config.credentials.keys)
        val restic = Restic(config)
        assertEquals(
            "Fatal: wrong password *** for ***",
            restic.scrub("Fatal: wrong password invented-backup-password for invented/secret/access/key/0001"),
        )
        // The remote defined in the app is a remote like one in the environment.
        assertEquals(listOf("box"), Rclone.remotes(r.environment().asMap).map { it.name })
        val box = BackupTarget("rclone", TargetKind.RCLONE, remote = "box", path = "Backups/chiro")
        val viaRclone = BackupConfig.of(box, BackupSchedule(), vault, r.environment())
        assertNull(viaRclone.problem)
        assertTrue("RCLONE_CONFIG_BOX_TOKEN" in viaRclone.credentials)
        assertFalse(
            "invented-access-token-0001" in Restic(viaRclone).scrub("GET ?access_token=invented-access-token-0001"),
        )
        // A run gets its own target's values from chiro, not the app's others.
        val run = Restic(config).environment(mapOf("PATH" to "/usr/bin"))
        assertEquals("invented-backup-password", run["RESTIC_PASSWORD"])
        assertTrue(run.keys.none { it.startsWith("RCLONE_") })
    }
}
