package chiro.core.knownsecrets

import com.exceptionfactory.jagged.framework.stream.StandardDecryptingChannelFactory
import com.exceptionfactory.jagged.framework.stream.StandardEncryptingChannelFactory
import com.exceptionfactory.jagged.x25519.X25519KeyFactory
import com.exceptionfactory.jagged.x25519.X25519KeyPairGenerator
import com.exceptionfactory.jagged.x25519.X25519RecipientStanzaReaderFactory
import com.exceptionfactory.jagged.x25519.X25519RecipientStanzaWriterFactory
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.channels.Channels
import java.security.GeneralSecurityException
import javax.crypto.spec.SecretKeySpec

/**
 * age (https://age-encryption.org/v1) with X25519 keys, through jagged: files the `age` tool
 * reads too, so the known-secrets list can be opened without chiro (`age -d -i key.txt`).
 */
object Age {
    private const val IDENTITY_PREFIX = "AGE-SECRET-KEY-1"

    /** A new identity, `AGE-SECRET-KEY-1…`, as `age-keygen` writes it. */
    fun generateIdentity(): String =
        X25519KeyPairGenerator()
            .generateKeyPair()
            .private
            .toString()

    /** The public recipient `age1…` of [identity]. */
    fun recipientOf(identity: String): String =
        X25519KeyFactory()
            .translateKey(SecretKeySpec(identity.trim().toByteArray(Charsets.US_ASCII), "X25519"))
            .toString()

    /**
     * The identity in [text]: the key itself, or a key file as `age-keygen` writes it (comment
     * lines starting with `#`). Throws when there is none.
     */
    fun identityIn(text: String): String =
        text
            .lineSequence()
            .map { it.trim() }
            .firstOrNull { it.startsWith(IDENTITY_PREFIX, ignoreCase = true) }
            ?.uppercase()
            ?: throw IllegalArgumentException("no age identity (AGE-SECRET-KEY-1…) found")

    fun encrypt(
        plain: ByteArray,
        recipient: String,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        val writer = X25519RecipientStanzaWriterFactory.newRecipientStanzaWriter(recipient)
        StandardEncryptingChannelFactory()
            .newEncryptingChannel(Channels.newChannel(out), listOf(writer))
            .use { Channels.newOutputStream(it).write(plain) }
        return out.toByteArray()
    }

    /** Throws [GeneralSecurityException] for a file encrypted to another key, or tampered with. */
    fun decrypt(
        cipher: ByteArray,
        identity: String,
    ): ByteArray {
        val reader = X25519RecipientStanzaReaderFactory.newRecipientStanzaReader(identity)
        return StandardDecryptingChannelFactory()
            .newDecryptingChannel(Channels.newChannel(ByteArrayInputStream(cipher)), listOf(reader))
            .use { Channels.newInputStream(it).readAllBytes() }
    }
}
