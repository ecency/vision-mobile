package com.ecency.app

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * An image handed to the system share sheet (a year recap's card, #3811): downloaded (https only, 30 s, at most
 * [MAX_BYTES]) into one private cache folder and offered through the app's file provider, so only the app the reader
 * picks can read it, and only for that share. Each share has a file of its own, kept for an hour ([store]).
 */
object SharedImages {
    internal const val MAX_BYTES = 10L * 1024 * 1024
    private const val DIR = "shared"

    /** How long a shared image stays for the app it went to. */
    internal const val KEEP_MILLIS = 60 * 60_000L

    /** The content uri of the downloaded image, or null when the answer was not an image of ours to share. */
    suspend fun download(context: Context, url: String): Uri? = withContext(Dispatchers.IO) {
        if (!url.startsWith("https://")) return@withContext null
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 30_000
        conn.readTimeout = 30_000
        try {
            if (conn.responseCode != 200 || conn.contentLengthLong > MAX_BYTES) return@withContext null
            val file = conn.inputStream.use { store(File(context.cacheDir, DIR), it, System.currentTimeMillis()) } ?: return@withContext null
            FileProvider.getUriForFile(context, "${context.packageName}.editorfiles", file)
        } finally {
            conn.disconnect()
        }
    }

    /** The first bytes of every PNG: the cards are PNGs, and a file offered as image/png must be one. */
    private val PNG = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

    /**
     * Writes [input] into [dir] as a file of its own, or null when it is not a PNG of at most [MAX_BYTES] (an error
     * page, a captive portal's answer). Earlier shares stay for [KEEP_MILLIS]: the app one went to may read it later
     * (a queued upload), and the share guard is released when the chooser opens, not when that app is done.
     */
    internal fun store(dir: File, input: java.io.InputStream, nowMillis: Long): File? {
        dir.mkdirs()
        dir.listFiles()?.filter { nowMillis - it.lastModified() > KEEP_MILLIS }?.forEach { it.delete() }
        val file = File.createTempFile("card-", ".png", dir)
        var total = 0L
        var head = ByteArray(0)
        // a download cut halfway (a timeout) leaves no partial file behind either
        val ok = try {
            file.outputStream().use { out ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                total += n
                if (total > MAX_BYTES) return@use false
                if (head.size < PNG.size) head += buffer.copyOf(minOf(n, PNG.size - head.size))
                out.write(buffer, 0, n)
            }
            head.contentEquals(PNG)
            }
        } catch (e: java.io.IOException) {
            file.delete()
            throw e
        }
        if (!ok) {
            file.delete()
            return null
        }
        file.setLastModified(nowMillis)
        return file
    }
}
