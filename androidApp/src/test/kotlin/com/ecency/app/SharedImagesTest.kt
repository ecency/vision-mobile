package com.ecency.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream

/** The images handed to the share sheet (a year recap's card, #3811). */
class SharedImagesTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) + ByteArray(32) { 7 }

    @Test
    fun aSecondShareKeepsTheFirstImageForTheAppStillReadingIt() {
        val dir = tmp.newFolder("shared")
        val first = SharedImages.store(dir, ByteArrayInputStream(png), 1_000)
        val second = SharedImages.store(dir, ByteArrayInputStream(png), 2_000)
        assertNotNull(first)
        assertNotNull(second)
        assertTrue("the first share's file is still there", first!!.exists())
        assertTrue(first != second)
    }

    @Test
    fun anAnswerThatIsNoPngIsNeverOfferedAsOne() {
        val dir = tmp.newFolder("shared")
        assertNull(SharedImages.store(dir, ByteArrayInputStream("<html>sign in to the wifi</html>".toByteArray()), 1_000))
        assertEquals("nothing left behind", 0, dir.listFiles()!!.size)
    }

    @Test
    fun imagesOlderThanAnHourGoAtTheNextShare() {
        val dir = tmp.newFolder("shared")
        val old = SharedImages.store(dir, ByteArrayInputStream(png), 1_000)!!
        old.setLastModified(1_000)
        SharedImages.store(dir, ByteArrayInputStream(png), 1_000 + SharedImages.KEEP_MILLIS + 1)
        assertTrue("an hour is long enough for any app to read it", !old.exists())
    }

    @Test
    fun aDownloadCutHalfwayLeavesNoFileBehind() {
        val dir = tmp.newFolder("shared")
        val cut = object : java.io.InputStream() {
            private var sent = 0
            override fun read(): Int = if (sent++ < 16) png[sent - 1].toInt() and 0xFF else throw java.io.IOException("timed out")
        }
        runCatching { SharedImages.store(dir, cut, 1_000) }
        assertEquals("the partial file is gone", 0, dir.listFiles()!!.size)
    }
}

