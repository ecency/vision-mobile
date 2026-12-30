package com.ecency.core.render.blocks

/**
 * Both apps draw a body's blocks as they come on screen, each of them in one go on the main thread. A quote, list, table
 * or wrapper with very much in it therefore comes in parts: blocks of their own that read as one, with the numbering, the
 * columns and the margins of the whole ([Block.Cut], [Block.Table.Whole]).
 */
object BlockParts {
    /** The most a block draws in one go ([weight]): 120 list items or table cells of a line each, or 7 pictures. */
    private const val MAX_WHOLE = 120

    /** What a part of a longer one holds: little enough to come on screen while the reader scrolls. */
    internal const val PART = 40

    /** The most a table row holds before it goes on in rows below it: a layout table has whole columns of a post in one. */
    private const val MAX_ROW = 300

    /**
     * What a place that is not lazy (a comment on Android, an opened spoiler) draws at first, and with each tap on "More":
     * longer than comments get, and no more pictures (37) than a phone holds at a time.
     */
    internal const val PORTION = 600

    /** [blocks] as both apps draw them, the long ones in parts. A body without any is returned as it is. */
    fun of(blocks: List<Block>): List<Block> =
        if (blocks.all { weight(it) <= MAX_WHOLE }) blocks
        else blocks.flatMap { if (weight(it) <= MAX_WHOLE) listOf(it) else parts(it, PART) }

    /** How many of [parts] a place that is not lazy draws once the reader wants more than [shown]: a [PORTION], at least one. */
    fun portion(parts: List<Block>, shown: Int): Int {
        var room = PORTION
        var end = shown
        while (end < parts.size) {
            room -= weight(parts[end])
            if (room < 0 && end > shown) break
            end++
        }
        return end
    }

    /** About how much it takes to draw [block], a line of text being 1. A picture counts for its memory, a card and a player load something too. */
    internal fun weight(block: Block): Int = when (block) {
        is Block.Paragraph -> textWeight(block.inlines)
        is Block.Heading -> textWeight(block.inlines)
        is Block.Details -> textWeight(block.summary)
        is Block.Code -> 1 + block.text.length / 1_000
        is Block.Quote -> weight(block.blocks)
        is Block.Container -> weight(block.blocks)
        is Block.ListBlock -> block.items.sumOf { maxOf(1, weight(it)) }
        is Block.Table -> block.rows.sumOf(::weight)
        is Block.Image, is Block.ImageGrid, is Block.Video, is Block.PostPreview, is Block.SpeakAudio -> 16
        Block.Rule -> 1
        is Block.Anchor -> 0
    }

    private fun weight(blocks: List<Block>): Int = blocks.sumOf(::weight)

    private fun weight(row: Block.Table.Row): Int = row.cells.sumOf { maxOf(1, weight(it.blocks)) }

    private fun textWeight(inlines: List<Inline>): Int = 1 + letters(drawnInlines(inlines)) / 1_000

    /** The letters of a text; a chip and a piece in a style of its own as the number of letters that take as long. */
    private fun letters(inlines: List<Inline>): Int = inlines.sumOf {
        when (it) {
            is Inline.Text -> it.text.length + if (it.marks.isEmpty()) 0 else 300
            is Inline.Link -> letters(it.children)
            is Inline.Mention, is Inline.Tag -> 1_000
            Inline.LineBreak -> 25
        }
    }

    /** [block] in parts of about [room]; one that has no place to cut it at stays whole. */
    private fun parts(block: Block, room: Int): List<Block> = when (block) {
        is Block.Quote -> pieces(block.blocks, room).let { all -> all.mapIndexed { i, blocks -> Block.Quote(blocks, edges(i, all), block.rtl) } }
        is Block.Container -> pieces(block.blocks, room).map { block.copy(blocks = it) }
        is Block.ListBlock -> list(block, room)
        is Block.Table -> table(block, room)
        else -> listOf(block)
    }

    private fun list(block: Block.ListBlock, room: Int): List<Block> {
        /** Blocks of item [at], which came before ([rest]) or goes on after them ([goesOn]) when it is long itself. */
        class Piece(val at: Int, val blocks: List<Block>, val rest: Boolean, val goesOn: Boolean)

        val items = block.items.flatMapIndexed { at, item ->
            val all = pieces(item, room).ifEmpty { listOf(item) }
            all.mapIndexed { i, blocks -> Piece(at, blocks, rest = i > 0, goesOn = i < all.lastIndex) }
        }
        val all = runs(items, room) { maxOf(1, weight(it.blocks)) }
        return all.mapIndexed { i, part ->
            Block.ListBlock(
                block.ordered, block.start + part.first().at, part.map { it.blocks },
                edges(i, all).copy(itemTop = part.first().rest, itemBottom = part.last().goesOn), block.rtl,
            )
        }
    }

    private fun table(block: Block.Table, room: Int): List<Block> {
        val all = runs(block.rows.flatMap(::rows), room, ::weight)
        if (all.size == 1) return listOf(block)
        val whole = Block.Table.Whole(TableLayout.columns(block))
        return all.mapIndexed { i, rows -> Block.Table(rows, edges(i, all), whole, block.rtl) }
    }

    /** [row], or when it holds more than [MAX_ROW] the rows its cells go on in. */
    private fun rows(row: Block.Table.Row): List<Block.Table.Row> {
        if (weight(row) <= MAX_ROW) return listOf(row)
        val cells = row.cells.map { pieces(it.blocks, maxOf(1, PART / row.cells.size)) }
        return List(cells.maxOf { it.size }) { r ->
            Block.Table.Row(row.cells.mapIndexed { c, cell -> cell.copy(blocks = cells[c].getOrElse(r) { emptyList() }) })
        }
    }

    /** What is in a quote, a wrapper, a list item or a cell, for parts of about [room]; a long block in it is cut too. */
    private fun pieces(blocks: List<Block>, room: Int): List<List<Block>> =
        runs(blocks.flatMap { if (weight(it) <= room) listOf(it) else parts(it, room) }, room, ::weight)

    /** [all] in runs of at most [room], or of one that is heavier. What draws nothing (an anchor) stays with the one after it. */
    private fun <T> runs(all: List<T>, room: Int, weight: (T) -> Int): List<List<T>> {
        val out = ArrayList<MutableList<T>>()
        val undrawn = ArrayList<T>()
        var left = 0
        for (one in all) {
            val heavy = weight(one)
            undrawn += one
            if (heavy == 0) continue
            if (out.isEmpty() || heavy > left) {
                out += ArrayList<T>()
                left = room
            }
            out.last() += undrawn
            undrawn.clear()
            left -= heavy
        }
        when {
            undrawn.isEmpty() -> {}
            out.isEmpty() -> out += undrawn
            else -> out.last() += undrawn
        }
        return out
    }

    private fun edges(at: Int, all: List<*>) = Block.Cut(top = at > 0, bottom = at < all.lastIndex, itemTop = false, itemBottom = false)
}
