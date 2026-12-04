package chiro.core.mail

import org.jsoup.Jsoup
import org.jsoup.nodes.Comment
import org.jsoup.nodes.DataNode
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * A mail's HTML as the text a reader of it sees. Nothing is loaded and nothing is run: the HTML is
 * parsed as text, a picture becomes its description, and a link is written with its address beside
 * its words, so that what a link says and where it goes can be told apart. What the HTML hides
 * from a reader (a size of nothing, `display: none`, white on white) is left out of the text and
 * handed back on its own, for the checks hidden text gets.
 *
 * Styles are read as a mail program reads them, as far as chiro goes: an element's own style, the
 * rules of the mail's style sheets that name it by tag, class and id (also inside one another),
 * the later and the weightier rule first, and sizes, colours and visibility handed down to what
 * lies inside. Where chiro cannot tell, the text counts as seen: a rule for an element by its
 * place among its siblings or by an attribute, a size or a colour that is worked out (`calc`,
 * `var`), text over a picture. Where a mail goes past what chiro reads at all (an element's style
 * or a nesting no mail program is given), the text counts as hidden.
 */
object MailHtml {
    /** The text a reader sees, and the text the HTML holds but shows no reader. */
    data class Text(
        val visible: String,
        val hidden: String,
        /** Whether the HTML holds more text than chiro kept of it. */
        val cut: Boolean = false,
        /**
         * Whether the HTML holds more styles than chiro reads: what it counts as seen may then be
         * hidden from a reader, and is checked as hidden text is.
         */
        val strained: Boolean = false,
        /** Whether the HTML holds more hidden text than [hidden] has: the rest was read by no check. */
        val unread: Boolean = false,
    )

    /** The most characters of HTML chiro reads, and of text it makes of them. */
    const val MAX_HTML = 2_000_000
    const val MAX_TEXT = 500_000

    /** How deep elements may lie in each other; what lies deeper is no text a reader is shown. */
    private const val MAX_DEPTH = 200

    /** The most characters of a mail's own style sheets chiro reads, and the most rules in them. */
    private const val MAX_CSS = 500_000
    private const val MAX_RULES = 2_000

    /** The most characters of one rule's selectors, and of one element's style or one rule's declarations. */
    private const val MAX_SELECTORS = 2_000
    private const val MAX_STYLE = 20_000

    /** The most steps of one selector (`table td .small`), and the most names in one step. */
    private const val MAX_STEPS = 6
    private const val MAX_NAMES = 6

    /** The most classes of one element chiro looks up rules for. */
    private const val MAX_CLASSES = 32

    /** How often an element is held against a selector's step before chiro stops reading the style sheets. */
    private const val MAX_MATCHING = 3_000_000
    private const val MAX_ADDRESS = 500

    /** The longest words of a link that are compared with its address, and what all comparing in a mail may cost. */
    private const val LINK_WORDS = 2 * MAX_ADDRESS
    private const val LINK_WORK = 50_000_000L

    /** Letters smaller than this many pixels no reader reads; the size letters have where nothing sets one. */
    private const val TINY = 5.0
    private const val ROOT_SIZE = 16.0

    /** The width chiro takes a reader's window to have, for sizes given in parts of it. */
    private const val WINDOW = 800.0

    /** At most this much of a colour, or of an element, is nothing to the eye. */
    private const val FAINT = 0.05

    /** How far two colours may lie apart, over their three channels, and still be one to the eye. */
    private const val CLOSE = 24

    /** How far to the left or above the page text is out of it: by a position, and by a margin. */
    private const val OUT = 100.0
    private const val FAR_OUT = 1_000.0

    fun text(html: String): Text {
        val document = Jsoup.parse(html.take(MAX_HTML))
        val sheet = Sheet.of(document)
        val walk = Walk(sheet)
        for (child in document.childNodes()) walk.node(child, 0, State())
        return Text(
            tidy(walk.visible.text.toString()),
            tidy(walk.hidden.text.toString()),
            cut = html.length > MAX_HTML || walk.cut || walk.visible.over,
            strained = sheet.strained,
            // Past the HTML chiro reads there may be text of either kind.
            unread = walk.hidden.over || html.length > MAX_HTML,
        )
    }

    /** A colour; [alpha] is how much of it there is. */
    private data class Paint(
        val red: Int,
        val green: Int,
        val blue: Int,
        val alpha: Double = 1.0,
    ) {
        /** This colour as the eye gets it on [ground]. */
        fun over(ground: Paint): Paint =
            if (alpha >= 1.0) this else Paint(mix(red, ground.red), mix(green, ground.green), mix(blue, ground.blue))

        private fun mix(
            mine: Int,
            behind: Int,
        ): Int = (behind + (mine - behind) * alpha).roundToInt()

        fun near(other: Paint): Boolean =
            abs(red - other.red) + abs(green - other.green) + abs(blue - other.blue) <= CLOSE

        companion object {
            val BLACK = Paint(0, 0, 0)
            val WHITE = Paint(255, 255, 255)
            val NONE = Paint(0, 0, 0, 0.0)

            /** A colour that is one, and that chiro cannot work out. Told by identity. */
            val UNKNOWN = Paint(-1, -1, -1)
        }
    }

    /**
     * How text looks where the walk stands: what the elements around it hand down. [colour] and
     * [background] are null where chiro does not know them; [fill] is the colour letters are filled
     * with when a style sets one apart from [colour].
     */
    private data class State(
        /** Taken out of the page with all that lies in it; nothing inside brings it back. */
        val gone: Boolean = false,
        /** `visibility: hidden`, which an element inside may undo for itself. */
        val invisible: Boolean = false,
        /** The size of the letters, in pixels. */
        val size: Double = ROOT_SIZE,
        val colour: Paint? = Paint.BLACK,
        val fill: Paint? = null,
        val background: Paint? = Paint.WHITE,
    ) {
        /** Whether no reader sees text written here. */
        val concealed: Boolean
            get() = gone || invisible || size < TINY || unseen

        /** Text in the colour of what is behind it, or in no colour at all. */
        private val unseen: Boolean
            get() {
                val ink = (if (fill == null) colour else fill.takeUnless { it === Paint.UNKNOWN }) ?: return false
                if (ink.alpha <= FAINT) return true
                val ground = background ?: return false
                return ink.over(ground).near(ground)
            }

        /** The state inside [element], which the mail's styles give [styles]. */
        fun under(
            element: Element,
            tag: String,
            styles: Map<String, Declared>,
        ): State {
            if (styles.isEmpty() && element.attributesSize() == 0) return this

            fun style(name: String): String? = styles[name]?.value

            var gone = gone
            var invisible = invisible
            var size = size
            var colour = colour
            var fill = fill
            var background = background
            val display = style("display")
            // A style that shows the element says the attribute over, as it does in a mail program.
            if (display == "none" || (display == null && element.hasAttr("hidden"))) gone = true
            // What the HTML itself says of colours and sizes, on the elements a mail program reads
            // it from; a style says it over.
            if (tag == "body" || tag in TABLE) {
                element.attr("bgcolor").takeIf { it.isNotBlank() }?.let { value ->
                    paint(value.trim().lowercase(), bare = true)?.let { background = it }
                }
                if (element.hasAttr("background")) background = null
            }
            val inked =
                when (tag) {
                    "font" -> element.attr("color")
                    "body" -> element.attr("text")
                    else -> ""
                }
            if (inked.isNotBlank()) paint(inked.trim().lowercase(), bare = true)?.let { colour = it }
            if (tag == "font") FONT_SIZES[element.attr("size").trim()]?.let { size = it }
            if (styles.isEmpty()) return State(gone, invisible, size, colour, fill, background)

            when (style("visibility")) {
                "hidden", "collapse" -> invisible = true
                "visible", "initial", "revert" -> invisible = false
            }
            style("font-size")?.let { value -> sizeOf(value, size)?.let { size = it } }
            when (val value = style("color")) {
                null, "inherit", "unset", "currentcolor" -> {}
                "initial", "revert" -> colour = Paint.BLACK
                else -> paint(value)?.let { read -> colour = read.takeUnless { it === Paint.UNKNOWN } }
            }
            when (val value = style("-webkit-text-fill-color")) {
                null, "inherit", "unset" -> {}
                "initial", "revert", "currentcolor" -> fill = null
                else -> paint(value)?.let { fill = it }
            }
            when (val value = style("background-color")) {
                null, "transparent", "inherit", "initial", "unset", "revert" -> {}
                "currentcolor" -> background = colour
                else -> {
                    val read = paint(value)
                    background =
                        when {
                            read == null -> background
                            read === Paint.UNKNOWN -> null
                            // A see-through background shows the one behind it.
                            read.alpha <= FAINT -> background
                            read.alpha >= 1.0 -> read
                            else -> background?.let { read.over(it) }
                        }
                }
            }
            // A picture behind the text: chiro cannot know its colour.
            if (style("background-image") == "some") background = null

            // Width, height and an indent hold for boxes, not for words in a line; a table's cell grows with its text.
            val boxed =
                when (display) {
                    null -> tag !in INLINE
                    "inline", "contents" -> false
                    else -> true
                }
            val cell = display == null && tag in TABLE
            val clipped = OVERFLOW.any { name -> style(name)?.let { "hidden" in it || "clip" in it } == true }
            val indent = style("text-indent")
            gone = gone ||
                style("opacity")?.let { share(it) }?.let { it <= FAINT } == true ||
                style("mso-hide") == "all" ||
                style("content-visibility") == "hidden" ||
                out(style("left"), size, OUT) ||
                out(style("top"), size, OUT) ||
                out(style("margin-left"), size, FAR_OUT) ||
                out(style("margin-top"), size, FAR_OUT) ||
                (boxed && (out(indent, size, OUT) || (clipped && pushed(indent, size)))) ||
                (boxed && !cell && clipped && ROOM.any { name -> noRoom(style(name), size) }) ||
                style("clip")?.let { clipsAll(it, size) } == true ||
                style("clip-path")?.let { CLIP_PATH.containsMatchIn(it) } == true ||
                style("transform")?.let { shrunk(it, size) } == true
            return State(gone, invisible, size, colour, fill, background)
        }
    }

    /** One value a style gives, and whether it is marked `!important`. */
    private class Declared(
        val value: String,
        val important: Boolean,
    )

    /** One step of a selector: `p`, `.preheader`, `#intro`, `span.small.print`. */
    private class Step(
        val tag: String?,
        val id: String?,
        val classes: List<String>,
    ) {
        /** An id counts more than any number of classes, a class more than any number of tags. */
        val weight: Int = (if (id != null) 10_000 else 0) + 100 * classes.size + (if (tag != null) 1 else 0)

        fun fits(element: Seen): Boolean =
            (tag == null || tag == element.tag) &&
                (id == null || id == element.id) &&
                element.classes.containsAll(classes)
    }

    /** A rule of a style sheet for one selector: the steps from the outermost element to the one it styles. */
    private class Rule(
        val steps: List<Step>,
        val styles: Map<String, Declared>,
        val weight: Int,
        val order: Int,
    )

    /** An element on the way down, as a selector sees it. */
    private class Seen(
        val tag: String,
        val id: String,
        val classes: Set<String>,
    )

    /**
     * The mail's own style sheets, as far as chiro reads selectors: tags, classes and ids, alone,
     * in a list or inside one another. Only rules that hold for every screen count: what an
     * `@media` block hides on a phone, a reader at a desk still sees.
     */
    private class Sheet(
        rules: List<Rule>,
        /** Whether the sheets hold more than chiro read of them. */
        var strained: Boolean,
    ) {
        val empty = rules.isEmpty()
        private val byClass = HashMap<String, MutableList<Rule>>()
        private val byId = HashMap<String, MutableList<Rule>>()
        private val byTag = HashMap<String, MutableList<Rule>>()
        private val forAll = ArrayList<Rule>()
        private var matching = 0

        init {
            // Each rule is found by one name of the element it styles: few rules are tried for an element.
            for (rule in rules) {
                val last = rule.steps.last()
                val list =
                    when {
                        last.classes.isNotEmpty() -> byClass.getOrPut(last.classes.first()) { ArrayList() }
                        last.id != null -> byId.getOrPut(last.id) { ArrayList() }
                        last.tag != null -> byTag.getOrPut(last.tag) { ArrayList() }
                        else -> forAll
                    }
                list += rule
            }
        }

        /** The rules for the last element of [path], the one that holds in the end last. */
        fun rules(path: List<Seen>): List<Rule> {
            if (empty || matching > MAX_MATCHING) return emptyList()
            val element = path.last()
            val found = ArrayList<Rule>()
            for (name in element.classes) byClass[name]?.forEach { if (fits(it, path)) found += it }
            if (element.id.isNotEmpty()) byId[element.id]?.forEach { if (fits(it, path)) found += it }
            byTag[element.tag]?.forEach { if (fits(it, path)) found += it }
            forAll.forEach { if (fits(it, path)) found += it }
            if (matching > MAX_MATCHING) {
                // Style sheets built to keep a reader busy: from here on chiro goes by each element's own style.
                strained = true
                return emptyList()
            }
            if (found.size > 1) found.sortWith(HOLDS_LAST)
            return found
        }

        /**
         * Whether [rule] names the last element of [path]: its last step fits it, and each step
         * before fits an element further out. A step that must be the very next element out (`>`)
         * is read as one that may be any.
         */
        private fun fits(
            rule: Rule,
            path: List<Seen>,
        ): Boolean {
            var at = path.lastIndex
            var step = rule.steps.lastIndex
            matching++
            if (!rule.steps[step].fits(path[at])) return false
            step--
            at--
            while (step >= 0) {
                while (at >= 0) {
                    matching++
                    if (rule.steps[step].fits(path[at])) break
                    at--
                }
                if (at < 0) return false
                step--
                at--
            }
            return true
        }

        companion object {
            private val HOLDS_LAST = compareBy<Rule>({ it.weight }, { it.order })

            fun of(document: Document): Sheet {
                var strained = false
                val source = StringBuilder()
                for (style in document.select("style")) {
                    if (!everyScreen(style.attr("media"))) continue
                    if (source.length > MAX_CSS) break
                    source.append(style.data()).append('\n')
                }
                if (source.length > MAX_CSS) {
                    strained = true
                    source.setLength(MAX_CSS)
                }
                if (source.isBlank()) return Sheet(emptyList(), false)
                val css = withoutAtRules(withoutComments(source.toString()))
                val rules = ArrayList<Rule>()
                var at = 0
                var read = 0
                // One pass, rule by rule: selectors, `{`, declarations, `}`.
                while (true) {
                    val open = css.indexOf('{', at)
                    val close = if (open < 0) -1 else css.indexOf('}', open + 1)
                    if (close < 0) break
                    if (++read > MAX_RULES) {
                        strained = true
                        break
                    }
                    val selectors = css.substring(at, open).trim()
                    val body = css.substring(open + 1, close)
                    at = close + 1
                    if (selectors.length > MAX_SELECTORS || body.length > MAX_STYLE) {
                        strained = true
                        continue
                    }
                    val styles = HashMap<String, Declared>()
                    declare(body, styles)
                    if (styles.isEmpty()) continue
                    for (selector in unescape(selectors).split(',')) {
                        val steps = steps(selector) ?: continue
                        rules += Rule(steps, styles, steps.sumOf { it.weight }, rules.size)
                    }
                }
                return Sheet(rules, strained)
            }

            /** The steps of [selector], outermost first; null for a selector chiro does not read. */
            private fun steps(selector: String): List<Step>? {
                val parts = selector.trim().lowercase().split(STEPS)
                if (parts.size > MAX_STEPS) return null
                return parts.map { part ->
                    // Every `a` with an address is a link; the page's root is its `html`.
                    val link = LINK.containsMatchIn(part)
                    val plain = if (part == ":root") "html" else part.replace(LINK, "")
                    if (plain.isEmpty() && !link) return null
                    val read = STEP.matchEntire(plain) ?: return null
                    val names = NAME.findAll(read.groupValues[2]).map { it.value }.toList()
                    if (names.size > MAX_NAMES) return null
                    Step(
                        read.groupValues[1].takeIf { it.isNotEmpty() && it != "*" } ?: "a".takeIf { link },
                        names.firstOrNull { it.startsWith("#") }?.drop(1),
                        names.filter { it.startsWith(".") }.map { it.drop(1) },
                    )
                }
            }

            private val STEPS = Regex("""\s*>\s*|\s+""")
            private val STEP = Regex("""([a-z][a-z0-9-]*|\*)?((?:[.#][a-z0-9_-]+)*)""")
            private val NAME = Regex("""[.#][a-z0-9_-]+""")
            private val LINK = Regex(""":(?:any-)?link$""")
        }
    }

    /** The words of [list] as a set. */
    private fun names(list: String): Set<String> = list.split(' ', '\n').filter { it.isNotEmpty() }.toSet()

    /** Elements whose text is code or a setting, for no reader and no check. */
    private val DROPPED =
        setOf("script", "style", "meta", "link", "base", "input", "embed", "area", "param", "source", "track")

    /** Elements a mail program shows nothing of, or draws rather than writes: their text is hidden text. */
    private val UNSHOWN = setOf("title", "template", "svg", "math", "canvas", "iframe", "datalist")

    /** Elements that are words in a line unless a style makes boxes of them. */
    private val INLINE =
        names(
            """
            a abbr acronym b bdi bdo big cite code del dfn em font i ins kbd label mark nobr q s samp small span
            strike strong sub sup time tt u var
            """,
        )
    private val TABLE = setOf("table", "thead", "tbody", "tfoot", "tr", "td", "th", "caption", "col", "colgroup")
    private val BLOCKS =
        names(
            """
            p div section article header footer main aside nav table ul ol blockquote pre center address figure
            figcaption dl dt dd form fieldset h1 h2 h3 h4 h5 h6
            """,
        )

    /** One of the two texts, up to [MAX_TEXT] characters and the piece that goes past them. */
    private class Stream {
        val text = StringBuilder()

        /** Whether there was more text than was kept. */
        var over = false
            private set

        /** Adds [more] as far as there is room: one piece of text may be as long as the mail. */
        fun add(more: CharSequence): Stream {
            val room = MAX_TEXT - text.length
            if (more.length > room) over = true
            if (room > 0) text.append(more, 0, minOf(more.length, room))
            return this
        }
    }

    private class Walk(
        private val sheet: Sheet,
    ) {
        val visible = Stream()
        val hidden = Stream()

        /** Whether elements lay deeper than chiro reads. */
        var cut = false
        private val path = ArrayList<Seen>()
        private var lists = 0
        private var pre = false

        /** How many characters the comparing of links with their words may still cost ([LINK_WORK]). */
        private var linkWork = LINK_WORK

        fun node(
            node: Node,
            depth: Int,
            state: State,
        ) {
            if (visible.over && hidden.over) return
            when (node) {
                // In the mail, and before no reader's eyes.
                is Comment -> hidden.add(" ").add(node.data)
                is TextNode -> {
                    val concealed = state.concealed
                    val text = if (pre) node.wholeText else node.text()
                    if (text.isBlank() && !pre) {
                        val shown = visible.text
                        if (!concealed && shown.isNotEmpty() && !shown.last().isWhitespace()) visible.add(" ")
                        return
                    }
                    if (concealed) hidden.add(" ").add(text) else visible.add(text)
                }
                is Element -> element(node, depth, state)
                // Text an element holds as it is: a mail program shows that of `xmp`, and of the
                // others (a frame's or a plug-in's stand-in) nothing.
                is DataNode ->
                    if ((node.parent() as? Element)?.normalName() == "xmp" && !state.concealed) {
                        visible.add("\n\n").add(node.wholeData).add("\n\n")
                    } else {
                        hidden.add(" ").add(node.wholeData)
                    }
                // A declaration, a document type: in the mail, and before no reader's eyes.
                else ->
                    hidden.add(" ").add(
                        node.outerHtml().let {
                            if (it.length >
                                MAX_STYLE
                            ) {
                                it.substring(0, MAX_STYLE)
                            } else {
                                it
                            }
                        },
                    )
            }
        }

        private fun element(
            element: Element,
            depth: Int,
            above: State,
        ) {
            val tag = element.normalName()
            if (tag in DROPPED) return
            if (depth > MAX_DEPTH) {
                // Deeper than a mail is built: its styles are not read any more, so it is no text chiro
                // can call seen, and the document says that the mail goes on.
                cut = true
                hidden.add(" ").add(element.text())
                return
            }
            val tracked = !sheet.empty
            if (tracked) path += seen(element, tag)
            val state = if (tag in UNSHOWN) above.copy(gone = true) else styled(element, tag, above)
            inside(element, tag, depth, state)
            if (tracked) path.removeAt(path.lastIndex)
        }

        private fun seen(
            element: Element,
            tag: String,
        ): Seen {
            // Without regard to case: so a mail program reads names in a mail that names no document type.
            val names = element.attr("class")
            val classes =
                if (names.isBlank()) {
                    emptySet()
                } else {
                    names
                        .lowercase()
                        .split(' ', '\t', '\n', '\r', '\u000C')
                        .filter { it.isNotEmpty() }
                        .take(MAX_CLASSES)
                        .toSet()
                }
            return Seen(tag, element.id().lowercase(), classes)
        }

        /** How text looks inside [element]: by the style sheets' rules for it, then by its own style. */
        private fun styled(
            element: Element,
            tag: String,
            above: State,
        ): State {
            val style = element.attr("style")
            // More style than a mail program is given for one element: not read, and nothing chiro calls seen.
            if (style.length > MAX_STYLE) return above.copy(gone = true)
            val rules = if (sheet.empty) emptyList() else sheet.rules(path)
            if (rules.isEmpty() && style.isBlank()) return above.under(element, tag, emptyMap())
            val styles = HashMap<String, Declared>()
            for (rule in rules) {
                for ((name, declared) in rule.styles) {
                    val had = styles[name]
                    if (had == null || !had.important || declared.important) styles[name] = declared
                }
            }
            declare(style, styles)
            return above.under(element, tag, styles)
        }

        private fun inside(
            element: Element,
            tag: String,
            depth: Int,
            state: State,
        ) {
            val out = if (state.concealed) hidden else visible
            when (tag) {
                "br" -> out.add("\n")
                "hr" -> out.add("\n\n")
                "img" -> {
                    // A picture is never loaded and never written as one: only what it says it shows.
                    val alt = oneLine(element.attr("alt").take(4 * MAX_ADDRESS)).take(MAX_ADDRESS)
                    if (alt.isNotEmpty()) {
                        out.add("(picture: ").add(alt).add(")")
                        // Who sees the picture does not read its description: it is checked as hidden text too.
                        if (out !== hidden) hidden.add(" ").add(alt)
                    }
                    return
                }
                "li" -> out.add("\n").add("  ".repeat((lists - 1).coerceAtLeast(0))).add("- ")
                "td", "th" -> out.add(" ")
            }
            val block = tag in BLOCKS
            if (block) out.add("\n\n")
            if (tag == "ul" || tag == "ol") lists++
            val wasPre = pre
            if (tag == "pre") pre = true
            val start = out.text.length
            for (child in element.childNodes()) node(child, depth + 1, state)
            pre = wasPre
            if (tag == "ul" || tag == "ol") lists--
            if (tag == "a") {
                // Cut before it is compared with the words: an address may be as long as the mail.
                val address = oneLine(element.attr("href").take(4 * MAX_ADDRESS)).take(MAX_ADDRESS)
                // Where it goes, in words beside what it says: never a link a reader's program dresses up.
                if (shown(address) && !says(out.text, start, address.substringAfter("mailto:"))) {
                    out.add(" (").add(address).add(")")
                }
                // No reader reads an address word by word: what it spells is checked as hidden text.
                if (address.isNotEmpty()) hidden.add(" ").add(address.replace("%20", " ").replace(BETWEEN_WORDS, " "))
            }
            if (tag == "tr") out.add("\n")
            if (block) out.add("\n\n")
        }

        /**
         * Whether the words of a link, [text] from [start] on, already say its [address]. Only
         * words about as long as an address can: a link around the whole mail does not, and
         * links may lie in each other, each around a megabyte. And only while the comparing has
         * cost less than [LINK_WORK]: past it every address is written out, which is never wrong.
         */
        private fun says(
            text: StringBuilder,
            start: Int,
            address: String,
        ): Boolean {
            val from = start.coerceAtMost(text.length)
            if (text.length - from > LINK_WORDS) return false
            linkWork -= (text.length - from).toLong() * address.length
            if (linkWork < 0) return false
            return text.substring(from).contains(address, ignoreCase = true)
        }
    }

    private val SPACES = Regex("""\s+""")
    private val BETWEEN_WORDS = Regex("""[-+_/=&?.:;,#%]+""")

    private fun oneLine(text: String): String = MailFiles.seen(text.replace(SPACES, " ")).trim()

    /** Addresses worth showing: where a link leads, not a script or a place inside the mail. */
    private fun shown(address: String): Boolean {
        val lower = address.lowercase()
        return lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("mailto:")
    }

    /** What chiro reads of a style, under the names it keeps them by. */
    private val READ =
        names(
            """
            display visibility opacity mso-hide content-visibility font font-size color -webkit-text-fill-color
            background background-color background-image text-indent left top margin margin-left margin-top
            height width max-height max-width overflow overflow-x overflow-y clip clip-path transform
            """,
        )
    private val OVERFLOW = listOf("overflow", "overflow-x", "overflow-y")
    private val ROOM = listOf("height", "width", "max-height", "max-width")

    /** Values every property takes. */
    private val ANYWHERE = setOf("inherit", "initial", "unset", "revert")
    private val DISPLAYS =
        names(
            """
            none block inline inline-block flex inline-flex grid inline-grid table inline-table table-row
            table-cell table-row-group table-header-group table-footer-group table-column table-column-group
            table-caption list-item flow-root contents run-in
            """,
        )
    private val VISIBILITIES = setOf("visible", "hidden", "collapse")
    private val OVERFLOWS = setOf("visible", "hidden", "clip", "scroll", "auto", "overlay")
    private val ROOMS = setOf("auto", "none", "max-content", "min-content", "fit-content")
    private val GROUND_WORDS =
        names(
            """
            none repeat no-repeat repeat-x repeat-y space round scroll fixed local center top bottom left right
            cover contain auto border-box padding-box content-box /
            """,
        ) + ANYWHERE
    private val SIZE_WORDS =
        mapOf(
            "xx-small" to 9.0,
            "x-small" to 10.0,
            "small" to 13.0,
            "medium" to 16.0,
            "large" to 18.0,
            "x-large" to 24.0,
            "xx-large" to 32.0,
            "xxx-large" to 48.0,
        )

    /** `<font size>`. */
    private val FONT_SIZES =
        mapOf("1" to 10.0, "2" to 13.0, "3" to 16.0, "4" to 18.0, "5" to 24.0, "6" to 32.0, "7" to 48.0)

    /**
     * The declarations of [css] (an element's style, or what stands in a rule's braces), added to
     * [into]. Of two values for one thing the later holds, except over one marked `!important`. A
     * value a mail program would not take is left out, so that the one before it holds, as it does
     * there. What sets several things at once (`font`, `background`, `margin`) is kept under the
     * names of the things it sets.
     */
    private fun declare(
        css: String,
        into: MutableMap<String, Declared>,
    ) {
        if (css.isBlank()) return
        for (piece in unescape(withoutComments(css)).lowercase().split(';')) {
            val colon = piece.indexOf(':')
            if (colon <= 0) continue
            val name = piece.substring(0, colon).trim()
            if (name !in READ) continue
            val whole = piece.substring(colon + 1)
            // By hand, not by a pattern: one that looks for blanks before a `!` is slow on a wall of blanks.
            val mark = whole.lastIndexOf('!')
            val important = mark >= 0 && whole.substring(mark + 1).trim() == "important"
            val value = (if (important) whole.substring(0, mark) else whole).trim().replace(SPACES, " ")
            if (value.isEmpty() || '!' in value) continue

            fun put(
                thing: String,
                said: String,
            ) {
                val had = into[thing]
                if (had == null || !had.important || important) into[thing] = Declared(said, important)
            }
            when (name) {
                "font" -> fontSize(value)?.let { put("font-size", it) }
                "background" ->
                    ground(value)?.let { (colour, picture) ->
                        put("background-color", colour)
                        put("background-image", picture)
                    }
                "margin" -> {
                    val sides = value.split(' ')
                    if (sides.size in 1..4 && sides.all { it == "auto" || it in ANYWHERE || measured(it) }) {
                        put("margin-top", sides[0])
                        put("margin-left", sides.getOrNull(3) ?: sides.getOrNull(1) ?: sides[0])
                    }
                }
                "background-image" ->
                    when {
                        value == "none" -> put(name, "none")
                        '(' in value -> put(name, "some")
                    }
                else -> if (value in ANYWHERE || valid(name, value)) put(name, value)
            }
        }
    }

    /** Whether a mail program takes [value] for [name]. */
    private fun valid(
        name: String,
        value: String,
    ): Boolean =
        when (name) {
            "display" -> value in DISPLAYS
            "visibility" -> value in VISIBILITIES
            "opacity" -> share(value) != null
            "content-visibility" -> value in VISIBILITIES || value == "auto"
            "font-size" -> sized(value)
            "color", "-webkit-text-fill-color", "background-color" -> value == "currentcolor" || paint(value) != null
            "text-indent", "left", "top", "margin-left", "margin-top" -> value == "auto" || measured(value)
            "height", "width", "max-height", "max-width" -> value in ROOMS || measured(value)
            "overflow", "overflow-x", "overflow-y" -> value.split(' ').all { it in OVERFLOWS }
            else -> true
        }

    private val LENGTH = Regex("""([+-]?(?:\d{1,7}(?:\.\d{1,7})?|\.\d{1,7}))([a-z%]{0,4})""")

    /**
     * The length [value] in pixels, where letters are [size] pixels high; a share (`%`) is one of
     * [whole]. Null for what is no length, or one chiro cannot work out.
     */
    private fun pixels(
        value: String,
        size: Double,
        whole: Double? = null,
    ): Double? {
        val read = LENGTH.matchEntire(value) ?: return null
        val number = read.groupValues[1].toDoubleOrNull() ?: return null
        return when (read.groupValues[2]) {
            "", "px" -> number
            "pt" -> number * 4 / 3
            "pc" -> number * 16
            "in" -> number * 96
            "cm" -> number * 96 / 2.54
            "mm" -> number * 9.6 / 2.54
            "q" -> number * 2.4 / 2.54
            "em" -> number * size
            "rem" -> number * ROOT_SIZE
            "ex", "ch" -> number * size / 2
            "vw", "vh", "vmin", "vmax" -> number * WINDOW / 100
            "%" -> if (whole != null) number * whole / 100 else 0.0.takeIf { number == 0.0 }
            else -> null
        }
    }

    /** Whether [value] is a length, or one that is worked out (`calc`), which chiro takes and cannot read. */
    private fun measured(value: String): Boolean = '(' in value || pixels(value, ROOT_SIZE, ROOT_SIZE) != null

    /** Whether [value] is a size for letters. */
    private fun sized(value: String): Boolean {
        if (value in SIZE_WORDS || value == "smaller" || value == "larger" || '(' in value) return true
        val read = LENGTH.matchEntire(value) ?: return false
        val number = read.groupValues[1].toDoubleOrNull() ?: return false
        if (number < 0 || pixels(value, ROOT_SIZE, ROOT_SIZE) == null) return false
        // A bare number is a size to some mail programs and nothing to others: taken only where it hides.
        return read.groupValues[2].isNotEmpty() || number < TINY
    }

    /** The size [value] gives letters inside an element whose own are [above] pixels; null to leave it. */
    private fun sizeOf(
        value: String,
        above: Double,
    ): Double? =
        SIZE_WORDS[value] ?: when (value) {
            "smaller" -> above / 1.2
            "larger" -> above * 1.2
            "initial", "revert" -> ROOT_SIZE
            else -> pixels(value, above, whole = above)?.takeIf { it >= 0 }
        }

    /** The size a `font` names, as a `font-size`; null when it names none a mail program takes. */
    private fun fontSize(font: String): String? {
        val words = font.replace(" /", "/").replace("/ ", "/").split(' ')
        for ((i, word) in words.withIndex()) {
            // A family has to follow the size.
            if (i == words.lastIndex) break
            val size = word.substringBefore('/')
            if (size in SIZE_WORDS || size == "smaller" || size == "larger") return size
            val read = LENGTH.matchEntire(size) ?: continue
            // A bare number is a weight (`400`), unless a line height follows it, or it is nothing.
            if (read.groupValues[2].isEmpty() && '/' !in word && read.groupValues[1].toDoubleOrNull() != 0.0) continue
            return size.takeIf { sized(it) }
        }
        return null
    }

    /**
     * The colour and the picture a `background` sets, as `background-color` and `background-image`;
     * null when a mail program would not take it.
     */
    private fun ground(value: String): Pair<String, String>? {
        var colour: String? = null
        var picture = false
        for (word in words(value)) {
            when {
                word == "currentcolor" || paint(word) != null -> colour = word
                '(' in word -> picture = true
                word in GROUND_WORDS || LENGTH.matches(word) -> {}
                else -> return null
            }
        }
        return (colour ?: "transparent") to (if (picture) "some" else "none")
    }

    /** [value] at its blanks and commas, but not inside brackets. */
    private fun words(value: String): List<String> {
        val out = ArrayList<String>()
        val word = StringBuilder()
        var depth = 0
        for (c in value) {
            if (depth == 0 && (c == ' ' || c == ',')) {
                if (word.isNotEmpty()) out += word.toString()
                word.clear()
                continue
            }
            if (c == '(') depth++
            if (c == ')' && depth > 0) depth--
            word.append(c)
        }
        if (word.isNotEmpty()) out += word.toString()
        return out
    }

    /** A share of the whole: `0.5`, `50%`. */
    private fun share(value: String): Double? =
        if (value.endsWith("%")) number(value.dropLast(1))?.let { it / 100 } else number(value)

    private val NUMBER = Regex("""[+-]?(?:\d{1,9}(?:\.\d{0,9})?|\.\d{1,9})""")

    private fun number(text: String): Double? = if (NUMBER.matches(text)) text.toDoubleOrNull() else null

    /** Whether [value] moves text at least [by] pixels out of the page, to the left or upwards. */
    private fun out(
        value: String?,
        size: Double,
        by: Double,
    ): Boolean {
        if (value == null) return false
        if (value.endsWith("%")) return (number(value.dropLast(1)) ?: return false) <= -100
        return (pixels(value, size) ?: return false) <= -by
    }

    /** Whether a width or a height of [value] leaves text no room. */
    private fun noRoom(
        value: String?,
        size: Double,
    ): Boolean = value?.let { pixels(it, size) }?.let { it <= 1.0 } == true

    /** Whether an indent of [value] pushes a line out of its box to the right. */
    private fun pushed(
        value: String?,
        size: Double,
    ): Boolean {
        if (value == null) return false
        if (value.endsWith("%")) return (number(value.dropLast(1)) ?: return false) >= 100
        return (pixels(value, size) ?: return false) >= FAR_OUT
    }

    private const val EDGE = """([^\s,)]{1,20})"""
    private val RECT = Regex("""rect\(\s*$EDGE[\s,]+$EDGE[\s,]+$EDGE[\s,]+$EDGE\s*\)""")

    /** Whether `clip: rect(top, right, bottom, left)` leaves nothing of an element. */
    private fun clipsAll(
        value: String,
        size: Double,
    ): Boolean {
        val edges =
            RECT
                .find(value)
                ?.groupValues
                ?.drop(1)
                ?.map { pixels(it, size) ?: return false } ?: return false
        return edges[2] <= edges[0] || edges[1] <= edges[3]
    }

    private val CLIP_PATH =
        Regex(
            """inset\(\s*(?:50|100)%|circle\(\s*0(?:px|%)?\s*(?:\)|at)|""" +
                """polygon\(\s*0(?:px|%)?\s+0(?:px|%)?\s*(?:,\s*0(?:px|%)?\s+0(?:px|%)?\s*){0,8}\)""",
        )
    private val SCALE = Regex("""scale(?:x|y|3d)?\(\s*(-?[0-9.]{1,12})""")
    private val SHIFT = Regex("""translate(?:x|y|3d)?\(\s*(-[0-9.]{1,12}[a-z%]{0,4})""")

    /** Whether `transform` shrinks an element to nothing, or moves it out of the page. */
    private fun shrunk(
        value: String,
        size: Double,
    ): Boolean =
        SCALE
            .find(value)
            ?.groupValues
            ?.get(1)
            ?.toDoubleOrNull()
            ?.let { abs(it) <= FAINT } == true ||
            SHIFT
                .find(value)
                ?.groupValues
                ?.get(1)
                ?.let { out(it, size, FAR_OUT) } == true

    private val PARTS = Regex("""[\s,/]+""")
    private val WORKED_OUT = Regex("""\b(?:var|calc|env|attr)\(""")

    /** Colour functions chiro takes and does not read. */
    private val UNREAD = setOf("color-mix", "light-dark", "device-cmyk", "contrast-color")
    private val RGB_SPACES = setOf("srgb", "srgb-linear", "display-p3", "a98-rgb", "rec2020")

    /**
     * The colour [value] names; [Paint.UNKNOWN] for one a mail program takes and chiro cannot work
     * out, null for what is no colour. [bare]: an HTML attribute's value, which may leave the `#`
     * out.
     */
    private fun paint(
        value: String,
        bare: Boolean = false,
    ): Paint? {
        NAMED[value]?.let { return it }
        if (value.startsWith("#")) return hex(value.substring(1))
        if (bare) return hex(value)
        val open = value.indexOf('(')
        if (open <= 0 || !value.endsWith(")")) return null
        val name = value.substring(0, open)
        if (WORKED_OUT.containsMatchIn(value)) return Paint.UNKNOWN.takeIf { name in COLOUR_FUNCTIONS || name == "var" }
        val parts =
            value
                .substring(open + 1, value.length - 1)
                .trim()
                .split(PARTS)
                .filter { it.isNotEmpty() }
        return when (name) {
            "rgb", "rgba" -> rgb(parts, 255.0)
            "hsl", "hsla" -> hsl(parts)
            "hwb" -> hwb(parts)
            "lab", "lch" -> grey(parts, 100.0, 8.0, polar = name == "lch")
            "oklab", "oklch" -> grey(parts, 1.0, 0.03, polar = name == "oklch")
            "color" -> if (parts.firstOrNull() in RGB_SPACES) rgb(parts.drop(1), 1.0) else Paint.UNKNOWN
            in UNREAD -> Paint.UNKNOWN
            else -> null
        }
    }

    private val COLOUR_FUNCTIONS =
        setOf("rgb", "rgba", "hsl", "hsla", "hwb", "lab", "lch", "oklab", "oklch", "color") + UNREAD

    private fun hex(digits: String): Paint? {
        if (digits.length !in HEX_LENGTHS || !digits.all { it in '0'..'9' || it in 'a'..'f' }) return null
        val full = if (digits.length <= 4) digits.map { "$it$it" }.joinToString("") else digits
        val channels = (0 until full.length / 2).map { full.substring(it * 2, it * 2 + 2).toInt(16) }
        return Paint(channels[0], channels[1], channels[2], channels.getOrNull(3)?.let { it / 255.0 } ?: 1.0)
    }

    private val HEX_LENGTHS = setOf(3, 4, 6, 8)

    /** A number that may be a share of [whole]. */
    private fun part(
        text: String,
        whole: Double,
    ): Double? = if (text.endsWith("%")) number(text.dropLast(1))?.let { it * whole / 100 } else number(text)

    private fun channel(share: Double): Int = (share * 255).roundToInt().coerceIn(0, 255)

    private fun alpha(text: String?): Double? = if (text == null) 1.0 else part(text, 1.0)?.coerceIn(0.0, 1.0)

    /** Red, green and blue, each up to [top], and how much of the colour there is. */
    private fun rgb(
        parts: List<String>,
        top: Double,
    ): Paint? {
        if (parts.size !in 3..4) return null
        val channels = parts.take(3).map { channel((part(it, top) ?: return null) / top) }
        return Paint(channels[0], channels[1], channels[2], alpha(parts.getOrNull(3)) ?: return null)
    }

    private fun angle(text: String): Double? {
        val degrees =
            when {
                text.endsWith("deg") -> number(text.dropLast(3))
                text.endsWith("grad") -> number(text.dropLast(4))?.let { it * 0.9 }
                text.endsWith("rad") -> number(text.dropLast(3))?.let { Math.toDegrees(it) }
                text.endsWith("turn") -> number(text.dropLast(4))?.let { it * 360 }
                else -> number(text)
            } ?: return null
        return ((degrees % 360) + 360) % 360
    }

    /** The shares of red, green and blue in a hue of [saturation] and [lightness]. */
    private fun shares(
        hue: Double,
        saturation: Double,
        lightness: Double,
    ): List<Double> {
        val spread = saturation * min(lightness, 1 - lightness)
        return listOf(0.0, 8.0, 4.0).map { n ->
            val k = (n + hue / 30) % 12
            lightness - spread * max(-1.0, minOf(k - 3, 9 - k, 1.0))
        }
    }

    private fun hsl(parts: List<String>): Paint? {
        if (parts.size !in 3..4) return null
        val hue = angle(parts[0]) ?: return null
        val saturation = (part(parts[1].removeSuffix("%"), 1.0) ?: return null).coerceIn(0.0, 100.0) / 100
        val lightness = (part(parts[2].removeSuffix("%"), 1.0) ?: return null).coerceIn(0.0, 100.0) / 100
        val (red, green, blue) = shares(hue, saturation, lightness).map { channel(it) }
        return Paint(red, green, blue, alpha(parts.getOrNull(3)) ?: return null)
    }

    private fun hwb(parts: List<String>): Paint? {
        if (parts.size !in 3..4) return null
        val hue = angle(parts[0]) ?: return null
        val white = (part(parts[1].removeSuffix("%"), 1.0) ?: return null).coerceIn(0.0, 100.0) / 100
        val black = (part(parts[2].removeSuffix("%"), 1.0) ?: return null).coerceIn(0.0, 100.0) / 100
        val (red, green, blue) =
            if (white + black >= 1) {
                List(3) { channel(white / (white + black)) }
            } else {
                shares(hue, 1.0, 0.5).map { channel(it * (1 - white - black) + white) }
            }
        return Paint(red, green, blue, alpha(parts.getOrNull(3)) ?: return null)
    }

    /**
     * A colour given by its lightness (up to [top]) and how far it is from grey, as the grey of that
     * lightness; [Paint.UNKNOWN] for one further from grey than [calm]. Enough to know white from
     * black, which is all that hides text.
     */
    private fun grey(
        parts: List<String>,
        top: Double,
        calm: Double,
        polar: Boolean,
    ): Paint? {
        if (parts.size !in 3..4) return null
        val lightness = ((part(parts[0], top) ?: return null) / top).coerceIn(0.0, 1.0)
        val first = part(parts[1], calm * 12) ?: return null
        val second = if (polar) 0.0.takeIf { angle(parts[2]) != null } else part(parts[2], calm * 12)
        if (abs(first) > calm || abs(second ?: return null) > calm) return Paint.UNKNOWN
        val light =
            if (top == 1.0) {
                lightness.pow(3)
            } else if (lightness > 0.08) {
                ((lightness * 100 + 16) / 116).pow(3)
            } else {
                lightness * 100 / 903.3
            }
        val shown = if (light <= 0.0031308) 12.92 * light else 1.055 * light.pow(1 / 2.4) - 0.055
        return Paint(channel(shown), channel(shown), channel(shown), alpha(parts.getOrNull(3)) ?: return null)
    }

    /** The colours with names, and the colours a reader's own system gives a page and its text. */
    private val NAMED: Map<String, Paint> =
        (
            """
            aliceblue f0f8ff antiquewhite faebd7 aqua 00ffff aquamarine 7fffd4 azure f0ffff beige f5f5dc
            bisque ffe4c4 black 000000 blanchedalmond ffebcd blue 0000ff blueviolet 8a2be2 brown a52a2a
            burlywood deb887 cadetblue 5f9ea0 chartreuse 7fff00 chocolate d2691e coral ff7f50
            cornflowerblue 6495ed cornsilk fff8dc crimson dc143c cyan 00ffff darkblue 00008b
            darkcyan 008b8b darkgoldenrod b8860b darkgray a9a9a9 darkgreen 006400 darkgrey a9a9a9
            darkkhaki bdb76b darkmagenta 8b008b darkolivegreen 556b2f darkorange ff8c00 darkorchid 9932cc
            darkred 8b0000 darksalmon e9967a darkseagreen 8fbc8f darkslateblue 483d8b darkslategray 2f4f4f
            darkslategrey 2f4f4f darkturquoise 00ced1 darkviolet 9400d3 deeppink ff1493 deepskyblue 00bfff
            dimgray 696969 dimgrey 696969 dodgerblue 1e90ff firebrick b22222 floralwhite fffaf0
            forestgreen 228b22 fuchsia ff00ff gainsboro dcdcdc ghostwhite f8f8ff gold ffd700
            goldenrod daa520 gray 808080 green 008000 greenyellow adff2f grey 808080 honeydew f0fff0
            hotpink ff69b4 indianred cd5c5c indigo 4b0082 ivory fffff0 khaki f0e68c lavender e6e6fa
            lavenderblush fff0f5 lawngreen 7cfc00 lemonchiffon fffacd lightblue add8e6 lightcoral f08080
            lightcyan e0ffff lightgoldenrodyellow fafad2 lightgray d3d3d3 lightgreen 90ee90
            lightgrey d3d3d3 lightpink ffb6c1 lightsalmon ffa07a lightseagreen 20b2aa lightskyblue 87cefa
            lightslategray 778899 lightslategrey 778899 lightsteelblue b0c4de lightyellow ffffe0
            lime 00ff00 limegreen 32cd32 linen faf0e6 magenta ff00ff maroon 800000
            mediumaquamarine 66cdaa mediumblue 0000cd mediumorchid ba55d3 mediumpurple 9370db
            mediumseagreen 3cb371 mediumslateblue 7b68ee mediumspringgreen 00fa9a mediumturquoise 48d1cc
            mediumvioletred c71585 midnightblue 191970 mintcream f5fffa mistyrose ffe4e1 moccasin ffe4b5
            navajowhite ffdead navy 000080 oldlace fdf5e6 olive 808000 olivedrab 6b8e23 orange ffa500
            orangered ff4500 orchid da70d6 palegoldenrod eee8aa palegreen 98fb98 paleturquoise afeeee
            palevioletred db7093 papayawhip ffefd5 peachpuff ffdab9 peru cd853f pink ffc0cb plum dda0dd
            powderblue b0e0e6 purple 800080 rebeccapurple 663399 red ff0000 rosybrown bc8f8f
            royalblue 4169e1 saddlebrown 8b4513 salmon fa8072 sandybrown f4a460 seagreen 2e8b57
            seashell fff5ee sienna a0522d silver c0c0c0 skyblue 87ceeb slateblue 6a5acd slategray 708090
            slategrey 708090 snow fffafa springgreen 00ff7f steelblue 4682b4 tan d2b48c teal 008080
            thistle d8bfd8 tomato ff6347 turquoise 40e0d0 violet ee82ee wheat f5deb3 white ffffff
            whitesmoke f5f5f5 yellow ffff00 yellowgreen 9acd32
            canvas ffffff window ffffff field ffffff highlighttext ffffff buttonface efefef
            canvastext 000000 windowtext 000000 fieldtext 000000 buttontext 000000 graytext 808080
            linktext 0000ee visitedtext 551a8b
            """
        ).trim()
            .split(SPACES)
            .chunked(2)
            .associate { (name, digits) -> name to hex(digits)!! } + ("transparent" to Paint.NONE)

    /** Whether a `media` (of a `<style>`, or of an `@media` rule) holds for every screen, with no condition. */
    private fun everyScreen(media: String): Boolean = media.isBlank() || EVERY_SCREEN.matches(media.trim().lowercase())

    private val EVERY_SCREEN = Regex("""(?:only\s+)?(?:all|screen)""")

    /** Whether the `@` rule whose words stand in [css] from [from] to [to] is an `@media` for every screen. */
    private fun forEveryScreen(
        css: String,
        from: Int,
        to: Int,
    ): Boolean = css.startsWith("@media", from, ignoreCase = true) && everyScreen(css.substring(from + 6, to))

    /** [css] with its escapes read: `\6e` is `n`, and `\n` is `n` too. */
    private fun unescape(css: String): String {
        if ('\\' !in css) return css
        val out = StringBuilder(css.length)
        var i = 0
        while (i < css.length) {
            val c = css[i]
            if (c != '\\' || i == css.lastIndex) {
                out.append(c)
                i++
                continue
            }
            var end = i + 1
            while (end < css.length && end - i <= 6 && Character.digit(css[end], 16) >= 0) end++
            if (end == i + 1) {
                out.append(css[end])
                i = end + 1
                continue
            }
            val point = css.substring(i + 1, end).toInt(16)
            if (point != 0 && Character.isValidCodePoint(point)) out.appendCodePoint(point) else out.append('�')
            // One blank ends an escape and is no blank of the text.
            i = if (end < css.length && css[end].isWhitespace()) end + 1 else end
        }
        return out.toString()
    }

    /** [css] without its comments; one that never ends takes the rest with it. */
    private fun withoutComments(css: String): String {
        if ("/*" !in css) return css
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

    /**
     * [css] without its `@` rules and all that stands in their braces. The rules of an `@media`
     * block for every screen stay, without the block around them.
     */
    private fun withoutAtRules(css: String): String {
        if ('@' !in css) return css
        val out = StringBuilder(css.length)
        var i = 0
        var kept = 0
        var inRule = false
        while (i < css.length) {
            val c = css[i]
            when {
                c == '@' && !inRule -> {
                    // To where the rule's words end: its `;`, or the brace that opens its block.
                    var end = i
                    while (end < css.length && css[end] != ';' && css[end] != '{' && css[end] != '}') end++
                    if (end >= css.length || css[end] != '{') {
                        i = if (end < css.length && css[end] == ';') end + 1 else end
                    } else if (forEveryScreen(css, i, end)) {
                        kept++
                        i = end + 1
                    } else {
                        // To the brace that closes the block.
                        var depth = 0
                        var at = end
                        while (at < css.length) {
                            val d = css[at++]
                            if (d == '{') depth++
                            if (d == '}' && --depth <= 0) break
                        }
                        i = at
                    }
                }
                c == '{' -> {
                    inRule = true
                    out.append(c)
                    i++
                }
                c == '}' -> {
                    if (inRule) {
                        out.append(c)
                    } else if (kept > 0) {
                        kept--
                    }
                    inRule = false
                    i++
                }
                else -> {
                    out.append(c)
                    i++
                }
            }
        }
        return out.toString()
    }

    private fun tidy(text: String): String = MailText.lines(text)
}
