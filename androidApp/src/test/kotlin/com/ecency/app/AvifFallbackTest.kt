package com.ecency.app

import android.graphics.Bitmap
import androidx.test.core.app.ApplicationProvider
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.util.Collections

/**
 * Android 4.0.1 showed no images on many phones: the image proxy wrote AVIF in the AV1 High profile (4:4:4), which
 * those phones cannot decode, while the startup probe (a 4:2:0 AVIF) decoded fine. The undecodable files stayed in
 * the image disk cache under year-long headers, so even a fixed proxy could not reach them.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AvifFallbackTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val accepts = Collections.synchronizedList(mutableListOf<String?>())

    private val png: ByteArray = ByteArrayOutputStream().also {
        Bitmap.createBitmap(4, 3, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it)
    }.toByteArray()

    /** An AVIF container this device "cannot decode": the brand, then nothing a decoder can read. */
    private val undecodableAvif = byteArrayOf(0, 0, 0, 0x18) + "ftypavif".toByteArray() + ByteArray(64) { 7 }

    @Before
    fun start() {
        AvifProbe.override(true)
        context.getSharedPreferences(AvifProbe.PREFS, android.content.Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences(ImageLoading.PREFS, android.content.Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After
    fun end() {
        AvifProbe.override(null)
    }

    /** As the proxy does: AVIF to who names it in Accept, and for a URL that names it whatever the Accept. */
    private fun proxyAnswering(): OkHttpClient.Builder = OkHttpClient.Builder().addInterceptor { chain ->
        val accept = chain.request().header("Accept")
        accepts += accept
        val avif = chain.request().url.queryParameter("format") == "avif" || accept?.startsWith("image/avif") == true
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("ok")
            .header("Content-Type", if (avif) "image/avif" else "image/png")
            .header("Cache-Control", "public,max-age=31536000,immutable")
            .body((if (avif) undecodableAvif else png).toResponseBody()).build()
    }

    /**
     * Each image that does not decode is shown as WebP, and AVIF stays on: the probe matches what the proxy writes now
     * (Main profile), so failures here are files kept from 4.0.1, not proof the phone cannot decode AVIF. A
     * decision that turned AVIF off could also be undone by a probe still running, or be made from two sizes of one
     * stale file before the update's cache wipe finished.
     */
    @Test
    fun eachAvifThePhoneCannotDecodeIsLoadedAgainAsWebPAndAvifStaysOn() = runBlocking {
        val loader = ImageLoading.loader(context, 35, proxyAnswering(), avifProbe = { true })
        loader.diskCache?.clear()
        val base = "https://i.ecency.com/p/fallback-${System.nanoTime()}"
        for (i in 1..3) {
            accepts.clear()
            val result = loader.execute(ImageRequest.Builder(context).data("$base-$i?format=match&mode=fit").build())
            assertTrue("image $i shown after the WebP retry: $result", result is SuccessResult)
            assertEquals("image $i asks AVIF first", listOf("image/avif,image/webp,*/*", "image/webp,*/*"), accepts.toList())
        }
        assertTrue("AVIF not turned off", AvifProbe.saved(context) != false)
    }

    /**
     * The retry does not depend on the file still being on disk: the update's cache wipe, or another image's
     * cleanup, can remove it between the failed decode and the check.
     */
    @Test
    fun aFailedImageWhoseFileIsAlreadyGoneIsStillAskedAgainAsWebP() = runBlocking {
        val loader = ImageLoading.loader(context, 35, proxyAnswering(), avifProbe = { true })
        loader.diskCache?.clear()
        val url = "https://i.ecency.com/p/gone-${System.nanoTime()}?format=match&mode=fit"
        val result = loader.execute(ImageRequest.Builder(context).data(url).diskCachePolicy(coil3.request.CachePolicy.DISABLED).build())
        assertTrue("shown as WebP: $result", result is SuccessResult)
        assertEquals(listOf("image/avif,image/webp,*/*", "image/webp,*/*"), accepts.toList())
    }

    /** Only a file that did not decode is asked again: offline or on a timeout, a second fetch would only fail again. */
    @Test
    fun aNetworkFailureIsNotFetchedAgain() = runBlocking {
        val offline = OkHttpClient.Builder().addInterceptor { chain ->
            accepts += chain.request().header("Accept")
            throw java.net.UnknownHostException("offline")
        }
        val loader = ImageLoading.loader(context, 35, offline, avifProbe = { true })
        loader.diskCache?.clear()
        val result = loader.execute(ImageRequest.Builder(context).data("https://i.ecency.com/p/offline-${System.nanoTime()}?format=match&mode=fit").build())
        assertTrue(result is coil3.request.ErrorResult)
        assertEquals("one fetch", 1, accepts.size)
    }

    /** An author can paste a URL that names AVIF, and the gallery loads it as written: a WebP Accept would fetch the same AVIF. */
    @Test
    fun aPastedUrlThatNamesAvifIsNotFetchedTwiceButItsBadFileIsDropped() = runBlocking {
        val loader = ImageLoading.loader(context, 35, proxyAnswering(), avifProbe = { true })
        loader.diskCache?.clear()
        val url = "https://i.ecency.com/p/pasted-${System.nanoTime()}?format=avif&mode=fit"
        val result = loader.execute(ImageRequest.Builder(context).data(url).build())
        assertEquals("one fetch", 1, accepts.size)
        assertTrue("$result", result is coil3.request.ErrorResult)
        assertNull("the undecodable file is not kept", loader.diskCache!!.openSnapshot(url))
    }

    /** A body image's size names no format (format=match), so it is asked again; what is kept on disk afterwards is the WebP. */
    @Test
    fun aBodyImageThePhoneCannotDecodeIsKeptAsWebP() = runBlocking {
        val loader = ImageLoading.loader(context, 35, proxyAnswering(), avifProbe = { true })
        loader.diskCache?.clear()
        val src = com.ecency.core.render.ImageProxy().proxify("https://files.peakd.com/file/peakd-hive/alice/${System.nanoTime()}.jpg", forceProxy = true)
        val url = com.ecency.core.render.ImageProxy.bodyVariant(src, 800, avif = true)
        assertTrue("shown", loader.execute(ImageRequest.Builder(context).data(url).build()) is SuccessResult)
        assertEquals(listOf("image/avif,image/webp,*/*", "image/webp,*/*"), accepts.toList())
        val kept = loader.diskCache!!.openSnapshot(url)!!.use { loader.diskCache!!.fileSystem.read(it.data) { readByteArray() } }
        assertTrue("the file that decodes is kept", kept.contentEquals(png))
    }

    /** An AVIF kept on disk from 4.0.1 on a phone that no longer asks for AVIF is still replaced, or it stays blank. */
    @Test
    fun anAvifLeftOnDiskAfterAvifWentOffIsStillReplaced() = runBlocking {
        val loader = ImageLoading.loader(context, 35, proxyAnswering(), avifProbe = { false })
        val cache = loader.diskCache!!
        cache.clear()
        val url = "https://i.ecency.com/p/late-${System.nanoTime()}?format=match&mode=fit"
        cache.openEditor(url)!!.also { e -> cache.fileSystem.write(e.data) { write(undecodableAvif) } }.commitAndOpenSnapshot()!!.close()
        val result = loader.execute(ImageRequest.Builder(context).data(url).build())
        assertTrue("shown as WebP: $result", result is SuccessResult)
        assertEquals(listOf("image/webp,*/*"), accepts.toList())
    }

    @Test
    fun theImageCacheIsClearedOnceAfterTheUpdate() {
        val loader = ImageLoading.loader(context, 35, proxyAnswering(), avifProbe = { true })
        val cache = loader.diskCache!!
        fun put(key: String) = cache.openEditor(key)!!.also { e -> cache.fileSystem.write(e.data) { write(png) } }.commitAndOpenSnapshot()!!.close()
        put("kept-from-4.0.1")
        assertTrue(ImageLoading.wipeOnce(context, cache))
        assertNull("files written before the update are gone", cache.openSnapshot("kept-from-4.0.1"))
        put("new-after-update")
        assertFalse("only once", ImageLoading.wipeOnce(context, cache))
        assertTrue(cache.openSnapshot("new-after-update")!!.use { true })
    }
}
