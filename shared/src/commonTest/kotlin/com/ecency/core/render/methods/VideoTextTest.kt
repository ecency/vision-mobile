package com.ecency.core.render.methods

import com.ecency.core.render.RenderHelper
import com.ecency.core.render.blocks.Block
import com.ecency.core.render.blocks.BlockBuilder
import com.ecency.core.render.blocks.Inline
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Video addresses in the text of an HTML block, where markdown makes no links of them. */
class VideoTextTest {
    private val helper = RenderHelper("https://i.ecency.com")
    private val one = "dQw4w9WgXcQ"
    private val two = "a-b_c-d_e-f"

    /** What [text] shows in a `<div>`: its words, and a player as its video and the second it starts at. */
    private fun shown(text: String): List<String> = BlockBuilder.build(helper.renderPostBody("<div>\n$text\n</div>", true)).map { block ->
        when (block) {
            is Block.Video -> "${block.youtubeId} at ${block.startSeconds}"
            is Block.Paragraph -> block.inlines.joinToString("") { (it as Inline.Text).text }
            else -> block.toString()
        }
    }

    @Test
    fun everyVideoAddressOfATextIsAPlayer() {
        assertEquals(listOf("$one at 0", "$two at 0"), shown("https://youtu.be/$one https://www.youtube.com/watch?v=$two"))
        assertEquals(
            listOf("first", "$one at 90", "second", "$two at 65", "last"),
            shown("first https://youtu.be/$one?t=90 second\nhttps://www.youtube.com/watch?v=$two&t=1m5s last"),
        )
        assertEquals(List(5) { "$one at 0" }, shown("https://youtube.com/shorts/$one\n".repeat(5)))
    }

    /** The words and links around it stay, on its line and on the next. */
    @Test
    fun aVideoAddressEndsAtTheNextSpace() {
        val page = "https://author.example/about/some-long-page"
        for (gap in listOf(" ", "\n", "\r\n  ", "\u00A0")) {
            assertEquals(listOf("$one at 0", "$page more"), shown("https://www.youtube.com/watch?v=$one$gap$page more"), "gap ${gap.map { it.code }}")
            assertEquals(listOf("https://www.youtube.com/@channel", "$one at 0"), shown("https://www.youtube.com/@channel${gap}https://youtu.be/$one"), "gap ${gap.map { it.code }}")
        }
        assertEquals(listOf("https://www.youtube.com/@channel and $page"), shown("https://www.youtube.com/@channel and $page"))
    }

    /** Any text of words and addresses shows what each of them shows alone, and nothing else. */
    @Test
    fun aTextShowsWhatItsWordsShowAlone() {
        val addresses = listOf("https://youtu.be/$one", "https://www.youtube.com/watch?v=$two", "http://m.youtube.com/shorts/$one", "youtube.com/embed/$two", "https://www.youtube.com/@channel")
        val parts = addresses + addresses + listOf(
            "https://", "www.", "youtube.com/", "YouTube.com/", "youtu.be/", "youtu", "watch?v=", "&v=", "v/", "shorts/", one, two,
            "/", "?", "&", "?t=90", "&t=1m5s", "&start=7", "(", ")", ".", ",", "a", "b/c", "author.example/", "some-long-page",
        )
        val spaces = listOf(" ", " ", "\n", "\t", " \n ", "\u00A0", "\u2028", "\u3000")
        val space = Regex("[\\s\\u00A0\\u2028\\u3000]+")
        // where a picture stands in the page decides how it is loaded, not what it is
        val thumbnail = Regex("(<img class=\"no-replace video-thumbnail\")(?: loading=\"lazy\")?( src=\"[^\"]*\")[^>]*>")
        fun page(text: String) = helper.renderPostBody("<div>$text</div>", true).removeSurrounding("<div>", "</div>").replace(thumbnail, "$1$2>").replace(space, " ")
        val rnd = Random(3)
        var several = 0
        repeat(3_000) {
            val words = List(1 + rnd.nextInt(6)) { buildString { repeat(1 + rnd.nextInt(3)) { append(parts.random(rnd)) } } }
            val alone = words.map(::page)
            if (alone.count { "data-youtube" in it } > 1) several++
            assertEquals(alone.joinToString(" "), page(words.reduce { a, b -> a + spaces.random(rnd) + b }), "$words")
        }
        assertTrue(several > 500, "$several")
    }
}
