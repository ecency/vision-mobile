package com.ecency.core.app

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import org.kotlincrypto.hash.sha2.SHA256
import platform.Foundation.NSData
import platform.Foundation.NSFileManager
import platform.Foundation.NSString
import platform.Foundation.NSURL
import platform.Foundation.NSURLIsExcludedFromBackupKey
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.create
import platform.Foundation.dataWithContentsOfFile
import platform.Foundation.stringWithContentsOfFile
import platform.Foundation.writeToFile
import platform.posix.memcpy

/**
 * Local drafts as private files under [directory] (a folder in Application Support): one folder per account,
 * one file per slot, both named by the SHA-256 of their key, so account and post names never appear in a path.
 * The folder is marked excluded from iCloud and device backups each time it is created. Writes are atomic, and
 * a failed write throws so the editor can say the draft is not stored.
 */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
class FileDraftStorage(private val directory: String) : DraftStorage {
    private fun hash(text: String) = SHA256().digest(text.encodeToByteArray()).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

    private fun folder(account: String) = "$directory/${hash(account)}"

    private fun path(account: String, slot: String) = "${folder(account)}/${hash(slot)}.json"

    /** True when [directory] exists and carries the "excluded from backup" mark. */
    val isExcludedFromBackup: Boolean
        get() = NSURL.fileURLWithPath(directory).resourceValuesForKeys(listOf(NSURLIsExcludedFromBackupKey), error = null)
            ?.get(NSURLIsExcludedFromBackupKey) == true

    private fun ensureDirectory(account: String) {
        val manager = NSFileManager.defaultManager
        manager.createDirectoryAtPath(folder(account), withIntermediateDirectories = true, attributes = null, error = null)
        // unpublished text never goes into a backup; set on every write, since a recreated folder starts without it
        NSURL.fileURLWithPath(directory).setResourceValue(true, forKey = NSURLIsExcludedFromBackupKey, error = null)
    }

    /**
     * Null only for a draft that is not there; a file that is there but cannot be read fails (as Android's does). A file
     * read whose bytes are no UTF-8 text (a corrupt file) is no draft (""), as Android's read of it decodes to none:
     * failing it would make every Retry of the editor fail the same way.
     */
    override fun read(account: String, slot: String): String? {
        val path = path(account, slot)
        return NSString.stringWithContentsOfFile(path, encoding = NSUTF8StringEncoding, error = null)
            ?: when {
                !NSFileManager.defaultManager.fileExistsAtPath(path) -> null
                NSData.dataWithContentsOfFile(path) != null -> ""
                else -> throw IllegalStateException("could not read the draft")
            }
    }

    override fun write(account: String, slot: String, value: String?) {
        if (value == null) {
            NSFileManager.defaultManager.removeItemAtPath(path(account, slot), error = null)
            return
        }
        ensureDirectory(account)
        val ok = NSString.create(string = value).writeToFile(path(account, slot), atomically = true, encoding = NSUTF8StringEncoding, error = null)
        if (!ok) throw IllegalStateException("could not store the draft")
    }

    override fun clear(account: String) = delete(listOf(folder(account)))

    override fun clearAll(except: Set<String>) {
        val kept = except.map(::hash)
        val manager = NSFileManager.defaultManager
        val folders = manager.contentsOfDirectoryAtPath(directory, error = null)
            // it is there and cannot be listed: nothing says who is in it
            ?: if (manager.fileExistsAtPath(directory)) throw IllegalStateException(COULD_NOT_DELETE) else emptyList<Any?>()
        delete(folders.map { it as String }.filter { it !in kept }.map { "$directory/$it" })
    }

    /** Deletes each of [paths], also after one that stayed; fails for that one. */
    private fun delete(paths: List<String>) {
        val manager = NSFileManager.defaultManager
        val stayed = paths.count { !manager.removeItemAtPath(it, error = null) && manager.fileExistsAtPath(it) }
        check(stayed == 0) { COULD_NOT_DELETE }
    }

    private companion object {
        const val COULD_NOT_DELETE = "could not delete the drafts"
    }
}

/** Swift's picked image data into a [PickedImage]: one bulk copy, off the main thread at the call sites. */
@OptIn(ExperimentalForeignApi::class)
object PickedImages {
    fun from(data: NSData, name: String, mime: String, width: Int, height: Int): PickedImage {
        val size = data.length.toInt()
        val bytes = ByteArray(size)
        if (size > 0) bytes.usePinned { memcpy(it.addressOf(0), data.bytes, data.length) }
        return PickedImage(bytes, name, mime, width, height)
    }

    /** The image's bytes for ImageIO (the avatar crop). */
    @OptIn(BetaInteropApi::class)
    fun data(image: PickedImage): NSData = image.bytes.let { b ->
        if (b.isEmpty()) NSData() else b.usePinned { NSData.create(bytes = it.addressOf(0), length = b.size.convert()) }
    }
}
