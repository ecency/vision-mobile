package com.ecency.app

import android.content.Context
import android.os.Build
import coil3.ImageLoader
import coil3.gif.AnimatedImageDecoder
import coil3.gif.GifDecoder
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import com.ecency.core.render.ImageAccept
import okhttp3.Interceptor
import okhttp3.OkHttpClient

/** The app's one image loader (Coil), set as Coil's singleton in MainActivity. */
internal object ImageLoading {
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
        val avif by lazy { sdk >= 31 && avifProbe() }
        val webp = sdk >= 28
        // first, so it runs before any interceptor a test puts after it
        network.interceptors().add(0, Interceptor { chain ->
            val request = chain.request()
            val accept = ImageAccept.header(request.url.toString(), avif, webp)
            chain.proceed(if (accept == null) request else request.newBuilder().header(ImageAccept.NAME, accept).build())
        })
        val client = network.build()
        return ImageLoader.Builder(context)
            .components {
                add(OkHttpNetworkFetcherFactory(callFactory = { client }))
                add(if (Build.VERSION.SDK_INT >= 28) AnimatedImageDecoder.Factory() else GifDecoder.Factory())
            }
            .build()
    }
}
