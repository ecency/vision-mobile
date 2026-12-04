package com.ecency.app

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [EveryScreen] lists every screen the app has: each `AppScreen` type in the shared core is one of its routes, or
 * left out here with its reason. A new screen fails this test until it is added (review: the browser home was missing).
 */
class EveryScreenTest {
    /** Screens the walk leaves out, with the reason. */
    private val leftOut = mapOf(
        "QrScan" to "the camera",
    )

    @Test
    fun everyScreenTypeIsWalked() {
        val navigation = generateSequence(java.io.File("").absoluteFile) { it.parentFile }
            .map { it.resolve("shared/src/commonMain/kotlin/com/ecency/core/app/Navigation.kt") }.first { it.isFile }.readText()
        val body = navigation.substring(navigation.indexOf("sealed interface AppScreen"))
        val types = Regex("""\n {4}data (?:class|object) (\w+)[\s(:]""").findAll(body).map { it.groupValues[1] }.toSet()
        val walked = EveryScreen.routes.mapNotNull { it.screen?.let { s -> s::class.simpleName } }.toSet()
        assertEquals(emptySet<String>(), types - walked - leftOut.keys)
    }
}
