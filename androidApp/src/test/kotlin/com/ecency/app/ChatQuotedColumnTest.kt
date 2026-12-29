package com.ecency.app

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.layout.IntrinsicMeasurable
import androidx.compose.ui.layout.IntrinsicMeasureScope
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasurePolicy
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.ecency.app.ui.LocalEcencyColors
import com.ecency.app.ui.QuotedColumn
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The quoted text of a chat message (README "Chats"): its bar, and that a quote is laid out once. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ChatQuotedColumnTest {
    @get:Rule
    val compose = createComposeRule()

    /** A box of 40 x 20 pixels that counts how often it is laid out or asked for its size. */
    private class Probe : MeasurePolicy {
        var measured = 0
        var asked = 0

        override fun MeasureScope.measure(measurables: List<Measurable>, constraints: Constraints): MeasureResult {
            measured++
            return layout(40, 20) {}
        }

        override fun IntrinsicMeasureScope.minIntrinsicWidth(measurables: List<IntrinsicMeasurable>, height: Int): Int = 40.also { asked++ }
        override fun IntrinsicMeasureScope.maxIntrinsicWidth(measurables: List<IntrinsicMeasurable>, height: Int): Int = 40.also { asked++ }
        override fun IntrinsicMeasureScope.minIntrinsicHeight(measurables: List<IntrinsicMeasurable>, width: Int): Int = 20.also { asked++ }
        override fun IntrinsicMeasureScope.maxIntrinsicHeight(measurables: List<IntrinsicMeasurable>, width: Int): Int = 20.also { asked++ }
    }

    @Composable
    private fun Nested(levels: Int, content: @Composable () -> Unit) {
        if (levels == 0) content() else QuotedColumn(own = false) { Column { Nested(levels - 1, content) } }
    }

    @Test
    fun textInsideQuotesIsLaidOutOnce() {
        val probe = Probe()
        compose.setContent { Box(Modifier.width(300.dp)) { Nested(3) { Layout({}, measurePolicy = probe) } } }
        compose.waitForIdle()
        assertEquals("laid out", 1, probe.measured)
        assertEquals("asked for its size before that", 0, probe.asked)
    }

    @Test
    fun theBarStandsBeforeTheTextOverItsWholeHeight() {
        var bar = Color.Unspecified
        compose.setContent {
            bar = LocalEcencyColors.current.blue
            Column(Modifier.background(Color.White)) {
                for (direction in listOf(LayoutDirection.Ltr, LayoutDirection.Rtl)) CompositionLocalProvider(LocalLayoutDirection provides direction) {
                    QuotedColumn(own = false, Modifier.testTag("$direction")) { Box(Modifier.size(40.dp, 20.dp).background(Color.Red)) }
                }
                Text("after")
            }
        }
        for (direction in listOf(LayoutDirection.Ltr, LayoutDirection.Rtl)) {
            val image = compose.onNodeWithTag("$direction").captureToImage().asAndroidBitmap()
            val dp = compose.density.density
            // 3 for the bar, 8 between, then the text
            assertEquals("$direction", (51 * dp).toInt() to (20 * dp).toInt(), image.width to image.height)
            for (y in listOf(0, image.height / 2, image.height - 1)) {
                val row = (0 until image.width).map { Color(image.getPixel(it, y)) }.let { if (direction == LayoutDirection.Rtl) it.reversed() else it }
                val expected = List((3 * dp).toInt()) { bar } + List((8 * dp).toInt()) { Color.White } + List((40 * dp).toInt()) { Color.Red }
                assertEquals("$direction at $y", expected, row)
            }
        }
    }
}
