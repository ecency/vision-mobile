package com.ecency.core.render.markdown

/** A run of chat text and the inline marks over it. */
data class InlineRun(
    val text: String,
    val bold: Boolean = false,
    val italic: Boolean = false,
    val strike: Boolean = false,
    val code: Boolean = false,
)

/**
 * The inline marks of a chat message as web's `simpleMarkdownToHTML` (remarkable, default preset) reads them: bold,
 * italic, strikethrough and code spans, with remarkable's own delimiter rules (`snake_case` stays, `a*b*c` italicises,
 * a code span takes a run of backticks, a backslash escapes a marker). Nothing else is markdown here: block
 * constructs, links, HTML and entities stay as typed, line breaks too. Emphasis never runs across a blank line (on
 * web that is a new paragraph).
 */
object ChatInline {
    private val parser = InlineParser.chat()

    fun runs(src: String): List<InlineRun> = runs(src, Env(src.length))

    /** The paragraphs of a message are one render: they share its [env]. */
    internal fun runs(src: String, env: Env): List<InlineRun> {
        if (src.isEmpty()) return emptyList()
        val out = ArrayList<InlineRun>()
        var last = 0
        var lineEnd = src.indexOf('\n')
        while (lineEnd >= 0) {
            val blankEnd = blankLinesEnd(src, lineEnd)
            if (blankEnd > 0) {
                paragraph(src.substring(last, lineEnd), env, out)
                add(out, InlineRun(src.substring(lineEnd, blankEnd)))
                last = blankEnd
            }
            lineEnd = src.indexOf('\n', maxOf(blankEnd, lineEnd + 1))
        }
        paragraph(src.substring(last), env, out)
        return out
    }

    /** Where the paragraph [at] stands in starts in [src]: no mark pairs across the blank lines before it. [at] is no white space. */
    internal fun paragraphStart(src: String, at: Int): Int {
        var lineEnd = src.lastIndexOf('\n', at)
        while (lineEnd >= 0) {
            val blankEnd = blankLinesEnd(src, lineEnd)
            if (blankEnd > 0) return blankEnd
            lineEnd = src.lastIndexOf('\n', lineEnd - 1)
        }
        return 0
    }

    /**
     * `\n(?:[ \t]*\n)+` at the line break [at]: where the blank lines after it end, or -1 when the next line has text.
     * Found by a scan in one pass.
     */
    private fun blankLinesEnd(src: String, at: Int): Int {
        var end = -1
        var i = at + 1
        while (i < src.length && (src[i] == '\n' || src[i] == ' ' || src[i] == '\t')) {
            if (src[i++] == '\n') end = i
        }
        return end
    }

    /** The runs of one paragraph (no blank line in it) of the message [env] is for, as [ChatBlocks] reads a block's text. */
    internal fun paragraph(src: String, env: Env): List<InlineRun> = ArrayList<InlineRun>().also { paragraph(src, env, it) }

    private fun paragraph(src: String, env: Env, out: MutableList<InlineRun>) {
        if (src.isEmpty()) return
        val tokens = ArrayList<Token>()
        parser.parse(src, env, tokens)
        var bold = 0
        var italic = 0
        var strike = 0
        for (t in tokens) {
            when (t.type) {
                "strong_open" -> bold++
                "strong_close" -> bold--
                "em_open" -> italic++
                "em_close" -> italic--
                "del_open" -> strike++
                "del_close" -> strike--
                "text" -> add(out, InlineRun(t.content, bold > 0, italic > 0, strike > 0))
                "code" -> add(out, InlineRun(t.content, bold > 0, italic > 0, strike > 0, code = true))
                // a backslash before a line break (escape rule)
                "hardbreak", "softbreak" -> add(out, InlineRun("\n", bold > 0, italic > 0, strike > 0))
            }
        }
    }

    private fun add(out: MutableList<InlineRun>, run: InlineRun) {
        if (run.text.isEmpty()) return
        val prev = out.lastOrNull()
        if (prev != null && prev.copy(text = "") == run.copy(text = "")) out[out.size - 1] = prev.copy(text = prev.text + run.text)
        else out += run
    }
}
