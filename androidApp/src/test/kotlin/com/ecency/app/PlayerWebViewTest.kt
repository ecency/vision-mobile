package com.ecency.app

import android.content.Context
import android.content.pm.ActivityInfo
import android.os.Looper
import android.view.View
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.test.core.app.ApplicationProvider
import com.ecency.app.ui.loadEmbed
import com.ecency.app.ui.mediaFilePage
import com.ecency.app.ui.setUpPlayer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowDialog

/**
 * A video file the post links directly (Skatehive IPFS) never loads as the page: a POST from whatever that URL
 * serves would not pass through the navigation rule. The player loads an app-made page with one video element.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlayerWebViewTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun player(url: String) = WebView(context).apply {
        setUpPlayer(url)
        loadEmbed(url)
    }

    @Test
    fun aMediaFileHostLoadsTheAppsOwnVideoPageNotTheUrl() {
        val url = "https://ipfs.skatehive.app/ipfs/QmVideoHash/clip.mp4"
        val view = player(url)
        val shadow = shadowOf(view)
        assertNull("the file is never the page", shadow.lastLoadedUrl)
        val page = shadow.lastLoadDataWithBaseURL
        assertTrue(page.data, "<video src=\"$url\" controls playsinline" in page.data)
        assertFalse("<script" in page.data)
        assertEquals("https://ipfs.skatehive.app/", page.baseUrl)
        assertFalse(view.settings.javaScriptEnabled)
    }

    @Test
    fun aPlayerHostStillLoadsItsEmbed() {
        val url = "https://www.youtube.com/embed/dQw4w9WgXcQ"
        val shadow = shadowOf(player(url))
        assertEquals(url, shadow.lastLoadedUrl)
        assertNull(shadow.lastLoadDataWithBaseURL)
    }

    /** A page shows full screen only when the app takes the view it hands over (RN `allowsFullscreenVideo`). */
    @Test
    fun aVideoGoesFullScreenAndComesBackWhereItWas() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        val web = WebView(activity).apply { setUpPlayer("https://www.youtube.com/embed/dQw4w9WgXcQ") }
        val page = shadowOf(web).webChromeClient
        assertNotNull("the page is told that there is no full screen", page)
        var ended = 0

        // the back button
        val video = View(activity)
        page!!.onShowCustomView(video) { ended++ }
        val window = ShadowDialog.getLatestDialog()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(window.isShowing)
        assertTrue("the page's own view, so its place and sound stay", video.isAttachedToWindow)
        assertEquals("the phone turns", ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, activity.requestedOrientation)
        page.onShowCustomView(View(activity)) { ended += 10 }
        assertEquals("one at a time", 10, ended)
        window.onBackPressed()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(window.isShowing)
        assertEquals("the page is told", 11, ended)
        assertNull(video.parent)
        assertEquals("held as before", ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, activity.requestedOrientation)

        // the page's own button
        page.onShowCustomView(video) { ended++ }
        page.onHideCustomView()
        assertFalse(ShadowDialog.getLatestDialog().isShowing)
        page.onShowCustomView(video) { ended++ }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("at once again", ShadowDialog.getLatestDialog().isShowing)
        page.onHideCustomView()
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, activity.requestedOrientation)
    }

    /** Without a chrome client the web view shows no page dialogs: it stays so. */
    @Test
    fun aPlayersPageShowsNoDialogs() {
        val page = shadowOf(player("https://www.youtube.com/embed/dQw4w9WgXcQ")).webChromeClient ?: return
        val web = WebView(context)
        val asks = listOf<(JsPromptResult) -> Boolean>(
            { page.onJsAlert(web, "", "hello", it) },
            { page.onJsConfirm(web, "", "hello", it) },
            { page.onJsPrompt(web, "", "hello", "", it) },
            { page.onJsBeforeUnload(web, "", "hello", it) },
        )
        for (ask in asks) {
            val result = Shadow.newInstanceOf(JsPromptResult::class.java)
            assertTrue(ask(result))
            assertTrue(shadowOf(result as JsResult).wasCancelled())
        }
    }

    @Test
    fun theVideoPageEscapesItsSource() {
        val page = mediaFilePage("https://ipfs.skatehive.app/ipfs/Qm\"><script>x</script>")
        assertFalse(page, "<script>" in page)
        assertTrue(page, "&quot;&gt;&lt;script&gt;" in page)
    }
}
