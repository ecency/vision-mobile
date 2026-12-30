package com.ecency.core.render.blocks

import kotlin.test.Test
import kotlin.test.assertEquals

/** A quote, list or table reads in the direction of its own text ([Block.Quote.rtl]), as render-helper 2.6.7 writes `dir`. */
class BlockDirectionTest {
    private fun build(html: String) = BlockBuilder.build(html)

    /** Every quote, list and table of [blocks] in their order, with what is set on it. */
    private fun directions(blocks: List<Block>): List<Pair<String, Boolean?>> = blocks.flatMap { b ->
        when (b) {
            is Block.Quote -> listOf("quote" to b.rtl) + directions(b.blocks)
            is Block.ListBlock -> listOf("list" to b.rtl) + directions(b.items.flatten())
            is Block.Table -> listOf("table" to b.rtl) + directions(b.rows.flatMap { r -> r.cells.flatMap { it.blocks } })
            is Block.Container -> directions(b.blocks)
            is Block.Details -> directions(b.blocks)
            else -> emptyList()
        }
    }

    @Test
    fun whatReadsAsItsPostDoesHasNoDirectionOfItsOwn() {
        assertEquals(setOf(null), directions(build(BlockInputs["rtl_blocks"])).map { it.second }.toSet())
        val english = "<blockquote><p>One</p><ul><li>two</li></ul></blockquote><table><tr><td>three</td></tr></table>"
        assertEquals(listOf("quote" to null, "list" to null, "table" to null), directions(build(english)))
    }

    @Test
    fun anArabicPartOfAnEnglishPostReadsFromTheRight() {
        assertEquals(listOf("list" to null, "quote" to true), directions(build(BlockInputs["rtl_in_ltr"])))
        val text = "\u0645\u0631\u062D\u0628\u0627"
        val parts = "<blockquote><p>$text</p></blockquote><ol><li>$text</li></ol><table><tr><td>1</td><td>$text</td></tr></table>"
        assertEquals(listOf("quote" to true, "list" to true, "table" to true), directions(build("<p>A text.</p>$parts")))
        assertEquals(listOf("quote" to null, "list" to null, "table" to null), directions(build("<p>$text</p>$parts")))
        // in a spoiler and in a centred part too
        assertEquals(listOf("quote" to true), directions(build("<p>A text.</p><details><summary>More</summary><blockquote>$text</blockquote></details>")))
        assertEquals(listOf("list" to true), directions(build("<p>A text.</p><div class=\"text-center\"><ul><li>$text</li></ul></div>")))
    }

    /** Its markers stay beside its texts: a list has a direction of its own only when all of it reads the other way. */
    @Test
    fun aListInTwoLanguagesReadsAsItsPostDoes() {
        val text = "\u0645\u0631\u062D\u0628\u0627"
        assertEquals(listOf("list" to null), directions(build("<p>$text</p><ul><li>Hive $text</li><li>$text</li></ul>")))
        assertEquals(listOf("list" to null), directions(build("<p>A text.</p><ol><li>$text</li><li>Hive</li></ol>")))
        // a number has no direction
        assertEquals(listOf("list" to true), directions(build("<p>A text.</p><ul><li>7</li><li>$text</li></ul>")))
    }

    @Test
    fun aPartWithoutLettersReadsAsWhatIsAroundIt() {
        val text = "\u05E9\u05DC\u05D5\u05DD"
        val inner = "<table><tr><td>12</td><td>3.50</td></tr></table>"
        assertEquals(listOf("quote" to true, "table" to null, "quote" to false, "table" to null), directions(build("<p>A text.</p><blockquote><p>$text</p>$inner<blockquote><p>Hive</p>$inner</blockquote></blockquote>")))
        // a mention says nothing of the language of its text
        assertEquals(listOf("list" to true), directions(build("<p>A text.</p><ul><li><a class=\"markdown-author-link\" data-author=\"spike-user\">@spike-user</a> $text</li></ul>")))
    }

    /** Most pictures are described by the name of their file, which no reader sees. */
    @Test
    fun aPicturesDescriptionDecidesNoDirection() {
        val picture = "<p><img src=\"https://images.ecency.com/p/abc\" alt=\"photo.jpg\" /></p>"
        val text = "<p>\u0645\u0631\u062D\u0628\u0627</p>"
        assertEquals(true, build(picture + text).isRtlContent())
        assertEquals(listOf("quote" to true), directions(build("<p>A text.</p><blockquote>$picture$text</blockquote>")))
    }
}
