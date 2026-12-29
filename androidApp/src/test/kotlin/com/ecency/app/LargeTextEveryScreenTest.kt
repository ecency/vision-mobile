package com.ecency.app

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.intercept.Interceptor
import coil3.request.ErrorResult
import coil3.request.ImageResult
import com.ecency.app.ui.AppHost
import com.ecency.app.ui.EcencyApp
import com.ecency.app.ui.EcencyTheme
import com.ecency.app.ui.Navigator
import com.ecency.core.app.AppTab
import com.ecency.core.app.NavState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Every tab and screen of the app ([EveryScreen]) at font scale 2 on a 360 dp phone (README "Accessibility"): no text
 * cut and no word broken mid-word. A reader with enlarged text reported labels broken down to a letter a line (4.0.0);
 * the flow tests scan the screens they open, this one leaves none out.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h740dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LargeTextEveryScreenTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val node = TestNode()
    private val env by lazy { node.env() }
    private val host = object : AppHost {
        override fun openExternal(url: String) {}
        override fun toast(text: String) {}
        override fun copy(text: String) {}
    }

    @Before
    fun setUp() {
        acceptTerms()
        node.extra = ::testersProfile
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
        SingletonImageLoader.reset()
        EcencyGraph.install(null)
    }

    private fun idleMain() = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(100))

    private fun settle(rounds: Int = 20) {
        repeat(rounds) { idleMain(); compose.mainClock.advanceTimeBy(100) }
        compose.waitForIdle()
    }

    private fun shownTexts(): List<String> = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true)
        .fetchSemanticsNodes().flatMap { n -> n.config[SemanticsProperties.Text].map { it.text } }

    @Test
    fun everyScreenKeepsWholeWordsAtFontScale2() {
        node.signIn()
        val navigator = Navigator(NavState(tab = AppTab.FEED))
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                EcencyTheme(dark = false) { EcencyApp(env, host, navigator) }
            }
        }
        settle()
        val texts = SemanticsMatcher.keyIsDefined(SemanticsProperties.Text)
        val found = mutableListOf<String>()
        for (route in EveryScreen.routes) {
            compose.runOnUiThread { route.tab?.let(navigator::selectTab); route.screen?.let(navigator::push) }
            // scanned once what it draws has settled: the same texts after two rounds of letting it run (the navigation
            // state changes at once, before the screen is drawn)
            // a screen whose content loads later (a feed's cards) first shows it: its header alone can look settled
            route.ready?.let { tag ->
                compose.await("${route.name}: $tag") {
                    idleMain()
                    compose.onAllNodes(androidx.compose.ui.test.hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
                }
            }
            var drawn = emptyList<String>()
            compose.await("${route.name} drawn and settled") {
                settle(5)
                val now = shownTexts()
                (now.isNotEmpty() && now == drawn).also { drawn = now }
            }
            found += (compose.clippedTexts().map { "cut $it" } + compose.midWordBreaks(texts)).map { "${route.name}: $it" }
            if (route.screen != null) compose.runOnUiThread { navigator.pop() }
            settle(5)
        }
        assertEquals(emptyList<String>(), found)
    }
}
