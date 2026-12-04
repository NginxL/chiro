package chiro.core.mail

import com.icegreen.greenmail.util.GreenMail
import com.icegreen.greenmail.util.ServerSetup
import com.icegreen.greenmail.util.ServerSetupTest
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory

/**
 * Mail servers in the tests' own process. They show a certificate made for this run and for the
 * name `localhost` only, and [trust] trusts that one certificate and nothing else: the tests talk
 * to them with chiro's checks of the certificate and of the server's name switched on, as it talks
 * to a real server.
 */
object MailTestServer {
    private const val ALIAS = "chiro-test"

    /** Trusts the test servers' certificate, in place of the JVM's trust store. */
    val trust: SSLSocketFactory

    init {
        // The key store's password is made for this run and written nowhere.
        val secret = UUID.randomUUID().toString()
        val store = Files.createTempDirectory("chiro-mail-tls").resolve("server.p12")
        store.toFile().deleteOnExit()
        store.parent.toFile().deleteOnExit()
        keytool(store, secret)
        // The test server reads its certificate from these, once in a JVM.
        System.setProperty("greenmail.tls.keystore.file", store.toString())
        System.setProperty("greenmail.tls.keystore.password", secret)
        System.setProperty("greenmail.tls.key.password", secret)
        val certificate =
            KeyStore
                .getInstance("PKCS12")
                .also { keys -> Files.newInputStream(store).use { keys.load(it, secret.toCharArray()) } }
                .getCertificate(ALIAS)
        val trusted =
            KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                load(null)
                setCertificateEntry(ALIAS, certificate)
            }
        val managers =
            TrustManagerFactory
                .getInstance(
                    TrustManagerFactory.getDefaultAlgorithm(),
                ).apply { init(trusted) }
        trust = SSLContext.getInstance("TLS").apply { init(null, managers.trustManagers, null) }.socketFactory
    }

    /** A started server: IMAP over TLS, unless [setup] says otherwise. */
    fun start(setup: ServerSetup = ServerSetupTest.IMAPS): GreenMail =
        GreenMail(setup.dynamicPort()).also { it.start() }

    /** A key and a certificate of its own for `localhost`, by the JDK's keytool. */
    private fun keytool(
        store: Path,
        secret: String,
    ) {
        val windows = System.getProperty("os.name").startsWith("Windows")
        val tool = Path.of(System.getProperty("java.home"), "bin", if (windows) "keytool.exe" else "keytool")
        val process =
            ProcessBuilder(
                tool.toString(),
                "-genkeypair",
                "-alias",
                ALIAS,
                "-keyalg",
                "RSA",
                "-keysize",
                "2048",
                "-dname",
                "CN=localhost",
                "-ext",
                "SAN=dns:localhost",
                "-validity",
                "2",
                "-storetype",
                "PKCS12",
                "-keystore",
                store.toString(),
                "-storepass:env",
                "MAIL_TEST_STORE",
            ).redirectErrorStream(true)
                .also { it.environment()["MAIL_TEST_STORE"] = secret }
                .start()
        val said = process.inputStream.bufferedReader().readText()
        check(process.waitFor(1, TimeUnit.MINUTES) && process.exitValue() == 0) { "keytool made no certificate: $said" }
    }
}
