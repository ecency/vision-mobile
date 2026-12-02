package com.ecency.app

import android.content.Context
import android.graphics.ImageDecoder
import android.os.Build
import java.nio.ByteBuffer

/**
 * Whether this device really decodes AVIF (issue #3772). Android 12 added AVIF to the platform decoders, but some
 * devices on 12 and later cannot decode it: the image proxies' AVIF answers then never show. The app decodes a
 * tiny AVIF of its own once per process (`res/raw/avif_probe.avif`, an 8 x 8 blue square written by macOS ImageIO,
 * `CGImageDestination` with type `public.avif`, 371 bytes) and asks the proxies for AVIF only when that worked
 * ([ImageLoading]). Called from an image request, never on the main thread.
 */
internal object AvifProbe {
    @Volatile private var result: Boolean? = null

    fun decodes(context: Context): Boolean {
        result?.let { return it }
        val decoded = Build.VERSION.SDK_INT >= 31 && runCatching {
            val bytes = context.resources.openRawResource(R.raw.avif_probe).use { it.readBytes() }
            val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes)))
            (bitmap.width == 8 && bitmap.height == 8).also { bitmap.recycle() }
        }.getOrDefault(false)
        result = decoded
        return decoded
    }

    /** What [decodes] found, null while it has not run (tests set it with [override]). */
    fun known(): Boolean? = result

    /** Tests: the probe's answer ([value]), or null to probe again. */
    @androidx.annotation.VisibleForTesting
    fun override(value: Boolean?) { result = value }
}
