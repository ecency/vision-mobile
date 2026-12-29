package com.ecency.app

import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import com.ecency.app.ui.PlayerWebView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/**
 * A WebView in a Compose box fills it: AndroidView gives a view wrap-content layout params, and with a wrap-content
 * height Chromium resolves the page's viewport units (100vh, dvh, svh) to 0. 3Speak's player sizes itself with 100vh
 * in iframe mode, so its video stayed black and its play button out of sight (reader feedback on 4.0).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WebViewSizingTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private fun View.webViews(): List<WebView> = when (this) {
        is WebView -> listOf(this)
        is ViewGroup -> (0 until childCount).flatMap { getChildAt(it).webViews() }
        else -> emptyList()
    }

    @Test
    fun theVideoPlayerFillsItsBox() {
        compose.setContent {
            Box(Modifier.size(320.dp, 180.dp)) { PlayerWebView("https://play.3speak.tv/watch?v=spike-user/abcdefgh&mode=iframe", Modifier.fillMaxSize()) }
        }
        compose.waitForIdle()
        val web = compose.activity.window.decorView.webViews().singleOrNull()
        assertNotNull("the player's web view", web)
        assertEquals("width", ViewGroup.LayoutParams.MATCH_PARENT, web!!.layoutParams.width)
        assertEquals("height (wrap-content makes the page's 100vh zero)", ViewGroup.LayoutParams.MATCH_PARENT, web.layoutParams.height)
    }

    /** The sheet closes, or the app lock takes the screen away: no full screen window stays over the app. */
    @Test
    fun aPlayerThatLeavesTakesItsFullScreenAlong() {
        var open by mutableStateOf(true)
        compose.setContent { if (open) PlayerWebView("https://www.youtube.com/embed/dQw4w9WgXcQ", Modifier.size(320.dp, 180.dp)) }
        compose.waitForIdle()
        val web = compose.activity.window.decorView.webViews().single()
        compose.runOnUiThread { shadowOf(web).webChromeClient!!.onShowCustomView(View(compose.activity)) {} }
        assertTrue(ShadowDialog.getLatestDialog().isShowing)
        open = false
        compose.waitForIdle()
        assertFalse(ShadowDialog.getLatestDialog().isShowing)
    }
}
