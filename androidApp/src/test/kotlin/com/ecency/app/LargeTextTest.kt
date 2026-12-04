package com.ecency.app

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The scan's own rules ([midWordBreaks]): which breaks are faults and which are not. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h740dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LargeTextTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val texts = SemanticsMatcher.keyIsDefined(SemanticsProperties.Text)

    private fun breaksIn(text: String, width: Int): List<String> {
        compose.setContent { Box(Modifier.width(width.dp)) { Text(text) } }
        compose.waitForIdle()
        return compose.midWordBreaks(texts)
    }

    /** Review: a word is measured between whitespace, a newline too, so a long line before it does not excuse it. */
    @Test
    fun aShortWordBrokenAfterANewlineIsReportedWhateverCameBefore() {
        val found = breaksIn("averyverylongaddresswithoutanyspacesatall.example.com/path\nEspañol", 40)
        // the reported line is the piece of "Español" before the break
        assertTrue(found.toString(), found.any { it.substringAfter("breaks after \"").startsWith("Esp") })
    }

    @Test
    fun aWordWiderThanMostOfTheWindowIsNoFault() {
        assertEquals(emptyList<String>(), breaksIn("averyverylongaddresswithoutanyspacesatallthatnoscreenholds.example.com", 300))
    }

    @Test
    fun scriptsThatWrapBetweenLettersAreNoFault() {
        assertEquals(emptyList<String>(), breaksIn("汉语简体字汉语简体字汉语简体字", 40))
    }

    @Test
    fun aWordSqueezedNarrowerThanItselfIsReported() {
        assertTrue(breaksIn("Percent", 30).isNotEmpty())
    }
}
