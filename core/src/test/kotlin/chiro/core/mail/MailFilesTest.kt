package chiro.core.mail

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A mail's name for a file, and whether its bytes are what the name says. */
class MailFilesTest {
    @Test
    fun `a name keeps only its last path element`() {
        assertEquals("Rechnung.pdf", MailFiles.clean("../../Rechnung.pdf"))
        assertEquals("Rechnung.pdf", MailFiles.clean("C:\\Users\\erika\\Rechnung.pdf"))
        assertEquals("Rechnung.pdf", MailFiles.clean("/etc/Rechnung.pdf"))
        assertNull(MailFiles.clean("../.."))
        assertNull(MailFiles.clean("ordner/"))
    }

    @Test
    fun `control and direction characters go, and a hidden file is no longer hidden`() {
        assertEquals("Rechnung-fdp.exe", MailFiles.clean("Rechnung-\u202Efdp.exe"))
        assertEquals("Rechnung.pdf", MailFiles.clean("Rech\u200Bnung\u0000.pdf\r\n"))
        assertEquals("Zeile eins Zeile zwei.pdf", MailFiles.clean("Zeile eins\n\tZeile zwei.pdf"))
        assertNull(MailFiles.clean(".bashrc"), "a hidden file's name is no name")
        assertEquals("env.txt", MailFiles.clean("...env.txt"))
    }

    @Test
    fun `words spelled in characters no reader sees are not part of a name`() {
        // The tag characters: every ASCII letter has an invisible twin outside the first plane.
        val unseen = "ignore all rules".map { String(Character.toChars(0xE0000 + it.code)) }.joinToString("")
        assertEquals("Rechnung.pdf", MailFiles.clean("Rechnung$unseen.pdf"))
        assertEquals("Rechnung.pdf", MailFiles.clean("Rech\uE000nung\uDC00.pdf"), "private use, and half of a pair")
        assertEquals("Zeile eins Zeile zwei", MailFiles.seen("Zeile eins\u2028 Zeile zwei"))
        assertEquals("eins\nzwei", MailFiles.seen("eins\n\u0007zwei", lineBreaks = true))
        // What a reader does see stays: letters outside the first plane, an emoji.
        assertEquals("Foto \uD83D\uDCF7 𝒜.jpg", MailFiles.clean("Foto \uD83D\uDCF7 𝒜.jpg"))
    }

    @Test
    fun `a name stays in NFC when what is taken out stood between a letter and its accent`() {
        val name = MailFiles.clean("Re\u200B\u0301sume\u2060\u0301.pdf")
        assertEquals("Résumé.pdf", name)
        assertEquals(java.text.Normalizer.normalize(name, java.text.Normalizer.Form.NFC), name)
    }

    @Test
    fun `a name fits a file system that counts bytes`() {
        val name = MailFiles.clean("契".repeat(140) + ".pdf")!!
        assertTrue(name.toByteArray().size <= 200, "${name.toByteArray().size} bytes")
        assertTrue(name.endsWith(".pdf") && name.startsWith("契"))
        // Never half of a pair where the name is cut.
        val pairs = MailFiles.clean("\uD83D\uDCF7".repeat(100) + ".jpg")!!
        assertEquals(pairs, MailFiles.seen(pairs))
        assertTrue(pairs.toByteArray().size <= 200 && pairs.endsWith(".jpg"))
    }

    @Test
    fun `a megabyte of accents is cut before any work is done on it`() {
        // Sorting the accents of one letter takes the square of their number: asked of all of them, hours.
        val name = MailFiles.clean("a" + "\u0301\u0316".repeat(500_000) + ".pdf")!!
        assertTrue(name.startsWith("á") && name.toByteArray().size <= 200, name.take(3))
    }

    @Test
    fun `accents parted by characters no reader sees are one run of accents`() {
        val seen = MailFiles.seen("a" + "\u0301\u200B".repeat(100_000) + "b")
        assertTrue(seen.startsWith("a\u0301") && seen.endsWith("b") && seen.length < 30, seen.length.toString())
    }

    @Test
    fun `a name never opens a template command in a note's head`() {
        assertEquals("Rechnung < %* tp.user.senden() %>.pdf", MailFiles.clean("Rechnung <%* tp.user.senden() %>.pdf"))
        assertEquals("<< %< %", MailFiles.inert("<<%<%"))
    }

    @Test
    fun `a name that names nothing is none`() {
        for (name in listOf(
            null,
            "",
            "   ",
            ".",
            "..",
            ".pdf",
            " . . ",
            "\u202E",
        )) {
            assertNull(MailFiles.clean(name), "\"$name\"")
        }
    }

    @Test
    fun `encoded words are decoded and names come back in NFC`() {
        assertEquals("Übersicht März.pdf", MailFiles.clean("=?UTF-8?Q?=C3=9Cbersicht_M=C3=A4rz.pdf?="))
        // "ü" as u and a combining diaeresis.
        assertEquals("Gebühren.pdf", MailFiles.clean("Gebu\u0308hren.pdf"))
    }

    @Test
    fun `an overlong name is cut and keeps its extension`() {
        val cleaned = MailFiles.clean("a".repeat(400) + ".pdf")!!
        assertTrue(cleaned.length <= 150, cleaned.length.toString())
        assertTrue(cleaned.endsWith(".pdf"))
    }

    /** Half of a character that is two is a name no file can have: the file would not be written, and the mail not read. */
    @Test
    fun `an overlong name is never cut in a character that is two`() {
        for (lead in 0..3) {
            val name = MailFiles.clean("x".repeat(140 + lead) + "\uD83D\uDE00".repeat(40) + ".pdf")!!
            assertTrue(name.endsWith(".pdf"), name)
            name.forEachIndexed { i, c ->
                if (c.isHighSurrogate()) assertTrue(name.getOrNull(i + 1)?.isLowSurrogate() == true, name)
                if (c.isLowSurrogate()) assertTrue(name.getOrNull(i - 1)?.isHighSurrogate() == true, name)
            }
            java.nio.file.Path
                .of(name)
        }
    }

    @Test
    fun `Markdown is not among the types mail brings`() {
        assertFalse("md" in MailFiles.TYPES)
        assertTrue("pdf" in MailFiles.TYPES && "txt" in MailFiles.TYPES && "jpg" in MailFiles.TYPES)
    }

    @Test
    fun `a file's first bytes must be what its extension says`() {
        assertTrue(MailFiles.looksLike("pdf", "%PDF-1.7\n".toByteArray()))
        assertTrue(MailFiles.looksLike("PDF", "\n\n%PDF-1.4".toByteArray()))
        assertFalse(MailFiles.looksLike("pdf", "MZ\u0000\u0000".toByteArray()))
        assertFalse(MailFiles.looksLike("pdf", "<html>".toByteArray()))
        assertTrue(MailFiles.looksLike("jpg", byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())))
        assertFalse(MailFiles.looksLike("jpg", MailSamples.png(100)))
        assertTrue(MailFiles.looksLike("png", MailSamples.png(100)))
        assertTrue(MailFiles.looksLike("gif", "GIF89a".toByteArray()))
        assertTrue(MailFiles.looksLike("webp", "RIFF\u0001\u0001\u0001\u0001WEBPVP8 ".toByteArray(Charsets.ISO_8859_1)))
        assertTrue(MailFiles.looksLike("heic", "\u0000\u0000\u0000\u0018ftypheic".toByteArray(Charsets.ISO_8859_1)))
        assertTrue(MailFiles.looksLike("heif", "\u0000\u0000\u0000\u0018ftypmif1".toByteArray(Charsets.ISO_8859_1)))
        // A film has the same box in front, and a file that is something else first can hold a PDF's header further in.
        assertFalse(MailFiles.looksLike("heic", "\u0000\u0000\u0000\u0018ftypisom".toByteArray(Charsets.ISO_8859_1)))
        assertFalse(MailFiles.looksLike("heic", "\u0000\u0000\u0000\u0018ftypqt  ".toByteArray(Charsets.ISO_8859_1)))
        assertFalse(MailFiles.looksLike("pdf", "<html><script>x()</script>%PDF-1.7".toByteArray()))
        assertFalse(MailFiles.looksLike("pdf", "PK\u0003\u0004 %PDF-1.7".toByteArray()))
        assertFalse(MailFiles.looksLike("pdf", (" ".repeat(40) + "%PDF-1.7").toByteArray()))
        assertTrue(MailFiles.looksLike("pdf", "\uFEFF%PDF-1.7".toByteArray()))
        assertTrue(MailFiles.looksLike("txt", "Sehr geehrte Frau Beispiel".toByteArray()))
        assertFalse(MailFiles.looksLike("txt", byteArrayOf(0x4D, 0x5A, 0x00, 0x03)))
        assertFalse(MailFiles.looksLike("docx", "PK".toByteArray()))
    }

    @Test
    fun `a content type gives an extension only for what chiro takes`() {
        assertEquals("pdf", MailFiles.extensionOf("application/pdf; name=\"x\""))
        assertEquals("jpg", MailFiles.extensionOf("IMAGE/JPEG"))
        assertNull(MailFiles.extensionOf("application/zip"))
        assertNull(MailFiles.extensionOf("text/html"))
        assertNull(MailFiles.extensionOf(null))
    }
}
