package com.ecency.app

import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Issue #3772: the AVIF probe runs once per system build. Its answer is kept, and a decode that never finished (a
 * native decoder crash takes the app down with it) counts as no AVIF on the next launch.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AvifProbeTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private var decodes = 0

    private fun probe(fingerprint: String, result: Boolean) = AvifProbe.decodes(context, fingerprint) { decodes++; result }

    @Before
    fun clean() {
        AvifProbe.override(null)
        context.getSharedPreferences(AvifProbe.PREFS, android.content.Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After
    fun reset() = AvifProbe.override(null)

    @Test
    fun theAnswerIsKeptForTheSameSystemBuild() {
        assertTrue(probe("build-1", true))
        AvifProbe.override(null) // a new process
        assertTrue(probe("build-1", false))
        assertEquals("decoded once", 1, decodes)
        AvifProbe.override(null)
        assertFalse("a system update probes again", probe("build-2", false))
        assertEquals(2, decodes)
    }

    @Test
    fun aDecodeThatNeverFinishedCountsAsNoAvif() {
        context.getSharedPreferences(AvifProbe.PREFS, android.content.Context.MODE_PRIVATE).edit()
            .putString(AvifProbe.KEY_BUILD, "build-1").putString(AvifProbe.KEY_STATE, AvifProbe.STATE_PROBING).commit()
        assertFalse(probe("build-1", true))
        assertEquals("not decoded again", 0, decodes)
    }
}
