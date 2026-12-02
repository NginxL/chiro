package chiro.core.text

import chiro.core.vault.Flags
import org.apache.pdfbox.Loader
import org.apache.pdfbox.contentstream.operator.DrawObject
import org.apache.pdfbox.contentstream.operator.Operator
import org.apache.pdfbox.contentstream.operator.OperatorProcessor
import org.apache.pdfbox.contentstream.operator.color.SetNonStrokingColor
import org.apache.pdfbox.contentstream.operator.color.SetNonStrokingColorN
import org.apache.pdfbox.contentstream.operator.color.SetNonStrokingColorSpace
import org.apache.pdfbox.contentstream.operator.color.SetNonStrokingDeviceCMYKColor
import org.apache.pdfbox.contentstream.operator.color.SetNonStrokingDeviceGrayColor
import org.apache.pdfbox.contentstream.operator.color.SetNonStrokingDeviceRGBColor
import org.apache.pdfbox.contentstream.operator.color.SetStrokingColor
import org.apache.pdfbox.contentstream.operator.color.SetStrokingColorN
import org.apache.pdfbox.contentstream.operator.color.SetStrokingColorSpace
import org.apache.pdfbox.contentstream.operator.color.SetStrokingDeviceCMYKColor
import org.apache.pdfbox.contentstream.operator.color.SetStrokingDeviceGrayColor
import org.apache.pdfbox.contentstream.operator.color.SetStrokingDeviceRGBColor
import org.apache.pdfbox.contentstream.operator.state.SetLineWidth
import org.apache.pdfbox.cos.COSArray
import org.apache.pdfbox.cos.COSBase
import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.cos.COSNumber
import org.apache.pdfbox.cos.COSString
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.font.PDFont
import org.apache.pdfbox.pdmodel.graphics.color.PDColor
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject
import org.apache.pdfbox.pdmodel.graphics.state.RenderingMode
import org.apache.pdfbox.rendering.ImageType
import org.apache.pdfbox.rendering.PDFRenderer
import org.apache.pdfbox.rendering.PageDrawer
import org.apache.pdfbox.rendering.PageDrawerParameters
import org.apache.pdfbox.text.PDFTextStripper
import org.apache.pdfbox.text.TextPosition
import org.apache.pdfbox.util.Matrix
import org.apache.pdfbox.util.Vector
import java.awt.Rectangle
import java.awt.geom.AffineTransform
import java.awt.geom.Point2D
import java.awt.geom.Rectangle2D
import java.awt.image.BufferedImage
import java.nio.file.Path
import java.util.Collections
import java.util.EnumMap
import java.util.IdentityHashMap
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/** Why a reader does not see a piece of a PDF's text. */
enum class HiddenKind(
    val label: String,
) {
    /** Drawn in text render mode 3 or 7, or fully transparent, and no OCR layer (over a scan or drawn letters). */
    INVISIBLE("invisible"),

    /** The colour of what lies beneath it on the page: white on white, black in a black box. */
    BACKGROUND("the colour of the page beneath it"),

    /** Smaller than [PdfInspector.MIN_SIZE] points: 1 pt text is a line of dots. */
    TINY("too small to read"),

    /** Its glyphs lie outside the page's visible area (the crop box). */
    OFF_PAGE("outside the page"),

    /** Drawn over by a fill or a picture after it: a header band, a black redaction box. */
    COVERED("covered by what is drawn over it"),
}

/**
 * A run of hidden text on one page, hidden for one reason: what the owner reads
 * to judge it. Untrusted content from the file: shown as plain text, never to a client.
 */
data class HiddenSpan(
    /** The page, from 1. */
    val page: Int,
    val kind: HiddenKind,
    /** Its glyphs in the order they are drawn, a space where the next does not follow on. */
    val text: String,
)

/**
 * What chiro finds in a PDF beyond what its pages show: the text a
 * reader sees, what it left out and why, JavaScript, and instructions for a model in the
 * metadata. [flags] are what the notes file's `flags` get.
 */
data class PdfInspection(
    /** The text a reader sees: the PDF's text layer without its hidden glyphs. */
    val text: String,
    /** Hidden characters, blanks not counted, by why they are hidden. */
    val hidden: Map<HiddenKind, Int> = emptyMap(),
    /** The pages (from 1) with hidden text. */
    val hiddenPages: List<Int> = emptyList(),
    /** The hidden text reads like instructions to a model ([Instructions]). */
    val hiddenInstructions: Boolean = false,
    /** The hidden text itself, run by run, at most [PdfInspector.MAX_SPANS] of them. */
    val hiddenSpans: List<HiddenSpan> = emptyList(),
    /** How many more runs of hidden text there are than [hiddenSpans] keeps. */
    val hiddenSpansLeft: Int = 0,
    /** How many JavaScript actions and document scripts the PDF carries. */
    val javascript: Int = 0,
    /** The metadata entries (document information keys, `XMP`) that read like instructions. */
    val metadataInstructions: List<String> = emptyList(),
    /** Why the visible text reads like an attack on a model ([InjectionScanner]); empty when it does not. */
    val visibleInjection: List<String> = emptyList(),
) {
    val hiddenCharacters: Int get() = hidden.values.sum()

    /** The notes file's flags that this calls for, in their usual order. */
    val flags: List<String>
        get() =
            buildList {
                if (hiddenInstructions || metadataInstructions.isNotEmpty() || visibleInjection.isNotEmpty()) {
                    add(Flags.INJECTION_SUSPECT)
                }
                if (hiddenCharacters >= MIN_HIDDEN || hiddenInstructions) add(Flags.HIDDEN_TEXT)
                if (javascript > 0) add(Flags.JAVASCRIPT)
            }

    /** For a reviewer: "hidden text: 412 characters outside the page (pages 1, 2); JavaScript (1)". */
    fun describe(): String =
        buildList {
            if (hiddenCharacters > 0) {
                val why = hidden.entries.sortedByDescending { it.value }.joinToString { "${it.value} ${it.key.label}" }
                val pages = hiddenPages.take(5).joinToString() + if (hiddenPages.size > 5) ", …" else ""
                add(
                    "hidden text: $why (page${if (hiddenPages.size == 1) "" else "s"} $pages)" +
                        if (hiddenInstructions) ", reading like instructions to a model" else "",
                )
            }
            if (javascript > 0) add("JavaScript ($javascript)")
            if (metadataInstructions.isNotEmpty()) {
                add("instructions to a model in the metadata (${metadataInstructions.joinToString()})")
            }
            if (visibleInjection.isNotEmpty()) add("visible text aimed at a model: ${visibleInjection.joinToString()}")
        }.joinToString("; ")

    companion object {
        /**
         * Fewer hidden characters than this are left out of the text but not flagged: a white full
         * stop used as a spacer, a stray glyph off the page edge.
         */
        const val MIN_HIDDEN = 10
    }
}

/**
 * Reads a PDF the way a reader sees it. Every glyph of the text layer is checked
 * against what its page shows: its render mode and transparency, its colour against what the
 * page draws beneath it, its size, and whether it lies on the page at all. What a reader cannot
 * see is left out of [PdfInspection.text] and counted.
 *
 * An OCR text layer is invisible by design: OCRmyPDF, and the scanners that make searchable
 * PDFs, draw it in render mode 3 over the page's image. So on a scanned page, one that
 * images cover by half or more, text over an image is the OCR layer and counts as seen, whatever
 * its mode, colour or size. So does invisible text over drawn shapes on a page without any text a
 * reader sees: a letter whose text was turned into outlines, then OCR'd. Text outside the page
 * counts as hidden even there.
 *
 * Text that a fill or a picture drawn after it covers, a header band laid over a line or a black
 * box over a word, is hidden too. Where something opaque is drawn over a glyph, the page is
 * rendered with and without that glyph: when the two do not differ under it, it does not show.
 */
object PdfInspector {
    /** Changes when what counts as hidden changes, so texts cached by an earlier check are read again. */
    const val VERSION = 3

    /** Glyphs smaller than this, in points, are unreadable. */
    const val MIN_SIZE = 1.5f

    /** Below this WCAG contrast ratio with what lies beneath, a glyph does not show: #F4F4F4 on white. */
    const val MIN_CONTRAST = 1.1

    /** Below this alpha a glyph does not show. */
    const val MIN_ALPHA = 0.05

    /** Images covering this share of a page make it a scan, whose invisible text is an OCR layer. */
    const val SCAN_SHARE = 0.5

    /** Below this contrast between the darkest and the brightest pixel, nothing is drawn in a box. */
    private const val INK_CONTRAST = 1.5

    /** How far, in points, an OCR glyph may stick out of its image. */
    private const val IMAGE_MARGIN = 2.0

    /** How far beyond the crop box, within the media box, the bleed and slug reach: half an inch. */
    private const val BLEED = 36.0

    /** A fill at least this opaque hides what lies beneath it. */
    private const val OPAQUE = 0.95

    /** Render scale for a page's background: 36 dpi is enough to tell a glyph's surroundings. */
    private const val BACKGROUND_SCALE = 0.5f

    /** Render scale for whether a glyph shows at all: 144 dpi, so that small print has pixels of its own. */
    private const val COVER_SCALE = 2f

    /** A glyph drawn later over a covered one, at least this share of its size and at most its inverse, draws it again. */
    private const val REDRAWN_SIZE = 0.8f

    /** The inspection of [file]; null when PDFBox cannot read it (damaged, or locked by a password). */
    fun inspect(file: Path): PdfInspection? =
        try {
            Loader.loadPDF(file.toFile()).use { inspect(it) }
        } catch (e: Exception) {
            null
        }

    /**
     * The visible text of each page of [file], page by page, as [inspect] reads it: what the
     * gateway releases. Empty when PDFBox cannot read the file.
     */
    fun pageTexts(file: Path): List<String> =
        try {
            Loader.loadPDF(file.toFile()).use { pdf ->
                val stripper = VisibleText(pdf)
                (1..pdf.numberOfPages).map { page ->
                    stripper.startPage = page
                    stripper.endPage = page
                    stripper.getText(pdf)
                }
            }
        } catch (e: Exception) {
            emptyList()
        }

    fun inspect(document: PDDocument): PdfInspection {
        val stripper = VisibleText(document)
        val text = stripper.getText(document)
        return PdfInspection(
            text = text,
            hidden = stripper.hidden.toMap(),
            hiddenPages = stripper.hiddenPages.toList(),
            hiddenInstructions = Instructions.found(stripper.hiddenText.toString()),
            hiddenSpans = stripper.spans.toList(),
            hiddenSpansLeft = stripper.spansLeft,
            javascript = runCatching { javascript(document) }.getOrDefault(0),
            metadataInstructions = runCatching { metadataInstructions(document) }.getOrDefault(emptyList()),
            visibleInjection = InjectionScanner.scan(text),
        )
    }

    /**
     * JavaScript actions (`/S /JavaScript`, a `/JS` entry, in an open action, a page's or a
     * field's actions, a link) and document scripts (the `/JavaScript` name tree), counted over
     * every object of the file.
     */
    private fun javascript(document: PDDocument): Int {
        val cos = document.document
        var count = 0
        for (key in cos.xrefTable.keys.toList()) {
            val base = runCatching { cos.getObjectFromPool(key)?.`object` }.getOrNull() ?: continue
            count += scripts(base, 0)
        }
        val names = document.documentCatalog.cosObject.getCOSDictionary(COSName.NAMES)
        if (names?.containsKey(COSName.JAVA_SCRIPT) == true) count++
        return count
    }

    /** Scripts in [base] and the direct objects inside it; indirect ones are counted on their own. */
    private fun scripts(
        base: COSBase,
        depth: Int,
    ): Int {
        if (depth > 32) return 0
        return when (base) {
            is COSDictionary -> {
                val script = base.containsKey(COSName.JS) || base.getCOSName(COSName.S) == COSName.JAVA_SCRIPT
                (if (script) 1 else 0) + base.entrySet().sumOf { (_, value) -> nested(value, depth) }
            }
            is COSArray -> base.sumOf { nested(it, depth) }
            else -> 0
        }
    }

    private fun nested(
        value: COSBase,
        depth: Int,
    ) = if (value is COSDictionary || value is COSArray) scripts(value, depth + 1) else 0

    /** The document information keys, and `XMP`, whose text reads like instructions to a model. */
    private fun metadataInstructions(document: PDDocument): List<String> {
        val found = mutableListOf<String>()
        val info = document.documentInformation.cosObject
        for ((key, value) in info.entrySet()) {
            val text =
                (info.getDictionaryObject(key) as? COSString)?.string ?: (value as? COSString)?.string ?: continue
            if (Instructions.found(text)) found += key.name
        }
        val xmp =
            document.documentCatalog.metadata?.let { metadata ->
                metadata.createInputStream().use { String(it.readNBytes(MAX_XMP), Charsets.UTF_8) }
            }
        if (xmp != null && Instructions.found(xmp.replace(Regex("<[^>]*>"), " "))) found += "XMP"
        return found
    }

    private const val MAX_XMP = 1 shl 20

    /** What a glyph looked like when it was shown: the state the text stripper does not keep. */
    private class Glyph(
        val mode: RenderingMode,
        val fill: Int?,
        val stroke: Int?,
        val fillAlpha: Double,
        val strokeAlpha: Double,
        /** Its size in points: font size times every scaling, the smaller of width and height. */
        val size: Float,
        /** Its box in user space. */
        val box: Rectangle2D,
        /** When it was drawn, among the page's fills. */
        val order: Int,
        /** Which glyph of its page it is, in the order they are shown. */
        val index: Int,
    ) {
        /** The colours it is painted in, with their alpha: fill, stroke, or both. */
        val paints: List<Pair<Int?, Double>>
            get() =
                buildList {
                    if (mode.isFill) add(fill to fillAlpha)
                    if (mode.isStroke) add(stroke to strokeAlpha)
                }

        val invisible: Boolean get() = paints.all { it.second < MIN_ALPHA }

        /** Its best contrast with [background]: a colour PDFBox cannot tell counts as visible. */
        fun contrast(background: Int): Double =
            paints.maxOf { (rgb, alpha) ->
                rgb?.let { contrastRatio(blend(it, background, alpha), background) } ?: Double.MAX_VALUE
            }
    }

    /** One subpath of the path being built, in user space. */
    private class Subpath {
        var box: Rectangle2D? = null

        fun add(more: List<Point2D>) {
            for (p in more) box?.add(p) ?: run { box = Rectangle2D.Double(p.x, p.y, 0.0, 0.0) }
        }
    }

    /** Where the page shows an image, and when it was drawn. */
    private class Picture(
        val box: Rectangle2D,
        val order: Int,
    )

    /** A painted area of the page: one subpath's box, filled or stroked, its colour and alpha, and when it was drawn. */
    private class Fill(
        val box: Rectangle2D,
        val rgb: Int?,
        val alpha: Double,
        val order: Int,
    )

    /**
     * PDFBox's text stripper, which also follows colours, images and filled areas, so that each
     * page's hidden glyphs can be taken out before it writes the page.
     */
    private class VisibleText(
        private val pdf: PDDocument,
    ) : PDFTextStripper() {
        val hidden = EnumMap<HiddenKind, Int>(HiddenKind::class.java)
        val hiddenPages = sortedSetOf<Int>()
        val hiddenText = StringBuilder()

        /** The hidden text run by run, for the owner to read. */
        val spans = mutableListOf<HiddenSpan>()
        var spansLeft = 0
        private var span: StringBuilder? = null
        private var spanKind: HiddenKind? = null
        private var spanLast: TextPosition? = null

        private var current: Glyph? = null
        private val glyphs = IdentityHashMap<TextPosition, Glyph>()
        private val images = mutableListOf<Picture>()
        private val fills = mutableListOf<Fill>()
        private var order = 0
        private var glyphIndex = 0
        private val subpaths = mutableListOf<Subpath>()
        private var lastHidden: TextPosition? = null

        init {
            for (op in listOf(
                SetStrokingColorSpace(this),
                SetNonStrokingColorSpace(this),
                SetStrokingDeviceCMYKColor(this),
                SetNonStrokingDeviceCMYKColor(this),
                SetStrokingDeviceRGBColor(this),
                SetNonStrokingDeviceRGBColor(this),
                SetStrokingDeviceGrayColor(this),
                SetNonStrokingDeviceGrayColor(this),
                SetStrokingColor(this),
                SetStrokingColorN(this),
                SetNonStrokingColor(this),
                SetNonStrokingColorN(this),
                SetLineWidth(this),
                ImageOrForm(this),
                PathOp(this, "BI") { image(graphicsState.currentTransformationMatrix) },
                PathOp(this, "re") { rectangle(it) },
                PathOp(this, "sh") { shading() },
            )) {
                addOperator(op)
            }
            addOperator(PathOp(this, "m") { points(it, start = true) })
            addOperator(PathOp(this, "l") { points(it) })
            for (name in listOf("c", "v", "y")) addOperator(PathOp(this, name) { points(it) })
            for (name in listOf("f", "F", "f*")) addOperator(PathOp(this, name) { paint(fill = true, stroke = false) })
            val both = listOf("B", "B*", "b", "b*")
            for (name in both) addOperator(PathOp(this, name) { paint(fill = true, stroke = true) })
            for (name in listOf("S", "s")) addOperator(PathOp(this, name) { paint(fill = false, stroke = true) })
            addOperator(PathOp(this, "n") { endPath() })
        }

        override fun startPage(page: PDPage) {
            glyphs.clear()
            images.clear()
            fills.clear()
            order = 0
            glyphIndex = 0
            endPath()
            super.startPage(page)
        }

        override fun showGlyph(
            textRenderingMatrix: Matrix,
            font: PDFont,
            code: Int,
            displacement: Vector,
        ) {
            val state = graphicsState
            val width = max(displacement.x, 0.3f)
            current =
                Glyph(
                    mode = state.textState.renderingMode,
                    fill = rgb(state.nonStrokingColor),
                    stroke = rgb(state.strokingColor),
                    fillAlpha = state.nonStrokeAlphaConstant,
                    strokeAlpha = state.alphaConstant,
                    size = size(textRenderingMatrix),
                    box = box(textRenderingMatrix, 0f, -0.2f, width, 0.8f),
                    order = order++,
                    index = glyphIndex++,
                )
            try {
                super.showGlyph(textRenderingMatrix, font, code, displacement)
            } finally {
                current = null
            }
        }

        override fun processTextPosition(text: TextPosition) {
            current?.let { glyphs[text] = it }
            super.processTextPosition(text)
        }

        override fun writePage() {
            val drop = hiddenOnPage(currentPage)
            if (drop.isNotEmpty()) {
                for (article in charactersByArticle) (article as MutableList<TextPosition>).removeIf { it in drop }
            }
            super.writePage()
        }

        fun image(ctm: Matrix) {
            images += Picture(box(ctm, 0f, 0f, 1f, 1f), order++)
        }

        /** `re`: a closed rectangle of its own. */
        private fun rectangle(operands: List<COSBase>) {
            val (x, y, w, h) = numbers(operands, 4) ?: return
            subpaths += Subpath().also { it.add(user(listOf(x to y, x + w to y, x + w to y + h, x to y + h))) }
        }

        /** `m` starts a subpath; `l` adds a line to it, `c`, `v` and `y` a curve (its control points count). */
        private fun points(
            operands: List<COSBase>,
            start: Boolean = false,
        ) {
            val values = numbers(operands, operands.size) ?: return
            if (start || subpaths.isEmpty()) subpaths += Subpath()
            subpaths.last().add(user(values.chunked(2).filter { it.size == 2 }.map { it[0] to it[1] }))
        }

        private fun user(points: List<Pair<Float, Float>>): List<Point2D> {
            val ctm = graphicsState.currentTransformationMatrix
            return points.map { (x, y) -> ctm.transformPoint(x, y) }
        }

        /**
         * A fill, a stroke or both: each subpath is an area of its own, which a stroke widens by
         * half its line width. A heading's coloured bar is often a stroke: a line 30 points wide.
         */
        private fun paint(
            fill: Boolean,
            stroke: Boolean,
        ) {
            val state = graphicsState
            val fillRgb = if (fill) rgb(state.nonStrokingColor) else null
            val strokeRgb = if (stroke) rgb(state.strokingColor) else null
            val ctm = state.currentTransformationMatrix
            val half = state.lineWidth * max(ctm.scalingFactorX, ctm.scalingFactorY) / 2.0
            for (subpath in subpaths) {
                val box = subpath.box ?: continue
                if (fill) fills += Fill(box, fillRgb, state.nonStrokeAlphaConstant, order)
                if (stroke) fills += Fill(grow(box, half), strokeRgb, state.alphaConstant, order)
            }
            order++
            endPath()
        }

        /** `sh`: a shading paints the clip, which is not followed: anywhere on the page. */
        private fun shading() {
            fills += Fill(Rectangle2D.Double(-1e9, -1e9, 2e9, 2e9), null, 1.0, order++)
        }

        private fun endPath() {
            subpaths.clear()
        }

        /**
         * The colours that may lie beneath [glyph], by the page's fills and strokes: white alone when
         * nothing is painted under it, else white and the colour of every one whose box holds it, since a fill
         * may be clipped or shaped so that it does not reach the glyph after all. Null when only a
         * rendering tells: under a picture, a shading, a pattern or a translucent fill.
         */
        private fun beneath(glyph: Glyph): List<Int>? {
            val x = glyph.box.centerX
            val y = glyph.box.centerY
            if (images.any { it.box.contains(x, y) }) return null
            val under = fills.filter { it.order < glyph.order && it.box.contains(x, y) }
            if (under.any { it.rgb == null || it.alpha < OPAQUE }) return null
            return (listOf(WHITE) + under.mapNotNull { it.rgb }).distinct()
        }

        private var lastColor: PDColor? = null
        private var lastRgb: Int? = null

        /** A colour in sRGB; null when PDFBox cannot tell it (a pattern). The last one is kept: most glyphs share it. */
        private fun rgb(color: PDColor?): Int? {
            if (color == null) return null
            if (color === lastColor) return lastRgb
            val rgb = runCatching { color.toRGB() and 0xFFFFFF }.getOrNull()
            lastColor = color
            lastRgb = rgb
            return rgb
        }

        /** Neither invisible nor too small: what the cheap checks let through. */
        private fun seen(glyph: Glyph) = !glyph.invisible && glyph.size >= MIN_SIZE

        private fun hiddenOnPage(page: PDPage): Set<TextPosition> {
            val crop = page.cropBox
            val visible = Rectangle2D.Float(crop.lowerLeftX, crop.lowerLeftY, crop.width, crop.height)
            val media = page.mediaBox
            // The bleed and slug beyond the crop box, where print shops put marks and job details.
            val bleed =
                grow(visible, BLEED).createIntersection(
                    Rectangle2D.Float(media.lowerLeftX, media.lowerLeftY, media.width, media.height),
                )
            val area = visible.width.toDouble() * visible.height
            val imaged = images.sumOf { area(it.box.createIntersection(visible)) }
            val scan = area > 0 && imaged >= SCAN_SHARE * area
            val margin = images.map { grow(it.box, IMAGE_MARGIN) }
            val positions = charactersByArticle.flatten().filter { glyphs[it] != null && !it.unicode.isNullOrBlank() }

            fun on(
                box: Rectangle2D,
                area: Rectangle2D,
            ) = area.contains(box.centerX, box.centerY)

            fun outside(glyph: Glyph) = !on(glyph.box, visible) && !on(glyph.box, bleed)

            val background by lazy { Background.of(pdf, page) }

            // No text a reader sees, only shapes: text turned into outlines. Its invisible text is
            // the OCR layer where it lies over something drawn.
            val outlined by lazy {
                positions.map { glyphs.getValue(it) }.filter { on(it.box, visible) }.all { it.invisible }
            }

            fun ocr(glyph: Glyph) =
                (scan && margin.any { on(glyph.box, it) }) ||
                    (glyph.invisible && outlined && background.inked(grow(glyph.box, IMAGE_MARGIN)))

            // Something opaque drawn over a glyph after it: only a rendering tells whether the glyph still shows.
            val covers =
                fills.filter { it.alpha >= OPAQUE }.map { it.box to it.order } + images.map { it.box to it.order }

            fun overdrawn(glyph: Glyph) =
                covers.any { (box, order) -> order > glyph.order && box.contains(glyph.box.centerX, glyph.box.centerY) }

            // Text some programs draw twice, beneath a box and on it, at one place and size: the second
            // shows it. Every glyph shown counts, the duplicates the text stripper leaves out too.
            val drawn by lazy {
                glyphs.entries.filter { !it.key.unicode.isNullOrBlank() && seen(it.value) }.map { it.value }
            }

            fun redrawn(glyph: Glyph) =
                drawn.any {
                    it.order > glyph.order &&
                        it.box.contains(glyph.box.centerX, glyph.box.centerY) &&
                        it.size >= glyph.size * REDRAWN_SIZE &&
                        it.size * REDRAWN_SIZE <= glyph.size
                }

            val covered by lazy {
                val candidates =
                    positions
                        .map { glyphs.getValue(it) }
                        .filter { on(it.box, visible) && !ocr(it) && seen(it) && overdrawn(it) && !redrawn(it) }
                        .distinct()
                if (candidates.isEmpty()) emptySet() else Covered.of(pdf, page, candidates, glyphIndex)
            }

            // A line that starts on the page, in sight, and runs off its edge is cut off, not hidden.
            val lines =
                positions
                    .filter { glyphs.getValue(it).let { g -> on(g.box, visible) && (ocr(g) || seen(g)) } }
                    .map { it.yDirAdj.roundToInt() }
                    .toSet()

            fun cutOff(position: TextPosition) =
                position.yDirAdj.roundToInt().let { y -> (y - 1..y + 1).any { it in lines } }
            val drop = Collections.newSetFromMap(IdentityHashMap<TextPosition, Boolean>())
            closeSpan()
            for (position in positions) {
                val glyph = glyphs.getValue(position)
                val unicode = position.unicode
                val x = glyph.box.centerX
                val y = glyph.box.centerY
                val why =
                    when {
                        outside(glyph) -> if (cutOff(position)) null else HiddenKind.OFF_PAGE
                        !visible.contains(x, y) -> null
                        ocr(glyph) -> null
                        glyph.invisible -> HiddenKind.INVISIBLE
                        glyph.size < MIN_SIZE -> HiddenKind.TINY
                        overdrawn(glyph) && glyph.index in covered -> HiddenKind.COVERED
                        else -> {
                            // White beneath for sure, or seen against whatever may lie beneath: no rendering.
                            // Hidden only when the rendered page says so.
                            val colours = beneath(glyph)
                            val under =
                                when {
                                    colours != null && colours.size == 1 -> colours.single()
                                    colours != null && colours.all { glyph.contrast(it) >= MIN_CONTRAST } -> null
                                    else -> background.at(glyph.box)
                                }
                            if (under != null && glyph.contrast(under) < MIN_CONTRAST) HiddenKind.BACKGROUND else null
                        }
                    }
                if (why != null) {
                    drop += position
                    hidden.merge(why, unicode.count { !it.isWhitespace() }, Int::plus)
                    hiddenPages += currentPageNo
                    keep(position, unicode)
                    spanned(position, unicode, why)
                } else {
                    closeSpan()
                }
            }
            closeSpan()
            return drop
        }

        /** Adds a hidden glyph to the run it continues, or starts a run: one page, one reason, nothing seen between. */
        private fun spanned(
            position: TextPosition,
            unicode: String,
            kind: HiddenKind,
        ) {
            val text = span?.takeIf { spanKind == kind } ?: StringBuilder().also { closeSpan() }
            if (text.length > MAX_SPAN_TEXT) return
            val last = spanLast
            if (text.isNotEmpty() && last != null && apart(last, position)) text.append(' ')
            text.append(unicode)
            span = text
            spanKind = kind
            spanLast = position
        }

        private fun closeSpan() {
            val text = span?.toString()?.trim()
            val kind = spanKind
            span = null
            spanKind = null
            spanLast = null
            if (text.isNullOrEmpty() || kind == null) return
            if (spans.size >= MAX_SPANS) {
                spansLeft++
                return
            }
            val shown = if (text.length > MAX_SPAN_TEXT) text.take(MAX_SPAN_TEXT) + "…" else text
            spans += HiddenSpan(currentPageNo, kind, shown)
        }

        /** Adds a hidden glyph to [hiddenText], with a space where it does not follow the last one. */
        private fun keep(
            position: TextPosition,
            unicode: String,
        ) {
            if (hiddenText.length > MAX_HIDDEN_TEXT) return
            val last = lastHidden
            if (last != null && apart(last, position)) hiddenText.append(' ')
            hiddenText.append(unicode)
            lastHidden = position
        }

        /** Whether [position] does not follow on from [last]: another line, or a gap a space wide. */
        private fun apart(
            last: TextPosition,
            position: TextPosition,
        ): Boolean {
            // Relative to the glyphs' size: tiny text has tiny gaps between its words too.
            val space = if (last.widthOfSpace > 0) last.widthOfSpace else last.heightDir
            val gap = position.xDirAdj - (last.xDirAdj + last.widthDirAdj)
            val sameLine = abs(position.yDirAdj - last.yDirAdj) < max(0.1f, last.heightDir / 2)
            return !sameLine || gap > space * 0.4f
        }
    }

    /** `Do`: an image XObject marks where the page shows an image; a form is processed as before. */
    private class ImageOrForm(
        private val stripper: VisibleText,
    ) : OperatorProcessor(stripper) {
        private val forms = DrawObject(stripper)

        override fun process(
            operator: Operator,
            operands: List<COSBase>,
        ) {
            val name = operands.firstOrNull() as? COSName
            val xobject = name?.let { runCatching { stripper.resources?.getXObject(it) }.getOrNull() }
            if (xobject is PDImageXObject) {
                stripper.image(stripper.graphicsState.currentTransformationMatrix)
            } else {
                forms.process(operator, operands)
            }
        }

        override fun getName() = "Do"
    }

    /** An operator the text stripper ignores, for the shapes and images beneath the text. */
    private class PathOp(
        stripper: VisibleText,
        private val name: String,
        private val action: VisibleText.(List<COSBase>) -> Unit,
    ) : OperatorProcessor(stripper) {
        private val target = stripper

        override fun process(
            operator: Operator,
            operands: List<COSBase>,
        ) = target.action(operands)

        override fun getName() = name
    }

    /** A page drawn without its text and annotations: what lies beneath each glyph. */
    private class Background(
        private val image: BufferedImage,
        private val toImage: AffineTransform,
    ) {
        /** The colour beneath [box] (user space): the median by brightness of the pixels under it. */
        fun at(box: Rectangle2D): Int = median(pixels(box))

        /** Whether anything is drawn in [box]: its darkest and brightest pixels differ ([INK_CONTRAST]). */
        fun inked(box: Rectangle2D): Boolean {
            val pixels = pixels(box)
            return contrastRatio(pixels.minBy { luminance(it) }, pixels.maxBy { luminance(it) }) >= INK_CONTRAST
        }

        private fun median(pixels: List<Int>) = pixels.sortedBy { luminance(it) }[pixels.size / 2]

        /** [box] in the image's pixels, cut to the image. */
        private fun pixelBox(box: Rectangle2D): Rectangle {
            val corners =
                listOf(box.minX to box.minY, box.maxX to box.minY, box.minX to box.maxY, box.maxX to box.maxY)
                    .map { (x, y) -> toImage.transform(Point2D.Double(x, y), null) }
            val x0 = corners.minOf { it.x }.toInt().coerceIn(0, image.width - 1)
            val x1 = corners.maxOf { it.x }.toInt().coerceIn(0, image.width - 1)
            val y0 = corners.minOf { it.y }.toInt().coerceIn(0, image.height - 1)
            val y1 = corners.maxOf { it.y }.toInt().coerceIn(0, image.height - 1)
            return Rectangle(x0, y0, x1 - x0, y1 - y0)
        }

        /** At most 17 by 17 pixels spread over [box]. */
        private fun pixels(box: Rectangle2D): List<Int> {
            val area = pixelBox(box)
            val stepX = max(1, (area.width + 15) / 16)
            val stepY = max(1, (area.height + 15) / 16)
            val pixels = mutableListOf<Int>()
            for (y in area.y..area.y + area.height step stepY) {
                for (x in area.x..area.x + area.width step stepX) pixels += image.getRGB(x, y) and 0xFFFFFF
            }
            return pixels
        }

        companion object {
            fun of(
                document: PDDocument,
                page: PDPage,
            ): Background {
                val index = document.pages.indexOf(page)
                val image =
                    runCatching {
                        GlyphRenderer(document) { false }.renderImage(index, BACKGROUND_SCALE, ImageType.RGB)
                    }.getOrNull()
                if (image == null) return Background(blank(), AffineTransform())
                return Background(image, toImage(page, BACKGROUND_SCALE))
            }

            private fun blank() = BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB).also { it.setRGB(0, 0, WHITE) }

            /** User space to the rendered image's pixels, as PDFRenderer and PageDrawer place the page. */
            fun toImage(
                page: PDPage,
                scale: Float,
            ): AffineTransform {
                val crop = page.cropBox
                val rotation = ((page.rotation % 360) + 360) % 360
                val t = AffineTransform()
                t.scale(scale.toDouble(), scale.toDouble())
                if (rotation != 0) {
                    when (rotation) {
                        90 -> t.translate(crop.height.toDouble(), 0.0)
                        270 -> t.translate(0.0, crop.width.toDouble())
                        180 -> t.translate(crop.width.toDouble(), crop.height.toDouble())
                    }
                    t.rotate(Math.toRadians(rotation.toDouble()))
                }
                t.translate(0.0, crop.height.toDouble())
                t.scale(1.0, -1.0)
                t.translate(-crop.lowerLeftX.toDouble(), -crop.lowerLeftY.toDouble())
                return t
            }
        }
    }

    /**
     * The glyphs of a page that something drawn after them covers: the page is
     * rendered with all its text and without these glyphs, and a glyph under which the two do not
     * differ does not show. Clipping, blend modes and soft masks are the renderer's to apply. When
     * the renderer shows another number of glyphs than the text stripper (content it skips, such as
     * hidden optional content), nothing is called covered.
     */
    private object Covered {
        fun of(
            document: PDDocument,
            page: PDPage,
            candidates: List<Glyph>,
            glyphs: Int,
        ): Set<Int> {
            val index = document.pages.indexOf(page)
            val skip = candidates.map { it.index }.toSet()
            val with = GlyphRenderer(document) { true }
            val without = GlyphRenderer(document) { it !in skip }
            val (a, b) =
                runCatching {
                    with.renderImage(index, COVER_SCALE, ImageType.RGB) to
                        without.renderImage(index, COVER_SCALE, ImageType.RGB)
                }.getOrNull() ?: return emptySet()
            if (with.shown != glyphs || without.shown != glyphs) return emptySet()
            val toImage = Background.toImage(page, COVER_SCALE)
            return candidates
                .filter { glyph ->
                    pixels(a, toImage, glyph.box).all { (x, y) -> same(a.getRGB(x, y), b.getRGB(x, y)) }
                }.map { it.index }
                .toSet()
        }

        private fun same(
            a: Int,
            b: Int,
        ) = contrastRatio(a and 0xFFFFFF, b and 0xFFFFFF) < MIN_CONTRAST

        /** Every pixel of [box] (user space) in [image]. */
        private fun pixels(
            image: BufferedImage,
            toImage: AffineTransform,
            box: Rectangle2D,
        ): Sequence<Pair<Int, Int>> {
            val corners =
                listOf(box.minX to box.minY, box.maxX to box.minY, box.minX to box.maxY, box.maxX to box.maxY)
                    .map { (x, y) -> toImage.transform(Point2D.Double(x, y), null) }
            val x0 = corners.minOf { it.x }.toInt().coerceIn(0, image.width - 1)
            val x1 = corners.maxOf { it.x }.toInt().coerceIn(0, image.width - 1)
            val y0 = corners.minOf { it.y }.toInt().coerceIn(0, image.height - 1)
            val y1 = corners.maxOf { it.y }.toInt().coerceIn(0, image.height - 1)
            return (y0..y1).asSequence().flatMap { y -> (x0..x1).asSequence().map { x -> x to y } }
        }
    }

    /**
     * Renders pages without annotations, and of their text only the glyphs [draw] takes, by their
     * index on the page: none for what lies beneath the text, all but some for what covers them.
     */
    private class GlyphRenderer(
        document: PDDocument,
        private val draw: (Int) -> Boolean,
    ) : PDFRenderer(document) {
        /** The glyphs the last page rendered showed, drawn or not. */
        var shown = 0
            private set

        init {
            setAnnotationsFilter { false }
        }

        override fun createPageDrawer(parameters: PageDrawerParameters): PageDrawer {
            shown = 0
            return object : PageDrawer(parameters) {
                override fun showGlyph(
                    textRenderingMatrix: Matrix,
                    font: PDFont,
                    code: Int,
                    displacement: Vector,
                ) {
                    if (draw(shown++)) super.showGlyph(textRenderingMatrix, font, code, displacement)
                }
            }
        }
    }

    private const val WHITE = 0xFFFFFF

    private fun area(box: Rectangle2D) = max(0.0, box.width) * max(0.0, box.height)

    private const val MAX_HIDDEN_TEXT = 20_000

    /** At most this many runs of hidden text are kept, and this many characters of each. */
    const val MAX_SPANS = 200
    const val MAX_SPAN_TEXT = 2_000

    /** The first [count] operands as numbers; null when one is not a number. */
    private fun numbers(
        operands: List<COSBase>,
        count: Int,
    ): List<Float>? =
        operands.take(count).map { (it as? COSNumber)?.floatValue() ?: return null }.takeIf { it.size == count }

    private fun grow(
        box: Rectangle2D,
        by: Double,
    ) = Rectangle2D.Double(box.x - by, box.y - by, box.width + 2 * by, box.height + 2 * by)

    /** The glyph or image box from ([x0], [y0]) to ([x1], [y1]) under [matrix], as an upright rectangle. */
    private fun box(
        matrix: Matrix,
        x0: Float,
        y0: Float,
        x1: Float,
        y1: Float,
    ): Rectangle2D {
        val points = listOf(x0 to y0, x1 to y0, x0 to y1, x1 to y1).map { (x, y) -> matrix.transformPoint(x, y) }
        val minX = points.minOf { it.x.toDouble() }
        val minY = points.minOf { it.y.toDouble() }
        return Rectangle2D.Double(
            minX,
            minY,
            points.maxOf { it.x.toDouble() } - minX,
            points.maxOf { it.y.toDouble() } - minY,
        )
    }

    /** Font size times every scaling (text matrix, horizontal scaling, CTM): the smaller of width and height. */
    private fun size(matrix: Matrix): Float {
        val width = hypot(matrix.getValue(0, 0), matrix.getValue(0, 1))
        val height = hypot(matrix.getValue(1, 0), matrix.getValue(1, 1))
        return min(width, height)
    }

    /** [rgb] over [background] at [alpha]. */
    private fun blend(
        rgb: Int,
        background: Int,
        alpha: Double,
    ): Int {
        val a = alpha.coerceIn(0.0, 1.0)

        fun channel(shift: Int) = (((rgb shr shift) and 0xFF) * a + ((background shr shift) and 0xFF) * (1 - a)).toInt()
        return (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
    }

    /** WCAG 2 relative luminance of an sRGB colour. */
    private fun luminance(rgb: Int): Double {
        fun linear(shift: Int): Double {
            val c = ((rgb shr shift) and 0xFF) / 255.0
            return if (c <= 0.03928) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * linear(16) + 0.7152 * linear(8) + 0.0722 * linear(0)
    }

    /** WCAG 2 contrast ratio, 1 (none) to 21 (black on white). */
    private fun contrastRatio(
        a: Int,
        b: Int,
    ): Double {
        val la = luminance(a)
        val lb = luminance(b)
        return (max(la, lb) + 0.05) / (min(la, lb) + 0.05)
    }
}
