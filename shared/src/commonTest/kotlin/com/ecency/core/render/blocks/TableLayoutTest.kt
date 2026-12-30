package com.ecency.core.render.blocks

import com.ecency.core.render.blocks.Inline.Mark
import com.ecency.core.render.blocks.TableLayout.Kind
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
    private fun code(s: String) = Inline.Text(s, setOf(Mark.Code))
    private fun row(vararg cells: Block.Table.Cell) = Block.Table.Row(cells.toList())
    private fun words(t: Block.Table) = TableLayout.cells(t).map { it.words }

    /** One row of words `c0`, `c1`, ..., under a header row of `h` cells when [header]. */
    private fun grid(columns: Int, header: Boolean = false, vararg more: Block.Table.Row) = Block.Table(
        (if (header) listOf(Block.Table.Row(List(columns) { cell(true, plain("h")) })) else emptyList()) +
            Block.Table.Row(List(columns) { cell(false, plain("c$it")) }) + more,
    )

    /** Lays [t] out on a 360 wide body (columns of at least 108, padding 20, no rounding slack) with these widths. */
    private fun layout(t: Block.Table, vararg widths: Pair<String, Double>, slack: Double = 0.0): TableLayout.Result {
        val w = mapOf("h" to 0.0) + widths
        return TableLayout.layout(t, maxWidth = 360.0, padding = 20.0, slack = slack) { w.getValue(it.text) }
    }

    private fun columns(vararg widths: Double) = widths.mapIndexed { i, v -> "c$i" to v }.toTypedArray()

    @Test
    fun wordsAreCollectedPerCellWithTheirWeight() {
        val t = Block.Table(
            listOf(
                row(cell(true, plain("Category")), cell(true, plain("2020"))),
                row(cell(false, plain("Infrastructure, APIs & data")), cell(false, bold("4,197"), plain(".3 HBD"))),
            ),
        )
        assertEquals(
            listOf(
                listOf(Word("Category", true, header = true)),
                listOf(Word("2020", true, header = true)),
                listOf(Word("Infrastructure,", false), Word("APIs", false), Word("&", false), Word("data", false)),
                // a word split over a bold and a plain run is one word, drawn partly bold
                listOf(Word("4,197.3", true), Word("HBD", false)),
            ),
            words(t),
        )
    }

    @Test
    fun wordsInsideNestedBlocksAndLineBreaksCountWithTheRoomTheirQuotesAndListsTake() {
        val nested = Block.Table.Cell(
            false,
            listOf(
                Block.Container(listOf(text(plain("one"), Inline.LineBreak, plain("two"))), BlockStyle.Default),
                Block.ListBlock(false, 1, listOf(listOf(text(plain("three")), Block.ListBlock(false, 1, listOf(listOf(text(plain("four")))))))),
                Block.Quote(listOf(text(plain("five")))),
            ),
        )
        assertEquals(
            listOf(listOf(Word("one", false), Word("two", false), Word("three", false, inset = 30.0), Word("four", false, inset = 60.0), Word("five", false, inset = 45.0))),
            words(Block.Table(listOf(row(nested)))),
        )
    }

    @Test
    fun aQuotedWordGetsItsColumnWideEnoughForTheQuote() {
        // 100 + 45 quote + 20 padding needs 165: beside a 240 label the table scrolls, where a 120 column would have
        // left the quoted word 45 short
        val quoted = Block.Table.Cell(false, listOf(Block.Quote(listOf(text(plain("quoted"))))))
        val t = Block.Table(listOf(row(cell(false, plain("label")), quoted)))
        val r = layout(t, "label" to 220.0, "quoted" to 100.0)
        assertTrue(r.scroll)
        assertEquals(listOf(240.0, 165.0), r.widths)
    }

    @Test
    fun aDetailsSummaryIsNotJoinedToItsBody() {
        val details = Block.Table.Cell(false, listOf(Block.Details(listOf(plain("Short")), listOf(text(plain("description"))))))
        // the summary draws bold after its chevron
        assertEquals(listOf(listOf(Word("Short", true, inset = 24.0), Word("description", false))), words(Block.Table(listOf(row(details)))))
        // the chevron keeps its room in a small place, where a quote would not be drawn
        val small = TableLayout.layout(Block.Table(listOf(row(details, cell(false, plain("label"))))), 0.0, slack = 0.0) { 60.0 }
        assertEquals(listOf(60.0 + 24.0 + 20.0, 80.0), small.widths)
    }

    @Test
    fun chineseAndJapaneseTextBreaksBetweenItsCharacters() {
        // closing punctuation stays with the character before it, opening with the one after
        val t = Block.Table(listOf(row(cell(false, plain("区块链ABC。テスト「引用」")))))
        assertEquals(listOf("区", "块", "链", "ABC。", "テ", "ス", "ト", "「引", "用」"), words(t).single().map { it.text })
    }

    @Test
    fun aScrollingTableWidensOnlyTheColumnWhoseWordIsLonger() {
        val r = layout(grid(4, header = true), *columns(130.0, 30.0, 30.0, 30.0))
        assertTrue(r.scroll)
        assertEquals(listOf(150.0, 108.0, 108.0, 108.0), r.widths)
    }

    @Test
    fun aNarrowTableFillsTheWidthInEqualColumnsWhenItsWordsFit() {
        val r = layout(grid(2), *columns(60.0, 40.0))
        assertFalse(r.scroll)
        assertEquals(listOf(180.0, 180.0), r.widths)
    }

    @Test
    fun aNarrowTableGivesALongWordItsWidthAndSharesTheRest() {
        val r = layout(grid(3), *columns(180.0, 20.0, 20.0))
        assertFalse(r.scroll)
        assertEquals(listOf(200.0, 80.0, 80.0), r.widths)
        assertEquals(360.0, r.total)
    }

    @Test
    fun aNarrowTableWhoseWordsDoNotFitScrolls() {
        val r = layout(grid(3), *columns(200.0, 150.0, 20.0))
        assertTrue(r.scroll)
        assertEquals(listOf(220.0, 170.0, 108.0), r.widths)
    }

    @Test
    fun aWordWiderThanTheScreenKeepsItsColumnWithinIt() {
        val r = layout(grid(4, header = true), *columns(900.0, 30.0, 30.0, 30.0))
        assertEquals(360.0, r.widths[0])
    }

    @Test
    fun aTableWithoutHeaderCellsKeepsTheRnRuleOfNotScrollingWhenItFits() {
        // RN scrolls on header columns only: five plain columns of short words still share the width
        val r = layout(grid(5), *columns(20.0, 20.0, 20.0, 20.0, 20.0))
        assertFalse(r.scroll)
        assertEquals(List(5) { 72.0 }, r.widths)
    }

    @Test
    fun aShortRowsLastCellSpansTheColumnsItLacks() {
        val r = TableLayout.Result(listOf(100.0, 60.0, 40.0), scroll = true, room = 130.0, padding = 20.0)
        fun cells(n: Int) = row(*Array(n) { cell(false, plain("a")) })
        assertEquals(listOf(100.0, 60.0, 40.0), r.cellWidths(cells(3)))
        assertEquals(listOf(100.0, 100.0), r.cellWidths(cells(2)))
        assertEquals(listOf(200.0), r.cellWidths(cells(1)))
        // a cell over several columns can be wider than the body, its pictures and tables not
        assertEquals(listOf(80.0, 130.0), listOf(r.contentWidth(100.0), r.contentWidth(200.0)))
        val t = grid(3, false, row(cell(false, plain("a")), cell(false, plain("b"))))
        assertEquals(listOf(1, 1, 1, 1, 2), TableLayout.cells(t).map { it.span })
    }

    /** `colspan`: the cell takes its columns, and the next one starts after them. */
    @Test
    fun aCellOverSeveralColumnsIsAsWideAsTheyAre() {
        fun over(span: Int, s: String) = cell(false, plain(s)).copy(span = span)
        val t = Block.Table(listOf(row(over(2, "title"), over(1, "end")), row(over(1, "a"), over(1, "b"), over(1, "c")), row(over(1, "d"), over(1, "rest"))))
        assertEquals(3, TableLayout.columnCount(t))
        assertEquals(listOf(0 to 2, 2 to 1, 0 to 1, 1 to 1, 2 to 1, 0 to 1, 1 to 2), TableLayout.cells(t).map { it.start to it.span })
        val r = TableLayout.Result(listOf(100.0, 60.0, 40.0), scroll = true, room = 130.0, padding = 20.0)
        assertEquals(listOf(listOf(2, 1), listOf(1, 1, 1), listOf(1, 2)), t.rows.map(r::spans))
        assertEquals(listOf(listOf(160.0, 40.0), listOf(100.0, 60.0, 40.0), listOf(100.0, 100.0)), t.rows.map(r::cellWidths))
        // its longest word needs its columns together, not one of them
        val laid = layout(t, "title" to 200.0, "end" to 10.0, "a" to 10.0, "b" to 10.0, "c" to 10.0, "d" to 10.0, "rest" to 10.0)
        assertFalse(laid.scroll)
        assertEquals(listOf(120.0, 120.0, 120.0), laid.widths)
    }

    @Test
    fun aSpanningCellNeedsOnlyTheColumnsItCoversTogether() {
        // a one-cell footer with a 280 word over three short columns fits 360: it does not push one column to 300
        val t = grid(3, false, row(cell(false, plain("footer"))))
        val r = layout(t, *columns(20.0, 20.0, 20.0), "footer" to 280.0)
        assertFalse(r.scroll)
        assertEquals(listOf(120.0, 120.0, 120.0), r.widths)
        // one wider than its columns together makes them share what they lack: 350 over 220 + 40 adds 45 to each
        val wide = layout(grid(2, false, row(cell(false, plain("y")))), *columns(200.0, 20.0), "y" to 330.0)
        assertFalse(wide.scroll)
        assertEquals(listOf(265.0, 95.0), wide.widths)
    }

    @Test
    fun chipsCodeAndHeadingsKeepHowTheyAreDrawn() {
        val t = Block.Table(
            listOf(
                row(
                    Block.Table.Cell(
                        false,
                        listOf(
                            text(Inline.Tag("hive-engine"), plain(" run "), code("npm"), plain("-ci")),
                            Block.Heading(2, listOf(plain("Totals"))),
                        ),
                    ),
                ),
            ),
        )
        assertEquals(
            listOf(
                listOf(
                    Word("#hive-engine", false, kind = Kind.Tag),
                    Word("run", false),
                    // drawn partly monospaced: the platform measures each part in its font
                    Word("npm-ci", false, kind = Kind.Code, prose = "-ci", mono = "npm"),
                    Word("Totals", true, heading = 2),
                ),
            ),
            words(t),
        )
    }

    @Test
    fun aCellWithCodeOrAnImageGetsAtLeastAMinimumColumn() {
        // a code block or image has no words, but its column must not shrink to its padding beside a long label
        for (block in listOf(Block.Code("val x = 1"), Block.Image("https://example.com/a.png", null))) {
            val t = Block.Table(listOf(row(cell(false, plain("label")), Block.Table.Cell(false, listOf(block)))))
            assertTrue(TableLayout.cells(t)[1].held.isNotEmpty())
            val r = layout(t, "label" to 280.0)
            assertTrue(r.scroll)
            assertEquals(listOf(300.0, 108.0), r.widths)
        }
    }

    private val picture = Block.Image("https://example.com/a.png", null)
    private fun holding(vararg blocks: Block) = Block.Table.Cell(false, blocks.toList())

    @Test
    fun aQuoteOrListInACellTakesItsRoomBesidesTheColumnOfWhatItHolds() {
        // a picture alone: 108, 88 of it the picture's
        for ((block, takes) in listOf(Block.Quote(listOf(picture)) to 45.0, Block.ListBlock(false, 1, listOf(listOf(Block.Quote(listOf(picture))))) to 75.0)) {
            val r = layout(Block.Table(listOf(row(cell(false, plain("label")), holding(block)))), "label" to 280.0)
            assertEquals(listOf(300.0, 108.0 + takes), r.widths)
            assertEquals(88.0 + takes, r.contentWidth(r.widths[1]))
        }
    }

    @Test
    fun aTableInACellHasRoomForAReadableColumn() {
        val inner = Block.Table(listOf(row(cell(false, plain("inner")))))
        val r = layout(Block.Table(listOf(row(cell(false, plain("label")), holding(inner)))), "label" to 280.0, "inner" to 10.0)
        val inside = r.contentWidth(r.widths[1])
        assertEquals(110.0, inside, "a cell of 90 and its padding")
        assertFalse(TableLayout.layout(inner, inside) { 88.0 }.scroll)
    }

    /** A third level reply on a small phone, a table in a cell, a narrow window. */
    @Test
    fun aTableInASmallPlaceKeepsReadableColumns() {
        val code = Block.Table(listOf(row(cell(false, plain("label")), holding(Block.Code("val x = 1")))))
        assertEquals(90.0, TableLayout.layout(code, 156.0, slack = 0.0) { 100.0 }.widths[1])
        val pictures = Block.Table(listOf(row(cell(false, plain("label")), holding(picture))))
        for (width in listOf(77.0, 20.0, 0.0, -13.0)) {
            val r = TableLayout.layout(pictures, width, slack = 0.0) { 60.0 }
            assertTrue(r.scroll, "$width")
            assertEquals(BodyRoom.LEAST, r.room, "$width")
            assertEquals(listOf(80.0, 40.0), r.widths, "$width")
        }
        // all of it readable without scrolling where there is that much, and only there
        assertFalse(TableLayout.layout(pictures, 120.0, slack = 0.0) { 60.0 }.scroll)
        assertEquals(listOf(true, false), listOf(100.0, 110.0).map { TableLayout.layout(pictures, it, slack = 0.0) { 40.0 }.scroll })
    }

    @Test
    fun aLinkInAQuoteWrapsInTheRoomTheQuoteLeavesIt() {
        // the label leaves the link 130: 45 for the quote, 20 for the padding and 65 for the link, less than any column's 88
        val quoted = Block.Table(listOf(row(cell(false, plain("label")), holding(Block.Quote(listOf(text(plain("link"))))))))
        val r = layout(quoted, "label" to 210.0, "link" to 900.0)
        assertTrue(r.scroll)
        assertEquals(listOf(230.0, 360.0), r.widths)
        // 170 are enough
        assertEquals(listOf(190.0, 170.0), layout(quoted, "label" to 170.0, "link" to 900.0).widths)
    }

    @Test
    fun quotesDeeperThanAreDrawnTakeNoRoomInACell() {
        // no frame leaves a text less than 90: of the 340 in a cell they take 250 at most
        val deep = (1..20).fold<Int, Block>(text(plain("word"))) { inner, _ -> Block.Quote(listOf(inner)) }
        val r = layout(Block.Table(listOf(row(holding(deep), cell(false, plain("label"))))), "word" to 40.0, "label" to 280.0)
        assertEquals(listOf(40.0 + 250.0 + 20.0, 300.0), r.widths)
    }

    @Test
    fun aNumberOfManyDigitsTakesMoreOfACellThanItsBox() {
        fun need(start: Int) = words(Block.Table(listOf(row(holding(Block.ListBlock(true, start, listOf(listOf(text(plain("a"))))))))))[0].single().inset
        assertEquals(30.0, need(99))
        assertEquals(50.0, need(2026))
    }

    @Test
    fun aSmallColumnMeasuresEveryDistinctWord() {
        // "WWWW" is shorter than "iiiiii" but may draw wider: in a small column every word is measured
        val words = List(5) { Word("iiiiii", false) } + Word("WWWW", false)
        assertEquals(listOf(Word("iiiiii", false), Word("WWWW", false)), TableLayout.candidates(words, perStyle = 1))
    }

    @Test
    fun aLargeColumnMeasuresTheLongestFewOfEachStyle() {
        val words = (1..50).map { Word("w".repeat(it % 10 + 1) + "x".repeat(it / 10), false) } +
            listOf(Word("short", false), Word("b", true), Word("bbbbbbbbbbbbbb", true))
        val candidates = TableLayout.candidates(words, all = 10, perStyle = 2)
        assertEquals(listOf(Word("wwwwwwwwwwxxxx", false), Word("wwwwwwwwwwxxx", false), Word("bbbbbbbbbbbbbb", true), Word("b", true)), candidates)
    }

    @Test
    fun aWordThatFitsAFullWidthColumnIsNotSqueezed() {
        // 340 + 20 padding fits a 360 column exactly: the table scrolls rather than break it
        val r = layout(grid(2), *columns(50.0, 340.0))
        assertTrue(r.scroll)
        assertEquals(listOf(108.0, 360.0), r.widths)
    }

    @Test
    fun roundingSlackDoesNotMakeAFittingWordLookTooWide() {
        // 340 fits a full-width column; the 2 of slack must not turn it into a word that wraps anyway
        val r = layout(grid(2), *columns(50.0, 340.0), slack = 2.0)
        assertTrue(r.scroll)
        assertEquals(listOf(108.0, 360.0), r.widths)
    }

    @Test
    fun aLongLinkBesideShortLabelsKeepsANarrowTableOnScreen() {
        // `| Source | https://peakd.com/... |`: the link column takes what the label leaves and wraps, no sideways scroll
        val r = layout(grid(2), *columns(50.0, 900.0))
        assertFalse(r.scroll)
        assertEquals(listOf(70.0, 290.0), r.widths)
    }

    @Test
    fun aLongLinkDoesNotSqueezeAWordOfItsColumnThatFitsTheScreen() {
        // the link column also holds a 250 word: squeezing it to 290 - 20 would break that word, so the table scrolls
        val t = grid(2, false, row(cell(false, plain("x")), cell(false, plain("word"))))
        val r = layout(t, *columns(50.0, 900.0), "x" to 0.0, "word" to 280.0)
        assertTrue(r.scroll)
        assertEquals(listOf(108.0, 360.0), r.widths)
    }

    @Test
    fun aLongLinkIsNotSqueezedUnderASpanningCellThatNeedsItsRoom() {
        // `| a | LINK | b |` over `| x | y spanning two |`: squeezing the link column to 220 leaves y 290 of its 300
        val t = Block.Table(
            listOf(
                row(cell(false, plain("a")), cell(false, plain("link")), cell(false, plain("b"))),
                row(cell(false, plain("x")), cell(false, plain("y"))),
            ),
        )
        val r = layout(t, "a" to 50.0, "link" to 900.0, "b" to 50.0, "x" to 0.0, "y" to 280.0)
        assertTrue(r.scroll)
        assertEquals(listOf(108.0, 360.0, 108.0), r.widths)
    }

    @Test
    fun aLinkInASpanningCellWrapsInsteadOfMakingTheTableScroll() {
        // a footer link over columns 2 and 3 wraps there: it does not push them to the whole width
        val t = Block.Table(
            listOf(
                row(cell(false, plain("a")), cell(false, plain("b")), cell(false, plain("c"))),
                row(cell(false, plain("x")), cell(false, plain("link"), plain(" "), plain("note"))),
            ),
        )
        val r = layout(t, "a" to 50.0, "b" to 50.0, "c" to 50.0, "x" to 0.0, "link" to 900.0, "note" to 200.0)
        assertFalse(r.scroll)
        // the note still fits: columns 2 and 3 keep 220 between them
        assertTrue(r.widths[1] + r.widths[2] >= 220.0, "${r.widths}")
    }

    @Test
    fun aNoBreakSpaceJoinsChineseCharactersToo() {
        val t = Block.Table(listOf(row(cell(false, plain("中\u00A0文 甲\u202F乙丙")))))
        assertEquals(listOf("中\u00A0文", "甲\u202F乙", "丙"), words(t).single().map { it.text })
    }

    @Test
    fun nestedSpansDoNotMakeAFittingTableScroll() {
        // three empty columns, a one-cell row of 308 and a two-cell row whose 258 spans the last two: 360 fits them all
        val t = Block.Table(
            listOf(
                row(cell(false), cell(false), cell(false)),
                row(cell(false, plain("all"))),
                row(cell(false), cell(false, plain("two"))),
            ),
        )
        val r = layout(t, "all" to 308.0, "two" to 258.0, slack = 2.0)
        assertFalse(r.scroll, "${r.widths}")
        assertTrue(r.widths[1] + r.widths[2] >= 280.0, "${r.widths}")
    }

    @Test
    fun aSqueezedLinkColumnFitsDespiteRoundingInTheSum() {
        // 0.3 + 33.3 and what they leave the link add up to 360.30000000000007: the table still fits
        val t = grid(3)
        val r = TableLayout.layout(t, maxWidth = 360.3, padding = 0.0, slack = 0.0) {
            mapOf("c0" to 0.3, "c1" to 33.3, "c2" to 900.0).getValue(it.text)
        }
        assertFalse(r.scroll, "${r.widths}")
    }

    @Test
    fun twoLongColumnsInANarrowTableScroll() {
        assertTrue(layout(grid(2), *columns(300.0, 300.0)).scroll)
    }

    @Test
    fun aNoBreakSpaceJoinsItsWords() {
        val t = Block.Table(listOf(row(cell(false, plain("1,204\u00A0HBD paid")))))
        assertEquals(listOf(listOf(Word("1,204\u00A0HBD", false), Word("paid", false))), words(t))
    }
}
