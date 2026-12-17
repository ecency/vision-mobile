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
 * picks can read it, and only for that share. The folder keeps the last image alone.
 */
object SharedImages {
    internal const val MAX_BYTES = 10L * 1024 * 1024
    private const val DIR = "shared"

    /** The content uri of the downloaded image, or null when the answer was not an image of ours to share. */
    suspend fun download(context: Context, url: String): Uri? = withContext(Dispatchers.IO) {
        if (!url.startsWith("https://")) return@withContext null
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 30_000
        conn.readTimeout = 30_000
        try {
            if (conn.responseCode != 200 || conn.contentLengthLong > MAX_BYTES) return@withContext null
            val dir = File(context.cacheDir, DIR).apply { mkdirs() }
            dir.listFiles()?.forEach { it.delete() }
            val file = File(dir, "${url.hashCode().toUInt()}.png")
            var total = 0L
            conn.inputStream.use { input ->
                file.outputStream().use { out ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        total += n
                        if (total > MAX_BYTES) { out.close(); file.delete(); return@withContext null }
                        out.write(buffer, 0, n)
                    }
                }
            }
            FileProvider.getUriForFile(context, "${context.packageName}.editorfiles", file)
        } finally {
            conn.disconnect()
        }
    }
}
