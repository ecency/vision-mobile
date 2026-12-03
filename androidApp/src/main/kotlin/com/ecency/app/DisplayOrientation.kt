package com.ecency.app

import android.content.pm.ActivityInfo

/**
 * The orientation the activity asks for (README "Android tablets", issue #3772): portrait on a phone sized display,
 * any orientation on a large one (a tablet, an unfolded foldable), from the display's smallest side, not the window's:
 * a tablet in split screen or a free window is still a tablet. RN locked an Android tablet held sideways at launch to
 * landscape (`useInitApplication.tsx`, `isAndroidTablet`); here the tablet turns freely. Read on every create: a
 * resize, a fold or a move to another display changes the screen size, which recreates the activity (the manifest
 * handles only locale and layout direction changes itself).
 */
internal object DisplayOrientation {
    /** The smallest width, in dp, from which a display is a large screen (Android's own sw600dp). */
    const val LARGE_SMALLEST_WIDTH_DP = 600

    /** The orientation for [activity]'s display. */
    fun requested(activity: android.app.Activity): Int = requested(smallestDisplayWidthDp(activity))

    /** The display's smallest side in dp: its largest window (API 30+), or its real size before that. */
    fun smallestDisplayWidthDp(activity: android.app.Activity): Int {
        val (w, h) = if (android.os.Build.VERSION.SDK_INT >= 30) {
            activity.windowManager.maximumWindowMetrics.bounds.let { it.width() to it.height() }
        } else {
            val metrics = android.util.DisplayMetrics()
            @Suppress("DEPRECATION") activity.windowManager.defaultDisplay.getRealMetrics(metrics)
            metrics.widthPixels to metrics.heightPixels
        }
        return (minOf(w, h) / activity.resources.displayMetrics.density).toInt()
    }

    fun requested(smallestWidthDp: Int): Int =
        if (smallestWidthDp >= LARGE_SMALLEST_WIDTH_DP) ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
}
