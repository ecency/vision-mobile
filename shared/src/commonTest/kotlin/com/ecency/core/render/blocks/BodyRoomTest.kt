package com.ecency.core.render.blocks

import kotlin.test.Test
import kotlin.test.assertEquals

class BodyRoomTest {
    /** How many frames of [take] are drawn inside each other in [room]. */
    private fun levels(room: Double, take: Double): Int = generateSequence(room) { it - take }.takeWhile { BodyRoom.fits(take, it) }.take(50).count()

    /** A post, a comment and a wave, and a third level reply, on screens 360 and 320 dp wide. */
    @Test
    fun quotesAndListsAreDrawnWhileTheirTextKeepsAReadableWidth() {
        val widths = listOf(328.0, 288.0, 284.0, 244.0, 196.0, 156.0)
        assertEquals(listOf(5, 4, 4, 3, 2, 1), widths.map { levels(it, BodyRoom.QUOTE) })
        assertEquals(listOf(7, 6, 6, 5, 3, 2), widths.map { levels(it, BodyRoom.LIST) })
        assertEquals(listOf(0, 0), listOf(100.0, -10.0).map { levels(it, BodyRoom.LIST) })
    }

    @Test
    fun aReplyIsMovedInAsFarAsItsTextAllows() {
        assertEquals(88.0, BodyRoom.indent(88.0, room = 244.0), "a third level reply on a small phone")
        assertEquals(54.0, BodyRoom.indent(88.0, room = 144.0), "in a narrow window")
        assertEquals(0.0, BodyRoom.indent(88.0, room = 60.0))
    }

    @Test
    fun anItemWithoutAMarkerBoxStartsWithItsMarker() {
        val text = Block.Paragraph(listOf(Inline.Text("text")), BlockStyle(BlockStyle.Align.Center))
        val title = Block.Heading(2, listOf(Inline.Text("title")))
        val place = Block.Anchor(listOf("note"))
        assertEquals(listOf(text.copy(inlines = listOf(Inline.Text("7. ")) + text.inlines), Block.Rule), BodyRoom.marked(listOf(text, Block.Rule), "7."))
        assertEquals(listOf(place, title.copy(inlines = listOf(Inline.Text("7. ")) + title.inlines)), BodyRoom.marked(listOf(place, title), "7."))
        val own = Block.Paragraph(listOf(Inline.Text("7.")))
        assertEquals(listOf(own, Block.Quote(listOf(text))), BodyRoom.marked(listOf(Block.Quote(listOf(text))), "7."))
        assertEquals(listOf<Block>(own), BodyRoom.marked(emptyList(), "7."))
    }
}
