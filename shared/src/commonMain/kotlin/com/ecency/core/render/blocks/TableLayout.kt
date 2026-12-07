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
     * A word a column must fit on one line. [bold] in bold runs and header cells, which draw wider; [header] in a header
     * cell, drawn at the header size.
     */
    data class Word(val text: String, val bold: Boolean, val header: Boolean = false)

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
     * Widths of [columnWidest].size columns. [columnWidest] is each column's widest word as the platform measured it,
     * [padding] the cell's horizontal padding (both sides). A word wider than [maxWidth] does not make its column
     * wider than [maxWidth]: a long link still wraps, the column stays within a screen.
     */
    fun widths(table: Block.Table, columnWidest: List<Double>, maxWidth: Double, minColumn: Double, padding: Double): Result {
        val n = columnWidest.size
        if (n == 0) return Result(emptyList(), false)
        val need = columnWidest.map { minOf(it + padding, maxWidth) }
        val fits = need.sum() <= maxWidth
        if (table.maxHeaderColumns <= 3 && fits) return Result(share(need, maxWidth), false)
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

    /** Splits a cell's text into words on white space; a word whose runs are partly bold counts as bold. */
    private class WordCollector(val out: MutableList<Word>, val header: Boolean) {
        private val word = StringBuilder()
        private var bold = false

        fun blocks(list: List<Block>) {
            for (b in list) {
                when (b) {
                    is Block.Paragraph -> inlines(b.inlines, false)
                    is Block.Heading -> inlines(b.inlines, true)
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
                is Inline.Text -> text(i.text, strong || Inline.Mark.Bold in i.marks)
                is Inline.Link -> inlines(i.children, strong)
                is Inline.Mention -> { end(); text("@" + i.author, strong); end() }
                is Inline.Tag -> { end(); text("#" + i.tag, strong); end() }
                Inline.LineBreak -> end()
            }
        }

        private fun text(s: String, strong: Boolean) {
            for (ch in s) {
                if (ch.isWhitespace()) end() else {
                    word.append(ch)
                    bold = bold || strong || header
                }
            }
        }

        private fun end() {
            if (word.isNotEmpty()) out += Word(word.toString(), bold, header)
            word.clear()
            bold = false
        }
    }
}
