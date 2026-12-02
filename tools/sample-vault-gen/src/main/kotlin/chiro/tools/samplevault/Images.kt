package chiro.tools.samplevault

import java.awt.BasicStroke
import java.awt.Color
import java.awt.Font
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.random.Random

object Images {
    /** A till receipt photographed on a table. */
    fun receiptPhoto(
        lines: List<String>,
        seed: String,
    ): ByteArray {
        val lineHeight = 30
        val receipt = BufferedImage(560, 110 + lines.size * lineHeight, BufferedImage.TYPE_INT_RGB)
        receipt.createGraphics().apply {
            smooth()
            color = Color(250, 248, 240)
            fillRect(0, 0, receipt.width, receipt.height)
            color = Color(40, 40, 40)
            font = Font(Font.MONOSPACED, Font.PLAIN, 21)
            lines.forEachIndexed { i, line -> drawString(line, 32, 64 + i * lineHeight) }
            dispose()
        }
        val random = Random(seed.hashCode())
        val photo = BufferedImage(receipt.width + 220, receipt.height + 220, BufferedImage.TYPE_INT_RGB)
        photo.createGraphics().apply {
            smooth()
            color = Color(92, 74, 58)
            fillRect(0, 0, photo.width, photo.height)
            rotate(Math.toRadians((random.nextDouble() - 0.5) * 6), photo.width / 2.0, photo.height / 2.0)
            drawImage(receipt, 110, 110, null)
            dispose()
        }
        return encode(photo, "jpg")
    }

    /** A one-page certificate, as a PNG screenshot of a portal would look. */
    fun certificatePng(
        heading: String,
        lines: List<String>,
    ): ByteArray {
        val image = BufferedImage(1240, 260 + lines.size * 44, BufferedImage.TYPE_INT_RGB)
        image.createGraphics().apply {
            smooth()
            color = Color.WHITE
            fillRect(0, 0, image.width, image.height)
            color = Color(30, 90, 140)
            stroke = BasicStroke(6f)
            drawRect(30, 30, image.width - 60, image.height - 60)
            font = Font(Font.SANS_SERIF, Font.BOLD, 44)
            drawString(heading, 80, 130)
            color = Color(30, 30, 30)
            font = Font(Font.SANS_SERIF, Font.PLAIN, 28)
            lines.forEachIndexed { i, line -> drawString(line, 80, 210 + i * 44) }
            dispose()
        }
        return encode(image, "png")
    }

    /** A specimen ID card, clearly marked as such. */
    fun idCardJpeg(fields: List<Pair<String, String>>): ByteArray {
        val image = BufferedImage(1012, 638, BufferedImage.TYPE_INT_RGB)
        image.createGraphics().apply {
            smooth()
            color = Color(60, 60, 60)
            fillRect(0, 0, image.width, image.height)
            color = Color(214, 232, 222)
            fillRoundRect(26, 26, image.width - 52, image.height - 52, 40, 40)
            color = Color(40, 70, 60)
            font = Font(Font.SANS_SERIF, Font.BOLD, 30)
            drawString("PERSONALAUSWEIS · MUSTER", 70, 90)
            color = Color(170, 190, 180)
            fillRect(70, 130, 220, 280)
            color = Color(30, 30, 30)
            fields.forEachIndexed { i, (label, value) ->
                font = Font(Font.SANS_SERIF, Font.PLAIN, 17)
                drawString(label, 320, 150 + i * 62)
                font = Font(Font.SANS_SERIF, Font.BOLD, 26)
                drawString(value, 320, 178 + i * 62)
            }
            color = Color(200, 40, 40, 120)
            font = Font(Font.SANS_SERIF, Font.BOLD, 150)
            rotate(Math.toRadians(-18.0), image.width / 2.0, image.height / 2.0)
            drawString("MUSTER", 230, 380)
            dispose()
        }
        return encode(image, "jpg")
    }

    private fun Graphics2D.smooth() {
        setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
    }

    private fun encode(
        image: BufferedImage,
        format: String,
    ): ByteArray = ByteArrayOutputStream().also { ImageIO.write(image, format, it) }.toByteArray()
}
