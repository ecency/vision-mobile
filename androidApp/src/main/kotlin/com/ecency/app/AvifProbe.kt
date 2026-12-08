package com.ecency.app

import android.content.Context
import android.graphics.ImageDecoder
import android.os.Build
import java.nio.ByteBuffer

/**
 * Whether this device really decodes AVIF (issue #3772). Android 12 added AVIF to the platform decoders, but some
 * devices on 12 and later cannot decode it: the image proxies' AVIF answers then never show. The app decodes a small
 * AVIF of its own (`res/raw/avif_probe.avif`, a 64 x 64 blue square written by macOS ImageIO: `CGImageDestination`
 * with type `public.avif`, quality 0.5, 378 bytes) and asks the proxies for AVIF only when that worked
 * ([ImageLoading]). The answer is kept per system build (`Build.FINGERPRINT`): a system update may change the
 * decoders, so it probes again then. "Probing" is written before the decode: a native decoder crash takes the app
 * down with it, and the next launch then finds the mark and counts it as no AVIF. Never on the main thread (the first
 * image request runs it, on an OkHttp thread).
 */
internal object AvifProbe {
    const val PREFS = "ecency.avif"
    const val KEY_BUILD = "build"
    const val KEY_STATE = "state"
    const val STATE_PROBING = "probing"
    const val STATE_YES = "yes"
    private const val STATE_NO = "no"

    @Volatile private var result: Boolean? = null

    @Synchronized
    fun decodes(context: Context, fingerprint: String = Build.FINGERPRINT, decode: () -> Boolean = { decodeProbe(context) }): Boolean {
        result?.let { return it }
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val decided = if (Build.VERSION.SDK_INT < 31) {
            false
        } else if (prefs.getString(KEY_BUILD, null) == fingerprint && prefs.getString(KEY_STATE, null) != null) {
            // a decode that never finished (STATE_PROBING) counts as no AVIF
            prefs.getString(KEY_STATE, null) == STATE_YES
        } else {
            prefs.edit().putString(KEY_BUILD, fingerprint).putString(KEY_STATE, STATE_PROBING).commit()
            decode().also { prefs.edit().putString(KEY_STATE, if (it) STATE_YES else STATE_NO).commit() }
        }
        result = decided
        android.util.Log.i("Ecency", "AVIF decodes: $decided")
        return decided
    }

    private fun decodeProbe(context: Context): Boolean = Build.VERSION.SDK_INT >= 31 && runCatching {
        val bytes = context.resources.openRawResource(R.raw.avif_probe).use { it.readBytes() }
        val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes)))
        (bitmap.width == 64 && bitmap.height == 64).also { bitmap.recycle() }
    }.getOrDefault(false)

    /**
     * The answer without decoding: what [decodes] found in this process, else what a past launch saved for this
     * system build (a decode that never finished counts as no AVIF), else null (never probed here). Reads one small
     * preferences file, so a body image can decide its URL before any image request has run the probe.
     */
    fun saved(context: Context, fingerprint: String = Build.FINGERPRINT): Boolean? {
        result?.let { return it }
        if (Build.VERSION.SDK_INT < 31) return false
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getString(KEY_BUILD, null) != fingerprint) return null
        return prefs.getString(KEY_STATE, null)?.let { it == STATE_YES }
    }

    /**
     * A real AVIF from the image proxy failed to decode here, whatever the probe found (4.0.1: the proxy wrote the
     * AV1 High profile, 4:4:4, which many phones cannot decode, while the probe is 4:2:0): no AVIF from now on, for
     * this system build ([ImageLoading]).
     */
    fun markUndecodable(context: Context, fingerprint: String = Build.FINGERPRINT) {
        result = false
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_BUILD, fingerprint).putString(KEY_STATE, STATE_NO).apply()
        android.util.Log.i("Ecency", "AVIF decodes: false (a proxy AVIF failed to decode)")
    }

    /** What [decodes] found in this process, null while it has not run (tests set it with [override]). */
    fun known(): Boolean? = result

    /** Tests: the probe's answer ([value]), or null to read it again. */
    @androidx.annotation.VisibleForTesting
    fun override(value: Boolean?) { result = value }
}
