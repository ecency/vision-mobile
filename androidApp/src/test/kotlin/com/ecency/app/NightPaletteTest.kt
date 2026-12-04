package com.ecency.app

import androidx.compose.ui.graphics.Color
import com.ecency.app.render.PostTheme
import com.ecency.app.ui.EcencyColors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #3784: the dark theme is ecency.com's night palette (`theme-night.scss`, tailwind `dark.*`), not RN's navy: the
 * page `dark.700`, raised surfaces and bars `dark.600`; RN's message gray stays (it stands out on both). Contrast by
 * [ContrastTest].
 */
class NightPaletteTest {
    @Test
    fun theDarkTokensAreTheWebsNight() {
        val c = EcencyColors.Dark
        assertEquals("page", Color(0xFF131111), c.background)
        assertEquals("the page under cards", c.background, c.white)
        assertEquals("bars and panels: the raised surface, set apart from the page", c.lightBackground, c.grayBackground)
        assertEquals("raised surfaces", Color(0xFF2C3747), c.lightBackground)
        assertEquals("RN's message gray", Color(0xFF526D91), c.darkGrayBackground)
    }

    /** Owner feedback: the filter strips under the top bar (feed, Waves, community, notifications) stood out as a slate band on the near black page. */
    @Test
    fun stripsUnderTheTopBarAreTheWebsBars() {
        assertEquals("the web's bars (dark.200), close to the page", Color(0xFF131A22), EcencyColors.Dark.barBackground)
        assertEquals("light mode unchanged", EcencyColors.Light.grayBackground, EcencyColors.Light.barBackground)
    }

    /** Every filter strip under a top bar draws [EcencyColors.barBackground]: a token test alone let two strips keep the raised colour. */
    @Test
    fun everyFilterStripDrawsTheBarColour() {
        val ui = generateSequence(java.io.File("").absoluteFile) { it.parentFile }
            .map { it.resolve("androidApp/src/main/kotlin/com/ecency/app/ui") }.first { it.isDirectory }
        val strips = ui.walkTopDown().filter { it.extension == "kt" }.flatMap { f ->
            f.readLines().mapIndexedNotNull { i, l -> if ("testTag(\"filterStrip\")" in l || "testTag(\"filterBar\")" in l) "${f.name}:${i + 1}" to l else null }
        }.toList()
        // feed, home feed filters, Waves, community, notifications, tag feed
        assertTrue("found ${strips.size} strips", strips.size >= 6)
        val wrong = strips.filter { "barBackground" !in it.second }.map { it.first }
        assertEquals("strips not on barBackground", emptyList<String>(), wrong)
    }

    @Test
    fun thePostBodyDrawsOnTheSamePage() {
        assertEquals(EcencyColors.Dark.background, PostTheme.Dark.background)
        assertEquals(EcencyColors.Dark.lightBackground, PostTheme.Dark.tableRow)
    }
}
