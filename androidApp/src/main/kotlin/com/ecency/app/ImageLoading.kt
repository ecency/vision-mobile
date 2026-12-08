package com.ecency.app

import android.content.Context
import android.os.Build
import coil3.ImageLoader
import coil3.gif.AnimatedImageDecoder
import coil3.gif.GifDecoder
import coil3.network.httpHeaders
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import com.ecency.core.render.ImageAccept
import okhttp3.Interceptor
import okhttp3.OkHttpClient

/** The app's one image loader (Coil), set as Coil's singleton in MainActivity. */
internal object ImageLoading {
    /** Clears the image disk cache once per [WIPE_MARK]; true when it cleared it. Off the main thread. */
    const val PREFS = "ecency.images"

    /** Request header between the two interceptors: ask this image as WebP. Never sent. */
    private const val NO_AVIF = "X-Ecency-No-Avif"

    /** A URL that names AVIF itself (a body image's sized variant): the Accept header does not change what it gets. */
    private val EXPLICIT_AVIF = Regex("[?&]format=avif(&|$)")
    private const val KEY_WIPED = "wiped"

    /**
     * Why the image disk cache was last cleared ([wipeOnce]). `avif-main-profile`: up to 4.0.1 the image proxy wrote
     * AVIF in the AV1 High profile (4:4:4), which many phones cannot decode, and those files were kept under
     * year-long headers, so they stayed blank after the proxy was fixed. Change it to clear the cache once more.
     */
    const val WIPE_MARK = "avif-main-profile"

    /**
     * Clears the image disk cache once per [WIPE_MARK]; true when it cleared it. Off the main thread (it deletes
     * files). Images loading meanwhile are fetched again.
     */
    fun wipeOnce(context: Context, diskCache: coil3.disk.DiskCache?): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (diskCache == null || prefs.getString(KEY_WIPED, null) == WIPE_MARK) return false
        diskCache.clear()
        prefs.edit().putString(KEY_WIPED, WIPE_MARK).apply()
        return true
    }

    /** Whether the bytes kept on disk for [key] are an AVIF (ISO BMFF `ftyp` box with an `avif` or `avis` brand). */
    private fun keptAvif(diskCache: coil3.disk.DiskCache?, key: String): Boolean {
        val snapshot = diskCache?.openSnapshot(key) ?: return false
        return snapshot.use {
            val head = runCatching {
                diskCache.fileSystem.read(it.data) { val buf = okio.Buffer(); while (buf.size < 64 && read(buf, 64 - buf.size) != -1L) Unit; buf.readByteArray() }
            }.getOrNull() ?: return false
            head.size >= 12 && String(head, 4, 4, Charsets.ISO_8859_1) == "ftyp" &&
                String(head, 8, head.size - 8, Charsets.ISO_8859_1).let { b -> "avif" in b || "avis" in b }
        }
    }

    /**
     * Coil decodes GIF and animated WebP only with an animated decoder registered: Android 9+ decodes both
     * (ImageDecoder), older versions GIF only. Requests to Ecency's image proxies name the formats this version
     * decodes ([ImageAccept], issue #3686): AVIF on Android 12+ where the device really decodes it ([AvifProbe],
     * issue #3772), else WebP from 9 on (an animated source comes back as animated WebP), nothing before 9, where an
     * animated WebP would stand still. [sdk], [network] and [avifProbe] are for tests.
     */
    fun loader(context: Context, sdk: Int = Build.VERSION.SDK_INT, network: OkHttpClient.Builder = OkHttpClient.Builder(), avifProbe: () -> Boolean = { AvifProbe.decodes(context.applicationContext) }): ImageLoader {
        // asked on the first image request (an OkHttp thread, never the main one), then kept; the probe itself decodes
        // once per system build (AvifProbe)
        val probed by lazy { sdk >= 31 && avifProbe() }
        // a real proxy AVIF that failed to decode here turns AVIF off for good (avifFallback)
        val undecodable = java.util.concurrent.atomic.AtomicBoolean(false)
        val avif = { probed && !undecodable.get() }
        val webp = sdk >= 28
        // first, so it runs before any interceptor a test puts after it
        network.interceptors().add(0, Interceptor { chain ->
            val request = chain.request()
            // an image asked again after its AVIF did not decode here (avifFallback): WebP, whatever the device does
            val noAvif = request.header(NO_AVIF) != null
            val accept = ImageAccept.header(request.url.toString(), avif() && !noAvif, webp)
            val asked = request.newBuilder().removeHeader(NO_AVIF)
            chain.proceed(if (accept == null) asked.build() else asked.header(ImageAccept.NAME, accept).build())
        })
        val client = network.build()
        var built: ImageLoader? = null
        val app = context.applicationContext
        // An image from the proxy that failed to decode, with AVIF bytes on disk: its
        // file is dropped and it is asked again as WebP (a body image names AVIF in its URL, so its view switches to
        // its WebP URL instead). A second image failing so means this phone cannot decode the proxy's AVIF, whatever
        // the probe found: AVIF goes off (kept per system build) and the disk cache is cleared (every AVIF in it is as
        // undecodable, and kept a year). One bad file alone never turns AVIF off.
        val failedKeys = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String, Boolean>())
        val avifFallback = coil3.intercept.Interceptor { chain ->
            val result = chain.proceed()
            val url = chain.request.data as? String
            val key = chain.request.diskCacheKey ?: url
            // decided on the bytes on disk, not on whether AVIF is still on: a request in flight when AVIF went off
            // can still leave its undecodable file there
            val failedAvif = result is coil3.request.ErrorResult && url != null && key != null &&
                chain.request.httpHeaders[NO_AVIF] == null &&
                ImageAccept.header(url, avif = true, webp = webp) != null &&
                result.throwable !is coil3.network.HttpException &&
                keptAvif(built?.diskCache, key)
            if (!failedAvif) return@Interceptor result
            built?.diskCache?.remove(key!!)
            failedKeys += key!!
            if (failedKeys.size >= 2 && undecodable.compareAndSet(false, true)) {
                AvifProbe.markUndecodable(app)
                built?.diskCache?.clear()
            }
            if (EXPLICIT_AVIF.containsMatchIn(url!!)) return@Interceptor result
            val headers = chain.request.httpHeaders.newBuilder().set(NO_AVIF, "1").build()
            chain.withRequest(chain.request.newBuilder().httpHeaders(headers).build()).proceed()
        }
        return ImageLoader.Builder(context)
            .components {
                add(avifFallback)
                add(OkHttpNetworkFetcherFactory(callFactory = { client }))
                add(if (Build.VERSION.SDK_INT >= 28) AnimatedImageDecoder.Factory() else GifDecoder.Factory())
            }
            .build()
            .also { built = it }
    }
}
