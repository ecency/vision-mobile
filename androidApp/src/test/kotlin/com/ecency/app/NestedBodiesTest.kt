package com.ecency.app

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.ecency.app.render.PostActions
import com.ecency.app.render.PostBody
import com.ecency.app.ui.CommentView
import com.ecency.app.ui.PostScreenActions
import com.ecency.core.api.model.Post
import com.ecency.core.app.CommentItem
import com.ecency.core.app.PostCard
import com.ecency.core.render.blocks.Block
import com.ecency.core.render.blocks.BlockBuilder
import com.ecency.core.render.blocks.BlockParts
import com.ecency.core.render.blocks.BodyRoom
import com.ecency.core.render.blocks.BuildOptions
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Quotes, lists, tables, spoilers and centred parts inside each other, around everything else a body holds. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h2000dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE) // real text sizes
class NestedBodiesTest {
    @get:Rule
    val compose = createComposeRule()

    private var drawn by mutableStateOf(emptyList<Block>() to 0.dp)

    /** Every picture loads, 1200 by 800, with no network. */
    @Before
    fun pictures() {
        val picture = object : coil3.intercept.Interceptor {
            override suspend fun intercept(chain: coil3.intercept.Interceptor.Chain): coil3.request.ImageResult =
                coil3.request.SuccessResult(image = coil3.ColorImage(0, width = 1200, height = 800), request = chain.request)
        }
        coil3.SingletonImageLoader.setUnsafe { ctx -> coil3.ImageLoader.Builder(ctx).components { add(picture) }.build() }
    }

    @After
    fun reset() = coil3.SingletonImageLoader.reset()

    private val around = mapOf<String, (String) -> String>(
        "quote" to { "<blockquote>$it</blockquote>" },
        "list" to { "<ol start=\"98\"><li>$it</li><li>98</li></ol>" },
        "table" to { "<table><tr><th>One</th><th>Two</th></tr><tr><td>$it</td><td>side</td></tr></table>" },
        "spoiler" to { "<details><summary>Open</summary>$it</details>" },
        "centred part" to { "<center>$it</center>" },
    )

    private fun leaves(text: String) = "<p>$text <a href=\"https://example.com/page\">$text</a> " +
        "<a class=\"markdown-author-link\" data-author=\"alice\">@alice</a> <a class=\"markdown-tag-link\" data-tag=\"hive\">#hive</a></p>" +
        "<img src=\"https://images.ecency.com/p/one.png\"><h2>$text</h2><pre><code>val x = 1</code></pre>" +
        "<p><a class=\"markdown-post-link\" data-is-inline=\"true\" data-author=\"alice\" data-permlink=\"a-post\">@alice/a-post</a></p>" +
        "<p><img src=\"https://images.ecency.com/p/two.png\"></p><p><img src=\"https://images.ecency.com/p/three.png\"></p>" +
        "<iframe src=\"https://www.youtube.com/embed/dQw4w9WgXcQ\"></iframe><hr>"

    /** [names] around each other in turn, [levels] deep, [text] at every level and the leaves inside. */
    private fun body(names: List<String>, levels: Int, text: String) =
        (levels - 1 downTo 0).fold(leaves(text)) { inner, level -> around.getValue(names[level % names.size])("<p>$text</p>$inner") }

    /** Each kind in itself, each two in turn, and all of them. */
    private val nestings = around.keys.flatMap { a -> around.keys.map { b -> listOf(a, b).distinct() } } + listOf(around.keys.toList())

    /** A post, a wave and a third level reply on screens 360 and 320 dp wide. */
    private val places = listOf(328, 284, 196, 288, 244, 156)

    /** The narrowest windows leave next to no room. */
    private val narrow = listOf(40, -20)

    /** A player stands below a body only. */
    private val audio = Block.SpeakAudio("", 83_000, List(48) { 0.5 })

    /** Draws [html] as wide as [width], its spoilers open. */
    private fun draw(html: String, width: Int) {
        compose.runOnIdle { drawn = BlockParts.of(BlockBuilder.build(html, BuildOptions(waves = true)) + audio) to width.dp }
        var open = 0
        while (true) {
            val spoilers = compose.onAllNodes(hasText("Open") and hasClickAction())
            if (spoilers.fetchSemanticsNodes().size <= open) break
            spoilers[open++].performSemanticsAction(SemanticsActions.OnClick)
        }
        // what stands innermost
        for (tag in listOf("post-link-card", "video")) compose.onAllNodesWithTag(tag).assertCountEquals(1)
    }

    /** The drawn texts with a word in two, or outside of a table ([inTable]) on several lines of less than a readable width. */
    private fun unreadable(inTable: Boolean): List<String> =
        compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult)).fetchSemanticsNodes().mapNotNull { node ->
            val layout = mutableListOf<TextLayoutResult>().also { node.config[SemanticsActions.GetTextLayoutResult].action!!(it) }.single()
            val text = layout.layoutInput.text
            val broken = (0 until layout.lineCount - 1).map(layout::getLineEnd).any { text[it - 1].isLetterOrDigit() && text[it].isLetterOrDigit() }
            val room = with(compose.density) { layout.layoutInput.constraints.maxWidth.toDp() }
            if (broken || (!inTable && layout.lineCount > 1 && room < BodyRoom.LEAST.dp)) "'$text' in $room" else null
        }

    @Test
    fun whateverStandsInWhatIsDrawn() {
        compose.setContent {
            val (blocks, width) = drawn
            key(drawn) { Column(Modifier.verticalScroll(rememberScrollState())) { PostBody(blocks, width, PostActions()) } }
        }
        // 22 is more than the builder keeps as frames (`BlockBuilder.MAX_LEVELS`)
        for (names in nestings) for (levels in listOf(3, 22)) for (text in listOf("Some words here", "بعض الكلمات هنا")) for (width in places + narrow) {
            val body = "$names, $levels deep, $width wide, \"$text\""
            val failed = runCatching { draw(body(names, levels, text), width) }.exceptionOrNull()
            assertEquals(body, null, failed)
            if (width in places) assertEquals(body, emptyList<String>(), unreadable(inTable = "table" in names))
        }
    }

    private fun left(text: String): Dp = compose.onNodeWithText(text).getBoundsInRoot().left

    /** Where a quote's bar or an item's marker would leave the text too little, it stands in the room around it. */
    @Test
    fun aQuoteOrListWithoutRoomShowsWhatItHolds() {
        val item = "<ol start=\"7\"><li>first</li><li><blockquote>second</blockquote></li></ol><blockquote>third</blockquote>"
        compose.setContent { PostBody(drawn.first, drawn.second, PostActions()) }
        compose.runOnIdle { drawn = BlockBuilder.build(item) to 170.dp }
        compose.onNodeWithText("7.").assertExists()
        assertEquals(listOf(30.dp, 45.dp, 15.dp), listOf(left("first"), left("second"), left("third")))
        compose.runOnIdle { drawn = BlockBuilder.build(item) to 134.dp }
        assertEquals("the quotes go first", listOf(30.dp, 30.dp, 0.dp), listOf(left("first"), left("second"), left("third")))
        compose.runOnIdle { drawn = BlockBuilder.build(item) to 119.dp }
        assertEquals(List(4) { 0.dp }, listOf("7. first", "8.", "second", "third").map(::left))
        // a long number takes more than the box
        compose.runOnIdle { drawn = BlockBuilder.build("<ol start=\"12345\"><li>first</li></ol>") to 130.dp }
        assertEquals(0.dp, left("12345. first"))
    }

    /** A table's columns get as wide as what is in them needs, so a quote or list in a cell keeps its bar and markers in a narrow column too. */
    @Test
    fun aQuoteInATableCellKeepsItsBar() {
        val quote = "<blockquote>one</blockquote>"
        compose.setContent { PostBody(drawn.first, drawn.second, PostActions()) }
        val cells = mapOf(
            quote to 25.dp, "<center>$quote</center>" to 25.dp, "<details><summary>Open</summary>$quote</details>" to 25.dp,
            "<blockquote>$quote</blockquote>" to 40.dp, "<ul><li>$quote</li></ul>" to 55.dp, "<ul><li><ul><li>one</li></ul></li></ul>" to 70.dp,
        )
        for ((cell, x) in cells) {
            compose.runOnIdle { drawn = BlockBuilder.build("<table><tr><td>$cell</td><td>two</td></tr></table>") to 200.dp }
            if ("Open" in cell) compose.onNode(hasText("Open") and hasClickAction()).performSemanticsAction(SemanticsActions.OnClick)
            assertEquals(cell, x, left("one"))
        }
    }

    /** A comment of [level] with [html] for its body. */
    @Composable
    private fun Comment(html: String, level: Int, width: Dp) {
        val post = Post(author = "alice", permlink = "re", body = "Some words here")
        val card = PostCard(post.key, "alice", "", 50, "", "", null, "", 0, "", null, null, 0.0, "", false, 0, 0, false, false, false, false, emptyList(), null)
        val actions = PostScreenActions({}, {}, {}, {}, {}, {}, PostActions())
        Box(Modifier.width(width)) { CommentView(CommentItem(post, level, false, false, card, BlockBuilder.build(html)), 0, width, false, actions) }
    }

    /** What stands beside the avatar gets the width that is there: a table that just fills it keeps its words whole. */
    @Test
    fun aTableInACommentIsAsWideAsTheComment() {
        compose.setContent { Comment("<table><tr><td>Photographers</td><td>Counterproductive</td></tr></table>", 1, 328.dp) }
        compose.onNodeWithText("Photographers").assertExists()
        assertEquals(emptyList<String>(), unreadable(inTable = true))
    }

    /** A third level reply: moved in by 88 on a phone, by less in a narrow window, where its text keeps a readable width. */
    @Test
    fun aReplyInANarrowWindowIsMovedInLess() {
        var width by mutableStateOf(328.dp)
        compose.setContent { Comment("<p>Some words here</p>", 3, width) }
        assertEquals(88.dp + 48.dp, left("Some words here"))
        width = 188.dp
        assertEquals(50.dp + 48.dp, left("Some words here"))
    }
}
