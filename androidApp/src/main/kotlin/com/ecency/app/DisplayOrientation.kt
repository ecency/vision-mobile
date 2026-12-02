package com.ecency.app

import android.content.pm.ActivityInfo

/**
 * The orientation the activity asks for (README "Android tablets", issue #3772): portrait on a phone sized display,
 * any orientation on a large one (a tablet, an unfolded foldable), from the display's smallest width as Android's
 * own large screen rules read it. RN locked an Android tablet held sideways at launch to landscape
 * (`useInitApplication.tsx`, `isAndroidTablet`); here the tablet turns freely. Read again on every create: moving to
 * another display (a fold) changes the smallest width, which recreates the activity.
 */
internal object DisplayOrientation {
    /** The smallest width, in dp, from which a display is a large screen (Android's own sw600dp). */
    const val LARGE_SMALLEST_WIDTH_DP = 600

    fun requested(smallestWidthDp: Int): Int =
        if (smallestWidthDp >= LARGE_SMALLEST_WIDTH_DP) ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
}
