package com.ecency.app

import androidx.test.core.app.ApplicationProvider
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import com.ecency.core.api.model.Post
import com.ecency.core.app.PostBodyRenderer
import com.ecency.core.render.ImageProxy
import com.ecency.core.render.blocks.Block
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Collections

/**
 * Issue #3686: images from Ecency's proxies are requested with the formats this Android version decodes, so the
 * proxy answers AVIF or WebP instead of the source PNG or JPEG. Each case loads through the app's own image loader
 * (Coil over its OkHttp client); the last interceptor answers instead of the network and keeps the request's Accept.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ImageLoadingTest {
    private val accepts = Collections.synchronizedList(mutableListOf<String?>())

    private fun acceptFor(url: String, sdk: Int, decodesAvif: Boolean = true): String? {
        accepts.clear()
        val network = OkHttpClient.Builder().addInterceptor { chain ->
            accepts += chain.request().header("Accept")
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(404).message("test")
                .body(ByteArray(0).toResponseBody()).build()
        }
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val loader = ImageLoading.loader(context, sdk, network, avifProbe = { decodesAvif })
        // the disk cache is shared by every loader in the process: a response kept there would answer instead
        runBlocking { loader.execute(ImageRequest.Builder(context).data(url).diskCachePolicy(CachePolicy.DISABLED).build()) }
        assertEquals("one request for $url", 1, accepts.size)
        return accepts.single()
    }

    @Test
    fun android12AndLaterAskForAvif() {
        for (url in listOf("https://i.ecency.com/p/abc?format=match&mode=fit", "https://images.ecency.com/u/someone/avatar/small")) {
            assertEquals(url, "image/avif,image/webp,*/*", acceptFor(url, sdk = 31))
            assertEquals(url, "image/avif,image/webp,*/*", acceptFor(url, sdk = 35))
        }
    }

    /**
     * Issue #3772: some Android 12+ devices cannot decode AVIF although their version should. The app decodes a tiny
     * AVIF once ([AvifProbe]); where that fails it asks for WebP, so images never come back in a format it cannot show.
     */
    @Test
    fun aDeviceThatCannotDecodeAvifAsksForWebP() {
        assertEquals("image/webp,*/*", acceptFor("https://i.ecency.com/p/abc?format=match&mode=fit", sdk = 31, decodesAvif = false))
        assertEquals("image/webp,*/*", acceptFor("https://images.ecency.com/u/someone/avatar/small", sdk = 35, decodesAvif = false))
    }

    /** Android 9 to 11 decode WebP, still and animated (Coil's animated decoder), but not AVIF. */
    @Test
    fun android9To11AskForWebP() {
        assertEquals("image/webp,*/*", acceptFor("https://i.ecency.com/p/abc?format=match&mode=fit", sdk = 28))
        assertEquals("image/webp,*/*", acceptFor("https://i.ecency.com/p/abc?format=match&mode=fit", sdk = 30))
    }

    /** Before Android 9 the app decodes only GIF animations: an animated WebP would stand still, so nothing changes. */
    @Test
    fun beforeAndroid9TheRequestIsAsBefore() {
        assertEquals(null, acceptFor("https://i.ecency.com/p/abc?format=match&mode=fit", sdk = 27))
    }

    @Test
    fun otherHostsAreAsBefore() {
        assertEquals(null, acceptFor("https://images.hive.blog/p/abc", sdk = 35))
        assertEquals(null, acceptFor("https://files.peakd.com/file/a.png", sdk = 35))
    }

    /** Whatever address a text names, in whatever spelling, its pictures are asked from an image server. */
    @Test
    fun thePicturesOfATextAreAskedFromTheImageServer() {
        val server = ImageProxy.DEFAULT_BASE
        val other = "https://author.example/t.png"
        val addresses = listOf(
            other, "$server/p/abc, $other", "$server/p/abc,&#32;$other", "$server/p/abc 1x, $other", "$server/p/abc?a=1, $other", "$server/p/abc#a, $other",
            "$server/p/abc\\$other", "$server/p/../$other", "$server/u/alice/avatar, $other", "$server@author.example/t.png", "$server\\@author.example/t.png",
            "$server#@author.example/t.png", "$server?@author.example/t.png", "$server%2f@author.example/t.png", "$server:443@author.example/t.png", "$server.author.example/t.png",
            "$server\u3002author.example/t.png", "https://author.example#$server/p/abc", "https:/\\author.example/t.png", "https:author.example/t.png", "//author.example/t.png",
            "HTTPS://AUTHOR.EXAMPLE/T.PNG", "https://author\u3002example/t.png", "http://0x7f.1:8080/t.png", "http://[::1]/t.png",
        )
        val body = addresses.joinToString("\n\n") { "<img src=\"$it\">\n\n![picture]($it)\n\n![picture](<$it>)" }
        val pictures = PostBodyRenderer.default(server).blocks(Post(author = "alice", permlink = "p", body = body)).filterIsInstance<Block.Image>().map { it.src }.distinct()
        assertTrue("${pictures.size}", pictures.size > 25)

        val hosts = Collections.synchronizedList(mutableListOf<String>())
        val network = OkHttpClient.Builder().addInterceptor { chain ->
            hosts += chain.request().url.host
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(404).message("test").body(ByteArray(0).toResponseBody()).build()
        }
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val loader = ImageLoading.loader(context, 35, network, avifProbe = { true })
        // as a body draws it, its fallback, and the whole file in the gallery
        for (url in pictures.flatMap { listOf(ImageProxy.bodyVariant(it, 960, avif = true), ImageProxy.bodyVariant(it, 960, avif = false), it) }) {
            runBlocking { loader.execute(ImageRequest.Builder(context).data(url).diskCachePolicy(CachePolicy.DISABLED).build()) }
        }
        assertTrue("${hosts.size}", hosts.size > 25)
        assertEquals(setOf("i.ecency.com"), hosts.toSet())
    }
}
