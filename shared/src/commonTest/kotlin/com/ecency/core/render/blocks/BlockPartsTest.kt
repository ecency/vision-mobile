package com.ecency.core.render.blocks

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** A long quote, list or table is drawn in parts that read as one (README "Post HTML to blocks"). */
class BlockPartsTest {
    private fun p(text: String) = Block.Paragraph(listOf(Inline.Text(text)))
    private fun picture(name: String) = Block.Image("https://example.com/$name.png", null)
    private fun list(n: Int, start: Int = 1, item: (Int) -> List<Block> = { listOf(p("Item $it")) }) = Block.ListBlock(true, start, List(n, item))
    private fun quote(n: Int, block: (Int) -> Block = { p("Paragraph $it") }) = Block.Quote(List(n, block))
    private fun cell(vararg blocks: Block, header: Boolean = false) = Block.Table.Cell(header, blocks.toList())
    private fun table(rows: Int, columns: Int, text: (Int, Int) -> String = { r, c -> "r${r}c$c" }) =
        Block.Table(List(rows) { r -> Block.Table.Row(List(columns) { c -> cell(p(text(r, c)), header = r == 0) }) })

    private val long: Map<String, Block> = mapOf(
        "list" to list(500, start = 5),
        "list of pictures" to list(90) { listOf(p("Picture $it"), picture("$it")) },
        "quote" to quote(500),
        "table" to table(200, 4),
        "list in an item" to list(3) { i -> if (i == 1) listOf(p("Here:"), list(300, start = 7), p("That was it.")) else listOf(p("Item $i")) },
        "text in an item" to list(3) { i -> if (i == 1) List(300) { p("Paragraph $it") } else listOf(p("Item $i")) },
        "item without text" to list(300) { i -> if (i % 2 == 0) emptyList() else listOf(p("Item $i")) },
        "list in a quote" to Block.Quote(listOf(p("Before"), list(300), p("After"))),
        "table in a quote in an item" to list(2) { listOf(Block.Quote(listOf(p("Table $it"), table(80, 3)))) },
        "text in a wrapper in a quote" to Block.Quote(listOf(Block.Container(List(300) { p("Line $it") }, CENTER), p("After"))),
        "text of many words" to quote(100) { i -> p("word $i ".repeat(600)) },
        "quote from right to left" to quote(500).copy(rtl = true),
        "list from right to left" to list(500).copy(rtl = true),
        "table from right to left" to table(200, 4).copy(rtl = true),
    )

    @Test
    fun aLongBlockComesInParts() {
        for ((name, block) in long) {
            val parts = BlockParts.of(listOf(block))
            assertTrue(parts.size > 2, "$name: ${parts.size} parts")
            assertTrue(parts.all { BlockParts.weight(it) <= BlockParts.PART }, "$name: ${parts.map(BlockParts::weight)}")
        }
    }

    /** With the edges marked where it was cut, nothing is lost, moved or numbered twice. */
    @Test
    fun thePartsTogetherAreTheWhole() {
        for ((name, block) in long) {
            val around = listOf(p("before"), block, p("after"))
            val parts = BlockParts.of(around)
            assertTrue(parts.size > around.size, name)
            assertEquals(around, joined(parts), name)
        }
    }

    @Test
    fun whatIsNotLongStaysOneBlock() {
        val ordinary = listOf(
            p("Text"), list(100), quote(100), table(30, 4), list(7) { listOf(p("Picture $it"), picture("$it")) },
            Block.Container(List(7) { picture("$it") }, CENTER),
        )
        assertSame(ordinary, BlockParts.of(ordinary))
        // one text has no place to cut it at
        val texts = listOf(Block.Code("line\n".repeat(20_000)), p("word ".repeat(24_000)))
        assertEquals(texts, BlockParts.of(texts))
    }

    @Test
    fun theColumnsOfEveryPartAreThoseOfTheWhole() {
        val table = table(200, 5) { r, c -> if (r == 199 && c == 2) "the-longest-word-of-its-column" else "r${r}c$c" }
        fun widths(t: Block) = TableLayout.layout(t as Block.Table, maxWidth = 360.0) { it.text.length * 9.0 }
        val parts = BlockParts.of(listOf(table))
        assertTrue(parts.size > 2)
        assertEquals(setOf(widths(table)), parts.map(::widths).toSet())
    }

    /** A row can hold a whole post; its cells go on in the row below. */
    @Test
    fun aRowWithVeryMuchInItComesAsSeveralRows() {
        fun pictures(column: String) = Array(100) { picture("$column$it") }
        val row = Block.Table.Row(listOf(cell(*pictures("a")), cell(*pictures("b")), cell(p("one line"))))
        val parts = BlockParts.of(listOf(Block.Table(listOf(row))))
        assertTrue(parts.size > 2, "${parts.size} parts")
        assertTrue(parts.all { BlockParts.weight(it) <= BlockParts.PART }, "${parts.map(BlockParts::weight)}")
        val rows = parts.flatMap { (it as Block.Table).rows }
        assertEquals(setOf(3), rows.map { it.cells.size }.toSet())
        for (c in 0..2) assertEquals(row.cells[c].blocks, rows.flatMap { it.cells[c].blocks })
        // a layout table of some pictures is left as it is
        val layout = Block.Table(listOf(Block.Table.Row(listOf(cell(*pictures("a").copyOf(9).requireNoNulls()), cell(*pictures("b").copyOf(9).requireNoNulls())))))
        assertEquals(listOf<Block>(layout), BlockParts.of(listOf(layout)))
    }

    /** A link to a place in a long quote opens the part with the text of that place, where a part ends too. */
    @Test
    fun anAnchorStaysWithTheTextAfterIt() {
        val lines = List(200) { p("Paragraph $it") }
        val note = Block.Anchor(listOf("note"))
        val missed = (0..200).filter { at ->
            val parts = BlockParts.of(listOf(Block.Quote(lines.take(at) + note + lines.drop(at))))
            val target = parts[BlockAnchors.resolve(parts, "note")!!] as Block.Quote
            // behind the last line there is none after it
            lines[minOf(at, 199)] !in target.blocks
        }
        assertEquals(emptyList(), missed)
    }

    @Test
    fun aPortionIsWhatCanBeDrawnAtOnce() {
        val body = List(2_000) { p("Paragraph $it") }
        assertEquals(BlockParts.PORTION, BlockParts.portion(body, 0))
        assertEquals(2 * BlockParts.PORTION, BlockParts.portion(body, BlockParts.PORTION))
        assertEquals(2_000, BlockParts.portion(body, 1_999))
        assertTrue(BlockParts.portion(List(1_000) { picture("$it") }, 0) in 20..50)
        val chips = Block.Paragraph(List(100) { Inline.Mention("alice") })
        assertTrue(BlockParts.portion(List(1_000) { chips }, 0) in 2..10)
        // one that is more than a portion on its own still shows
        assertEquals(1, BlockParts.portion(listOf(list(1_000), p("after")), 0))
    }

    /** The body as the reader sees it: a block with a cut edge and the one that goes on from it are one again. */
    private fun joined(blocks: List<Block>): List<Block> = blocks.fold(emptyList<Block>()) { out, next ->
        val last = out.lastOrNull()
        val one: Block? = when {
            last is Block.Quote && next is Block.Quote && goesOn(last.cut, next.cut) ->
                Block.Quote(joined(last.blocks + next.blocks), ends(last.cut, next.cut), last.rtl)
            last is Block.Table && next is Block.Table && goesOn(last.cut, next.cut) && last.whole === next.whole ->
                Block.Table(last.rows + next.rows, ends(last.cut, next.cut), last.whole, last.rtl)
            last is Block.ListBlock && next is Block.ListBlock && goesOn(last.cut, next.cut) -> {
                assertEquals(last.cut.itemBottom, next.cut.itemTop)
                val items = if (next.cut.itemTop) last.items.dropLast(1) + listOf(joined(last.items.last() + next.items.first())) + next.items.drop(1) else last.items + next.items
                assertEquals(last.start + items.size - next.items.size, next.start)
                Block.ListBlock(last.ordered, last.start, items, ends(last.cut, next.cut), last.rtl)
            }
            // a wrapper has no edge of its own: its parts are only blocks below each other
            last is Block.Container && next is Block.Container && last.style == next.style -> Block.Container(joined(last.blocks + next.blocks), last.style)
            else -> null
        }
        if (one == null) out + next else out.dropLast(1) + one
    }.map { if (it is Block.Table && it.cut == Block.Cut.None) it.copy(whole = null) else it }

    private fun goesOn(above: Block.Cut, below: Block.Cut) = above.bottom && below.top

    private fun ends(first: Block.Cut, last: Block.Cut) = Block.Cut(first.top, last.bottom, first.itemTop, last.itemBottom)

    private companion object {
        val CENTER = BlockStyle(BlockStyle.Align.Center)
    }
}
