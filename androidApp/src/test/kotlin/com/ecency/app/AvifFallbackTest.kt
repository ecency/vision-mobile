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

    private fun proxyAnswering(): OkHttpClient.Builder = OkHttpClient.Builder().addInterceptor { chain ->
        val accept = chain.request().header("Accept")
        accepts += accept
        val avif = accept?.startsWith("image/avif") == true
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("ok")
            .header("Content-Type", if (avif) "image/avif" else "image/png")
            .header("Cache-Control", "public,max-age=31536000,immutable")
            .body((if (avif) undecodableAvif else png).toResponseBody()).build()
    }

    @Test
    fun anAvifThePhoneCannotDecodeIsLoadedAgainAsWebPAndASecondTurnsAvifOff() = runBlocking {
        val loader = ImageLoading.loader(context, 35, proxyAnswering(), avifProbe = { true })
        loader.diskCache?.clear()
        val base = "https://i.ecency.com/p/fallback-${System.nanoTime()}"
        // one image that does not decode: shown as WebP, but one bad file is not proof the phone cannot decode AVIF
        val first = loader.execute(ImageRequest.Builder(context).data("$base-1?format=match&mode=fit").build())
        assertTrue("shown after the WebP retry: $first", first is SuccessResult)
        assertEquals(listOf("image/avif,image/webp,*/*", "image/webp,*/*"), accepts.toList())
        assertTrue("AVIF still on after one failure", AvifProbe.saved(context) != false)
        // a second image that does not decode: this phone cannot decode the proxy's AVIF
        accepts.clear()
        val second = loader.execute(ImageRequest.Builder(context).data("$base-2?format=match&mode=fit").build())
        assertTrue(second is SuccessResult)
        assertEquals(listOf("image/avif,image/webp,*/*", "image/webp,*/*"), accepts.toList())
        assertEquals("no AVIF on this system build from now on", false, AvifProbe.saved(context))
        // the next image goes straight to WebP
        accepts.clear()
        loader.execute(ImageRequest.Builder(context).data("$base-3?format=match&mode=fit").build())
        assertEquals(listOf("image/webp,*/*"), accepts.toList())
    }

    /** A body image names AVIF in its URL: asking again with a WebP Accept would fetch the same AVIF; its view switches. */
    @Test
    fun anExplicitAvifUrlIsNotFetchedAgainHereButItsBadFileIsDropped() = runBlocking {
        val loader = ImageLoading.loader(context, 35, proxyAnswering(), avifProbe = { true })
        loader.diskCache?.clear()
        val url = "https://i.ecency.com/p/body-${System.nanoTime()}?format=avif&mode=fit&width=800"
        val result = loader.execute(ImageRequest.Builder(context).data(url).build())
        assertTrue(result is coil3.request.ErrorResult)
        assertEquals("one fetch", 1, accepts.size)
        assertNull("the undecodable file is not kept", loader.diskCache!!.openSnapshot(url))
    }

    /**
     * An AVIF request in flight when AVIF went off can still leave its file on disk: the image is asked again as WebP
     * whatever the setting is now, or it would stay blank.
     */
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
