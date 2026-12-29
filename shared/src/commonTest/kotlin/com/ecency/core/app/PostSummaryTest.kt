package com.ecency.core.app

import com.ecency.core.api.broadcast.codePointCount
import com.ecency.core.api.model.Post
import com.ecency.core.api.model.PostMetadata
import com.ecency.core.render.RenderHelper
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** RN `utils/postSummary.test.ts`, on the app's own renderer: the text under a title on feed cards, link cards and a comment's parent. */
class PostSummaryTest {
    private val length = PostBodyRenderer.SUMMARY_LENGTH

    /** What a client that copies the whole post into `description` publishes. */
    private val markdown = """
        https://youtu.be/abc123

        ![Image](https://images.hive.blog/cover.png)

        # Dev Update

        ## Inbox Rendering Fix

        * Fixed an issue where text lines could appear in the **wrong order** on the Inbox page.
        * Added **preLinkMentions** processing to **hiveBodyRenderer.ts**.

        | | |
        |---|---|
        | [![](https://images.hive.blog/a.png)](https://example.com/) | [Docs](https://x.io/d) |
    """.trimIndent().repeat(6)

    private val chinese = "這是一段完全沒有空格的中文描述文字".repeat(20)

    private fun summary(description: JsonElement?, body: String = "Plain body text for the fallback."): String {
        val metadata = PostMetadata.parse(buildJsonObject { description?.let { put("description", it) } })
        val post = Post(author = "alice", permlink = "p", body = body, metadata = metadata)
        val (android, ios) = RenderHelper.Platform.entries.filter { it != RenderHelper.Platform.WEB }.map { RenderHelperPostBodyRenderer(platform = it).summary(post) }
        assertEquals(android, ios)
        return android
    }

    private fun described(description: String) = summary(JsonPrimitive(description))

    @Test
    fun theAuthorsDescriptionIsTheSummary() {
        assertEquals("Author summary", described("  Author summary  "))
    }

    @Test
    fun aWholePostInTheDescriptionBecomesPlainTextOfTheSameLength() {
        val text = described(markdown)
        // postBodySummary's joiner may overshoot the cap by one word, never by more
        assertTrue(text.length <= length + 10, "${text.length}")
        assertTrue(text.startsWith("Dev Update Inbox Rendering Fix"), text)
        assertTrue(!Regex("[#*|]|!\\[|http").containsMatchIn(text), text)
    }

    /** RN cuts only a description this way; here a body too, so its card is not left without text. */
    @Test
    fun textWithoutSpacesIsCutByCharacter() {
        assertEquals(chinese.take(length), described(chinese))
        assertEquals(chinese.take(length), summary(null, body = "# \n\n$chinese"))
        val party = "\uD83C\uDF89"
        assertEquals(party.repeat(length), described(party.repeat(400)))
        assertEquals(length, summary(null, body = party.repeat(400)).codePointCount())
        // some words before the long run: the words that fit, as before
        assertEquals("今日 晴れ", summary(null, body = "今日 晴れ $chinese"))
    }

    @Test
    fun aDescriptionThatSaysNothingLeavesTheBody() {
        val nothing = listOf(null, buildJsonObject { put("en", JsonPrimitive("nope")) }, JsonPrimitive(7), JsonPrimitive("   "), JsonPrimitive("![](https://images.hive.blog/x.png)"))
        for (description in nothing) assertEquals("Plain body text for the fallback.", summary(description), "$description")
        assertEquals("Body heading here", summary(null, body = "## Body **heading** here"))
        assertEquals("", summary(null, body = "![](https://images.hive.blog/x.png)"))
    }
}
