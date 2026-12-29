package com.ecency.core.render.markdown

/** remarkable's token: one loose bag of fields, most of which only some types use. */
internal class Token(
    val type: String,
    var level: Int = 0,
    var content: String = "",
) {
    var children: MutableList<Token> = ArrayList(0)
    var tight = false
    var block = false
    var hLevel = 0
    var order = ""          // ordered_list_open: the start number as written (digits)
    var params = ""         // fence
    var href = ""
    var title: String? = null
    var src = ""
    var alt = ""
    var align = ""
    var id = 0
    var subId = 0
    var label = ""

    companion object {
        fun inline(content: String, level: Int) = Token("inline", level, content)
    }
}

/** A footnote list entry. [count] is null where JS would hold undefined/NaN (inline notes). */
internal class Footnote(val label: String?, var count: Int?, val tokens: MutableList<Token>? = null)

/** The parse environment (`env`) shared by all rules for one render of a text of [length] characters, with a budget of [least] steps whatever its length ([spend]). */
internal class Env(length: Int, least: Long = MIN_STEPS) {
    /** The parser's steps so far ([InlineParser.skipToken]) and where the last one ended, the inline notes and the uses of notes: see `InlineRules.bounded`. */
    var steps = 0
    var lastStepEnd = 0
    var inlineNotes = 0
    var noteUses = 0

    /** The steps this render has spent on marks that turned out to be none, and on definitions copied into the page (render-helper `boundedMarks`). */
    var wastedSteps = 0.0

    /** Whether [wastedSteps] are used up: from then on marks and abbreviations stay as typed. */
    val isSpent: Boolean get() = wastedSteps > MAX_WASTED_STEPS

    fun waste(steps: Double) {
        wastedSteps += steps
    }

    /** The lines that this render's quotes looked ahead at and that were not theirs: see `BlockRules.blockquote`. */
    var linesAhead = 0

    private var allowance = least + length.toLong() * STEPS_PER_CHARACTER

    /**
     * Takes [n] steps of this text's budget (labels, link destinations, titles, html tags, uses of a definition), far above
     * real posts. False once it is used up: the rest stays as typed. Behind what is counted as in render-helper
     * (`InlineRules.bounded`, `BlockRules.blockquote`).
     */
    fun spend(n: Int = 1): Boolean {
        allowance -= n
        return allowance >= 0
    }

    val references = HashMap<String, Pair<String, String>>() // label -> (href, title)

    /** The definition of [label], or null. Paid for at each use. */
    fun reference(label: String): Pair<String, String>? {
        if (references.isEmpty() || !spend(label.length)) return null
        return references[Utils.normalizeReference(label)]?.takeIf { (href, title) -> spendCopy(href) && spendCopy(title) }
    }

    /** Whether a copy of [definition] may still go into the page, where a quotation mark takes six characters. */
    fun spendCopy(definition: String): Boolean = spend(STEPS_PER_COPIED_CHARACTER * Utils.escapeHtml(definition).length)

    var abbreviations: LinkedHashMap<String, String>? = null  // label -> title, in definition order
    var footnotesStarted = false
    var footnoteRefs: HashMap<String, Int>? = null
    var footnoteList: MutableList<Footnote?>? = null

    /** render-helper 2.5.46 `ampEscapes` (module-global there, per render here): pair escaped `&` in links. */
    var ampEscapes = false

    /**
     * render-helper 2.5.53 (#2154) `withAngleDestinations` / `withAngleReferences`, set on the full render only: an
     * angle-bracket destination goes back to its source, URI-normalised but undecoded, with the app render's
     * placeholders put back first (this function; the identity on the web render), so decode_destinations decodes it
     * once like every other destination.
     */
    var angleUnswap: ((String) -> String)? = null

    companion object {
        /** render-helper's; no ordinary post comes near it. */
        private const val MAX_WASTED_STEPS = 2_000_000

        /** Far above a real post. */
        private const val STEPS_PER_CHARACTER = 64

        /** What a short text may use whatever its length. */
        private const val MIN_STEPS = 2_000_000L

        /** Copies stay in proportion to the text. */
        const val STEPS_PER_COPIED_CHARACTER = 8
    }
}
