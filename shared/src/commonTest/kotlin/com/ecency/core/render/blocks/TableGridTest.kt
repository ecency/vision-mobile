package com.ecency.core.render.blocks

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TableGridTest {
    private fun source(text: String, columns: Int, rows: Int) =
        TableGrid.Source(Block.Table.Cell(false, listOf(Block.Paragraph(listOf(Inline.Text(text))))), columns, rows)

    /** The column each cell starts in by the rule of HTML: the first one free, each cell taking its columns in its rows. */
    private fun starts(rows: List<List<TableGrid.Source>>): List<List<Int>> {
        val taken = HashSet<Pair<Int, Int>>()
        return rows.mapIndexed { r, row ->
            var at = 0
            row.map { cell ->
                while (r to at in taken) at++
                val start = at
                while (at < start + cell.columns && r to at !in taken) {
                    for (below in r until r + cell.rows) taken += below to at
                    at++
                }
                start
            }
        }
    }

    @Test
    fun everyCellStaysInItsRowAndColumn() {
        val rnd = Random(2_607)
        fun over() = if (rnd.nextInt(3) == 0) rnd.nextInt(2, 5) else 1
        repeat(3_000) {
            val rows = List(rnd.nextInt(1, 7)) { r -> List(rnd.nextInt(1, 6)) { c -> source("r${r}c$c", over(), over()) } }
            val table = TableGrid.tables(rows).single()
            val shown = table.map { row ->
                var at = 0
                row.cells.mapNotNull { cell -> (BlockText.of(cell.blocks).trim() to at).also { at += cell.span }.takeIf { it.first.isNotEmpty() } }
            }
            assertEquals(rows.mapIndexed { r, row -> List(row.size) { "r${r}c$it" } }, shown.map { row -> row.map { it.first } })
            // cells that start in one column of the page do so here, and one further right is further right
            val columns = starts(rows).flatten().zip(shown.flatten().map { it.second }).distinct().sortedBy { it.first }
            assertEquals(columns, columns.distinctBy { it.first }, "$columns")
            assertTrue(columns.zipWithNext().all { (a, b) -> a.second < b.second }, "$columns")
        }
    }
}
