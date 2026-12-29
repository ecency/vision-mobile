package com.ecency.core.render.markdown

import com.ecency.core.render.js.Js
internal typealias InlineRule = (state: StateInline, silent: Boolean) -> Boolean

/** remarkable's StateInline. `pending` is a builder; JS concatenates strings. */
internal class StateInline(
    src: String,
    val parser: InlineParser,
    val env: Env,
    val tokens: MutableList<Token>,
    /** Scans of the source a caller shares between states over the same string (one paragraph's definitions). */
    private val scans: SourceScans? = null,
) {
    /** Mutable for the escaped `&` pairing (render-helper 2.5.46): swapped while a link parses, same length. */
    var src: String = src
    var pos = 0
    var posMax = src.length

    // render-helper `PairState`: the paired source computed once per state, and whether it is in place
    var ampPairedDone = false
    var ampPaired: String? = null
    var ampInside = false
    var ampOriginal: String? = null
    var level = 0
    val pending = StringBuilder()
    var pendingLevel = 0
    private var cache = IntArray(0)
    private var cacheSize = 0
    var isInLabel = false
    var linkLevel = 0
    var linkContent = ""
    var labelUnmatchedScopes = 0

    /** Last index of '>' in [src]; `src.indexOf('>', pos) < 0` is `pos > lastGt` without a scan. */
    val lastGt: Int by lazy { scans?.lastGt ?: src.lastIndexOf('>') }

    private val backticks: Map<Int, Int> by lazy { (scans ?: SourceScans(src)).backticks }

    /**
     * Whether a code mark of [length] backticks has an end from [from] on, as in remarkable: a run of as many, and for a
     * single one also any backtick after the part of [src] that is read (up to [posMax], where another mark closes).
     */
    fun codeEnds(length: Int, from: Int): Boolean {
        fun last(n: Int) = backticks[n] ?: -1
        return last(length) >= from || (length == 1 && last(0) >= posMax)
    }

    /** render-helper `PairState`'s paired source of [src], from the shared scans when there are some. */
    fun pairedSource(): String? = if (scans != null) scans.paired else AmpPairing.pairedSource(src)

    fun pushPending() {
        tokens.add(Token("text", pendingLevel, pending.toString()))
        pending.setLength(0)
    }

    fun push(token: Token) {
        if (pending.isNotEmpty()) pushPending()
        tokens.add(token)
        pendingLevel = level
    }

    /**
     * The first position the cache holds: a state that parses only the rest of its source from [cacheBase] on
     * (reference definitions) keeps a cache the size of that rest, not of the whole source.
     */
    var cacheBase = 0

    fun cacheSet(key: Int, value: Int) {
        val k = key - cacheBase
        if (k < 0) return
        if (k >= cache.size) cache = cache.copyOf(maxOf(k + 1, cache.size * 2, 16))
        if (k >= cacheSize) cacheSize = k + 1
        cache[k] = value
    }

    fun cacheGet(key: Int): Int {
        val k = key - cacheBase
        return if (k in 0 until cacheSize) cache[k] else 0
    }
}

/** remarkable's ParserInline with every inline rule enabled, as render-helper configures it. */
internal class InlineParser private constructor(
    private val rules: List<InlineRule>,
    /** One more character `_` emphasis counts as part of a word (chat's link and mention placeholder), or -1. */
    val extraWordChar: Int = -1,
) {
    // `full` adds ins, mark, sub, sup and footnote_inline (render-helper); false is the default preset.
    constructor(full: Boolean = true) : this(presetRules(full))

    companion object {
        /**
         * Chat's inline subset (README "Chats"): the default preset's text, escape, code span, strikethrough and
         * emphasis rules alone, so `**`, `*`, `_`, `~~` and backticks read exactly as `simpleMarkdownToHTML` reads
         * them while links, autolinks, HTML (`<user>` stays text), entities and line breaks stay as typed.
         */
        fun chat(placeholder: Char = '\uFFFC'): InlineParser = InlineParser(
            listOf(InlineRules::text, InlineRules::escape, InlineRules::backticks, InlineRules::del, InlineRules::emphasis),
            placeholder.code,
        )

        private fun presetRules(full: Boolean): List<InlineRule> = if (full) {
            listOf(
                InlineRules::text, InlineRules::newline, InlineRules::escape, InlineRules::backticks,
                InlineRules::del, InlineRules::ins, InlineRules::mark, InlineRules::emphasis, InlineRules::sub,
                InlineRules::sup, AmpPairing::links, InlineRules::footnoteInline, InlineRules::footnoteRef,
                AmpPairing::autolink, InlineRules::htmltag, InlineRules::entity,
            )
        } else {
            listOf(
                InlineRules::text, InlineRules::newline, InlineRules::escape, InlineRules::backticks,
                InlineRules::del, InlineRules::emphasis, InlineRules::links, InlineRules::footnoteRef,
                InlineRules::autolink, InlineRules::htmltag, InlineRules::entity,
            )
        }
    }

    fun skipToken(state: StateInline) {
        state.env.steps++
        val pos = state.pos
        val cachedPos = state.cacheGet(pos)
        if (cachedPos > 0) {
            state.pos = cachedPos
            return
        }
        for (rule in rules) {
            if (rule(state, true)) {
                state.cacheSet(pos, state.pos)
                return
            }
        }
        state.pos++
        state.cacheSet(pos, state.pos)
    }

    fun tokenize(state: StateInline) {
        val end = state.posMax
        while (state.pos < end) {
            var ok = false
            for (rule in rules) {
                ok = rule(state, false)
                if (ok) break
            }
            if (ok) {
                if (state.pos >= end) break
                continue
            }
            state.pending.append(state.src[state.pos++])
        }
        if (state.pending.isNotEmpty()) state.pushPending()
    }

    fun parse(str: String, env: Env, outTokens: MutableList<Token>) {
        tokenize(StateInline(str, this, env, outTokens))
    }

    /** [parseLinkLabel] for a link or a definition, paid out of [Env.spend]; an inline note's counts in `InlineRules.bounded`. */
    fun paidLinkLabel(state: StateInline, start: Int): Int {
        if (!state.env.spend(0)) return -1
        val before = state.env.steps
        val end = parseLinkLabel(state, start)
        state.env.spend(state.env.steps - before)
        return end
    }

    /** Link label scanner shared by links, footnotes, references and abbreviations. */
    fun parseLinkLabel(state: StateInline, start: Int): Int {
        var labelEnd = -1
        val max = state.posMax
        val oldPos = state.pos
        val oldFlag = state.isInLabel
        if (state.isInLabel) return -1
        if (state.labelUnmatchedScopes != 0) {
            state.labelUnmatchedScopes--
            return -1
        }
        state.pos = start + 1
        state.isInLabel = true
        var level = 1
        var found = false
        while (state.pos < max) {
            val marker = Js.cc(state.src, state.pos)
            if (marker == 0x5B) {
                level++
            } else if (marker == 0x5D) {
                level--
                if (level == 0) {
                    found = true
                    break
                }
            }
            skipToken(state)
        }
        if (found) {
            labelEnd = state.pos
            state.labelUnmatchedScopes = 0
        } else {
            state.labelUnmatchedScopes = level - 1
        }
        state.pos = oldPos
        state.isInLabel = oldFlag
        return labelEnd
    }
}

/** Whole-source scans computed once for every [StateInline] over [src]: each definition of a paragraph parses its own state. */
internal class SourceScans(private val src: String) {
    val lastGt: Int by lazy { src.lastIndexOf('>') }
    val paired: String? by lazy { AmpPairing.pairedSource(src) }

    /** Where the last run of backticks of each length starts; under 0 the last run of any length. */
    val backticks: Map<Int, Int> by lazy {
        val last = HashMap<Int, Int>()
        var at = src.indexOf('`')
        while (at >= 0) {
            var end = at + 1
            while (end < src.length && src[end] == '`') end++
            last[end - at] = at
            last[0] = at
            at = src.indexOf('`', end)
        }
        last
    }
}
