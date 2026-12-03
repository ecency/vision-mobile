package com.ecency.app

import androidx.compose.ui.graphics.Color
import com.ecency.app.render.PostTheme
import com.ecency.app.ui.EcencyColors
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * #3784: the dark theme is ecency.com's night palette (`theme-night.scss`, tailwind `dark.*`), not RN's navy: the
 * page `dark.700`, bars `dark.200`, raised surfaces `dark.600`, the message gray `dark.500`. Contrast stays checked by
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
        assertEquals("message gray", Color(0xFF364357), c.darkGrayBackground)
    }

    @Test
    fun thePostBodyDrawsOnTheSamePage() {
        assertEquals(EcencyColors.Dark.background, PostTheme.Dark.background)
        assertEquals(EcencyColors.Dark.lightBackground, PostTheme.Dark.tableRow)
    }
}
