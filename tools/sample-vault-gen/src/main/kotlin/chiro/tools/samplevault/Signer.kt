package chiro.tools.samplevault

import org.apache.pdfbox.Loader
import org.apache.pdfbox.pdmodel.interactive.digitalsignature.PDSignature
import org.bouncycastle.asn1.DERSet
import org.bouncycastle.asn1.cms.Attribute
import org.bouncycastle.asn1.cms.AttributeTable
import org.bouncycastle.asn1.cms.CMSAttributes
import org.bouncycastle.asn1.cms.Time
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaCertStore
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.cms.CMSProcessableByteArray
import org.bouncycastle.cms.CMSSignedDataGenerator
import org.bouncycastle.cms.DefaultSignedAttributeTableGenerator
import org.bouncycastle.cms.jcajce.JcaSignerInfoGeneratorBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.bouncycastle.operator.jcajce.JcaDigestCalculatorProviderBuilder
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Date
import java.util.GregorianCalendar
import java.util.TimeZone

/**
 * Signs a PDF with a throwaway self-signed certificate, so the sample vault has a digitally
 * signed document that chiro must never rewrite. The key is derived from a fixed seed and is
 * worthless outside this vault.
 */
object Signer {
    private val keyPair: KeyPair =
        KeyPairGenerator.getInstance("RSA").run {
            initialize(
                2048,
                SecureRandom.getInstance("SHA1PRNG").apply { setSeed("chiro-sample-signer".toByteArray()) },
            )
            generateKeyPair()
        }

    private val certificate: X509Certificate =
        X500Name("CN=Nordlicht Software GmbH (SAMPLE), O=chiro sample vault").let { name ->
            val builder =
                JcaX509v3CertificateBuilder(
                    name,
                    BigInteger.ONE,
                    Date.from(Instant.parse("2024-01-01T00:00:00Z")),
                    Date.from(Instant.parse("2034-01-01T00:00:00Z")),
                    name,
                    keyPair.public,
                )
            JcaX509CertificateConverter().getCertificate(
                builder.build(JcaContentSignerBuilder("SHA256withRSA").build(keyPair.private)),
            )
        }

    fun sign(
        pdf: ByteArray,
        date: LocalDate,
        reason: String,
    ): ByteArray =
        Loader.loadPDF(pdf).use { doc ->
            val signingTime = date.atTime(10, 0).toInstant(ZoneOffset.UTC)
            val signature =
                PDSignature().apply {
                    setFilter(PDSignature.FILTER_ADOBE_PPKLITE)
                    setSubFilter(PDSignature.SUBFILTER_ADBE_PKCS7_DETACHED)
                    name = "Nordlicht Software GmbH"
                    this.reason = reason
                    signDate =
                        GregorianCalendar(TimeZone.getTimeZone("UTC")).apply {
                            timeInMillis = signingTime.toEpochMilli()
                        }
                }
            doc.addSignature(signature) { content ->
                val attributes =
                    AttributeTable(
                        Attribute(CMSAttributes.signingTime, DERSet(Time(Date.from(signingTime)))),
                    )
                val signerInfo =
                    JcaSignerInfoGeneratorBuilder(JcaDigestCalculatorProviderBuilder().build())
                        .setSignedAttributeGenerator(DefaultSignedAttributeTableGenerator(attributes))
                        .build(JcaContentSignerBuilder("SHA256withRSA").build(keyPair.private), certificate)
                CMSSignedDataGenerator()
                    .apply {
                        addSignerInfoGenerator(signerInfo)
                        addCertificates(JcaCertStore(listOf(certificate)))
                    }.generate(CMSProcessableByteArray(content.readAllBytes()), false)
                    .encoded
            }
            ByteArrayOutputStream().also { doc.saveIncremental(it) }.toByteArray()
        }
}
