package com.ecency.core.render.blocks

/**
 * Column widths of a post table. Every column is at least as wide as its longest word plus the cell padding, as a
 * browser's automatic table layout does (min-content), so a word never breaks in the middle ("Infrastructur e").
 * The rest follows the RN app (`postHtmlRenderer.tsx`, `_minTableColWidth`): a table with more than three header
 * columns scrolls sideways with each column at least `minColumn`; a narrower one fills `maxWidth` in equal columns.
 * When a narrower table's words need more than `maxWidth`, it scrolls too.
 */
object TableLayout {
    /**
     * A word a column must fit on one line, with what the platform needs to measure it as drawn: [bold] in bold runs,
     * headings and header cells; [header] in a header cell (header size); [heading] the level of a heading in a cell
     * (its size), 0 for none; [kind] a chip (`@user` with its avatar, `#tag`: a padded 12 pt pill) or code: a word
     * partly or wholly in code draws [prose] in the body font and [mono] monospaced, and the platform adds both widths.
     * [inset] is the room the quotes and lists around the word take from its cell; [layout] adds it.
     */
    data class Word(
        val text: String,
        val bold: Boolean,
        val header: Boolean = false,
        val kind: Kind = Kind.Text,
        val heading: Int = 0,
        val prose: String = "",
        val mono: String = "",
        val inset: Double = 0.0,
    )

    enum class Kind { Text, Code, Mention, Tag }

    /**
     * The words of one cell, which starts at column [start] and spans [span] columns (a short row's last cell spans the
     * columns it lacks). [block] when it also holds something that is not text (an image, code, a video, a nested
     * table): it then needs at least a minimum column, not only its padding.
     */
    data class Cell(val start: Int, val span: Int, val words: List<Word>, val block: Boolean)

    data class Result(val widths: List<Double>, val scroll: Boolean) {
        val total: Double get() = widths.sum()

        /** Width of cell [index] in a row of [cells] cells: its column's, and a short row's last cell spans the rest. */
        fun cellWidth(index: Int, cells: Int): Double =
            if (index == cells - 1) widths.drop(index).sum() else widths.getOrElse(index) { 0.0 }
    }

    /** Columns of [table]: the cell count of its widest row. */
    fun columnCount(table: Block.Table): Int = table.rows.maxOfOrNull { it.cells.size } ?: 0

    /** Every cell of [table] with its words, row by row. */
    fun cells(table: Block.Table): List<Cell> {
        val n = columnCount(table)
        return table.rows.flatMap { row ->
            row.cells.mapIndexed { c, cell ->
                val words = ArrayList<Word>()
                val collector = WordCollector(words, cell.header)
                collector.blocks(cell.blocks)
                Cell(c, if (c == row.cells.size - 1) n - c else 1, words, collector.block)
            }
        }
    }

    /**
     * The words worth measuring: every distinct one up to [all], else for each way of drawing (weight, size, kind,
     * inset) the [perStyle] longest. A long table then costs a bounded number of measurements per column; in a column
     * that large, a short word wider than every long one of its style is the rare miss.
     */
    fun candidates(words: List<Word>, all: Int = 40, perStyle: Int = 16): List<Word> {
        val distinct = words.distinct()
        if (distinct.size <= all) return distinct
        return distinct.groupBy { it.copy(text = "", prose = "", mono = "") }.values
            .flatMap { group -> group.sortedByDescending { it.text.length }.take(perStyle) }
    }

    /**
     * Widths of [table]'s columns. [measure] gives a word's width as the platform draws it; [padding] is the cell's
     * horizontal padding (both sides) and [slack] what pixel rounding of the cell and its padding can take from a word.
     * A word wider than [maxWidth] does not make its column wider than [maxWidth]: a long link still wraps. In a table
     * that does not scroll, one column holding a word that cannot fit even a full-width column (a link beside short
     * labels) takes what the others leave, as long as that is at least [minColumn] and fits its other words; the link
     * wraps there and the table stays on screen.
     */
    fun layout(
        table: Block.Table,
        maxWidth: Double,
        minColumn: Double,
        padding: Double,
        slack: Double = 2.0,
        measure: (Word) -> Double,
    ): Result {
        val n = columnCount(table)
        if (n == 0) return Result(emptyList(), false)
        val need = DoubleArray(n)
        val oversized = BooleanArray(n)
        val fitting = DoubleArray(n)
        val spans = ArrayList<Triple<Int, Int, Double>>()
        for ((key, group) in cells(table).groupBy { it.start to it.span }) {
            val (start, span) = key
            // the word, the quotes and lists around it and the padding; rounding slack only after the fit decision
            val raw = candidates(group.flatMap { it.words }).map { measure(it) + it.inset + padding }
            val floor = if (group.any { it.block }) minColumn else 0.0
            val cellNeed = maxOf(minOf((raw.maxOrNull() ?: padding) + slack, maxWidth), floor)
            if (span > 1) {
                // a word too wide even for the whole table wraps anyway: the cell needs room for its other words only
                val spanNeed = if (raw.any { it > maxWidth }) maxOf(floor, raw.filter { it <= maxWidth }.maxOrNull()?.plus(slack) ?: 0.0) else cellNeed
                spans += Triple(start, span, spanNeed)
                continue
            }
            need[start] = cellNeed
            oversized[start] = raw.any { it > maxWidth }
            fitting[start] = maxOf(floor, raw.filter { it <= maxWidth }.maxOrNull()?.plus(slack) ?: 0.0)
        }
        // a spanning cell needs the columns it covers together; what they lack is shared among them. Spans all end at
        // the last column, so the narrower ones go first: a wider one then adds only what they still leave it short
        for ((start, span, cellNeed) in spans.sortedBy { it.second }) {
            val range = start until start + span
            val lack = cellNeed - range.sumOf { need[it] }
            if (lack > 0) range.forEach { need[it] += lack / span }
        }
        if (table.maxHeaderColumns <= 3) {
            if (need.sum() > maxWidth && n > 1) {
                val widest = need.indices.maxBy { need[it] }
                val left = maxWidth - (need.sum() - need[widest])
                // only a word that cannot fit even a full-width column wraps, and never squeezing its column's other words
                // nor a spanning cell over it
                if (oversized[widest] && left >= maxOf(minColumn, fitting[widest])) {
                    val before = need[widest]
                    need[widest] = left
                    if (spans.any { (start, span, cellNeed) -> (start until start + span).sumOf { need[it] } < cellNeed - EPSILON }) need[widest] = before
                }
            }
            // a squeezed column is maxWidth less the others: their sum can land a rounding error above maxWidth
            if (need.sum() <= maxWidth + EPSILON) return Result(share(need.toList(), maxWidth), false)
        }
        return Result(need.map { maxOf(it, minColumn) }, true)
    }

    /** [total] in equal columns, except that a column needing more keeps its need and the others share what is left. */
    private fun share(need: List<Double>, total: Double): List<Double> {
        val fixed = BooleanArray(need.size)
        while (true) {
            val free = need.indices.filter { !fixed[it] }
            if (free.isEmpty()) return need
            val each = (total - need.indices.filter { fixed[it] }.sumOf { need[it] }) / free.size
            val grown = free.filter { need[it] > each }
            if (grown.isEmpty()) return need.indices.map { if (fixed[it]) need[it] else each }
            grown.forEach { fixed[it] = true }
        }
    }

    /** Han, kana, Hangul, their punctuation and full-width forms: a line may break before and after each of them. */
    private fun breaksAround(ch: Char): Boolean = ch.code in 0x2E80..0x9FFF || ch.code in 0xAC00..0xD7AF ||
        ch.code in 0xF900..0xFAFF || ch.code in 0xFF00..0xFFEF

    private const val CLOSING = "、。，．・：；？！）〕］｝〉》」』】〙〗ー々ゝゞヽヾ"
    private const val OPENING = "（〔［｛〈《「『【〘〖"

    private const val EPSILON = 1e-6

    private const val NONE = 0
    private const val AFTER = 1
    private const val OPEN = 2

    private const val QUOTE_INSET = 45.0
    private const val LIST_INSET = 30.0
    private const val SUMMARY_INSET = 24.0

    /**
     * Splits a cell's text into words where the drawn text may break: at white space other than a no-break space, and
     * around each Chinese, Japanese or Korean character. A word partly bold counts as bold. A quote takes 45 and each
     * list level 30 from the cell, as both renderers draw them (`BlockView` quote, `ListView` marker box).
     */
    private class WordCollector(val out: MutableList<Word>, val header: Boolean) {
        var block = false
        private val word = StringBuilder()
        private val prose = StringBuilder()
        private val mono = StringBuilder()
        private var bold = false
        private var heading = 0
        private var inset = 0.0

        /**
         * What the word so far ends in: [AFTER] a line may break after it (a CJK character), [OPEN] it may not (opening
         * punctuation, a no-break space).
         */
        private var last = NONE

        fun blocks(list: List<Block>) {
            for (b in list) {
                when (b) {
                    is Block.Paragraph -> inlines(b.inlines, false)
                    is Block.Heading -> { heading = b.level; inlines(b.inlines, true); end(); heading = 0 }
                    is Block.Quote -> nested(QUOTE_INSET) { blocks(b.blocks) }
                    is Block.ListBlock -> nested(LIST_INSET) { b.items.forEach(::blocks) }
                    is Block.Container -> blocks(b.blocks)
                    // the summary is its own line, bold after the chevron (body size + 4; 24 covers the text sizes)
                    is Block.Details -> { nested(SUMMARY_INSET) { inlines(b.summary, true) }; blocks(b.blocks) }
                    Block.Rule, is Block.Anchor -> {}
                    else -> block = true
                }
                end()
            }
        }

        private fun nested(by: Double, body: () -> Unit) {
            end()
            inset += by
            body()
            end()
            inset -= by
        }

        private fun inlines(list: List<Inline>, strong: Boolean) {
            for (i in list) when (i) {
                is Inline.Text -> text(i.text, strong || Inline.Mark.Bold in i.marks, Inline.Mark.Code in i.marks)
                is Inline.Link -> inlines(i.children, strong)
                is Inline.Mention -> { end(); out += Word("@" + i.author, false, header, Kind.Mention, inset = inset) }
                is Inline.Tag -> { end(); out += Word("#" + i.tag, false, header, Kind.Tag, inset = inset) }
                Inline.LineBreak -> end()
            }
        }

        private fun text(s: String, strong: Boolean, code: Boolean) {
            for (ch in s) {
                when {
                    // a no-break space joins its words, as the drawn text keeps them on one line, CJK ones too
                    ch == '\u00A0' || ch == '\u202F' || ch == '\u2007' -> { add(ch, strong, code); last = OPEN }
                    ch.isWhitespace() -> end()
                    // closing punctuation never starts a line, opening never ends one: each stays with its neighbour
                    ch in CLOSING -> { add(ch, strong, code); last = AFTER }
                    ch in OPENING -> { if (last != OPEN) end(); add(ch, strong, code); last = OPEN }
                    breaksAround(ch) -> { if (last != OPEN) end(); add(ch, strong, code); last = AFTER }
                    else -> { if (last == AFTER) end(); add(ch, strong, code); last = NONE }
                }
            }
        }

        private fun add(ch: Char, strong: Boolean, code: Boolean) {
            word.append(ch)
            (if (code) mono else prose).append(ch)
            bold = bold || strong || header
        }

        private fun end() {
            if (word.isNotEmpty()) {
                out += if (mono.isEmpty()) {
                    Word(word.toString(), bold, header, Kind.Text, heading, inset = inset)
                } else {
                    Word(word.toString(), bold, header, Kind.Code, heading, prose.toString(), mono.toString(), inset)
                }
            }
            word.clear()
            prose.clear()
            mono.clear()
            bold = false
            last = NONE
        }
    }
}
