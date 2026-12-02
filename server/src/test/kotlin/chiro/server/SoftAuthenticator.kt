package chiro.server

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.Base64

/**
 * A passkey in software for the tests (W3C WebAuthn Level 3): an ES256 key, "none" attestation,
 * user verification. It answers `create()` and `get()` options with the JSON a browser's
 * `PublicKeyCredential.toJSON()` gives, so the server's whole path is what a real browser drives.
 */
class SoftAuthenticator(
    /** The origin the "browser" is on; a phishing page would have another. */
    private val origin: String,
    /** The RP ID it signs for. */
    private val rpId: String = "localhost",
) {
    private val keys =
        KeyPairGenerator
            .getInstance("EC")
            .apply {
                initialize(ECGenParameterSpec("secp256r1"))
            }.generateKeyPair()
    val credentialId: ByteArray = ByteArray(16).also { SecureRandom().nextBytes(it) }
    private var userHandle = ByteArray(0)
    private var counter = 0

    fun create(options: JsonObject): JsonObject {
        val challenge = options["challenge"]!!.jsonPrimitive.content
        userHandle = B64.decode(options["user"]!!.jsonObject["id"]!!.jsonPrimitive.content)
        val clientData =
            """{"type":"webauthn.create","challenge":"$challenge","origin":"$origin","crossOrigin":false}"""
                .toByteArray()
        val authData =
            ByteArrayOutputStream()
                .apply {
                    write(sha256(rpId.toByteArray()))
                    write(UP or UV or AT)
                    write(int32(counter))
                    write(ByteArray(16)) // AAGUID: none
                    write(byteArrayOf((credentialId.size shr 8).toByte(), credentialId.size.toByte()))
                    write(credentialId)
                    write(coseKey())
                }.toByteArray()
        val attestation =
            Cbor.map(
                listOf(
                    Cbor.text("fmt") to Cbor.text("none"),
                    Cbor.text("attStmt") to Cbor.map(emptyList()),
                    Cbor.text("authData") to Cbor.bytes(authData),
                ),
            )
        return buildJsonObject {
            put("id", B64E.encodeToString(credentialId))
            put("rawId", B64E.encodeToString(credentialId))
            put("type", "public-key")
            putJsonObject("response") {
                put("clientDataJSON", B64E.encodeToString(clientData))
                put("attestationObject", B64E.encodeToString(attestation))
                putJsonArray("transports") { add("internal") }
            }
            putJsonObject("clientExtensionResults") {}
            put("authenticatorAttachment", "platform")
        }
    }

    fun get(
        options: JsonObject,
        origin: String = this.origin,
    ): JsonObject {
        val challenge = options["challenge"]!!.jsonPrimitive.content
        val allowed =
            options["allowCredentials"]
                ?.jsonArray
                ?.map { it.jsonObject["id"]!!.jsonPrimitive.content }
                .orEmpty()
        check(
            allowed.isEmpty() || B64E.encodeToString(credentialId) in allowed,
        ) { "the browser would not offer this passkey" }
        counter++
        val clientData =
            """{"type":"webauthn.get","challenge":"$challenge","origin":"$origin","crossOrigin":false}""".toByteArray()
        val authData =
            ByteArrayOutputStream()
                .apply {
                    write(sha256(rpId.toByteArray()))
                    write(UP or UV)
                    write(int32(counter))
                }.toByteArray()
        val signature =
            Signature.getInstance("SHA256withECDSA").run {
                initSign(keys.private)
                update(authData + sha256(clientData))
                sign()
            }
        return buildJsonObject {
            put("id", B64E.encodeToString(credentialId))
            put("rawId", B64E.encodeToString(credentialId))
            put("type", "public-key")
            putJsonObject("response") {
                put("clientDataJSON", B64E.encodeToString(clientData))
                put("authenticatorData", B64E.encodeToString(authData))
                put("signature", B64E.encodeToString(signature))
                put("userHandle", B64E.encodeToString(userHandle))
            }
            putJsonObject("clientExtensionResults") {}
            put("authenticatorAttachment", "platform")
        }
    }

    /** The public key as COSE: EC2, ES256, P-256. */
    private fun coseKey(): ByteArray {
        val point = (keys.public as ECPublicKey).w
        return Cbor.map(
            listOf(
                Cbor.int(1) to Cbor.int(2),
                Cbor.int(3) to Cbor.int(-7),
                Cbor.int(-1) to Cbor.int(1),
                Cbor.int(-2) to Cbor.bytes(coordinate(point.affineX)),
                Cbor.int(-3) to Cbor.bytes(coordinate(point.affineY)),
            ),
        )
    }

    private fun coordinate(n: BigInteger): ByteArray {
        val raw = n.toByteArray().dropWhile { it == 0.toByte() }.toByteArray()
        return ByteArray(32 - raw.size) + raw
    }

    private fun int32(n: Int) = byteArrayOf((n shr 24).toByte(), (n shr 16).toByte(), (n shr 8).toByte(), n.toByte())

    private fun sha256(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b)

    /** Just enough CBOR (RFC 8949) for an attestation object and a COSE key. */
    private object Cbor {
        fun int(n: Long): ByteArray = if (n >= 0) head(0, n) else head(1, -1 - n)

        fun int(n: Int) = int(n.toLong())

        fun bytes(b: ByteArray) = head(2, b.size.toLong()) + b

        fun text(s: String) = s.toByteArray().let { head(3, it.size.toLong()) + it }

        fun map(entries: List<Pair<ByteArray, ByteArray>>) =
            entries.fold(head(5, entries.size.toLong())) { acc, (k, v) -> acc + k + v }

        private fun head(
            major: Int,
            n: Long,
        ): ByteArray =
            when {
                n < 24 -> byteArrayOf(((major shl 5) or n.toInt()).toByte())
                n < 256 -> byteArrayOf(((major shl 5) or 24).toByte(), n.toByte())
                else -> byteArrayOf(((major shl 5) or 25).toByte(), (n shr 8).toByte(), n.toByte())
            }
    }

    companion object {
        private const val UP = 0x01
        private const val UV = 0x04
        private const val AT = 0x40
        private val B64 = Base64.getUrlDecoder()
        private val B64E = Base64.getUrlEncoder().withoutPadding()
    }
}
