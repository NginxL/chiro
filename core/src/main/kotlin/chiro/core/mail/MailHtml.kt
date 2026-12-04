package chiro.core.mail

import org.jsoup.Jsoup
import org.jsoup.nodes.Comment
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import kotlin.math.abs

/**
 * A mail's HTML as the text a reader of it sees. Nothing is loaded and nothing is run: the HTML is
 * parsed as text, a picture becomes its description, and a link is written with its address beside
 * its words, so that what a link says and where it goes can be told apart. What the HTML hides
 * from a reader (a size of nothing, `display: none`, white on white) is left out of the text and
 * handed back on its own, for the checks hidden text gets.
 */
object MailHtml {
    /** The text a reader sees, and the text the HTML holds but shows no reader. */
    data class Text(
        val visible: String,
        val hidden: String,
    )

    /** The most characters of HTML chiro reads, and of text it makes of them. */
    const val MAX_HTML = 2_000_000
    const val MAX_TEXT = 500_000

    /** How deep elements may lie in each other before the rest is read as flat text. */
    private const val MAX_DEPTH = 200

    /** The most characters of a mail's own style sheets chiro reads, and the most rules in them that hide. */
    private const val MAX_CSS = 200_000
    private const val MAX_HIDING_RULES = 100
    private const val MAX_SELECTOR = 200
    private const val MAX_ADDRESS = 500

    /** The most characters of one element's style, or of one rule, chiro reads. */
    private const val MAX_STYLE = 2_000

    fun text(html: String): Text {
        val document = Jsoup.parse(html.take(MAX_HTML))
        val walk = Walk(byStyleSheet(document))
        walk.node(document.body(), 0, hiddenAbove = false, Look())
        return Text(tidy(walk.visible.toString()).take(MAX_TEXT), tidy(walk.hidden.toString()).take(MAX_TEXT))
    }

    /** The colour of the text and of what lies behind it, as far as chiro knows them; null for a colour it cannot read. */
    private data class Look(
        val colour: String? = "000000",
        val background: String? = "ffffff",
    ) {
        /** Text in the colour of what is behind it, or in no colour at all. */
        val unseen: Boolean
            get() = colour == TRANSPARENT || (colour != null && background != null && close(colour, background))

        private fun close(
            a: String,
            b: String,
        ): Boolean {
            if (a.length != 6 || b.length != 6) return false
            val distance =
                (0 until 3).sumOf {
                    abs(
                        a.substring(it * 2, it * 2 + 2).toInt(16) - b.substring(it * 2, it * 2 + 2).toInt(16),
                    )
                }
            return distance <= CLOSE
        }
    }

    private const val TRANSPARENT = "transparent"

    /** How far two colours may lie apart, over their three channels, and still be one to the eye. */
    private const val CLOSE = 24

    private val DROPPED =
        setOf(
            "script",
            "style",
            "head",
            "title",
            "meta",
            "link",
            "template",
            "noscript",
            "object",
            "embed",
            "iframe",
            "svg",
            "math",
            "canvas",
            "audio",
            "video",
            "form",
            "input",
            "button",
            "select",
            "textarea",
            "map",
            "area",
        )
    private val BLOCKS =
        setOf(
            "p",
            "div",
            "section",
            "article",
            "header",
            "footer",
            "main",
            "aside",
            "nav",
            "table",
            "ul",
            "ol",
            "blockquote",
            "pre",
            "center",
            "address",
            "figure",
            "figcaption",
            "dl",
            "dt",
            "dd",
            "h1",
            "h2",
            "h3",
            "h4",
            "h5",
            "h6",
        )

    private class Walk(
        private val bySheet: List<Hidden>,
    ) {
        val visible = StringBuilder()
        val hidden = StringBuilder()
        private var lists = 0
        private var pre = false

        fun node(
            node: Node,
            depth: Int,
            hiddenAbove: Boolean,
            look: Look,
        ) {
            if (visible.length > MAX_TEXT || hidden.length > MAX_TEXT) return
            when (node) {
                is Comment -> return
                is TextNode -> {
                    val concealed = hiddenAbove || look.unseen
                    val text = if (pre) node.wholeText else node.text()
                    if (text.isBlank() && !pre) {
                        if (!concealed && visible.isNotEmpty() && !visible.last().isWhitespace()) visible.append(' ')
                        return
                    }
                    if (concealed) hidden.append(' ').append(text) else visible.append(text)
                }
                is Element -> element(node, depth, hiddenAbove, look)
            }
        }

        private fun element(
            element: Element,
            depth: Int,
            hiddenAbove: Boolean,
            above: Look,
        ) {
            val tag = element.normalName()
            if (tag in DROPPED) return
            val concealed = hiddenAbove || conceals(element) || bySheet.any { it.names(element) }
            val look = lookOf(element, above)
            val out = if (concealed || look.unseen) hidden else visible
            if (depth > MAX_DEPTH) {
                out.append(' ').append(element.text())
                return
            }
            when (tag) {
                "br" -> out.append('\n')
                "hr" -> out.append("\n\n")
                "img" -> {
                    // A picture is never loaded and never written as one: only what it says it shows.
                    val alt = oneLine(element.attr("alt").take(4 * MAX_ADDRESS)).take(MAX_ADDRESS)
                    if (alt.isNotEmpty()) out.append("(picture: ").append(alt).append(')')
                    return
                }
                "li" -> out.append('\n').append("  ".repeat((lists - 1).coerceAtLeast(0))).append("- ")
                "td", "th" -> out.append(' ')
            }
            val block = tag in BLOCKS
            if (block) out.append("\n\n")
            if (tag == "ul" || tag == "ol") lists++
            val wasPre = pre
            if (tag == "pre") pre = true
            val start = out.length
            for (child in element.childNodes()) node(child, depth + 1, concealed, look)
            pre = wasPre
            if (tag == "ul" || tag == "ol") lists--
            if (tag == "a") {
                // Cut before it is compared with the words: an address may be as long as the mail.
                val address = oneLine(element.attr("href").take(4 * MAX_ADDRESS)).take(MAX_ADDRESS)
                val words = out.substring(start.coerceAtMost(out.length)).trim()
                // Where it goes, in words beside what it says: never a link a reader's program dresses up.
                if (shown(address) && !words.contains(address.substringAfter("mailto:"), ignoreCase = true)) {
                    out.append(" (").append(address).append(')')
                }
            }
            if (tag == "tr") out.append('\n')
            if (block) out.append("\n\n")
        }
    }

    private fun oneLine(text: String): String = MailFiles.seen(text.replace(Regex("""\s+"""), " ")).trim()

    /** Addresses worth showing: where a link leads, not a script or a place inside the mail. */
    private fun shown(address: String): Boolean {
        val lower = address.lowercase()
        return lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("mailto:")
    }

    private val HIDES =
        listOf(
            Regex("""(?<![a-z-])display\s*:\s*none"""),
            Regex("""(?<![a-z-])visibility\s*:\s*(hidden|collapse)"""),
            Regex("""(?<![a-z-])opacity\s*:\s*(0{1,7}(\.0{1,7})?|\.0{1,7})\s*(;|$|!)"""),
            Regex("""mso-hide\s*:\s*all"""),
            Regex("""(?<![a-z-])text-indent\s*:\s*-\d{3,}"""),
            Regex("""(?<![a-z-])(left|top)\s*:\s*-\d{3,}"""),
            Regex("""(?<![a-z-])clip\s*:\s*rect\(\s*0(px)?[\s,]+0(px)?[\s,]+0(px)?[\s,]+0(px)?\s*\)"""),
            Regex("""(?<![a-z-])transform\s*:\s*scale\(\s*0\s*\)"""),
        )
    private val FONT_SIZE =
        Regex("""(?<![a-z-])font-size\s*:\s*(\d{1,7}(?:\.\d{1,7})?|\.\d{1,7})\s*(px|pt|em|rem|%)?\s*(;|$|!)""")
    private val NO_ROOM =
        Regex("""(?<![a-z-])(max-)?(height|width)\s*:\s*0{1,7}(\.0{1,7})?\s*(px|pt|em|rem|%)?\s*(;|$|!)""")
    private val CLIPPED = Regex("""(?<![a-z-])overflow(-[xy])?\s*:\s*hidden""")

    /** Whether CSS [css] (lower case declarations) takes what it is written on out of a reader's sight. */
    private fun hides(css: String): Boolean {
        val declarations = css.take(MAX_STYLE)
        if (HIDES.any { it.containsMatchIn(declarations) }) return true
        if (NO_ROOM.containsMatchIn(declarations) && CLIPPED.containsMatchIn(declarations)) return true
        // Of two sizes the last one holds.
        val size = FONT_SIZE.findAll(declarations).lastOrNull() ?: return false
        val value = size.groupValues[1].toDoubleOrNull() ?: return false
        return when (size.groupValues[2]) {
            "", "px", "pt" -> value <= 1.0
            "%" -> value <= 10.0
            else -> value <= 0.1
        }
    }

    /** Whether [element] is written so that a reader does not see it, whatever its colours. */
    private fun conceals(element: Element): Boolean {
        if (element.hasAttr("hidden")) return true
        val style = element.attr("style").take(MAX_STYLE).lowercase()
        return style.isNotEmpty() && hides(style)
    }

    private val COLOUR = Regex("""(?<![a-z-])color\s*:\s*([^;!]+)""")
    private val BACKGROUND = Regex("""(?<![a-z-])background(-color)?\s*:\s*([^;!]+)""")

    /** The colours [element] gives its text, on top of those [above] it. */
    private fun lookOf(
        element: Element,
        above: Look,
    ): Look {
        val style = element.attr("style").take(MAX_STYLE).lowercase()
        var colour = above.colour
        var background = above.background
        element.attr("bgcolor").takeIf { it.isNotBlank() }?.let { background = colour(it.lowercase(), bare = true) }
        (element.attr("color").ifBlank { element.attr("text") }).takeIf { it.isNotBlank() }?.let {
            colour = colour(it.lowercase(), bare = true)
        }
        if (style.isNotEmpty()) {
            // Of two colours the last one holds.
            COLOUR.findAll(style).lastOrNull()?.let { colour = colour(it.groupValues[1]) }
            BACKGROUND.findAll(style).lastOrNull()?.let {
                val value = it.groupValues[2]
                val read = if ("url(" in value || "gradient" in value) null else colour(value)
                // A see-through background shows the one behind it.
                if (read != TRANSPARENT) background = read
            }
        }
        if (element.hasAttr("background")) background = null
        return if (colour == above.colour && background == above.background) above else Look(colour, background)
    }

    private val NAMED = mapOf("white" to "ffffff", "black" to "000000", "transparent" to TRANSPARENT)
    private val HEX = Regex("""#([0-9a-f]{6}|[0-9a-f]{3})(?![0-9a-f])""")
    private val BARE_HEX = Regex("""#?([0-9a-f]{6})""")
    private val RGB =
        Regex("""rgba?\(\s*(\d{1,3})\s*[, ]\s*(\d{1,3})\s*[, ]\s*(\d{1,3})(?:\s*[,/]\s*([0-9.]+%?))?\s*\)""")

    /**
     * A colour as six hex digits, `transparent`, or null when chiro does not know it. [bare]: an
     * HTML attribute's value, which may leave the `#` out.
     */
    private fun colour(
        value: String,
        bare: Boolean = false,
    ): String? {
        val v = value.trim().lowercase()
        NAMED[v.substringBefore(' ')]?.let { return it }
        if (bare) BARE_HEX.matchEntire(v)?.let { return it.groupValues[1] }
        HEX.find(v)?.groupValues?.get(1)?.let {
            return if (it.length ==
                3
            ) {
                it.map { c -> "$c$c" }.joinToString("")
            } else {
                it
            }
        }
        RGB.find(v)?.let { m ->
            if (m.groupValues[4].trimEnd('%').toDoubleOrNull() == 0.0) return TRANSPARENT
            return m.groupValues.subList(1, 4).joinToString("") { "%02x".format(it.toInt().coerceIn(0, 255)) }
        }
        return null
    }

    /** What one simple selector names: `p`, `.preheader`, `#intro`, `span.small.print`. */
    private class Hidden(
        private val tag: String?,
        private val id: String?,
        private val classes: List<String>,
    ) {
        fun names(element: Element): Boolean =
            (tag == null || element.normalName() == tag) &&
                (id == null || element.id() == id) &&
                classes.all { element.hasClass(it) }
    }

    private val SIMPLE = Regex("""([A-Za-z][A-Za-z0-9]*|\*)?((?:[.#][A-Za-z0-9_-]+)*)""")
    private val NAME = Regex("""[.#][A-Za-z0-9_-]+""")

    /**
     * What a rule of the mail's own style sheets takes out of sight (`.preheader { display: none }`),
     * as far as chiro reads selectors: a tag, classes and an id, alone or in a list. A rule about
     * how elements lie in each other is not read, and its text counts as seen. Only rules that hold
     * for every screen count: what an `@media` block hides on a phone, a reader at a desk still sees.
     */
    private fun byStyleSheet(document: Document): List<Hidden> {
        val css =
            document
                .select("style")
                .joinToString("\n") { it.data() }
                .take(MAX_CSS)
        if (css.isBlank()) return emptyList()
        val found = mutableListOf<Hidden>()
        val plain = withoutAtBlocks(withoutComments(css))
        var at = 0
        // One pass, rule by rule: a selector, `{`, its declarations, `}`.
        while (found.size < MAX_HIDING_RULES) {
            val open = plain.indexOf('{', at)
            val close = if (open < 0) -1 else plain.indexOf('}', open + 1)
            if (close < 0) break
            val selectors = plain.substring(at, open).trim()
            val declarations = plain.substring(open + 1, close)
            at = close + 1
            if (selectors.length > MAX_SELECTOR || !hides(declarations.lowercase())) continue
            for (selector in selectors.split(',')) {
                val simple = SIMPLE.matchEntire(selector.trim()) ?: continue
                val tag = simple.groupValues[1].lowercase().takeIf { it.isNotEmpty() && it != "*" }
                val names = NAME.findAll(simple.groupValues[2]).map { it.value }.toList()
                // A rule for every element, or for all of a kind (`td { height: 0 }`), is layout, not hiding.
                if (names.isEmpty()) continue
                found +=
                    Hidden(
                        tag,
                        names.firstOrNull { it.startsWith("#") }?.drop(1),
                        names.filter { it.startsWith(".") }.map { it.drop(1) },
                    )
            }
        }
        return found
    }

    /** [css] without its comments; one that never ends takes the rest with it. */
    private fun withoutComments(css: String): String {
        val out = StringBuilder(css.length)
        var at = 0
        while (true) {
            val open = css.indexOf("/*", at)
            if (open < 0) {
                out.append(css, at, css.length)
                break
            }
            out.append(css, at, open).append(' ')
            val close = css.indexOf("*/", open + 2)
            if (close < 0) break
            at = close + 2
        }
        return out.toString()
    }

    /** [css] without its `@` rules and all that stands in their braces. */
    private fun withoutAtBlocks(css: String): String {
        val out = StringBuilder(css.length)
        var i = 0
        while (i < css.length) {
            val c = css[i]
            if (c != '@') {
                out.append(c)
                i++
                continue
            }
            // To the end of the rule: its `;`, or the brace that closes the block it opens.
            var depth = 0
            while (i < css.length) {
                val d = css[i++]
                if (d == ';' && depth == 0) break
                if (d == '{') depth++
                if (d == '}' && --depth <= 0) break
            }
        }
        return out.toString()
    }

    private fun tidy(text: String): String = MailText.lines(text)
}
