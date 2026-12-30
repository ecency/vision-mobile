package com.ecency.core.render.markdown

import com.ecency.core.render.js.Js
/** remarkable's core rules (lib/rules_core) that run with render-helper's options, in order. */
internal object CoreRules {

    /**
     * Takes the definitions each paragraph starts with out of its text: [parse] reads the one at the given position and
     * returns where it ends, or -1. Each is read in place from where the trimmed rest of the paragraph starts, up to the
     * state's posMax.
     */
    private inline fun takeDefinitions(tokens: List<Token>, inline: InlineParser, env: Env, parse: (state: StateInline, from: Int) -> Int) {
        for (i in 1 until tokens.size - 1) {
            if (tokens[i].type != "inline" || tokens[i - 1].type != "paragraph_open" || tokens[i + 1].type != "paragraph_close") continue
            val content = tokens[i].content
            var from = 0
            var end = content.length
            val scans = SourceScans(content)
            while (from < end) {
                val state = StateInline(content, inline, env, ArrayList(), scans)
                state.posMax = end
                state.cacheBase = from
                val pos = parse(state, from)
                if (pos < 0) break
                // the rest is trimmed from here on: String.prototype.trim at both ends
                while (end > 0 && Js.isSpace(content[end - 1])) end--
                from = pos
                while (from < end && Js.isSpace(content[from])) from++
            }
            if (from > 0) tokens[i].content = content.substring(minOf(from, end), end)
            if (tokens[i].content.isEmpty()) {
                tokens[i - 1].tight = true
                tokens[i + 1].tight = true
            }
        }
    }

    /** The end of the label that opens at [open] when a colon follows it, or -1. */
    private fun definedLabelEnd(state: StateInline, open: Int): Int {
        val colon = state.src.indexOf("]:", open)
        if (colon == -1 || colon + 2 > state.posMax) return -1
        val labelEnd = state.parser.paidLinkLabel(state, open)
        return if (labelEnd < 0 || labelEnd + 1 >= state.posMax || Js.cc(state.src, labelEnd + 1) != 0x3A) -1 else labelEnd
    }

    // ---- abbr: `*[label]: title` definitions --------------------------------------------------

    fun abbr(tokens: List<Token>, inline: InlineParser, env: Env) = takeDefinitions(tokens, inline, env, ::parseAbbr)

    private fun parseAbbr(state: StateInline, from: Int): Int {
        val str = state.src
        val env = state.env
        if (Js.cc(str, from) != 0x2A || Js.cc(str, from + 1) != 0x5B) return -1
        val labelEnd = definedLabelEnd(state, from + 1)
        if (labelEnd < 0) return -1
        var pos = labelEnd + 2
        while (pos < state.posMax && Js.cc(str, pos) != 0x0A) pos++
        val label = Js.slice(str, from + 2, labelEnd)
        val title = Js.trim(Js.slice(str, labelEnd + 2, pos))
        if (title.isEmpty()) return -1
        val abbreviations = env.abbreviations ?: LinkedHashMap<String, String>().also { env.abbreviations = it }
        if (!abbreviations.containsKey(label)) abbreviations[label] = title
        return pos
    }

    // ---- references: `[label]: href "title"` definitions --------------------------------------

    fun references(tokens: List<Token>, inline: InlineParser, env: Env) = takeDefinitions(tokens, inline, env, ::parseReference)

    private fun parseReference(state: StateInline, from: Int): Int {
        val str = state.src
        val env = state.env
        if (Js.cc(str, from) != 0x5B) return -1
        val labelEnd = definedLabelEnd(state, from)
        if (labelEnd < 0) return -1
        val max = state.posMax
        var pos = labelEnd + 2
        while (pos < max) {
            val code = Js.cc(state.src, pos)
            if (code != 0x20 && code != 0x0A) break
            pos++
        }
        val destinationAt = pos
        if (!InlineRules.parseLinkDestination(state, pos)) return -1
        var href = state.linkContent
        // 2.5.53 withAngleReferences (#2154): the definition that wins its label keeps its angle destination undecoded
        val unswap = env.angleUnswap
        if (unswap != null && Js.cc(str, destinationAt) == 0x3C) {
            href = InlineRules.undecodedAngleDestination(href, Js.slice(str, destinationAt + 1, state.pos - 1), unswap) ?: href
        }
        pos = state.pos
        val start = pos
        pos++
        while (pos < max) {
            val code = Js.cc(state.src, pos)
            if (code != 0x20 && code != 0x0A) break
            pos++
        }
        val title: String
        if (pos < max && start != pos && InlineRules.parseLinkTitle(state, pos)) {
            title = state.linkContent
            pos = state.pos
        } else {
            title = ""
            pos = start
        }
        while (pos < max && Js.cc(state.src, pos) == 0x20) pos++
        if (pos < max && Js.cc(state.src, pos) != 0x0A) return -1
        val label = Utils.normalizeReference(Js.slice(str, from + 1, labelEnd))
        if (!env.references.containsKey(label)) env.references[label] = href to title
        return pos
    }

    fun inline(tokens: List<Token>, inline: InlineParser, env: Env) {
        for (tok in tokens) {
            if (tok.type == "inline") inline.parse(tok.content, env, tok.children)
        }
    }

    // ---- footnote_tail ------------------------------------------------------------------------

    fun footnoteTail(stateTokens: MutableList<Token>, env: Env): MutableList<Token> {
        if (!env.footnotesStarted) return stateTokens
        var insideRef = false
        var current: MutableList<Token> = ArrayList()
        var currentLabel = ""
        val refTokens = HashMap<String, MutableList<Token>>()
        val tokens = ArrayList<Token>(stateTokens.size)
        for (tok in stateTokens) {
            if (tok.type == "footnote_reference_open") {
                insideRef = true
                current = ArrayList()
                currentLabel = tok.label
                continue
            }
            if (tok.type == "footnote_reference_close") {
                insideRef = false
                refTokens[currentLabel] = current
                continue
            }
            if (insideRef) current.add(tok) else tokens.add(tok)
        }
        val list = env.footnoteList ?: return tokens

        var level = 0
        tokens.add(Token("footnote_block_open", level++))
        var noteTokens: List<Token>? = null
        for (i in list.indices) {
            val note = list[i]!!
            tokens.add(Token("footnote_open", level++).also { it.id = i })
            if (note.tokens != null) {
                val t = ArrayList<Token>(3)
                t.add(Token("paragraph_open", level++))
                t.add(Token("inline", level, "").also { it.children = note.tokens })
                t.add(Token("paragraph_close", --level))
                noteTokens = t
            } else if (!note.label.isNullOrEmpty()) {
                noteTokens = refTokens[note.label]
            }
            // `state.tokens.concat(undefined)` appends an undefined token and the next line throws.
            tokens.addAll(noteTokens ?: throw IllegalStateException("footnote tokens missing"))
            val lastParagraph = if (tokens.last().type == "paragraph_close") tokens.removeAt(tokens.size - 1) else null
            val count = note.count
            val t = if (count != null && count > 0) count else 1
            for (j in 0 until t) {
                tokens.add(Token("footnote_anchor", level).also {
                    it.id = i
                    it.subId = j
                })
            }
            if (lastParagraph != null) tokens.add(lastParagraph)
            tokens.add(Token("footnote_close", --level))
        }
        tokens.add(Token("footnote_block_close", --level))
        return tokens
    }

    // ---- abbr2: wrap known abbreviations in text tokens ----------------------------------------

    fun abbr2(blockTokens: List<Token>, env: Env) {
        val matcher = AbbrMatcher(env.abbreviations ?: return, env)
        for (blockToken in blockTokens) {
            if (blockToken.type != "inline") continue
            val children = ArrayList<Token>(blockToken.children.size)
            for (token in blockToken.children) {
                if (token.type == "text") markAbbreviations(token, matcher, env, children) else children.add(token)
            }
            blockToken.children = children
        }
    }

    /** Adds [token] to [out], its abbreviations as tokens of their own. */
    private fun markAbbreviations(token: Token, matcher: AbbrMatcher, env: Env, out: MutableList<Token>) {
        val text = token.content
        var level = token.level
        val before = out.size
        var pos = 0
        var lastIndex = 0
        while (true) {
            val m = matcher.exec(text, lastIndex) ?: break
            val title = matcher.titles.getValue(m.label)
            if (env.isSpent || !env.spendCopy(title)) break
            env.waste(title.length * Env.STEPS_PER_COPIED_CHARACTER.toDouble())
            lastIndex = m.end
            if (lastIndex > pos) out.add(Token("text", level, Js.slice(text, pos, m.index + m.prefixLength)))
            out.add(Token("abbr_open", level++).also { it.title = title })
            out.add(Token("text", level, m.label))
            out.add(Token("abbr_close", --level))
            pos = lastIndex - m.suffixLength
            if (m.end == m.index) break // an empty match would loop forever in JS
        }
        if (out.size == before) out.add(token) else if (pos < text.length) out.add(Token("text", level, Js.slice(text, pos)))
    }
}

/**
 * abbr2's `new RegExp('(^|[PUNCT])(' + labels sorted by length desc + ')($|[PUNCT])', 'g')`.
 * Labels are regex-escaped in JS, so they match literally; this scans with the same alternation
 * order and backtracking.
 */
internal class AbbrMatcher(val titles: Map<String, String>, private val env: Env) {
    private val alternatives = titles.keys.sortedByDescending { it.length } // stable, like Array.sort

    class Match(val index: Int, val end: Int, val prefixLength: Int, val label: String, val suffixLength: Int)

    private fun isPunct(c: Int) = c >= 0 && PUNCT.indexOf(c.toChar()) >= 0

    private fun tryAt(text: String, i: Int, prefixLength: Int, matchIndex: Int): Match? {
        for (label in alternatives) {
            if (!env.spend(1 + label.length / 16)) return null
            if (!text.startsWith(label, i)) continue
            val after = i + label.length
            if (after == text.length) return Match(matchIndex, after, prefixLength, label, 0)
            if (isPunct(text[after].code)) return Match(matchIndex, after + 1, prefixLength, label, 1)
        }
        return null
    }

    fun exec(text: String, from: Int): Match? {
        var i = from
        while (i <= text.length) {
            if (i == 0) tryAt(text, 0, 0, 0)?.let { return it }
            if (i < text.length && isPunct(text[i].code)) tryAt(text, i + 1, 1, i)?.let { return it }
            i++
        }
        return null
    }

    private companion object {
        const val PUNCT = " \n()[]'\".,!?-"
    }
}
