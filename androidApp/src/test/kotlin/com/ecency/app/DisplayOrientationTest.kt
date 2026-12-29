package com.ecency.app

import android.content.ComponentName
import android.content.pm.ActivityInfo
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Issue #3772: a phone stays portrait, a large display (a tablet, an unfolded foldable) turns, so a tablet held
 * sideways gets the whole screen instead of a phone sized box. RN locked an Android tablet held sideways to landscape
 * (useInitApplication.tsx, isAndroidTablet); the rule here is the display's size, as iOS reads the display's shape.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DisplayOrientationTest {
    @Test
    fun theManifestLeavesTheOrientationToTheActivity() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val info = context.packageManager.getActivityInfo(ComponentName(context, MainActivity::class.java), 0)
        assertEquals("no orientation lock in the manifest", ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, info.screenOrientation)
    }

    /** RN's own list (rn-3.x-final android/app/src/main/AndroidManifest.xml): a turn, a fold, a resize, a keyboard or the dark theme ends nothing. */
    @Test
    fun theActivityStaysThroughWhatTheOldAppStayedThrough() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val handled = context.packageManager.getActivityInfo(ComponentName(context, MainActivity::class.java), 0).configChanges
        val rn = listOf(
            ActivityInfo.CONFIG_KEYBOARD, ActivityInfo.CONFIG_KEYBOARD_HIDDEN, ActivityInfo.CONFIG_ORIENTATION, ActivityInfo.CONFIG_SCREEN_LAYOUT,
            ActivityInfo.CONFIG_SCREEN_SIZE, ActivityInfo.CONFIG_SMALLEST_SCREEN_SIZE, ActivityInfo.CONFIG_UI_MODE,
        )
        for (change in rn + ActivityInfo.CONFIG_LOCALE + ActivityInfo.CONFIG_LAYOUT_DIRECTION) assertTrue(change.toString(16), handled and change != 0)
    }

    @Test
    fun portraitOnlyOnAPhoneSizedDisplay() {
        for (sw in listOf(320, 360, 411, 599)) assertEquals("sw$sw", ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, DisplayOrientation.requested(sw))
        for (sw in listOf(600, 673, 800, 1200)) assertEquals("sw$sw", ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, DisplayOrientation.requested(sw))
    }
}
