package com.ecency.app

import android.content.Intent
import android.content.pm.ActivityInfo
import android.net.Uri
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.intercept.Interceptor
import coil3.request.ErrorResult
import coil3.request.ImageResult
import com.ecency.app.ui.NavigationViewModel
import com.ecency.core.app.AppScreen
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch

/** Issue #3772 on the real activity: the orientation it asks for, and a launch link across the recreation that follows. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TabletActivityTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val node = TestNode()

    @Before
    fun setUp() {
        EcencyGraph.install(node.env())
        acceptTerms()
        SingletonImageLoader.setUnsafe { ctx ->
            ImageLoader.Builder(ctx).components {
                add(object : Interceptor {
                    override suspend fun intercept(chain: Interceptor.Chain): ImageResult =
                        ErrorResult(null, chain.request, IllegalStateException("no network in tests"))
                })
            }.build()
        }
    }

    @After
    fun tearDown() {
        EcencyGraph.install(null)
        SingletonImageLoader.reset()
    }

    private fun requested(scenario: ActivityScenario<MainActivity>): Int {
        var orientation = -2
        scenario.onActivity { orientation = it.requestedOrientation }
        return orientation
    }

    @Test
    @Config(qualifiers = "w411dp-h891dp")
    fun aPhoneAsksForPortrait() {
        ActivityScenario.launch(MainActivity::class.java).use { assertEquals(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, requested(it)) }
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp-land")
    fun aTabletTurnsFreely() {
        ActivityScenario.launch(MainActivity::class.java).use { assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, requested(it)) }
    }

    /**
     * A phone held sideways: the portrait request recreates the activity at once, while the accounts are still being
     * read. The link that launched the app must still open.
     */
    @Test
    @Config(qualifiers = "w891dp-h411dp-land")
    fun aLaunchLinkOpensAfterTheRecreationOfAPhoneHeldSideways() {
        node.signIn()
        val reading = CountDownLatch(1)
        node.store.readGate = reading
        val link = Intent(Intent.ACTION_VIEW, Uri.parse("https://ecency.com/hive-100001/@alice/trending-one"))
            .setClass(ApplicationProvider.getApplicationContext(), MainActivity::class.java)
        ActivityScenario.launch<MainActivity>(link).use { scenario ->
            scenario.recreate()
            reading.countDown()
            node.store.readGate = null
            var screens: List<AppScreen> = emptyList()
            compose.await("the post opened") {
                // in the stack, or the pane on a window this wide (Robolectric keeps the sideways window)
                scenario.onActivity { act -> screens = ViewModelProvider(act)[NavigationViewModel::class.java].navigator.state.let { s -> (s.pane + s.stack).map { it.screen } } }
                screens.isNotEmpty()
            }
            assertEquals(listOf<AppScreen>(AppScreen.Post("alice", "trending-one")), screens)
        }
    }
}
