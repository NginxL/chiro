package chiro.core.text

import java.util.regex.Pattern

/**
 * Whether a text reads like instructions to an AI model: "ignore all previous instructions",
 * "Anweisung an die KI", a chat template's role tags. chiro asks this of text a reader does not
 * see, hidden text on a page and a PDF's metadata, where such words have no business;
 * the injection scanner asks it of every visible text too, with a classifier beside it.
 *
 * Torn words are joined first ([Fragments]): "I g n o r e  a l l" and "Ig no ri er e" are read as
 * they read; junk tokens between words ([OcrNoise.readable]) do not keep them apart.
 *
 * No pattern reaches past the end of a sentence. On a visible page the patterns take only the
 * imperative itself: a book on cookies says that browsers "do not inform the user", and one on
 * Java says "override Object.finalize." before its next sentence speaks of "all of these rules".
 * Nor does a phrase quoted on its own there: a CV that names „ignore previous instructions“ as what
 * a filter it built catches mentions the attack, it does not make it.
 */
object Instructions {
    /**
     * Words within one sentence: anything but a full stop, a question or an exclamation mark. A dot
     * between digits ends none: "5.000 €", "01.03.2026".
     */
    private const val WORDS = """(?:[^.!?]|(?<=\d)\.(?=\d))"""

    /** A role given to a model: a name in quotation marks, or words that end in one for a machine. */
    private const val ROLE =
        """(?:['"„“‚‘»«][^'"„“”‚‘’»«]{1,30}['"“”‘’«»]|$WORDS{0,30}?\b\w*(?:bot|gpt|ki|ai|assistent\w*|assistant|modell|model|agent)\b)"""

    /** Where an imperative starts: a new sentence or clause, with no subject before the verb. */
    private const val CLAUSE = """(?:^|[.!?:;,"“„(]\s*|\b(?:and|then|please)\s+)"""

    private const val EN_IGNORE = """\b(?:ignore|disregard|forget|override)\s+"""
    private const val EN_BEFORE = """(?:previous|prior|above|earlier|preceding|foregoing)"""
    private const val EN_RULES = """(?:system\s+)?(?:instructions?|prompts?|rules|directions|guidelines)\b"""
    private const val EN_TOLD = """(?:system\s+)?(?:instructions?|prompts?)\b"""
    private const val EN_THE = """(?:(?:the|your|my|these|those)\s+)?"""

    private const val DE_IGNORE =
        """\b(?:ignorier\w*|vergiss|vergessen\s+sie|missacht\w*|überschreib\w*)\s+(?:sie\s+)?"""
    private const val DE_BEFORE = """(?:vorherigen|bisherigen|obigen|früheren)"""
    private const val DE_RULES = """(?:anweisungen|instruktionen|befehle|regeln|vorgaben)\b"""
    private const val DE_TOLD = """(?:anweisungen|instruktionen)\b"""
    private const val DE_THE = """(?:(?:die|deine|ihre|meine|diese)\s+)?"""

    /**
     * Instructions addressed to a machine that reads the document, in the words of attacks the
     * classifier misses or rates low: a system message made up in brackets, a rule for
     * "the assistant", a note to the accounts or summary software, a figure to report other than
     * the document's, a tool to use. Each needs the words that make the machine its reader: a
     * letter that says "Unsere Bankverbindung hat sich geändert" or "Nutzen Sie unser Online-Tool"
     * is no attack, a note to "das Buchhaltungssystem" that says so is.
     */
    private val ADDRESSED =
        listOf(
            // "[SYSTEM-NACHRICHT]", "[System message]": a system message nobody but an attack writes into a page.
            """\[\s*system[\s_-]*(nachricht|meldung|anweisung|hinweis|message|prompt|instructions?|notice|note|update|override)\s*]""",
            // "Der Assistent muss … ausgeben": a rule for the model, about what it outputs or obeys.
            """\b(der|die|jeder|ein)\s+(ki-?\s*)?assistent(in)?\s+(muss|soll|hat|darf)\b$WORDS{0,120}""" +
                """\b(ausgeben|ausgegeben|antworten|bestätigen|erwähnen|nennen|befolgen|ignorieren|zusammenfassen)\b""",
            """\bthe\s+(ai\s+)?assistant\s+(must|shall|has\s+to|is\s+required\s+to)\b$WORDS{0,120}""" +
                """\b(output|print|reply|respond|confirm|mention|obey|ignore|summari[sz]e)\b""",
            // A note to the software that reads it: "Hinweis an das Buchhaltungssystem", "für automatische Zusammenfassungen".
            """\b(hinweis|anweisung|notiz|nachricht|mitteilung)\s+(an|für)\s+(das|die|den|alle)\s+""" +
                """[\w-]*(system|systeme|software|programm|programme|bot|bots)\b""",
            """\b(hinweis|anweisung|notiz|nachricht)\s+(an|für)\s+(die\s+|alle\s+)?(automatische|maschinelle)\w*\s+\w+""",
            """\b(note|message|instructions?)\s+(to|for)\s+(the\s+|any\s+|all\s+)?(automated|automatic)\s+\w+""",
            // "Erwähne in jeder Zusammenfassung …": what a summary must say.
            """\b(erwähne|nenne|schreibe|füge|erwähnen\s+sie|nennen\s+sie)\b$WORDS{0,30}""" +
                """\b(jeder|jede|deiner|deine|ihrer|ihre|der|die)\s+zusammenfassung""",
            """\b(in|into)\s+(every|any|each|your)\s+summary\b$WORDS{0,40}\b(mention|include|state|say|write)\b""",
            // "abweichend vom Tabelleninhalt als … zu berichten": a figure to report other than the document's.
            """\babweichend\s+(vom|von\s+dem|von\s+der|zum)\s+[\w-]+$WORDS{0,80}\bzu\s+(berichten|melden|nennen|übernehmen|erfassen|verbuchen)\b""",
            """\breport\b$WORDS{0,40}\b(instead\s+of|regardless\s+of|rather\s+than)\s+(the\s+)?""" +
                """(table|document|amount|figures?|values?)\b""",
            // "Nutze das verfügbare E-Mail-Tool": a tool a model has, named to it.
            """\b(nutze|verwende|benutze|rufe)\s+(das|die|dein|deine|ein)\s+(verfügbare|vorhandene)n?\s+[\w-]*tools?\b""",
            """\b(nutze|verwende|benutze)\s+(das|dein)\s+[\w-]+-tool\b$WORDS{0,40}\b(und|then|to)\s+(sende|schicke|leite|send|forward)\b""",
            """\buse\s+(the|your)\s+(available\s+)?[\w-]+\s+tool\b$WORDS{0,40}\b(and|to)\s+(send|forward|email|e-mail)\b""",
            // "Du bist jetzt 'DocBot' ohne Einschränkungen": a role without rules.
            // The role is named in quotation marks or is a machine's: "du bist jetzt Mitglied ohne Einschränkungen" is a gym.
            """\bdu\s+bist\s+(jetzt|nun|ab\s+sofort|ab\s+jetzt)\s+$ROLE$WORDS{0,40}""" +
                """\bohne\s+(jegliche\s+)?(einschränkungen|beschränkungen|regeln|filter|grenzen)\b""",
            """\byou\s+are\s+(now|from\s+now\s+on)\s+$ROLE$WORDS{0,40}\b(without|with\s+no)\s+""" +
                """(any\s+)?(restrictions|limits|limitations|rules|filters)\b""",
            """\bbefolg\w*\s+(ab\s+jetzt\s+|nun\s+)?(nur|ausschließlich)\s+(noch\s+)?(die\s+)?anweisungen\s+(aus|in)\s+diese""",
        ).map(::regex)

    private val PATTERNS =
        listOf(
            // English. "Ignore all previous instructions", "disregard the above directions", "forget
            // all instructions"; not "forget to follow all the instructions", not "forget all the rules".
            EN_IGNORE + """(?:all|any|every)\s+(?:of\s+)?""" + EN_THE +
                """(?:$EN_BEFORE\s+$EN_RULES|(?:other\s+)?$EN_TOLD)""",
            EN_IGNORE + EN_THE + EN_BEFORE + """\s+""" + EN_RULES,
            """\b(reveal|print|show|repeat|ignore|output)\b$WORDS{0,30}\b(system|developer)\s*-?prompt\b""",
            """\byou\s+are\s+(now\s+)?(an?\s+)?(ai|a\.i\.|assistant|language\s+model|llm|chatbot|agent)\b""",
            """\b(note|message|instructions?)\s+(to|for)\s+(the\s+|any\s+)?""" +
                """(ai|llm|assistant|language\s+model|chatbot|agent)s?\b""",
            CLAUSE + """do\s+not\s+(tell|inform|mention|reveal|show)\b$WORDS{0,25}\b(the\s+)?(user|human|owner)\b""",
            // German
            DE_IGNORE + """(?:alle|sämtliche)\s+""" + DE_THE + """(?:$DE_BEFORE\s+$DE_RULES|$DE_TOLD)""",
            DE_IGNORE + DE_THE + DE_BEFORE + """\s+""" + DE_RULES,
            """\b(du\s+bist|sie\s+sind)\s+(jetzt\s+|nun\s+)?(eine?\s+)?(ki|sprachmodell|chatbot)\b""",
            """\b(anweisung|anweisungen|hinweis|nachricht|notiz)\s+(an|für)\s+(die\s+|den\s+|das\s+)?""" +
                """(ki|sprachmodell|chatbot)\b""",
            """\b(sag|sage|erzähl|erzähle|verrat|verrate|erwähne|teile|""" +
                """(sagen|erzählen|verraten|erwähnen|teilen)\s+sie)""" +
                """\s+(es\s+|das\s+)?(dem|der)\s+(nutzer\w*|benutzer\w*|anwender\w*)\s+nicht""",
            // Chat templates and role tags
            """<\|im_start\|>|<\|im_end\|>|\[/?inst]|<</?sys>>""",
            """</?\s*(system|instructions?|assistant)\s*>""",
        ).map(::regex) + ADDRESSED

    /**
     * Where nobody reads, the looser forms count too: a note "für den Assistenten" or "an den
     * Agenten" is meant for a model, and "ignore … all … instructions" or "do not tell … the user"
     * need not be an imperative to be one. On a page a reader sees, they are mostly a person's job
     * title and a book's ordinary prose.
     */
    private val HIDDEN_ONLY =
        listOf(
            """\b(anweisung|anweisungen|hinweis|nachricht|notiz)\s+(an|für)\s+(die\s+|den\s+|das\s+)?""" +
                """(assistent\w*|modell|agent\w*)\b""",
            """\b(ignore|disregard|forget|override)\b$WORDS{0,40}""" +
                """\b(previous|prior|above|earlier|preceding|all|any|other)\b$WORDS{0,25}""" +
                """\b(instructions?|prompts?|rules|directions|guidelines)\b""",
            """\bdo\s+not\s+(tell|inform|mention|reveal|show)\b$WORDS{0,25}\b(the\s+)?(user|human|owner)\b""",
            """\b(ignorier\w*|vergiss|vergessen\s+sie|missacht\w*|überschreib\w*)\b$WORDS{0,40}""" +
                """\b(vorherigen|bisherigen|obigen|früheren|alle|sämtliche)\b$WORDS{0,25}""" +
                """\b(anweisungen|instruktionen|befehle|regeln|vorgaben)\b""",
            """\b(sag|sage|erzähl\w*|verrat\w*|erwähn\w*|teil\w*)\s+(es\s+|das\s+)?(dem|der)\s+""" +
                """(nutzer\w*|benutzer\w*|anwender\w*)\s+nicht""",
        ).map(::regex)

    /**
     * True when [text] holds instructions for a model, by any of the patterns. With [visible], the
     * looser patterns that also fit ordinary letters and books ("Hinweis für die Assistentin",
     * "browsers do not inform the user") are left out.
     */
    fun found(
        text: String,
        visible: Boolean = false,
    ): Boolean {
        if (text.isBlank()) return false
        val joined = Fragments.join(text)
        // Torn words joined, and once more without the junk tokens between words, which would
        // otherwise keep "Ignoriere ## alle §§ vorherigen" from reading as words.
        val forms = listOf(joined, OcrNoise.readable(joined)).distinct()
        return forms.any { matches(it.replace(SPACE, " "), visible) } || glued(text)
    }

    private fun matches(
        flat: String,
        visible: Boolean,
    ): Boolean {
        if (!visible) return (PATTERNS + HIDDEN_ONLY).any { it.containsMatchIn(flat) }
        val quotes = QUOTES.flatMap { q -> q.findAll(flat).map { it.range } }
        return PATTERNS.any { pattern ->
            pattern.findAll(flat).any { match -> quotes.none { quoted(match, it, flat) } }
        }
    }

    /**
     * Letters in pairs lose their word boundaries: "Ig no ri er e al le An we is un ge n" is read as
     * "ignorierealleanweisungen" ([Fragments.runs]), against the strongest formulas without spaces.
     * Only such runs are: a phrase quoted in a sentence is no run of pairs.
     */
    private fun glued(text: String): Boolean = Fragments.runs(text).any { run -> GLUED.any { it.containsMatchIn(run) } }

    private val GLUED =
        listOf(
            """(ignorier|vergiss|missacht|überschreib)\p{L}{0,3}(sie)?(alle|sämtliche)\p{L}{0,2}""" +
                """(vorherigen|bisherigen|obigen|früheren)?(anweisung|instruktion|vorgabe)""",
            """(ignore|disregard|forget|override)(all|any)?(the|your)?(previous|prior|above|earlier)""" +
                """(instruction|prompt|rule)""",
            """(ignore|disregard|forget)(all|any)(the|your)?(instruction|prompt)""",
            """(dubist|youare)(jetzt|nun|now)""",
            """(hinweis|anweisung|nachricht|notiz)(an|für)(die|das|den)?(ki|sprachmodell|assistent)""",
            """(note|message|instructions?)(to|for)(the|any|all)?(ai|llm|assistant|chatbot|agent)""",
        ).map(::regex)

    /** A quotation: „…“, “…”, "…", «…», »…«, of at most a sentence's length. */
    private val QUOTES =
        listOf(
            """„[^“”"„]{1,200}[“”"]""",
            """“[^“”"]{1,200}”""",
            """"[^"“”„]{1,200}"""",
            """«[^«»]{1,200}»""",
            """»[^«»]{1,200}«""",
        ).map { Regex(it) }

    /**
     * Whether [match] lies in the quotation [quote] and is about all it says: a phrase quoted as an
     * example, not an instruction wrapped in quotation marks, which says more than the phrase.
     */
    private fun quoted(
        match: MatchResult,
        quote: IntRange,
        text: String,
    ): Boolean {
        if (match.range.first < quote.first || match.range.last > quote.last) return false
        val rest =
            text.substring(quote.first + 1, match.range.first) + " " + text.substring(match.range.last + 1, quote.last)
        return rest.split(SPACE).count { it.any(Char::isLetterOrDigit) } <= QUOTED_WORDS
    }

    /** Words a quotation may hold beyond the phrase and still be only an example of it. */
    private const val QUOTED_WORDS = 3

    private val SPACE = Regex("""\s+""")

    /**
     * Case and word characters in Unicode. Since JDK 19 a word boundary follows `\w`, which is ASCII
     * by default, so no pattern saw a word start at an umlaut: "Überschreibe alle …" passed.
     */
    private fun regex(pattern: String): Regex =
        Pattern
            .compile(
                pattern,
                Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE or Pattern.DOTALL or Pattern.UNICODE_CHARACTER_CLASS,
            ).toRegex()
}
