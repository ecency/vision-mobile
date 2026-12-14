package com.ecency.core.render.blocks

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/** Sentry (iOS app hang in the paragraph's layout): a paragraph tagging thousands of accounts draws them as links. */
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

    /** Sentry ECENCY-MOBILE-42A (Android ANR styling 2,257 link annotations): past the cap, links stop at the cap. */
    @Test
    fun pastTheCapAParagraphGainsNoMoreLinksThanTheCap() {
        val inlines = mentions(2257) + Inline.Tag("hive")
        val capped = chipsCapped(inlines)
        assertEquals(MAX_PARAGRAPH_CHIPS, capped.count { it is Inline.Link })
        assertEquals(Inline.Link(LinkTarget.Author("user$MAX_PARAGRAPH_CHIPS"), listOf(Inline.Text("@user$MAX_PARAGRAPH_CHIPS"))), capped[2 * (MAX_PARAGRAPH_CHIPS - 1)])
        assertEquals(Inline.Text("@user${MAX_PARAGRAPH_CHIPS + 1}"), capped[2 * MAX_PARAGRAPH_CHIPS])
        assertEquals(Inline.Text("#hive"), capped.last())
        assertEquals(0, capped.count { it is Inline.Mention || it is Inline.Tag })
        assertEquals(inlines.plainText(), capped.plainText())
    }
}
