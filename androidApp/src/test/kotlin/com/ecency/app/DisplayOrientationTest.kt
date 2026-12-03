package com.ecency.app

import android.content.ComponentName
import android.content.pm.ActivityInfo
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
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

    @Test
    fun portraitOnlyOnAPhoneSizedDisplay() {
        for (sw in listOf(320, 360, 411, 599)) assertEquals("sw$sw", ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, DisplayOrientation.requested(sw))
        for (sw in listOf(600, 673, 800, 1200)) assertEquals("sw$sw", ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, DisplayOrientation.requested(sw))
    }
}
