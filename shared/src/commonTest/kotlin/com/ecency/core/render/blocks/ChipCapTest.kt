package com.ecency.core.render.blocks

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/**
 * Sentry (iOS app hang in the paragraph's layout): a paragraph tagging thousands of accounts draws them as links. The
 * styled pieces of a paragraph have a limit too; the later ones draw plain.
 */
class ChipCapTest {
    private fun mentions(n: Int): List<Inline> = (1..n).flatMap { listOf(Inline.Mention("user$it"), Inline.Text(" ")) }

    @Test
    fun aParagraphWithinTheCapKeepsItsChips() {
        val inlines = mentions(MAX_PARAGRAPH_CHIPS - 1) + Inline.Tag("hive")
        assertSame(inlines, chipsCapped(inlines))
    }

    @Test
    fun pastTheCapEveryMentionAndTagIsALink() {
        val inlines = listOf(Inline.Text("Hi ")) + mentions(MAX_PARAGRAPH_CHIPS) + Inline.Link(LinkTarget.External("https://ecency.com"), listOf(Inline.Tag("hive", "trending")))
        val capped = chipsCapped(inlines)
        assertEquals(Inline.Text("Hi "), capped.first())
        assertEquals(Inline.Link(LinkTarget.Author("user1"), listOf(Inline.Text("@user1"))), capped[1])
        assertEquals(Inline.Text(" "), capped[2])
        // a tag inside a link stays inside it, as its text
        assertEquals(Inline.Link(LinkTarget.External("https://ecency.com"), listOf(Inline.Text("#hive"))), capped.last())
        assertEquals(0, capped.count { it is Inline.Mention || it is Inline.Tag })
        assertEquals(inlines.plainText(), capped.plainText())
    }

    private fun styled(n: Int): List<Inline> = (1..n).flatMap { listOf(Inline.Text("word$it", setOf(Inline.Mark.Italic)), Inline.Text(" ")) }

    @Test
    fun aParagraphKeepsTheStylesOfItsFirstPieces() {
        val within = styled(MAX_PARAGRAPH_STYLES)
        assertSame(within, drawnInlines(within))
        val link = Inline.Link(LinkTarget.External("https://ecency.com"), listOf(Inline.Text("a bold link", setOf(Inline.Mark.Bold))))
        val drawn = drawnInlines(within + styled(2) + link)
        assertEquals(within, drawn.take(within.size))
        // the pieces after them are plain, a link stays one
        val rest = listOf(Inline.Text("word1"), Inline.Text(" "), Inline.Text("word2"), Inline.Text(" "), link.copy(children = listOf(Inline.Text("a bold link"))))
        assertEquals(rest, drawn.drop(within.size))
    }
}
