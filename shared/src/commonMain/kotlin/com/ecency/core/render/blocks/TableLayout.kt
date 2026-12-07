package com.ecency.core.render.blocks

/**
 * Column widths of a post table. Every column is at least as wide as its longest word plus the cell padding, as a
 * browser's automatic table layout does (min-content), so a word never breaks in the middle ("Infrastructur e").
 * The rest follows the RN app (`postHtmlRenderer.tsx`, `_minTableColWidth`): a table with more than three header
 * columns scrolls sideways with each column at least [minColumn]; a narrower one fills [maxWidth] in equal columns.
 * When a narrower table's words need more than [maxWidth], it scrolls too.
 */
object TableLayout {
    /**
     * A word a column must fit on one line, with what the platform needs to measure it as drawn: [bold] in bold runs,
     * headings and header cells; [header] in a header cell (header size); [heading] the level of a heading in a cell
     * (its size), 0 for none; [kind] code (monospaced; a word only partly code is code, and the platform takes the wider
     * of both fonts) or a chip (`@user` with its avatar, `#tag`: a padded 12 pt pill).
     */
    data class Word(
        val text: String,
        val bold: Boolean,
        val header: Boolean = false,
        val kind: Kind = Kind.Text,
        val heading: Int = 0,
    )

    enum class Kind { Text, Code, Mention, Tag }

    data class Result(val widths: List<Double>, val scroll: Boolean) {
        val total: Double get() = widths.sum()

        /** Width of cell [index] in a row of [cells] cells: its column's, and a short row's last cell spans the rest. */
        fun cellWidth(index: Int, cells: Int): Double =
            if (index == cells - 1) widths.drop(index).sum() else widths.getOrElse(index) { 0.0 }
    }

    /** Columns of [table]: the cell count of its widest row. */
    fun columnCount(table: Block.Table): Int = table.rows.maxOfOrNull { it.cells.size } ?: 0

    /** Words of each column, the cells at that index in every row, in order; a column with no text has none. */
    fun columnWords(table: Block.Table): List<List<Word>> {
        val columns = List(columnCount(table)) { ArrayList<Word>() }
        for (row in table.rows) row.cells.forEachIndexed { c, cell -> WordCollector(columns[c], cell.header).blocks(cell.blocks) }
        return columns
    }

    /**
     * The words of each column worth measuring: every distinct one while a column has at most [all], else for each way
     * of drawing (weight, size, kind) the [perStyle] longest. A long table then costs a bounded number of measurements
     * per column; in a column that large, a short word wider than every long one of its style is the rare miss.
     */
    fun columnCandidates(table: Block.Table, all: Int = 40, perStyle: Int = 16): List<List<Word>> = columnWords(table).map { words ->
        val distinct = words.distinct()
        if (distinct.size <= all) distinct
        else distinct.groupBy { it.copy(text = "") }.values.flatMap { group -> group.sortedByDescending { it.text.length }.take(perStyle) }
    }

    /**
     * Widths of [columnWidest].size columns. [columnWidest] is each column's widest word as the platform measured it,
     * [padding] the cell's horizontal padding (both sides). A word wider than [maxWidth] does not make its column
     * wider than [maxWidth]: a long link still wraps, the column stays within a screen. In a table that does not scroll,
     * one column whose word is longer than what the others leave (a link beside short labels) takes what they leave, at
     * least [minColumn], and that word (wider than the screen, so it wraps anyway) wraps there: the table stays on screen.
     */
    fun widths(table: Block.Table, columnWidest: List<Double>, maxWidth: Double, minColumn: Double, padding: Double): Result {
        val n = columnWidest.size
        if (n == 0) return Result(emptyList(), false)
        val need = columnWidest.map { minOf(it + padding, maxWidth) }.toMutableList()
        if (table.maxHeaderColumns <= 3) {
            if (need.sum() > maxWidth && n > 1) {
                val widest = need.indices.maxBy { need[it] }
                val left = maxWidth - (need.sum() - need[widest])
                // only a word that cannot fit even a full-width column: it wraps anyway
                if (columnWidest[widest] + padding > maxWidth && left >= minColumn) need[widest] = left
            }
            if (need.sum() <= maxWidth) return Result(share(need, maxWidth), false)
        }
        return Result(need.map { maxOf(it, minColumn) }, true)
    }

    /** [total] in equal columns, except that a column needing more keeps its need and the others share what is left. */
    private fun share(need: List<Double>, total: Double): List<Double> {
        val fixed = BooleanArray(need.size)
        while (true) {
            val free = need.indices.filter { !fixed[it] }
            val each = (total - need.indices.filter { fixed[it] }.sumOf { need[it] }) / free.size
            val grown = free.filter { need[it] > each }
            if (grown.isEmpty()) return need.indices.map { if (fixed[it]) need[it] else each }
            grown.forEach { fixed[it] = true }
        }
    }

    /** Splits a cell's text into words on white space; a word partly bold or partly code counts as bold or code. */
    private class WordCollector(val out: MutableList<Word>, val header: Boolean) {
        private val word = StringBuilder()
        private var bold = false
        private var code = false
        private var heading = 0

        fun blocks(list: List<Block>) {
            for (b in list) {
                when (b) {
                    is Block.Paragraph -> inlines(b.inlines, false)
                    is Block.Heading -> { heading = b.level; inlines(b.inlines, true); end(); heading = 0 }
                    is Block.Quote -> blocks(b.blocks)
                    is Block.ListBlock -> b.items.forEach(::blocks)
                    is Block.Container -> blocks(b.blocks)
                    is Block.Details -> { inlines(b.summary, false); blocks(b.blocks) }
                    else -> {}
                }
                end()
            }
        }

        private fun inlines(list: List<Inline>, strong: Boolean) {
            for (i in list) when (i) {
                is Inline.Text -> text(i.text, strong || Inline.Mark.Bold in i.marks, Inline.Mark.Code in i.marks)
                is Inline.Link -> inlines(i.children, strong)
                is Inline.Mention -> { end(); out += Word("@" + i.author, false, header, Kind.Mention) }
                is Inline.Tag -> { end(); out += Word("#" + i.tag, false, header, Kind.Tag) }
                Inline.LineBreak -> end()
            }
        }

        private fun text(s: String, strong: Boolean, mono: Boolean) {
            for (ch in s) {
                // a no-break space joins its words, as the drawn text keeps them on one line
                if (ch.isWhitespace() && ch != '\u00A0' && ch != '\u202F' && ch != '\u2007') end() else {
                    word.append(ch)
                    bold = bold || strong || header
                    code = code || mono
                }
            }
        }

        private fun end() {
            if (word.isNotEmpty()) out += Word(word.toString(), bold, header, if (code) Kind.Code else Kind.Text, heading)
            word.clear()
            bold = false
            code = false
        }
    }
}
