package com.ecency.core.app

import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSFileImmutable
import platform.Foundation.NSFileManager
import platform.Foundation.NSISOLatin1StringEncoding
import platform.Foundation.NSString
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.create
import platform.Foundation.stringWithContentsOfFile
import platform.Foundation.writeToFile
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * A draft that is not there reads as null; one whose file could not be read fails (Greptile on #3759): the reply
 * editor that reads its draft again when it shows keeps its text on a failed read and clears it only for a draft
 * confirmed gone, so the two must not both come back as null.
 */
@OptIn(ExperimentalForeignApi::class)
class FileDraftStorageTest {
    private val directory = NSTemporaryDirectory() + "drafts-" + NSUUID().UUIDString
    private val storage = FileDraftStorage(directory)

    @Test
    fun aMissingDraftIsNullAndAStoredOneReadsBack() {
        assertNull(storage.read("alice", "reply:bob/post"))
        storage.write("alice", "reply:bob/post", "{\"body\":\"hi\"}")
        assertEquals("{\"body\":\"hi\"}", storage.read("alice", "reply:bob/post"))
    }

    @Test
    fun aDraftWhoseFileCannotBeReadFailsInsteadOfReadingAsMissing() {
        storage.write("alice", "reply:bob/post", "{\"body\":\"hi\"}")
        // the draft's file replaced by something that is no readable text: a folder at its path
        val files = NSFileManager.defaultManager
        val file = files.subpathsAtPath(directory)!!.map { it as String }.single { it.endsWith(".json") }
        val path = "$directory/$file"
        files.removeItemAtPath(path, error = null)
        files.createDirectoryAtPath(path, withIntermediateDirectories = false, attributes = null, error = null)
        assertFailsWith<IllegalStateException> { storage.read("alice", "reply:bob/post") }
    }

    /** What the device refuses to delete is no success: it is deleted at a later start ([LocalDrafts.finishClears]). */
    @Test
    fun aDeleteThatTheDeviceRefusesFails() {
        for (who in listOf("alice", "bob", "carol")) storage.write(who, "new", who)
        val files = NSFileManager.defaultManager
        val file = "$directory/" + files.subpathsAtPath(directory)!!.map { it as String }
            .single { it.endsWith(".json") && NSString.stringWithContentsOfFile("$directory/$it", encoding = NSUTF8StringEncoding, error = null) == "alice" }
        fun locked(on: Boolean) = files.setAttributes(mapOf<Any?, Any?>(NSFileImmutable to on), ofItemAtPath = file, error = null)
        locked(true)
        assertFailsWith<IllegalStateException> { storage.clear("alice") }
        assertFailsWith<IllegalStateException> { storage.clearAll(setOf("bob")) }
        assertNull(storage.read("carol", "new"), "the others go all the same")
        locked(false)
        storage.clearAll(setOf("bob"))
        assertNull(storage.read("alice", "new"))
        assertEquals("bob", storage.read("bob", "new"))
        storage.clearAll(emptySet())
        assertNull(storage.read("bob", "new"))
        // nothing there is nothing left
        storage.clear("alice")
        storage.clearAll(emptySet())
    }

    @Test
    fun aFileThatIsNoTextReadsAsNoDraftNotAsAFailedRead() {
        storage.write("alice", "staged", "{\"body\":\"hi\"}")
        // the file there, but its bytes are no UTF-8 text (a corrupt file): no draft, which the editor replaces, never
        // a read that fails the same way on every Retry
        val files = NSFileManager.defaultManager
        val file = files.subpathsAtPath(directory)!!.map { it as String }.single { it.endsWith(".json") }
        NSString.create(string = "caf\u00e9").writeToFile("$directory/$file", atomically = true, encoding = NSISOLatin1StringEncoding, error = null)
        assertEquals("", storage.read("alice", "staged"))
        assertNull(LocalDraft.decode(""))
    }
}
