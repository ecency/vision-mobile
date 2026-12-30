package com.ecency.app

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.layout.onSizeChanged
import com.ecency.app.render.PostActions
import com.ecency.app.render.PostBody
import com.ecency.core.render.blocks.Block
import com.ecency.core.render.blocks.Inline
import com.ecency.core.render.blocks.LinkTarget
import com.ecency.core.render.blocks.BlockBuilder
import com.ecency.core.render.blocks.SampleHtml
import android.graphics.drawable.Animatable
import android.graphics.drawable.ColorDrawable
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.TextAlign
import androidx.test.core.app.ApplicationProvider
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.asImage
import coil3.intercept.Interceptor
import coil3.request.ImageResult
import coil3.request.SuccessResult
import com.ecency.app.render.RevealedImages
import com.ecency.app.render.paragraphAlign
import com.ecency.core.render.blocks.BlockStyle
import java.util.Collections
import androidx.compose.ui.test.performSemanticsAction
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PostBodyTest {
    @get:Rule
    val compose = createComposeRule()

    private val taps = mutableListOf<LinkTarget>()
    private val actions = PostActions(onLink = { taps += it })

    @Test
    fun mentionAndTagChipsRouteToProfileAndTag() {
        val blocks = listOf(Block.Paragraph(listOf(Inline.Text("Hi "), Inline.Mention("ecency"), Inline.Text(" "), Inline.Tag("hive"))))
        compose.setContent { PostBody(blocks, 360.dp, actions) }
        compose.onNodeWithTag("chip:@ecency").performClick()
        compose.onNodeWithTag("chip:#hive").performClick()
        assertEquals(listOf(LinkTarget.Author("ecency"), LinkTarget.Tag("hive", null)), taps)
    }

    /** The third level's square is drawn as text (U+FE0E asks for it), not as a coloured picture. */
    @Test
    fun theThirdLevelOfAListHasATextMark() {
        val body = BlockBuilder.build("<ul><li>one<ul><li>two<ul><li>three</li></ul></li></ul></li></ul>")
        compose.setContent { PostBody(body, 360.dp, actions) }
        for (mark in listOf("\u2022", "\u25E6", "\u25AA\uFE0E")) compose.onNodeWithText(mark, useUnmergedTree = true).assertExists()
    }

    @Test
    fun videoThumbnailOpensTheYoutubePlayer() {
        val blocks = listOf(Block.Video("https://www.youtube.com/embed/abc", null, youtubeId = "abc", startSeconds = 42))
        compose.setContent { PostBody(blocks, 360.dp, actions) }
        compose.onNodeWithTag("video").performClick()
        assertEquals(listOf(LinkTarget.Youtube("abc", 42)), taps)
    }

    @Test
    fun imageInsideALinkFollowsTheLinkInsteadOfOpeningTheViewer() {
        val viewed = mutableListOf<String>()
        val link = LinkTarget.External("https://example.com")
        val blocks = listOf(Block.Image("https://example.com/a.png", null, link))
        compose.setContent { PostBody(blocks, 360.dp, PostActions(onLink = { taps += it }, onImage = { url, _ -> viewed += url })) }
        compose.onNodeWithTag("image").performClick()
        assertEquals(listOf(link), taps)
        assertEquals(emptyList<String>(), viewed)
    }

    @Test
    fun samplePostRendersEveryBlockKindFromHtml() {
        compose.setContent { HomeScreen(actions = actions) }
        compose.scrollListTo("post", hasTestTag("video"))
        compose.onNodeWithTag("video").performClick()
        compose.scrollListTo("post", androidx.compose.ui.test.hasText("some-post"))
        compose.onNodeWithText("some-post").performClick()
        assertEquals(listOf(LinkTarget.Youtube("dQw4w9WgXcQ", 0), LinkTarget.Post("ecency", "some-post")), taps)
        assertEquals(true, BlockBuilder.build(SampleHtml.POST).size > 10)
    }

    /** Every URL Coil is asked for; answers each with an animated drawable so no network is used. */
    private val requested = Collections.synchronizedList(mutableListOf<String>())
    /** The size Coil decodes each request at, by URL. */
    private val sizes = java.util.concurrent.ConcurrentHashMap<String, coil3.size.Size>()

    private class FakeAnimated : ColorDrawable(0xFF336699.toInt()), Animatable {
        override fun start() {}
        override fun stop() {}
        override fun isRunning() = true
    }

    @Before
    fun fakeImageLoader() {
        RevealedImages.clear()
        // another test class may have run the real probe in this process (Robolectric decodes no AVIF): these tests
        // stand for a device whose probe found AVIF, unless they say otherwise
        AvifProbe.override(true)
        avifPrefs().edit().clear().commit()
        val recorder = object : Interceptor {
            override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
                requested += chain.request.data.toString()
                sizes[chain.request.data.toString()] = chain.size
                return SuccessResult(image = FakeAnimated().asImage(), request = chain.request)
            }
        }
        SingletonImageLoader.setUnsafe { ctx -> ImageLoader.Builder(ctx).components { add(recorder) }.build() }
        ApplicationProvider.getApplicationContext<android.content.Context>()
    }

    @After
    fun resetImageLoader() {
        SingletonImageLoader.reset()
        RevealedImages.clear()
    }

    private fun waitForRequest(url: String) = runCatching { compose.await("url in requested", boundMillis = 5_000) { url in requested } }
        .getOrElse { throw AssertionError("$url not requested, saw $requested", it) }

    @Test
    fun mentionChipLoadsTheSmallAvatarAndTagChipHasNone() {
        val blocks = listOf(Block.Paragraph(listOf(Inline.Mention("alice"), Inline.Text(" "), Inline.Tag("hive"))))
        compose.setContent { PostBody(blocks, 360.dp, actions) }
        compose.onNodeWithTag("chip-avatar:https://images.ecency.com/u/alice/avatar/small", useUnmergedTree = true).assertExists()
        waitForRequest("https://images.ecency.com/u/alice/avatar/small")
        val avatars = compose.onAllNodes(hasTestTagStartingWith("chip-avatar:"), useUnmergedTree = true).fetchSemanticsNodes()
        assertEquals(1, avatars.size)
    }

    @Test
    fun justifyHoldsUnlessChipsWouldOverlap() {
        val justify = BlockStyle(justify = true)
        assertEquals(TextAlign.Justify, paragraphAlign(justify, hasChips = false))
        assertEquals(TextAlign.Start, paragraphAlign(justify, hasChips = true))
        assertEquals(TextAlign.Center, paragraphAlign(BlockStyle(align = BlockStyle.Align.Center), hasChips = true))
    }

    @Test
    fun paragraphLongPressHandsOverPlainText() {
        val pressed = mutableListOf<String>()
        val blocks = listOf(
            Block.Paragraph(listOf(Inline.Text("Hello "), Inline.Mention("alice"), Inline.Text(" and "), Inline.Tag("hive"))),
        )
        compose.setContent { PostBody(blocks, 360.dp, PostActions(onParagraphLongPress = { pressed += it })) }
        compose.onNodeWithText("Hello", substring = true).performTouchInput { longClick() }
        assertEquals(listOf("Hello @alice and #hive"), pressed)
    }

    @Test
    fun imageTapOpensTheGalleryWithEveryImageInDocumentOrder() {
        val opened = mutableListOf<Pair<String, List<String>>>()
        fun img(n: Int) = Block.Image("https://example.com/$n.png", null)
        val blocks = listOf(
            img(1),
            Block.Quote(listOf(img(2))),
            Block.ListBlock(false, 1, listOf(listOf(img(3)))),
        )
        compose.setContent { PostBody(blocks, 360.dp, PostActions(onImage = { url, all -> opened += url to all })) }
        compose.onAllNodesWithTag("image")[1].performClick()
        val all = (1..3).map { "https://example.com/$it.png" }
        assertEquals(listOf(all[1] to all), opened)
    }

    @Test
    fun animatedImageShowsTheGifBadge() {
        val blocks = listOf(Block.Image("https://example.com/a.gif", null))
        compose.setContent { PostBody(blocks, 360.dp, actions) }
        runCatching { compose.await("compose.onAllNodesWithTag(\"gif\", useUnmergedTree = true).fetchSemanticsNodes().isNotEmp...", boundMillis = 5_000) { compose.onAllNodesWithTag("gif", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() } }
            .onFailure { throw AssertionError("requested=$requested", it) }
    }

    @Test
    fun showImagesOffNeverRequestsBytesUntilOneImageIsTapped() {
        val opened = mutableListOf<String>()
        val blocks = listOf(Block.Image("https://example.com/1.png", null), Block.Image("https://example.com/2.png", null))
        compose.setContent { PostBody(blocks, 360.dp, PostActions(onImage = { url, _ -> opened += url }, showImages = false)) }
        compose.onAllNodesWithTag("image-hidden").assertCountEquals(2)
        compose.onAllNodesWithTag("image").assertCountEquals(0)
        compose.onAllNodesWithText("Tap to load image").assertCountEquals(2)
        compose.waitForIdle()
        Thread.sleep(200)
        compose.waitForIdle()
        assertEquals(emptyList<String>(), requested.toList())

        // The tap reveals that image only, and does not open the gallery.
        compose.onAllNodesWithTag("image-hidden")[1].performClick()
        compose.onAllNodesWithTag("image-hidden").assertCountEquals(1)
        compose.onAllNodesWithTag("image").assertCountEquals(1)
        waitForRequest("https://example.com/2.png")
        assertEquals(listOf("https://example.com/2.png"), requested.toList())
        assertEquals(emptyList<String>(), opened)
    }

    @Test
    fun tablesScrollSidewaysOnlyAboveThreeHeaderColumns() {
        fun table(columns: Int) = Block.Table(
            listOf(Block.Table.Row(List(columns) { Block.Table.Cell(true, listOf(Block.Paragraph(listOf(Inline.Text("h$it"))))) })),
        )
        compose.setContent { PostBody(listOf(table(3), table(5)), 360.dp, actions) }
        compose.onAllNodesWithTag("table-scroll").assertCountEquals(1)
        compose.onNodeWithTag("table-scroll").assertExists()
        assertTrue(compose.onAllNodesWithText("h4").fetchSemanticsNodes().isNotEmpty())
    }

    @Test
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE) // real text widths
    fun aTableColumnIsAtLeastAsWideAsItsLongestWord() {
        // The web sizes a column to its longest word; equal RN columns broke "Infrastructure" mid-word.
        fun p(text: String) = listOf(Block.Paragraph(listOf(Inline.Text(text))))
        val head = Block.Table.Row(listOf("Category", "2020", "2021", "2022").map { Block.Table.Cell(true, p(it)) })
        val body = Block.Table.Row(listOf("Infrastructure, APIs & data", "38.9", "83.2", "79.0").map { Block.Table.Cell(false, p(it)) })
        compose.setContent { PostBody(listOf(Block.Table(listOf(head, body))), 360.dp, actions) }
        val long = compose.onNodeWithText("Infrastructure, APIs & data").fetchSemanticsNode().boundsInRoot.width
        val short = compose.onNodeWithText("38.9").fetchSemanticsNode().boundsInRoot.width
        assertTrue("long word column $long, short column $short", long > short + 5f)
    }

    private fun table(vararg rows: List<Block>) = Block.Table(rows.map { row -> Block.Table.Row(row.map { Block.Table.Cell(false, listOf(it)) }) })
    private fun text(value: String) = Block.Paragraph(listOf(Inline.Text(value)))

    /** Its height at the full width of the cell is not what it takes: a picture is never drawn larger than it is. */
    @Test
    fun aTableRowIsNoTallerThanItsPicture() {
        val icon = android.graphics.Bitmap.createBitmap(20, 20, android.graphics.Bitmap.Config.ARGB_8888)
        val loader = object : Interceptor {
            override suspend fun intercept(chain: Interceptor.Chain): ImageResult = SuccessResult(image = icon.asImage(), request = chain.request)
        }
        SingletonImageLoader.setUnsafe { ctx -> ImageLoader.Builder(ctx).components { add(loader) }.build() }
        compose.setContent { PostBody(listOf(table(listOf(Block.Image("https://example.com/icon.png", null), text("one")), listOf(text("below"), text("two")))), 360.dp, actions) }
        compose.await("the picture at its size") { compose.onNodeWithTag("image").fetchSemanticsNode().size.height == with(compose.density) { 20.dp.roundToPx() } }
        val top = with(compose.density) { compose.onNodeWithText("below").fetchSemanticsNode().boundsInRoot.top.toDp() }
        // 6 above the table, the first row (the picture, 4 around it, 10 of padding) and the second row's own padding
        assertTrue("the second row's text starts at $top", top < (6 + 48 + 10 + 10).dp)
    }

    @Test
    fun aTableRowIsAsTallAsItsTallestCell() {
        val lines = Block.Paragraph(listOf(Inline.Text("first"), Inline.LineBreak, Inline.Text("second"), Inline.LineBreak, Inline.Text("third")))
        compose.setContent { PostBody(listOf(table(listOf(text("beside"), lines), listOf(text("below"), text("last")))), 360.dp, actions) }
        fun bounds(text: String) = compose.onNodeWithText(text, substring = true).fetchSemanticsNode().boundsInRoot
        // the padding below the lines, and the one of the next row
        assertEquals(bounds("third").bottom + with(compose.density) { 20.dp.toPx() }, bounds("below").top, 1f)
    }

    @Test
    fun aTableCellIsOnTheSideOfItsColumnAndInTheMiddleWithoutOne() {
        val sides = listOf(BlockStyle.Align.Left, BlockStyle.Align.Center, BlockStyle.Align.End, null)
        val row = Block.Table.Row(sides.map { Block.Table.Cell(false, listOf(text("side $it"))).copy(align = it) })
        compose.setContent { PostBody(listOf(Block.Table(listOf(row))), 360.dp, actions) }
        fun drawn(text: String): TextAlign {
            val results = mutableListOf<TextLayoutResult>()
            compose.onNodeWithText(text).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
            return results.single().layoutInput.style.textAlign
        }
        assertEquals(listOf(TextAlign.Left, TextAlign.Center, TextAlign.Right, TextAlign.Center), sides.map { drawn("side $it") })
    }

    @Test
    fun aCellOverTwoColumnsIsAsWideAsBoth() {
        fun cell(value: String, span: Int = 1) = Block.Table.Cell(false, listOf(text(value))).copy(span = span)
        val rows = listOf(listOf(cell("title", 2), cell("end")), listOf(cell("a"), cell("b"), cell("c")))
        compose.setContent { PostBody(listOf(Block.Table(rows.map { Block.Table.Row(it) })), 360.dp, actions) }
        fun bounds(text: String) = compose.onNodeWithText(text).fetchSemanticsNode().boundsInRoot
        assertEquals(bounds("a").left, bounds("title").left, 1f)
        assertEquals(bounds("b").right, bounds("title").right, 1f)
        assertEquals(bounds("c").left, bounds("end").left, 1f)
        assertEquals(bounds("c").right, bounds("end").right, 1f)
    }

    /** A short row's last cell spans the columns it lacks, which can be many screens of them. */
    @Test
    fun aPictureInACellOverManyColumnsIsNoWiderThanTheBody() {
        val names = Block.Table.Row((1..8).map { Block.Table.Cell(true, listOf(Block.Paragraph(listOf(Inline.Text("column $it"))))) })
        val picture = Block.Table.Row(listOf(Block.Table.Cell(false, listOf(Block.Image("https://example.com/a.png", null)))))
        compose.setContent { PostBody(listOf(Block.Table(listOf(names, picture))), 360.dp, PostActions(showImages = false)) }
        val width = with(compose.density) { compose.onNodeWithTag("image-hidden").fetchSemanticsNode().size.width.toDp() }
        assertEquals(340.dp, width)
    }

    @Test
    fun showImagesOffDoesNotFetchVideoThumbnailsButKeepsThePlayButton() {
        val blocks = listOf(Block.Video("https://www.youtube.com/embed/abc", "https://img.youtube.com/vi/abc/0.jpg", youtubeId = "abc"))
        compose.setContent { PostBody(blocks, 360.dp, PostActions(onLink = { taps += it }, showImages = false)) }
        compose.waitForIdle()
        Thread.sleep(200)
        compose.waitForIdle()
        assertEquals(emptyList<String>(), requested.toList())
        compose.onNodeWithTag("video").performClick()
        assertEquals(listOf(LinkTarget.Youtube("abc", 0)), taps)
    }

    @Test
    fun showImagesOnFetchesVideoThumbnails() {
        val blocks = listOf(Block.Video("https://www.youtube.com/embed/abc", "https://img.youtube.com/vi/abc/0.jpg", youtubeId = "abc"))
        compose.setContent { PostBody(blocks, 360.dp, actions) }
        waitForRequest("https://img.youtube.com/vi/abc/0.jpg")
    }

    /** #3787: a wave's image set is one placeholder; its tap shows the set, which loads the page on screen only. */
    @Test
    fun aHiddenImageSetIsOnePlaceholderAndLoadsOnlyThePageOnScreen() {
        val grid = Block.ImageGrid(listOf(Block.Image("https://example.com/g1.png", null), Block.Image("https://example.com/g2.png", null)))
        compose.setContent { PostBody(listOf(grid), 360.dp, PostActions(showImages = false)) }
        compose.onAllNodesWithTag("image-hidden").assertCountEquals(1)
        compose.waitForIdle()
        Thread.sleep(200)
        compose.waitForIdle()
        assertEquals(emptyList<String>(), requested.toList())
        compose.onAllNodesWithTag("image-hidden")[0].performClick()
        compose.onAllNodesWithTag("image-hidden").assertCountEquals(0)
        waitForRequest("https://example.com/g1.png")
        assertEquals("the next page waits for a swipe", listOf("https://example.com/g1.png"), requested.toList())
    }

    @Test
    fun galleryLeavesOutHiddenAndLinkedImages() {
        val opened = mutableListOf<List<String>>()
        val blocks = listOf(
            Block.Image("https://example.com/1.png", null),
            Block.Image("https://example.com/2.png", null),
            Block.Image("https://example.com/linked.png", null, LinkTarget.External("https://example.com")),
        )
        compose.setContent { PostBody(blocks, 360.dp, PostActions(onImage = { _, all -> opened += all }, showImages = false)) }
        compose.onAllNodesWithTag("image-hidden")[1].performClick()
        compose.onAllNodesWithTag("image")[0].performClick()
        assertEquals(listOf(listOf("https://example.com/2.png")), opened)
    }

    @Test
    fun linkIsAnAccessibleClickableNode() {
        val link = LinkTarget.External("https://example.com/page")
        val blocks = listOf(Block.Paragraph(listOf(Inline.Text("Read "), Inline.Link(link, listOf(Inline.Text("this page"))), Inline.Text(" now"))))
        compose.setContent { PostBody(blocks, 360.dp, actions) }
        // Each LinkAnnotation is its own clickable semantics node: what TalkBack lists and activates.
        val links = compose.onAllNodes(androidx.compose.ui.test.hasClickAction(), useUnmergedTree = true)
        links.assertCountEquals(1)
        links[0].performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        assertEquals(listOf(link), taps)
    }

    /**
     * Past the link cap the links are plain annotations (Android ANR in 4.0.2), opened by the paragraph: a tap on one
     * opens it, also on the right half of its last character with the next link right after it, and a tap beside a
     * centred line opens none.
     */
    private fun tapLinkPastTheCap(selectable: Boolean) {
        val n = 150
        val target = { i: Int -> LinkTarget.External("https://example.com/$i") }
        // pairs of links with nothing between them, then a space
        val inlines = (1..n).flatMap { listOf(Inline.Link(target(it), listOf(Inline.Text("link$it"))), if (it % 2 == 1) Inline.Text("") else Inline.Text(" ")) }
        var paragraphTaps = 0
        val tapActions = PostActions(onLink = { taps += it }, onParagraphTap = { paragraphTaps++ }, onSelection = if (selectable) ({ _, _ -> }) else null)
        val style = BlockStyle(align = BlockStyle.Align.Center)
        compose.setContent { PostBody(listOf(Block.Paragraph(inlines, style)), 360.dp, tapActions) }
        val text = compose.onNodeWithText("link1link2", substring = true)
        val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        text.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult].action!!(layouts)
        val layout = layouts.single()
        val plain = layout.layoutInput.text.text
        fun box(i: Int, at: Int = 1) = layout.getBoundingBox(plain.indexOf("link$i") + at)
        // the middle of a link, and the right edge of link 119's last character with link 120 right after it
        text.performTouchInput { click(box(1).center) }
        val last = box(119, "link119".length - 1)
        text.performTouchInput { click(androidx.compose.ui.geometry.Offset(last.right - 1f, last.center.y)) }
        compose.waitForIdle()
        assertEquals("a link tap is no paragraph tap", 0, paragraphTaps)
        // the blank margin left of the centred first line
        assertTrue("the first line is centred", layout.getLineLeft(0) > 4f)
        text.performTouchInput { click(androidx.compose.ui.geometry.Offset(1f, box(1).center.y)) }
        compose.waitForIdle()
        assertEquals(listOf(target(1), target(119)), taps)
        assertEquals("the margin tap reaches the paragraph", 1, paragraphTaps)
        if (!selectable) {
            // a press on link 5 that slides onto link 6 before it lifts opens neither (in selectable text it selects)
            text.performTouchInput { down(box(5).center); moveTo(box(6).center); up() }
            compose.waitForIdle()
            assertEquals(listOf(target(1), target(119)), taps)
        }
        if (selectable) {
            // a long press selects; its release opens nothing (a mouse press: a finger's shows the platform magnifier,
            // which Robolectric has no surface for)
            text.performMouseInput { longClick(box(3).center) }
            compose.waitForIdle()
            assertEquals(listOf(target(1), target(119)), taps)
        }
    }

    @Test
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE) // real line breaks, so the tap lands on the link
    fun pastTheLinkCapATapOpensTheTappedLink() = tapLinkPastTheCap(selectable = false)

    @Test
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun pastTheLinkCapATapOpensTheTappedLinkInSelectableText() = tapLinkPastTheCap(selectable = true)

    @Test
    fun aParagraphKeepsItsLinkAnnotationsUpToTheCap() {
        fun links(n: Int) = (1..n).flatMap { listOf(Inline.Link(LinkTarget.External("https://example.com/$it"), listOf(Inline.Text("l$it"))), Inline.Text(" ")) }
        val built = mutableMapOf<Int, com.ecency.app.render.InlineText>()
        compose.setContent {
            for (n in listOf(100, 101)) built[n] = com.ecency.app.render.rememberInlineText(links(n), actions)
        }
        compose.waitForIdle()
        assertEquals(100, built[100]!!.text.getLinkAnnotations(0, built[100]!!.text.length).size)
        assertEquals(0, built[100]!!.links.size)
        assertEquals(0, built[101]!!.text.getLinkAnnotations(0, built[101]!!.text.length).size)
        assertEquals(101, built[101]!!.links.size)
    }

    @Test
    fun longPressOnAChipCopiesTheParagraphAndDoesNotNavigate() {
        val pressed = mutableListOf<String>()
        val blocks = listOf(Block.Paragraph(listOf(Inline.Text("Hello "), Inline.Mention("alice"), Inline.Text(" there"))))
        compose.setContent { PostBody(blocks, 360.dp, PostActions(onLink = { taps += it }, onParagraphLongPress = { pressed += it })) }
        compose.onNodeWithTag("chip:@alice", useUnmergedTree = true).performTouchInput { longClick() }
        compose.waitForIdle()
        assertEquals(emptyList<LinkTarget>(), taps)
        assertEquals(listOf("Hello @alice there"), pressed)
    }

    @Test
    fun invalidAccountNamesGetNoAvatarRequest() {
        val blocks = listOf(Block.Paragraph(listOf(Inline.Mention("../evil"), Inline.Mention("alice"))))
        compose.setContent { PostBody(blocks, 360.dp, actions) }
        waitForRequest("https://images.ecency.com/u/alice/avatar/small")
        compose.onNodeWithTag("chip:@../evil", useUnmergedTree = true).assertExists()
        assertEquals(listOf("https://images.ecency.com/u/alice/avatar/small"), requested.toList())
    }

    // Body images load the proxy size web's srcset picks (README "Body images"), so they share its CDN cache entries.
    private val raw = "https://files.peakd.com/file/peakd-hive/alice/photo.jpg"
    private val src = com.ecency.core.render.ImageProxy().proxify(raw, forceProxy = true)
    private val hash = src.substringAfter("/p/").substringBefore('?')
    private fun sized(format: String, width: Int) = "https://i.ecency.com/p/$hash?format=$format&mode=fit&width=$width"

    /** Neither a URL that names AVIF nor the one the proxy may answer in it (format=match) was asked for. */
    private fun assertNoAvifAsked() =
        assertTrue("no AVIF asked for: $requested", requested.none { "format=avif" in it || "format=match" in it })

    @Test
    @Config(qualifiers = "xxhdpi")
    fun bodyImagesRequestWebsAvifSizeForTheirWidthInPixels() {
        val tile = com.ecency.core.render.ImageProxy().proxify("https://files.peakd.com/file/peakd-hive/alice/tile.png", forceProxy = true)
        val grid = Block.ImageGrid(listOf(Block.Image(tile, null), Block.Image(tile, null)))
        compose.setContent { PostBody(listOf(Block.Image(src, null), grid), 360.dp, actions) }
        // 360dp at 3x is 1080 px: the 1280 entry; a wave's image set is as wide as the body (#3787), so the 1280 entry too
        waitForRequest(sized("match", 1280))
        waitForRequest(tile.replace("?format=match&mode=fit", "?format=match&mode=fit&width=1280"))
        assertTrue("full size requested: $requested", requested.none { it == src || it == tile })
    }

    @Test
    @Config(sdk = [30])
    fun androidWithoutAvifRequestsTheWebpSize() {
        compose.setContent { PostBody(listOf(Block.Image(src, null)), 360.dp, actions) }
        waitForRequest(sized("webp", 600))
    }

    /** Issue #3772: once the app knows this device cannot decode AVIF ([AvifProbe]), body images ask for WebP first. */
    @Test
    fun aDeviceKnownNotToDecodeAvifRequestsTheWebpSizeFirst() {
        AvifProbe.override(false)
        try {
            compose.setContent { PostBody(listOf(Block.Image(src, null)), 360.dp, actions) }
            waitForRequest(sized("webp", 600))
            assertNoAvifAsked()
        } finally {
            AvifProbe.override(null)
        }
    }

    private fun avifPrefs() = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        .getSharedPreferences(AvifProbe.PREFS, android.content.Context.MODE_PRIVATE)

    /**
     * Issue #3772 review: a cold start where the last launch died during the AVIF probe (a decoder crash). Nothing in
     * this process has asked the probe yet; the first body image must still ask for WebP, as the saved answer says.
     */
    @Test
    fun aColdStartAfterAProbeThatNeverFinishedRequestsTheWebpSizeFirst() {
        AvifProbe.override(null)
        avifPrefs().edit().putString(AvifProbe.KEY_BUILD, android.os.Build.FINGERPRINT).putString(AvifProbe.KEY_STATE, AvifProbe.STATE_PROBING).commit()
        compose.setContent { PostBody(listOf(Block.Image(src, null)), 360.dp, actions) }
        waitForRequest(sized("webp", 600))
        assertNoAvifAsked()
    }

    /** Before the probe has ever answered on this system build, a body image asks for WebP: AVIF only once it is known. */
    @Test
    fun aBodyImageBeforeAnyProbeAnswerRequestsTheWebpSize() {
        AvifProbe.override(null)
        compose.setContent { PostBody(listOf(Block.Image(src, null)), 360.dp, actions) }
        waitForRequest(sized("webp", 600))
        assertNoAvifAsked()
    }

    /** A cold start on a device the probe found decoding AVIF asks for AVIF from the saved answer. */
    @Test
    fun aColdStartOnADeviceSavedAsDecodingAvifRequestsTheAvifSize() {
        AvifProbe.override(null)
        avifPrefs().edit().putString(AvifProbe.KEY_BUILD, android.os.Build.FINGERPRINT).putString(AvifProbe.KEY_STATE, AvifProbe.STATE_YES).commit()
        compose.setContent { PostBody(listOf(Block.Image(src, null)), 360.dp, actions) }
        waitForRequest(sized("match", 600))
    }

    @Test
    fun animatedSourceKeepsWebsMatchSize() {
        val gif = com.ecency.core.render.ImageProxy().proxify("https://media.giphy.com/media/abc/giphy.gif", forceProxy = true)
        compose.setContent { PostBody(listOf(Block.Image(gif, null)), 360.dp, actions) }
        waitForRequest(gif.replace("?format=match&mode=fit", "?format=match&mode=fit&width=600"))
    }

    @Test
    fun anAvifThatFailsToDecodeFallsBackToWebp() {
        val failAvif = object : Interceptor {
            override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
                val url = chain.request.data.toString()
                requested += url
                if ("format=match" in url) return coil3.request.ErrorResult(null, chain.request, IllegalStateException("no avif"))
                return SuccessResult(image = ColorDrawable(0xFF336699.toInt()).asImage(), request = chain.request)
            }
        }
        SingletonImageLoader.setUnsafe { ctx -> ImageLoader.Builder(ctx).components { add(failAvif) }.build() }
        compose.setContent { PostBody(listOf(Block.Image(src, null)), 360.dp, actions) }
        waitForRequest(sized("match", 600))
        waitForRequest(sized("webp", 600))
    }

    @Test
    fun galleryImageLoadsTheFullResolutionProxyUrlForZoom() {
        // the viewer zooms up to 5x, so a capped width would blur; it loads the full file, still through the proxy
        compose.setContent { com.ecency.app.ui.ZoomableImage(src, "image 1 of 1") }
        waitForRequest(src)
        assertTrue("sized variant requested: $requested", requested.none { "width=" in it })
    }

    @Test
    fun galleryImageDecodesForItsZoomNotTheScreenWidth() {
        // decoded at the screen width, a 5x zoom scales a thumbnail up and blurs
        var widthPx = 0
        compose.setContent {
            androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.fillMaxSize().onSizeChanged { widthPx = it.width }) {
                com.ecency.app.ui.ZoomableImage(src, "image 1 of 1")
            }
        }
        waitForRequest(src)
        compose.await("decode size known", boundMillis = 5_000) { sizes[src] != null && widthPx > 0 }
        val width = (sizes[src]!!.width as? coil3.size.Dimension.Pixels)?.px ?: Int.MAX_VALUE
        assertTrue("decoded at $width px for a $widthPx px wide viewer", width >= widthPx * 5)
    }

    private fun hasTestTagStartingWith(prefix: String) = androidx.compose.ui.test.SemanticsMatcher("tag starts with $prefix") {
        it.config.getOrElseNullable(androidx.compose.ui.semantics.SemanticsProperties.TestTag) { null }?.startsWith(prefix) == true
    }
}
