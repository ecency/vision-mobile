package com.ecency.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [EveryScreen] lists every screen the app has: each `AppScreen` type is one of its routes, or
 * left out here with its reason. A new screen fails this test until it is added (review: the browser home was missing).
 */
class EveryScreenTest {
    /** Screens the walk leaves out, with the reason. */
    private val leftOut = mapOf(
        "QrScan" to "the camera",
    )

    @Test
    fun everyScreenTypeIsWalked() {
        // the sealed interface's own list of its types (the class file's PermittedSubclasses), not a reading of the source
        val permitted = com.ecency.core.app.AppScreen::class.java.permittedSubclasses
        assertTrue("the compiler records AppScreen's types", permitted != null && permitted.size > 20)
        val types = permitted!!.map { it.simpleName }.toSet()
        val walked = EveryScreen.routes.mapNotNull { it.screen?.let { s -> s::class.java.simpleName } }.toSet()
        assertEquals(emptySet<String>(), types - walked - leftOut.keys)
    }
}
