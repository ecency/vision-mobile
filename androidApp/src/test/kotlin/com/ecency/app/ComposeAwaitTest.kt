package com.ecency.app

import androidx.activity.ComponentActivity
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ComposeAwaitTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    /**
     * Compose passes changed values on in one job per process, on the main looper, which Robolectric empties between
     * tests: later in a long run a value changed by a test reached the screen only when its nodes were looked at.
     */
    @Test
    fun aChangedValueArrivesWithoutComposesOwnJob() {
        val passesOn = Class.forName("androidx.compose.ui.platform.GlobalSnapshotManager").getDeclaredField("sent").apply { isAccessible = true }.get(null) as AtomicBoolean
        var value by mutableIntStateOf(0)
        var seen = -1
        compose.setContent { LaunchedEffect(value) { seen = value } }
        compose.await("the first value") { seen == 0 }
        // "a pass is on its way": as after a job that ended with its looper's messages
        val before = passesOn.getAndSet(true)
        try {
            compose.runOnUiThread { value = 1 }
            compose.await("the new value", boundMillis = 5_000) { seen == 1 }
        } finally {
            passesOn.set(before)
        }
    }
}
