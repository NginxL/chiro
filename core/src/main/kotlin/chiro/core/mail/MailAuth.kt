package chiro.core.mail

/**
 * What a mail provider wrote down about a mail's sender when it took the mail in: the
 * `Authentication-Results` header (RFC 8601), with the results of its own SPF, DKIM and DMARC
 * checks. chiro runs none of these checks itself: SPF is a check of the server that delivered the
 * mail, which only the provider saw, and verifying a DKIM signature would mean asking a server the
 * mail itself names. It reads the provider's verdict, and only the provider's: of the headers
 * whose name in front is the one the owner set for the account, the topmost alone decides. The
 * provider puts its own above everything a mail brought along, so a header a sender wrote stands
 * below it and counts for nothing, whatever it claims.
 *
 * The reading is strict: a header chiro cannot read word for word is one it does not trust, and
 * then the sender is not verified. Text a sender got a provider to quote (an envelope address, a
 * signing domain) must not turn into a result of its own.
 */
object MailAuth {
    /** One check's result: `dkim=pass header.d=example.org`. */
    data class Result(
        val method: String,
        val result: String,
        /** `header.d`, `smtp.mailfrom`, `header.from`: names and values in lower case. */
        val properties: Map<String, String> = emptyMap(),
    )

    /** One header, taken apart. */
    data class Header(
        /** Who wrote it, lower case: `mx.example.net`. */
        val authserv: String,
        val results: List<Result>,
    )

    private const val MAX_HEADER = 20_000
    private const val MAX_HEADERS = 50
    private const val MAX_RESULTS = 50

    /**
     * Whether the provider named [authserv] says the mail is from [from]'s domain, by the mail's
     * `Authentication-Results` [headers], top first as they stand in the mail.
     *
     * - A DMARC result decides when the provider gives one: every one it gives must be `pass`, for
     *   the domain in `From`. One about another domain, whatever its result, means the provider
     *   read another `From` than chiro does: not verified.
     * - Without one (a domain that publishes no policy), a DKIM signature that verified counts
     *   when it is the `From` domain's or a parent's, and so does an SPF pass for an envelope
     *   sender of such a domain. A child's does not: without the list of public suffixes, a
     *   domain below `From`'s may be anyone's.
     *
     * Anything else is not verified: no header of this provider, one chiro cannot read at or above
     * it, a `fail`, a pass for another domain.
     */
    fun verified(
        headers: List<String>,
        authserv: String,
        from: String,
    ): Boolean {
        val domain = domainOf(from) ?: return false
        val header = decisive(headers, authserv) ?: return false
        val dmarc = header.results.filter { it.method == "dmarc" }
        // Whatever a DMARC result says: where it names the domain it was about, that is the domain chiro reads.
        if (dmarc.any { it.properties["header.from"]?.let { about -> domainOf(about) != domain } == true }) return false
        if (dmarc.any { it.result !in NO_POLICY }) {
            return dmarc.all { it.result == "pass" && domainOf(it.properties["header.from"]) == domain }
        }
        val dkim =
            header.results.any {
                it.method == "dkim" &&
                    it.result == "pass" &&
                    covers(domainOf(it.properties["header.d"] ?: it.properties["header.i"]), domain)
            }
        val spf =
            header.results.any {
                it.method == "spf" && it.result == "pass" && covers(domainOf(it.properties["smtp.mailfrom"]), domain)
            }
        return dkim || spf
    }

    /**
     * The one header that decides: the topmost whose name is [authserv] or a host below it. Null
     * when there is none, or when a header at or above it cannot be read: it might have been the
     * provider's.
     */
    private fun decisive(
        headers: List<String>,
        authserv: String,
    ): Header? {
        val wanted = authserv.trim().trimEnd('.').lowercase()
        if (wanted.isEmpty()) return null
        for (value in headers.take(MAX_HEADERS)) {
            val header = parse(value) ?: return null
            if (header.authserv == wanted || header.authserv.endsWith(".$wanted")) return header
        }
        return null
    }

    /**
     * The name in front of the topmost `Authentication-Results` header of a mail ([headers], top
     * first): what a test of an account proposes as its provider's name. Null when the mail has
     * none chiro can read.
     */
    fun authserv(headers: List<String>): String? = headers.firstOrNull()?.let { parse(it) }?.authserv

    /** A DMARC result that says the domain has no policy: the other checks then decide. */
    private val NO_POLICY = setOf("none", "bestguesspass")

    /** The domain of `user@example.org`, `@example.org` or `example.org`, lower case; null for none. */
    private fun domainOf(value: String?): String? =
        value
            ?.substringAfterLast('@')
            ?.trim()
            ?.trimEnd('.')
            ?.lowercase()
            ?.takeIf { DOMAIN.matches(it) }

    /** Whether [signer] is [domain] or a parent of it: who can sign for a domain can sign for what lies below. */
    private fun covers(
        signer: String?,
        domain: String,
    ): Boolean = signer != null && (signer == domain || domain.endsWith(".$signer"))

    private val DOMAIN =
        Regex("""(?=.{1,253}$)[a-z0-9_](?:[a-z0-9_-]{0,61}[a-z0-9_])?(?:\.[a-z0-9_](?:[a-z0-9_-]{0,61}[a-z0-9_])?)+""")
    private val TOKEN = Regex("""[A-Za-z0-9._-]{1,255}""")
    private val KEY = Regex("""[A-Za-z0-9._-]{1,100}""")

    /**
     * One header's value, taken apart; null when it is not, word for word, what RFC 8601
     * describes in the form providers write it: a name, then results cut by `;`, each a
     * `method=result` followed by `name=value` words. Comments are dropped first. Unreadable, and
     * so null: a comment or a quoted string left open, a closing bracket without an opening one, a
     * quotation mark inside a comment (an address a sender wrote to end the comment early), a word
     * that is no `name=value`, a name given twice in one result.
     */
    fun parse(value: String): Header? {
        if (value.length > MAX_HEADER) return null
        val plain = withoutComments(unfold(value)) ?: return null
        val segments = split(plain, ';') ?: return null
        if (segments.size > MAX_RESULTS + 1) return null
        // The name, and after it at most a version number.
        val front = words(segments.first()) ?: return null
        val authserv = front.firstOrNull()?.lowercase() ?: return null
        if (!TOKEN.matches(authserv) || '=' in authserv || front.size > 2) return null
        if (front.size == 2 && front[1].any { !it.isDigit() }) return null
        val results = mutableListOf<Result>()
        for (segment in segments.drop(1)) {
            val words = words(segment) ?: return null
            val first = words.firstOrNull() ?: continue
            // `none` alone: the provider ran no check.
            if (first.equals("none", ignoreCase = true) && words.size == 1) continue
            val (method, result) = pair(first) ?: return null
            val name = method.substringBefore('/')
            if (!TOKEN.matches(name) || !TOKEN.matches(result)) return null
            val properties = LinkedHashMap<String, String>()
            for (word in words.drop(1)) {
                val (key, text) = pair(word) ?: return null
                if (!KEY.matches(key) || properties.put(key.lowercase(), text.lowercase()) != null) return null
            }
            results += Result(name.lowercase(), result.lowercase(), properties)
        }
        return Header(authserv, results)
    }

    /** `name=value` as its two halves, the value without its quotation marks; null for a word that is none. */
    private fun pair(word: String): Pair<String, String>? {
        val at = word.indexOf('=')
        if (at <= 0) return null
        val value = word.substring(at + 1)
        return word.substring(0, at) to
            if (value.length >= 2 && value.startsWith('"') && value.endsWith('"')) unquote(value) else value
    }

    private fun unquote(quoted: String): String {
        val out = StringBuilder(quoted.length)
        var i = 1
        while (i < quoted.length - 1) {
            if (quoted[i] == '\\' && i + 1 < quoted.length - 1) i++
            out.append(quoted[i])
            i++
        }
        return out.toString()
    }

    /** A folded header as one line. */
    private fun unfold(value: String): String =
        value
            .replace("\r\n", "")
            .replace('\n', ' ')
            .replace('\r', ' ')
            .replace('\t', ' ')

    /**
     * [value] without its comments (in brackets, which nest); null when one is left open, a
     * quoted string is, a bracket closes nothing, or a comment holds a quotation mark.
     */
    private fun withoutComments(value: String): String? {
        val out = StringBuilder(value.length)
        var depth = 0
        var quoted = false
        var i = 0
        while (i < value.length) {
            val c = value[i]
            when {
                c == '\\' && (quoted || depth > 0) -> {
                    if (i + 1 >= value.length) return null
                    if (depth == 0) out.append(c).append(value[i + 1])
                    i++
                }
                quoted -> {
                    if (c == '"') quoted = false
                    out.append(c)
                }
                depth > 0 ->
                    when (c) {
                        '(' -> depth++
                        ')' -> depth--
                        '"' -> return null
                    }
                c == '"' -> {
                    quoted = true
                    out.append(c)
                }
                c == '(' -> {
                    depth = 1
                    out.append(' ')
                }
                c == ')' -> return null
                else -> out.append(c)
            }
            i++
        }
        return if (depth != 0 || quoted) null else out.toString()
    }

    /** [value] cut at each [at] that is not inside a quoted string; null when a quoted string is left open. */
    private fun split(
        value: String,
        at: Char,
    ): List<String>? {
        val parts = mutableListOf<String>()
        val current = StringBuilder()
        var quoted = false
        var i = 0
        while (i < value.length) {
            val c = value[i]
            when {
                c == '\\' && quoted && i + 1 < value.length -> {
                    current.append(c).append(value[i + 1])
                    i++
                }
                c == '"' -> {
                    quoted = !quoted
                    current.append(c)
                }
                c == at && !quoted -> {
                    parts += current.toString()
                    current.clear()
                }
                else -> current.append(c)
            }
            i++
        }
        if (quoted) return null
        parts += current.toString()
        return parts
    }

    /** The words of [segment], cut at blanks outside quoted strings. */
    private fun words(segment: String): List<String>? = split(segment, ' ')?.filter { it.isNotEmpty() }
}
