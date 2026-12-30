package com.ecency.core.render.blocks

/**
 * Column widths of a post table. Every column is at least as wide as its longest word plus the cell padding, as a
 * browser's automatic table layout does (min-content), so a word never breaks in the middle ("Infrastructur e").
 * The rest follows the RN app (`postHtmlRenderer.tsx`, `_minTableColWidth`): a table with more than three header
 * columns scrolls sideways with each column at least a third of the width less 12; a narrower one fills the width in
 * equal columns. When a narrower table's words need more than that, it scrolls too, and so does a table in a place with
 * no room for a readable cell ([BodyRoom.LEAST]).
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
     * Something in a cell that is not words, whose column has a least width: a picture or a video, or with a [least] of
     * its own what holds more text (code, a post's card, another table). [inset] as [Word.inset].
     */
    data class Held(val inset: Double, val least: Double)

    /**
     * What one cell holds, which starts at column [start] and spans [span] columns (`colspan`, and a short row's last cell
     * the columns it lacks): its [words], and what it needs at least a minimum column for ([held]).
     */
    data class Cell(val start: Int, val span: Int, val words: List<Word>, val held: Set<Held>)

    /** The columns' [widths], and [room], the widest the content of a cell gets: what is in it is no wider than the body. */
    data class Result(val widths: List<Double>, val scroll: Boolean, val room: Double, private val padding: Double) {
        val total: Double get() = widths.sum()

        /** The columns each cell of [row] takes. */
        fun spans(row: Block.Table.Row): List<Int> = spans(row, widths.size)

        /** Width of each cell of [row]: that of its columns together. */
        fun cellWidths(row: Block.Table.Row): List<Double> {
            var start = 0
            return spans(row).map { span -> widths.subList(start, start + span).sum().also { start += span } }
        }

        /** Width of what is in a cell [cellWidth] wide. */
        fun contentWidth(cellWidth: Double): Double = minOf(cellWidth - padding, room)
    }

    /** Columns of [table]: what the cells of its widest row take. */
    fun columnCount(table: Block.Table): Int = table.rows.maxOfOrNull { row -> row.cells.sumOf { it.span } } ?: 0

    /** The columns each cell of [row] takes, its last one also those the row lacks of the table's [columns]. */
    private fun spans(row: Block.Table.Row, columns: Int): List<Int> {
        val lacks = columns - row.cells.sumOf { it.span }
        return row.cells.mapIndexed { c, cell -> if (c == row.cells.lastIndex) cell.span + lacks else cell.span }
    }

    /** Every cell of [table] with its words, row by row. */
    fun cells(table: Block.Table): List<Cell> {
        val n = columnCount(table)
        return table.rows.flatMap { row ->
            var start = 0
            row.cells.zip(spans(row, n)) { cell, span ->
                val words = ArrayList<Word>()
                val collector = WordCollector(words, cell.header)
                collector.blocks(cell.blocks)
                Cell(start, span, words, collector.held).also { start += span }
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
     * What decides the widths of a table's columns, before any word is measured: the columns' [count], how many have a
     * header, and the words of each run of columns a cell takes. A long table's are found once for all its parts.
     */
    class Columns internal constructor(internal val count: Int, internal val headers: Int, internal val runs: List<Cell>)

    /** The [Columns] of [table]; each run of them as one [Cell] with its [candidates]. */
    fun columns(table: Block.Table): Columns = Columns(
        columnCount(table), table.maxHeaderColumns,
        cells(table).groupBy { it.start to it.span }.map { (at, cells) ->
            Cell(at.first, at.second, candidates(cells.flatMap { it.words }), cells.flatMapTo(HashSet()) { it.held })
        },
    )

    /**
     * Widths of [table]'s columns; a part of a longer table has those of the whole. [measure] gives a word's width as the
     * platform draws it; [padding] is the cell's horizontal padding (both sides) and [slack] what pixel rounding of the
     * cell and its padding can take from a word. The page the columns share is [maxWidth], or in a smaller place one
     * readable cell. A word wider than the page does not make its column wider than that: a long link still wraps. In a
     * table that does not scroll, one column holding a word that cannot fit even a full-width column (a link beside short
     * labels) takes what the others leave, as long as that is at least a minimum column and fits its other words; the link
     * wraps there and the table stays on screen.
     */
    fun layout(
        table: Block.Table,
        maxWidth: Double,
        padding: Double = BodyRoom.CELL,
        slack: Double = 2.0,
        measure: (Word) -> Double,
    ): Result {
        val columns = table.whole?.columns ?: columns(table)
        val page = maxOf(maxWidth, BodyRoom.LEAST + padding)
        val room = page - padding
        val minColumn = maxOf(page / 3 - 12, MIN_COLUMN)
        // quotes and lists are drawn while [BodyRoom.LEAST] is left, a summary's chevron always
        fun drawn(inset: Double) = minOf(inset, maxOf(room - BodyRoom.LEAST, SUMMARY_INSET))
        val n = columns.count
        if (n == 0) return Result(emptyList(), false, room, padding)
        val need = DoubleArray(n)
        val oversized = BooleanArray(n)
        val fitting = DoubleArray(n)
        val spans = ArrayList<Triple<Int, Int, Double>>()
        for ((start, span, words, held) in columns.runs) {
            // the word, the quotes and lists around it and the padding; rounding slack only after the fit decision
            val raw = words.map { measure(it) + drawn(it.inset) + padding }
            // what is in a quote or list has the least column besides the room those take: a picture, a word that wraps
            val least = held.map { maxOf(minColumn, it.least) to it.inset } +
                words.indices.filter { raw[it] > page && words[it].inset > 0 }.map { minColumn to words[it].inset }
            val floor = least.maxOfOrNull { (width, inset) -> minOf(width + drawn(inset), page) } ?: 0.0
            val cellNeed = maxOf(minOf((raw.maxOrNull() ?: padding) + slack, page), floor)
            if (span > 1) {
                // a word too wide even for the whole table wraps anyway: the cell needs room for its other words only
                val spanNeed = if (raw.any { it > page }) maxOf(floor, raw.filter { it <= page }.maxOrNull()?.plus(slack) ?: 0.0) else cellNeed
                spans += Triple(start, span, spanNeed)
                continue
            }
            need[start] = cellNeed
            oversized[start] = raw.any { it > page }
            fitting[start] = maxOf(floor, raw.filter { it <= page }.maxOrNull()?.plus(slack) ?: 0.0)
        }
        // a spanning cell needs the columns it covers together; what they lack is shared among them. The narrower ones go
        // first: a wider one then adds only what they still leave it short
        for ((start, span, cellNeed) in spans.sortedBy { it.second }) {
            val range = start until start + span
            val lack = cellNeed - range.sumOf { need[it] }
            if (lack > 0) range.forEach { need[it] += lack / span }
        }
        if (columns.headers <= 3) {
            if (need.sum() > page && n > 1) {
                val widest = need.indices.maxBy { need[it] }
                val left = page - (need.sum() - need[widest])
                // only a word that cannot fit even a full-width column wraps, and never squeezing its column's other words
                // nor a spanning cell over it
                if (oversized[widest] && left >= maxOf(minColumn, fitting[widest])) {
                    val before = need[widest]
                    need[widest] = left
                    if (spans.any { (start, span, cellNeed) -> (start until start + span).sumOf { need[it] } < cellNeed - EPSILON }) need[widest] = before
                }
            }
            // a squeezed column is the page less the others: their sum can land a rounding error above it
            if (need.sum() <= page + EPSILON) return Result(share(need.toList(), page), page > maxWidth, room, padding)
        }
        return Result(need.map { maxOf(it, minColumn) }, true, room, padding)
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

    /** The least a column of pictures is: a third of the narrowest place an ordinary body has, a reply on a small phone. */
    private const val MIN_COLUMN = 40.0

    private const val NONE = 0
    private const val AFTER = 1
    private const val OPEN = 2

    private const val SUMMARY_INSET = 24.0

    /** What a digit past the second adds to a list's marker box. */
    private const val DIGIT = 10.0

    /**
     * Splits a cell's text into words where the drawn text may break: at white space other than a no-break space, and
     * around each Chinese, Japanese or Korean character. A word partly bold counts as bold. Quotes and lists take their
     * room from the cell as both renderers draw them ([BodyRoom]).
     */
    private class WordCollector(val out: MutableList<Word>, val header: Boolean) {
        val held = HashSet<Held>()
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
                    is Block.Quote -> nested(BodyRoom.QUOTE) { blocks(b.blocks) }
                    is Block.ListBlock -> nested(marker(b)) { b.items.forEach(::blocks) }
                    is Block.Container -> blocks(b.blocks)
                    // the summary is its own line, bold after the chevron (body size + 4; 24 covers the text sizes)
                    is Block.Details -> { nested(SUMMARY_INSET) { inlines(b.summary, true) }; blocks(b.blocks) }
                    Block.Rule, is Block.Anchor -> {}
                    // its own page, and this cell's padding
                    is Block.Table -> held += Held(inset, BodyRoom.LEAST + 2 * BodyRoom.CELL)
                    is Block.Code, is Block.PostPreview -> held += Held(inset, BodyRoom.LEAST)
                    is Block.Image, is Block.ImageGrid, is Block.Video, is Block.SpeakAudio -> held += Held(inset, 0.0)
                }
                end()
            }
        }

        private fun marker(list: Block.ListBlock): Double {
            val digits = if (list.ordered) (list.start + list.items.lastIndex).toString().length else 0
            return BodyRoom.LIST + maxOf(digits - 2, 0) * DIGIT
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
