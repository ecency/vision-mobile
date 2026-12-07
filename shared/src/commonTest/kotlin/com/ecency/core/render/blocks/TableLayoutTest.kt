package com.ecency.core.render.blocks

import com.ecency.core.render.blocks.Inline.Mark
import com.ecency.core.render.blocks.TableLayout.Word
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TableLayoutTest {
    private fun text(vararg runs: Inline) = Block.Paragraph(runs.toList())
    private fun cell(header: Boolean, vararg runs: Inline) = Block.Table.Cell(header, listOf(text(*runs)))
    private fun plain(s: String) = Inline.Text(s)
    private fun bold(s: String) = Inline.Text(s, setOf(Mark.Bold))
    private fun row(vararg cells: Block.Table.Cell) = Block.Table.Row(cells.toList())
    private fun table(columns: Int, header: Boolean = false) = Block.Table(
        listOf(Block.Table.Row(List(columns) { cell(header, plain("x")) }), Block.Table.Row(List(columns) { cell(false, plain("y")) })),
    )

    @Test
    fun wordsAreCollectedPerColumnWithTheirWeight() {
        val t = Block.Table(
            listOf(
                row(cell(true, plain("Category")), cell(true, plain("2020"))),
                row(cell(false, plain("Infrastructure, APIs & data")), cell(false, bold("4,197"), plain(".3 HBD"))),
                row(cell(false, Inline.Mention("ecency"), Inline.Link(LinkTarget.External("https://example.com"), listOf(plain("a link"))))),
            ),
        )
        assertEquals(
            listOf(
                listOf(Word("Category", true, header = true), Word("Infrastructure,", false), Word("APIs", false), Word("&", false), Word("data", false),
                    Word("@ecency", false, kind = TableLayout.Kind.Mention), Word("a", false), Word("link", false)),
                // a word split over a bold and a plain run is one word, drawn partly bold
                listOf(Word("2020", true, header = true), Word("4,197.3", true), Word("HBD", false)),
            ),
            TableLayout.columnWords(t),
        )
    }

    @Test
    fun wordsInsideNestedBlocksAndLineBreaksCount() {
        val nested = Block.Table.Cell(
            false,
            listOf(Block.Container(listOf(text(plain("one"), Inline.LineBreak, plain("two"))), BlockStyle.Default), Block.ListBlock(false, 1, listOf(listOf(text(plain("three")))))),
        )
        assertEquals(listOf(listOf(Word("one", false), Word("two", false), Word("three", false))), TableLayout.columnWords(Block.Table(listOf(row(nested)))))
    }

    @Test
    fun aScrollingTableWidensOnlyTheColumnWhoseWordIsLonger() {
        val r = TableLayout.widths(table(4, header = true), listOf(130.0, 30.0, 30.0, 30.0), maxWidth = 360.0, minColumn = 108.0, padding = 20.0)
        assertTrue(r.scroll)
        assertEquals(listOf(150.0, 108.0, 108.0, 108.0), r.widths)
    }

    @Test
    fun aNarrowTableFillsTheWidthInEqualColumnsWhenItsWordsFit() {
        val r = TableLayout.widths(table(2), listOf(60.0, 40.0), maxWidth = 360.0, minColumn = 108.0, padding = 20.0)
        assertFalse(r.scroll)
        assertEquals(listOf(180.0, 180.0), r.widths)
    }

    @Test
    fun aNarrowTableGivesALongWordItsWidthAndSharesTheRest() {
        val r = TableLayout.widths(table(3), listOf(180.0, 20.0, 20.0), maxWidth = 360.0, minColumn = 108.0, padding = 20.0)
        assertFalse(r.scroll)
        assertEquals(listOf(200.0, 80.0, 80.0), r.widths)
        assertEquals(360.0, r.total)
    }

    @Test
    fun aNarrowTableWhoseWordsDoNotFitScrolls() {
        val r = TableLayout.widths(table(3), listOf(200.0, 150.0, 20.0), maxWidth = 360.0, minColumn = 108.0, padding = 20.0)
        assertTrue(r.scroll)
        assertEquals(listOf(220.0, 170.0, 108.0), r.widths)
    }

    @Test
    fun aWordWiderThanTheScreenKeepsItsColumnWithinIt() {
        val r = TableLayout.widths(table(4, header = true), listOf(900.0, 30.0, 30.0, 30.0), maxWidth = 360.0, minColumn = 108.0, padding = 20.0)
        assertEquals(360.0, r.widths[0])
    }

    @Test
    fun aTableWithoutHeaderCellsKeepsTheRnRuleOfNotScrollingWhenItFits() {
        // RN scrolls on header columns only: five plain columns of short words still share the width
        val r = TableLayout.widths(table(5), List(5) { 20.0 }, maxWidth = 360.0, minColumn = 108.0, padding = 20.0)
        assertFalse(r.scroll)
        assertEquals(List(5) { 72.0 }, r.widths)
    }

    @Test
    fun aShortRowsLastCellSpansTheColumnsItLacks() {
        val r = TableLayout.Result(listOf(100.0, 60.0, 40.0), scroll = false)
        assertEquals(listOf(100.0, 60.0, 40.0), (0 until 3).map { r.cellWidth(it, 3) })
        assertEquals(listOf(100.0, 100.0), (0 until 2).map { r.cellWidth(it, 2) })
        assertEquals(200.0, r.cellWidth(0, 1))
    }

    @Test
    fun chipsCodeAndHeadingsKeepHowTheyAreDrawn() {
        val t = Block.Table(
            listOf(
                row(
                    Block.Table.Cell(
                        false,
                        listOf(
                            text(Inline.Tag("hive-engine"), plain(" run "), Inline.Text("npm", setOf(Mark.Code)), plain("-ci")),
                            Block.Heading(2, listOf(plain("Totals"))),
                        ),
                    ),
                ),
            ),
        )
        assertEquals(
            listOf(
                listOf(
                    Word("#hive-engine", false, kind = TableLayout.Kind.Tag),
                    Word("run", false),
                    Word("npm-ci", false, kind = TableLayout.Kind.Code),
                    Word("Totals", true, heading = 2),
                ),
            ),
            TableLayout.columnWords(t),
        )
    }

    @Test
    fun aSmallColumnMeasuresEveryDistinctWord() {
        // "WWWW" is shorter than "iiiiii" but may draw wider: in a small column every word is measured
        val rows = List(5) { row(cell(false, plain("iiiiii"))) } + row(cell(false, plain("WWWW")))
        assertEquals(listOf(Word("iiiiii", false), Word("WWWW", false)), TableLayout.columnCandidates(Block.Table(rows), perStyle = 1).single())
    }

    @Test
    fun aLargeColumnMeasuresTheLongestFewOfEachStyle() {
        val words = (1..50).map { "w".repeat(it % 10 + 1) + "x".repeat(it / 10) } + listOf("short")
        val rows = words.map { row(cell(false, plain(it))) } + row(cell(false, bold("b"))) + row(cell(false, bold("bbbbbbbbbbbbbb")))
        val candidates = TableLayout.columnCandidates(Block.Table(rows), all = 10, perStyle = 2).single()
        assertEquals(listOf(Word("wwwwwwwwwwxxxx", false), Word("wwwwwwwwwwxxx", false), Word("bbbbbbbbbbbbbb", true), Word("b", true)), candidates)
    }

    @Test
    fun aWordThatFitsAFullWidthColumnIsNotSqueezed() {
        // 340 + 20 padding fits a 360 column exactly: the table scrolls rather than break it
        val r = TableLayout.widths(table(2), listOf(50.0, 340.0), maxWidth = 360.0, minColumn = 108.0, padding = 20.0)
        assertTrue(r.scroll)
        assertEquals(listOf(108.0, 360.0), r.widths)
    }

    @Test
    fun aLongLinkBesideShortLabelsKeepsANarrowTableOnScreen() {
        // `| Source | https://peakd.com/... |`: the link column takes what the label leaves and wraps, no sideways scroll
        val r = TableLayout.widths(table(2), listOf(50.0, 900.0), maxWidth = 360.0, minColumn = 108.0, padding = 20.0)
        assertFalse(r.scroll)
        assertEquals(listOf(70.0, 290.0), r.widths)
    }

    @Test
    fun twoLongColumnsInANarrowTableScroll() {
        val r = TableLayout.widths(table(2), listOf(300.0, 300.0), maxWidth = 360.0, minColumn = 108.0, padding = 20.0)
        assertTrue(r.scroll)
    }

    @Test
    fun aNoBreakSpaceJoinsItsWords() {
        val t = Block.Table(listOf(row(cell(false, plain("1,204\u00A0HBD paid")))))
        assertEquals(listOf(listOf(Word("1,204\u00A0HBD", false), Word("paid", false))), TableLayout.columnWords(t))
    }
}
