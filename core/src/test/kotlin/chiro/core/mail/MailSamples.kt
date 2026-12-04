package chiro.core.mail

import jakarta.activation.DataHandler
import jakarta.mail.Message
import jakarta.mail.Part
import jakarta.mail.Session
import jakarta.mail.internet.InternetAddress
import jakarta.mail.internet.MimeBodyPart
import jakarta.mail.internet.MimeMessage
import jakarta.mail.internet.MimeMultipart
import jakarta.mail.util.ByteArrayDataSource
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.font.PDType1Font
import org.apache.pdfbox.pdmodel.font.Standard14Fonts
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.Date
import java.util.Properties

/** Invented mails for the tests, built in code: no mail here was ever sent by anyone. */
object MailSamples {
    val session: Session = Session.getInstance(Properties())

    /** A file a test mail brings. */
    class Attached(
        val name: String?,
        val bytes: ByteArray,
        val type: String,
        val disposition: String? = Part.ATTACHMENT,
        val contentId: String? = null,
    )

    /** A one-page PDF with [lines] as its text. */
    fun pdf(vararg lines: String): ByteArray =
        PDDocument().use { document ->
            val page = PDPage()
            document.addPage(page)
            PDPageContentStream(document, page).use { content ->
                content.beginText()
                content.setFont(PDType1Font(Standard14Fonts.FontName.HELVETICA), 12f)
                content.newLineAtOffset(72f, 720f)
                lines.forEach {
                    content.showText(it)
                    content.newLineAtOffset(0f, -18f)
                }
                content.endText()
            }
            ByteArrayOutputStream().also { document.save(it) }.toByteArray()
        }

    /** The first bytes of a PNG and enough after them to be [size] long. */
    fun png(size: Int): ByteArray =
        ByteArray(size).also {
            byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A).copyInto(it)
            for (i in 8 until size) it[i] = (i % 251).toByte()
        }

    fun part(file: Attached): MimeBodyPart =
        MimeBodyPart().apply {
            dataHandler = DataHandler(ByteArrayDataSource(file.bytes, file.type))
            when {
                file.disposition != null -> {
                    disposition = file.disposition
                    file.name?.let { fileName = it }
                }
                // No disposition at all, as some mail programs send pictures: the name is the content type's.
                file.name != null -> setHeader("Content-Type", "${file.type}; name=\"${file.name}\"")
            }
            file.contentId?.let { contentID = "<$it>" }
            setHeader("Content-Transfer-Encoding", "base64")
        }

    fun mail(
        from: String = "rechnung@stadtwerke-musterstadt.example",
        subject: String = "Ihre Abrechnung",
        body: String = "Guten Tag, anbei erhalten Sie Ihre Abrechnung.",
        id: String? = "<${subject.hashCode()}.${body.hashCode()}@stadtwerke-musterstadt.example>",
        sent: Date = Date(1_796_000_000_000),
        files: List<Attached> = emptyList(),
        /** The text once more as HTML: the mail then offers both, as most mail programs send it. */
        html: String? = null,
        extra: (MimeMultipart) -> Unit = {},
    ): MimeMessage {
        val message =
            object : MimeMessage(session) {
                // The Message-ID as the test gives it, not one the library makes on save.
                override fun updateMessageID() {
                    if (id != null) setHeader("Message-ID", id) else removeHeader("Message-ID")
                }
            }
        message.setFrom(InternetAddress(from))
        message.setRecipient(Message.RecipientType.TO, InternetAddress("erika@beispiel.example"))
        message.setSubject(subject, "UTF-8")
        message.sentDate = sent
        val multipart = MimeMultipart("mixed")
        val text = MimeBodyPart().apply { setText(body, "UTF-8") }
        if (html == null) {
            multipart.addBodyPart(text)
        } else {
            val forms = MimeMultipart("alternative")
            forms.addBodyPart(text)
            forms.addBodyPart(MimeBodyPart().apply { setText(html, "UTF-8", "html") })
            multipart.addBodyPart(MimeBodyPart().apply { setContent(forms) })
        }
        files.forEach { multipart.addBodyPart(part(it)) }
        extra(multipart)
        message.setContent(multipart)
        message.saveChanges()
        return message
    }

    /** [message] as the bytes a server would hand out, in a file. */
    fun write(
        message: MimeMessage,
        into: Path,
    ): Path {
        Files.newOutputStream(into).use { message.writeTo(it) }
        return into
    }
}
