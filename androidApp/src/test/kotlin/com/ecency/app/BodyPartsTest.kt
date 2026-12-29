package com.ecency.app

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.dp
import com.ecency.app.render.PostActions
import com.ecency.app.render.PostBody
import com.ecency.core.render.blocks.Block
import com.ecency.core.render.blocks.BlockParts
import com.ecency.core.render.blocks.BlockStyle
import com.ecency.core.render.blocks.Inline
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A long quote, list or table is drawn in parts ([BlockParts]) that nobody sees. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h7000dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE) // real text sizes
class BodyPartsTest {
    @get:Rule
    val compose = createComposeRule()

    private var drawn by mutableStateOf(emptyList<Block>())
    private var width by mutableStateOf(360.dp)

    private fun p(text: String) = Block.Paragraph(listOf(Inline.Text(text)))
    private fun list(n: Int, start: Int = 1, item: (Int) -> List<Block> = { listOf(p("Item $it")) }) = Block.ListBlock(true, start, List(n, item))
    private fun quote(n: Int) = Block.Quote(List(n) { p("Paragraph $it") })
    private fun table(rows: Int, columns: Int) = Block.Table(
        List(rows) { r -> Block.Table.Row(List(columns) { c -> Block.Table.Cell(r == 0, listOf(p("r${r}c$c ".repeat(1 + r % 3).trim()))) }) },
    )

    private val long = mapOf(
        "list" to list(130, start = 95),
        "list in an item" to list(3) { i -> if (i == 1) listOf(p("Here:"), list(130), p("That was it.")) else listOf(p("Item $i")) },
        "list below text in a quote" to Block.Quote(listOf(p("Before"), quote(130), list(20), p("After"))),
        // a part of the item begins and one ends with a list
        "text and lists in an item" to list(3) { i -> if (i == 1) List(130) { if (it % 9 == 8) list(4) else p("Paragraph $it") } else listOf(p("Item $i")) },
        // the later parts have no text for the hidden number to stand beside
        "lines below text in an item" to list(3) { i -> if (i == 1) listOf(p("Here:")) + List(130) { Block.Rule } else listOf(p("Item $i")) },
        "quote" to quote(130),
        "table" to table(33, 4),
        "table in a quote" to Block.Quote(listOf(table(45, 3))),
        "wrapper" to Block.Container(List(130) { p("Line $it") }, BlockStyle(BlockStyle.Align.Center)),
    )

    private fun show() = compose.setContent { Box(Modifier.width(width).testTag("body")) { PostBody(drawn, width, PostActions()) } }

    private fun image(blocks: List<Block>): Bitmap {
        compose.runOnIdle { drawn = blocks }
        return compose.onNodeWithTag("body").captureToImage().asAndroidBitmap()
    }

    @Test
    fun aLongBlockInPartsLooksLikeTheWhole() {
        show()
        val differ = long.mapNotNull { (name, block) ->
            val around = listOf(p("before"), block, p("after"))
            val parts = BlockParts.of(around)
            assertTrue(name, parts.size > around.size + 1)
            val whole = image(around)
            val cut = image(parts)
            fun line(image: Bitmap, y: Int) = IntArray(image.width).also { image.getPixels(it, 0, image.width, 0, y, image.width, 1) }
            val y = (0 until minOf(whole.height, cut.height)).firstOrNull { !line(whole, it).contentEquals(line(cut, it)) }
            if (y == null && whole.height == cut.height) null else "$name from line $y, ${cut.height} instead of ${whole.height} high"
        }
        assertEquals(emptyList<String>(), differ)
    }

    /** Its number is laid out again, for the room it takes, and neither drawn nor read out. */
    @Test
    fun anItemInPartsHasOneNumber() {
        show()
        image(BlockParts.of(listOf(long.getValue("text and lists in an item"))))
        compose.onAllNodesWithText("Paragraph 129").assertCountEquals(1)
        // the numbers of the outer list, at the body's edge
        assertEquals(listOf(1, 1, 1), listOf("1.", "2.", "3.").map { n -> compose.onAllNodesWithText(n).fetchSemanticsNodes().count { it.boundsInRoot.left < 5f } })
    }

    /** Its columns are measured once for all parts, and again when the device is turned or the text size changes. */
    @Test
    fun aLongTableFitsAnotherWidth() {
        val table = listOf(table(45, 3))
        val parts = BlockParts.of(table)
        show()
        image(parts)
        width = 250.dp
        assertTrue(image(parts).sameAs(image(table)))
    }

    /** Not a touch: the row is far below the test's window. */
    private fun more() {
        compose.onNodeWithTag("body-more").performSemanticsAction(SemanticsActions.OnClick)
    }

    /** A comment or a wave is one row of its list, drawn in one go. */
    @Test
    fun aVeryLongCommentShowsItsStartAndMore() {
        var opened = 0
        val ordinary = List(100) { p("Paragraph $it") }
        drawn = ordinary
        compose.setContent { PostBody(drawn, 360.dp, PostActions()) { opened++ } }
        compose.onNodeWithTag("body-more").assertDoesNotExist()
        compose.runOnIdle { drawn = BlockParts.of(ordinary + list(2_000)) }
        compose.onAllNodesWithText("Item", substring = true).assertCountEquals(480)
        more()
        assertEquals(1, opened)
    }

    @Test
    fun aLongSpoilerOpensAPortionAtATime() {
        drawn = listOf(Block.Details(listOf(Inline.Text("Entries")), listOf(list(1_000))), p("after"))
        show()
        compose.onNodeWithText("Entries").performClick()
        compose.onAllNodesWithText("Item", substring = true).assertCountEquals(600)
        more()
        compose.onAllNodesWithText("Item", substring = true).assertCountEquals(1_000)
        compose.onNodeWithText("1000.").assertExists()
        compose.onNodeWithTag("body-more").assertDoesNotExist()
    }

    /** An open spoiler whose post was edited meanwhile. */
    @Test
    fun aSpoilerThatGrewIsStillShownWhole() {
        fun spoiler(n: Int) = listOf(Block.Details(listOf(Inline.Text("Notes")), List(n) { p("Note $it") }))
        drawn = spoiler(3)
        show()
        compose.onNodeWithText("Notes").performClick()
        compose.runOnIdle { drawn = spoiler(5) }
        compose.onNodeWithText("Note 4").assertExists()
        compose.onNodeWithTag("body-more").assertDoesNotExist()
    }

    @Test
    fun aLongTableScrollsSidewaysAsOne() {
        show()
        image(BlockParts.of(listOf(table(40, 5))))
        assertTrue(compose.onAllNodesWithTag("table-scroll").fetchSemanticsNodes().size > 2)
        fun left(text: String) = compose.onNodeWithText(text).fetchSemanticsNode().positionInRoot.x
        val rows = listOf("r0c1", "r39c1")
        val before = rows.map(::left)
        compose.onAllNodesWithTag("table-scroll")[0].performTouchInput { swipe(center, center - Offset(100f, 0f), 400) }
        compose.waitForIdle()
        val moved = rows.map(::left).zip(before) { now, was -> was - now }
        assertTrue("$moved", moved[0] > 50f)
        assertEquals(moved[0], moved[1], 0.5f)
    }
}
