package com.ecency.core.render

import com.ecency.core.render.methods.orFallback
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class RenderSafeTest {
    private val helper = RenderHelper("https://images.ecency.com")

    @Test
    fun normalBodiesRenderAsRenderPostBody() {
        for (body in listOf("Hello **world** @example-user #tag", "![](https://example.com/a.png)", "")) {
            assertEquals(helper.renderPostBody(body), helper.renderPostBodySafe(body))
        }
    }

    @Test
    fun blankResultForAContentBodyFallsBackToEscapedText() {
        // The sanitizer drops a style-only body entirely.
        val body = "<style>p{color:\"red\"}</style>\n<style>a & b</style>"
        assertTrue(helper.renderPostBody(body).isBlank())
        assertEquals("<p>&lt;style&gt;p{color:&quot;red&quot;}&lt;/style&gt;<br>&lt;style&gt;a &amp; b&lt;/style&gt;</p>", helper.renderPostBodySafe(body))
    }

    /** A body far past any real one: markdown up to a line end, what follows as typed, and nothing left out. */
    @Test
    fun theRestOfAVeryLongBodyShowsAsTyped() {
        val lines = 8_000
        val body = "Some **words** here.\n".repeat(lines) + "\nThe **end**.\n\nReally."
        val html = helper.renderPostBodySafe(body)
        assertTrue("Some <strong>words</strong> here." in html.take(100), html.take(100))
        assertTrue(html.endsWith("Some **words** here.</p><p>The **end**.</p><p>Really.</p>"), html.takeLast(100))
        assertEquals(lines, Regex("words").findAll(html).count())
        // the whole text, as "Copy text" takes it
        val text = helper.postBodySummary(body, 0)
        assertTrue(text.startsWith("Some words here. Some words"), text.take(100))
        assertTrue(text.endsWith("Really."), text.takeLast(100))
        assertEquals(lines, Regex("words").findAll(text).count())
    }

    /** Without a line end in its second half the part read as markdown ends between two words, and never inside a character. */
    @Test
    fun aVeryLongLineIsCutBetweenWords() {
        val limit = RenderHelper.MAX_BODY
        // one line end near the start, **words** up to a space some letters before the limit
        val start = ("First\n" + "**word** ".repeat(limit / 9)).take(limit - 4).substringBeforeLast(' ') + " "
        for (across in listOf("https://example.com/the/long/address/of/a/page", "\uD83D\uDE42".repeat(20))) {
            val body = "$start$across end" + " more".repeat(100)
            assertTrue(start.length < limit && limit < start.length + across.length)
            val html = helper.renderPostBodySafe(body)
            assertTrue("<strong>word</strong> <strong>word</strong>" in html.take(100), html.take(100))
            assertTrue("<p>$across end more" in html, html.takeLast(700))
            assertTrue(helper.postBodySummary(body, 0).contains("$across end more"))
        }
        // one word all through
        val smile = "x".repeat(limit - 1) + "\uD83D\uDE42"
        assertEquals(listOf(limit - 1, limit), listOf(smile, "x".repeat(limit + 1)).map(RenderHelper::readEnd))
    }

    @Test
    fun aPageThatOutgrowsItsTextShowsTheText() {
        val body = "[^a] ".repeat(20_000).trim() + "\n\n[^a]: note"
        val html = helper.renderPostBodySafe(body)
        assertTrue(html.startsWith("<p>[^a] [^a]"), html.take(100))
        assertTrue(html.endsWith("[^a]</p><p>[^a]: note</p>"), html.takeLast(100))
        assertEquals(body.length - "\n\n".length + 2 * "<p></p>".length, html.length)
    }

    /** An address longer than the picture proxy takes, or of several lines, is not read for what it points to; nothing of it is lost. */
    @Test
    fun anAddressTooLongToReadIsAPlainLink() {
        fun filled(start: String, length: Int) = start + "b".repeat(length - start.length)
        fun link(length: Int): Pair<String, String> {
            val address = filled("https://peakd.com/x/@alice/my-post?a=", length)
            return address to helper.renderPostBody("<a href=\"$address\">read</a>", true)
        }
        assertTrue("class=\"markdown-post-link\"" in link(2_048).second)
        val (address, page) = link(2_049)
        assertTrue("<a class=\"markdown-external-link\" data-href=\"$address\">read</a>" in page, page.take(300))
        val lines = helper.renderPostBody("<a href=\"https://3speak.tv/watch?v=alice/abc&#10;x\"><img src=\"https://example.com/t.png\"></a>", true)
        assertTrue("<a class=\"markdown-external-link\" data-href=\"https://3speak.tv/watch?v=alice/abc\nx\"><img " in lines, lines)
        fun player(length: Int) = helper.renderPostBody("<iframe src=\"${filled("https://www.youtube.com/embed/dQw4w9WgXcQ?a=", length)}\"></iframe>", true)
        assertTrue("<iframe src=\"https://www.youtube.com/embed/dQw4w9WgXcQ\"" in player(2_048), player(2_048).take(300))
        assertTrue("(Unsupported https://www.youtube.com/embed/dQw4w9WgXcQ?a=bb" in player(2_049), player(2_049).take(300))
    }

    @Test
    fun aDigitBetweenEntitiesStaysInTheSummary() {
        fun summary(body: String) = helper.postBodySummary(body, 200, RenderHelper.Platform.IOS)
        assertEquals("a & b < c & \u00A9", summary("a &amp; b &lt; c &amp; &copy;"))
        // digits between entities, and a zero-width space the author typed, are text
        assertEquals("\u00A9 a\u00A00\u00A0b", summary("&copy; a&nbsp;0&nbsp;b"))
        assertEquals("\u00A9 a\u200B23\u00A0b", summary("&copy; a\u200B23&nbsp;b"))
    }

    @Test
    fun aRenderThatFailsGivesItsFallback() {
        val read = runCatching { orFallback("text", "render.test") { throw NotImplementedError("a failure that is no Exception") } }
        assertEquals("text", read.getOrNull())
        // a cancelled render stops
        assertFailsWith<CancellationException> { orFallback("text", "render.test") { throw CancellationException("gone") } }
    }

    @Test
    fun bodiesThatAreOnlyABylineStayEmpty() {
        assertEquals("", helper.renderPostBodySafe("Posted using [Partiko Android](https://partiko.app/x)"))
    }
}
