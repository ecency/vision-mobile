package com.ecency.core.render.blocks

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/** Sentry (iOS app hang in the paragraph's layout): a paragraph tagging thousands of accounts draws them as links. */
class ChipCapTest {
    private fun mentions(n: Int): List<Inline> = (1..n).flatMap { listOf(Inline.Mention("user$it"), Inline.Text(" ")) }

    private fun links(list: List<Inline>): Int = list.sumOf { if (it is Inline.Link) 1 + links(it.children) else 0 }

    @Test
    fun aParagraphWithinTheCapKeepsItsChips() {
        val inlines = mentions(MAX_PARAGRAPH_CHIPS - 1) + Inline.Tag("hive")
        assertSame(inlines, chipsCapped(inlines))
    }

    @Test
    fun pastTheCapEveryMentionAndTagIsALink() {
        val inlines = listOf(Inline.Text("Hi "), Inline.Link(LinkTarget.External("https://ecency.com"), listOf(Inline.Tag("hive", "trending")))) +
            mentions(MAX_PARAGRAPH_CHIPS)
        val capped = chipsCapped(inlines)
        assertEquals(Inline.Text("Hi "), capped.first())
        // a tag inside a link stays inside it, as its text
        assertEquals(Inline.Link(LinkTarget.External("https://ecency.com"), listOf(Inline.Text("#hive"))), capped[1])
        assertEquals(Inline.Link(LinkTarget.Author("user1"), listOf(Inline.Text("@user1"))), capped[2])
        assertEquals(Inline.Text(" "), capped[3])
        assertEquals(0, capped.count { it is Inline.Mention || it is Inline.Tag })
        assertEquals(MAX_PARAGRAPH_LINKS, links(capped))
        assertEquals(inlines.plainText(), capped.plainText())
    }

    /** Sentry ECENCY-MOBILE-42G (Android ANR in Compose's link styling): past the link cap the rest draw as text. */
    @Test
    fun aParagraphTaggingThousandsDrawsAtMostTheLinkCap() {
        val inlines = mentions(2257)
        val capped = chipsCapped(inlines)
        assertEquals(MAX_PARAGRAPH_LINKS, links(capped))
        assertEquals(0, capped.count { it is Inline.Mention || it is Inline.Tag })
        assertEquals(Inline.Link(LinkTarget.Author("user1"), listOf(Inline.Text("@user1"))), capped[0])
        assertEquals(Inline.Text("@user2257"), capped[capped.size - 2])
        assertEquals(inlines.plainText(), capped.plainText())
    }

    @Test
    fun pastTheLinkCapTheParagraphsOwnLinksDrawAsTheirTextAndChipsStay() {
        val inlines = (1..MAX_PARAGRAPH_LINKS + 5).flatMap {
            listOf(Inline.Link(LinkTarget.External("https://ecency.com/$it"), listOf(Inline.Text("l$it", setOf(Inline.Mark.Bold)))), Inline.Text(" "))
        } + Inline.Mention("alice")
        val capped = chipsCapped(inlines)
        assertEquals(MAX_PARAGRAPH_LINKS, links(capped))
        assertEquals(Inline.Text("l${MAX_PARAGRAPH_LINKS + 1}", setOf(Inline.Mark.Bold)), capped[2 * MAX_PARAGRAPH_LINKS])
        assertEquals(Inline.Mention("alice"), capped.last())
        assertEquals(inlines.plainText(), capped.plainText())
    }
}
