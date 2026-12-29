package com.ecency.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** A device writes a changed preference to its disk some time later (Robolectric does at once): an app that ends before loses it. */
@RunWith(AndroidJUnit4::class)
class SharedPrefsTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val name = "test.prefs"

    @After
    fun clean() {
        context.deleteSharedPreferences(name)
    }

    @Test
    fun aFlushReturnsOnceEveryEarlierChangeIsOnTheDisk() {
        val file = File(context.applicationInfo.dataDir, "shared_prefs/$name.xml")
        val prefs = SharedPrefs(context.getSharedPreferences(name, Context.MODE_PRIVATE))
        prefs.putString("first", "one")
        prefs.putString("second", "two")
        assumeFalse("written at once: nothing to wait for", file.exists())
        prefs.flush()
        val stored = file.readText()
        assertTrue(stored, "one" in stored && "two" in stored)
    }
}
