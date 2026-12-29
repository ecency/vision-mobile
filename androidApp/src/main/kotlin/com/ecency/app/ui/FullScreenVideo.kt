package com.ecency.app.ui

import android.app.Activity
import android.app.Dialog
import android.content.pm.ActivityInfo
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.ecency.app.DisplayOrientation

/**
 * Full screen for a player's page (RN `allowsFullscreenVideo`, `videoPlayerView.tsx`): the page hands over the view it
 * draws the video in, and that view shows in a window of its own over the sheet. The page goes on, so the video keeps
 * its place and its sound. The phone may turn meanwhile (RN `unlockAllOrientations`) and is held as before after it.
 */
internal class FullScreenVideo(private val activity: Activity?) : WebChromeClient() {
    private class Shown(val window: Dialog, val box: FrameLayout, val callback: CustomViewCallback)

    private var shown: Shown? = null

    override fun onShowCustomView(view: View, callback: CustomViewCallback) {
        if (shown != null || activity == null || activity.isFinishing) return callback.onCustomViewHidden()
        val box = FrameLayout(activity)
        box.addView(view, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        val dialog = Dialog(activity, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        dialog.setContentView(box)
        dialog.window?.let { fill(it, secure = activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) }
        // the back button; it reports a moment later, maybe after the next one opened
        dialog.setOnDismissListener { if (shown?.window === dialog) close() }
        shown = Shown(dialog, box, callback)
        dialog.show()
        activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    }

    override fun onHideCustomView() = close()

    /** The page's own button, the back button, a sheet that closes and the app lock all end here. */
    fun close() {
        val ended = shown ?: return
        shown = null
        ended.window.dismiss()
        ended.box.removeAllViews()
        activity?.let { it.requestedOrientation = DisplayOrientation.requested(it) }
        ended.callback.onCustomViewHidden()
    }

    private fun fill(window: android.view.Window, secure: Int) {
        window.addFlags(secure)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply { layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES }
        }
        WindowInsetsControllerCompat(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    // a web view without a chrome client shows no page dialogs, and a player needs none
    override fun onJsAlert(view: WebView, url: String?, message: String?, result: JsResult) = refuse(result)

    override fun onJsConfirm(view: WebView, url: String?, message: String?, result: JsResult) = refuse(result)

    override fun onJsPrompt(view: WebView, url: String?, message: String?, defaultValue: String?, result: JsPromptResult) = refuse(result)

    override fun onJsBeforeUnload(view: WebView, url: String?, message: String?, result: JsResult) = refuse(result)

    private fun refuse(result: JsResult): Boolean {
        result.cancel()
        return true
    }
}
