package com.ecency.core.render.blocks

/**
 * The cells of a table in its columns. A cell over several columns keeps them ([Block.Table.Cell.span]); below one over
 * several rows are empty cells, so what else those rows hold stays in its own column (neither app draws a cell over two
 * rows). A column in which no cell starts is none, and what is past [BlockBuilder.MAX_COLUMNS] goes on in a table below.
 */
internal object TableGrid {
    /** A cell as its post has it, over [columns] columns and [rows] rows. */
    class Source(val cell: Block.Table.Cell, val columns: Int, val rows: Int) {
        /** At most over the [left] rows its part of the table still has. */
        fun within(left: Int) = if (rows <= left) this else Source(cell, columns, left)
    }

    /** Empty cells one table gets, each of which is drawn: far more than a timetable has. After them a cell is in its own row only. */
    const val MAX_EMPTY = 2_000

    /** [cell] in the columns from [start] up to [end], over [rows] rows; [own] is false for one that goes on from the row above. */
    private class Placed(val cell: Block.Table.Cell, val start: Int, val end: Int, val rows: Int, val own: Boolean)

    fun tables(source: List<List<Source>>): List<List<Block.Table.Row>> {
        val rows = placed(source)
        val starts = rows.flatMap { row -> row.map { it.start } }.distinct().sorted()
        fun column(at: Int) = starts.binarySearch(at).let { if (it < 0) -it - 1 else it }
        val most = BlockBuilder.MAX_COLUMNS
        val tables = List((starts.size + most - 1) / most) { ArrayList<Block.Table.Row>() }
        for (row in rows) {
            var table = 0
            var cells = ArrayList<Block.Table.Cell>()
            var own = false
            fun end() {
                if (own) tables[table] += Block.Table.Row(cells)
                cells = ArrayList()
                own = false
            }
            for (placed in row) {
                val start = column(placed.start)
                val end = column(placed.end)
                var from = start
                while (from < end) {
                    if (from / most > table) {
                        end()
                        table = from / most
                    }
                    val to = minOf(end, (table + 1) * most)
                    val shown = placed.own && from == start
                    cells += placed.cell.copy(blocks = if (shown) placed.cell.blocks else emptyList(), span = to - from)
                    own = own || shown
                    from = to
                }
            }
            end()
        }
        return tables
    }

    private fun placed(source: List<List<Source>>): List<List<Placed>> {
        var above = emptyList<Placed>()
        var empty = 0
        return source.map { row ->
            val out = ArrayList<Placed>(row.size)
            var next = 0 // of those above
            var at = 0
            fun goOn() {
                while (next < above.size && above[next].start == at) {
                    out += above[next]
                    at = above[next++].end
                }
            }
            for (cell in row) {
                goOn()
                val end = minOf(at + cell.columns, above.getOrNull(next)?.start ?: Int.MAX_VALUE)
                out += Placed(cell.cell, at, end, cell.rows, own = true)
                at = end
            }
            while (next < above.size) {
                if (above[next].start > at) out += Placed(NOTHING, at, above[next].start, 1, own = false)
                at = above[next].start
                goOn()
            }
            empty += out.count { !it.own }
            above = if (empty > MAX_EMPTY) emptyList() else out.filter { it.rows > 1 }.map { Placed(it.cell, it.start, it.end, it.rows - 1, own = false) }
            out
        }
    }

    private val NOTHING = Block.Table.Cell(false, emptyList())
}
