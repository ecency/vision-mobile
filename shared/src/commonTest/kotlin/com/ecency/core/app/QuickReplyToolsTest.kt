package com.ecency.core.app

import com.ecency.core.api.FakeTransport
import com.ecency.core.api.Fixtures.entry
import com.ecency.core.api.Sent
import com.ecency.core.api.model.Post
import com.ecency.core.api.model.PostKey
import com.ecency.core.api.rpc.HttpResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * RN quick reply (quickPostModalContent in comment mode): the image button (one image, `text\n\n ![](url)`), the
 * clipboard chip, dictation, AI assist (improve, grammar, summarize) and expand, over [ComposeReplyModel].
 */
class QuickReplyToolsTest {
    private val key = PostKey("alice", "root")
    private val parent = Post("alice", "root")
    private val url = "https://images.ecency.com/DQmReply/photo.jpg"

    private fun handler(): suspend FakeTransport.(Sent) -> HttpResult = { req ->
        when (req.method) {
            "condenser_api.broadcast_transaction" -> FakeTransport.result(req, "null")
            "bridge.get_post" -> FakeTransport.result(req, entry("alice", "root"))
            else -> TestApp.chain(req) ?: HttpResult(500, "")
        }
    }

    private fun TestScope.signedIn(): TestApp {
        val app = TestApp(this, handler = handler())
        app.signIn()
        app.env.session.start()
        testScheduler.advanceUntilIdle()
        return app
    }

    private fun TestApp.uploads(answer: suspend (WaveImageSource) -> String?): MutableList<Pair<String, WaveImageSource>> {
        val asked = mutableListOf<Pair<String, WaveImageSource>>()
        env.waves.attacher = object : WaveImageAttacher {
            override suspend fun attach(username: String, source: WaveImageSource): String? {
                asked += username to source
                return answer(source)
            }
        }
        return asked
    }

    private fun TestApp.sentBody(): String =
        broadcasts().last().params.jsonArray.single().jsonObject.getValue("operations").jsonArray[0].jsonArray[1].jsonObject.getValue("body").jsonPrimitive.content

    private fun TestApp.sentPermlink(): String =
        broadcasts().last().params.jsonArray.single().jsonObject.getValue("operations").jsonArray[0].jsonArray[1].jsonObject.getValue("permlink").jsonPrimitive.content

    @Test
    fun aRetryOfAReplyDeletedHereSinceTakesANewPermlink() = runTest {
        var offline = true
        val app = TestApp(this) { req ->
            if (req.method == "condenser_api.broadcast_transaction" && offline) throw IllegalStateException("offline")
            handler()(req)
        }
        app.signIn()
        app.env.session.start()
        testScheduler.advanceUntilIdle()
        val reply = app.env.replyModel(key, parent)
        reply.setText("Nice post")
        reply.send()
        testScheduler.advanceUntilIdle()
        val first = app.sentPermlink()
        // the lost reply landed after all and was deleted from this device: a retry is a new reply, as in the editor
        app.env.api.posts.forgetLocal(PostKey(TestApp.USER, first))
        app.now += 1_000
        offline = false
        reply.clearError()
        reply.send()
        testScheduler.advanceUntilIdle()
        assertTrue(app.broadcasts().size >= 2, reply.current.error?.message)
        assertNotEquals(first, app.sentPermlink())
    }

    @Test
    fun aReplyDeletedHereThatALaggingNodeStillHoldsIsSentAgainUnderANewPermlink() = runTest {
        var offline = true
        var lagging: String? = null
        val app = TestApp(this) { req ->
            if (req.method == "condenser_api.broadcast_transaction" && offline) throw IllegalStateException("offline")
            // a node a moment behind the chain still holds the reply that was deleted
            if (req.method == "database_api.find_comments" && lagging != null && TestApp.commentAsked(req) == (TestApp.USER to lagging)) {
                return@TestApp TestApp.comments(req, entry(TestApp.USER, lagging!!, parent = "alice" to "root").replace("Body of $lagging", "Nice post"))
            }
            handler()(req)
        }
        app.signIn()
        app.env.session.start()
        testScheduler.advanceUntilIdle()
        val reply = app.env.replyModel(key, parent)
        reply.setText("Nice post")
        reply.send()
        testScheduler.advanceUntilIdle()
        val first = app.sentPermlink()
        app.env.api.posts.forgetLocal(PostKey(TestApp.USER, first))
        lagging = first
        app.now += 1_000
        offline = false
        reply.clearError()
        val before = app.broadcasts().size
        reply.send()
        testScheduler.advanceUntilIdle()
        assertEquals(before + 1, app.broadcasts().size, "sent again, never taken as published: " + reply.current.error?.message)
        assertNotEquals(first, app.sentPermlink())
    }

    /** A photo that waits goes neither with a send that failed nor with the one that got through: only its writer gives it up. */
    @Test
    fun aPhotoThatWaitsOutlivesItsReply() = runTest {
        var offline = true
        val app = TestApp(this) { req ->
            if (req.method == "condenser_api.broadcast_transaction" && offline) throw IllegalStateException("offline")
            handler()(req)
        }
        app.signIn()
        app.env.session.start()
        app.env.waves.attacher = object : WaveImageAttacher {
            override suspend fun attach(username: String, source: WaveImageSource): String? = null
            override suspend fun attach(username: String, source: WaveImageSource, taken: suspend (PickedImage) -> Unit): String? {
                val image = PickedImage(ByteArray(10), "photo.jpg", "image/jpeg", 12, 8)
                taken(image)
                throw ImageNotSent(image, IllegalStateException("offline"))
            }
        }
        testScheduler.advanceUntilIdle()
        val reply = app.env.replyModel(key, parent)
        reply.setText("Nice post")
        reply.attach(WaveImageSource.CAMERA)
        testScheduler.advanceUntilIdle()
        assertTrue(reply.current.canRetryImage)
        reply.send()
        testScheduler.advanceUntilIdle()
        assertNotNull(reply.current.error)
        assertFalse(reply.current.canRetryImage, "the message is the reply's")
        reply.clearError()
        testScheduler.advanceUntilIdle()
        assertTrue(reply.current.canRetryImage)
        // another picture instead of it
        reply.pickUploaded(url)
        testScheduler.advanceUntilIdle()
        assertEquals(url, reply.current.imageUrl)
        assertTrue(reply.current.canRetryImage)
        offline = false
        reply.send()
        testScheduler.advanceUntilIdle()
        assertNotNull(reply.current.sent)
        val next = app.env.replyModel(key, parent)
        testScheduler.advanceUntilIdle()
        assertTrue(next.current.canRetryImage)
        next.clearError()
        testScheduler.advanceUntilIdle()
        assertFalse(next.current.canRetryImage)
        assertTrue(app.env.keptPhotos.of(TestApp.USER, LocalDrafts.reply("alice", "root")).isEmpty())
    }

    @Test
    fun anImageGoesThroughTheAppsUploadAndOutWithTheReplyAsRnWritesIt() = runTest {
        val app = signedIn()
        val reply = app.env.replyModel(key, parent)
        // no uploader wired: a notice, nothing attached
        reply.attach(WaveImageSource.GALLERY)
        assertEquals(WaveComposeModel.NO_UPLOAD, reply.current.error?.message)
        reply.clearError()
        val upload = CompletableDeferred<String?>()
        val asked = app.uploads { upload.await() }
        reply.setText("Nice post")
        reply.attach(WaveImageSource.CAMERA)
        testScheduler.advanceUntilIdle()
        assertTrue(reply.current.isAttaching)
        assertFalse(reply.current.canSend, "Reply waits for the upload")
        upload.complete(url)
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(TestApp.USER to WaveImageSource.CAMERA), asked, "uploaded for the account that opened the composer")
        assertEquals(url, reply.current.imageUrl)
        assertFalse(reply.current.isAttaching)
        reply.send()
        testScheduler.advanceUntilIdle()
        assertEquals("Nice post\n\n ![]($url)", app.sentBody(), "RN _submitPost: the text, a blank line, then the image")
        assertNull(reply.current.imageUrl, "a sent reply starts empty")
    }

    @Test
    fun anImageFromTheUploadsGalleryBecomesTheRepliesOneImageAsRnsUploadsGalleryModal() = runTest {
        val app = signedIn()
        val reply = app.env.replyModel(key, parent)
        val gallery = "https://images.ecency.com/DQmGallery/funny.gif"
        // RN UploadsGalleryModal allowMultiple={false}: a tapped upload is the reply's image, nothing is uploaded
        reply.pickUploaded(gallery)
        assertEquals(gallery, reply.current.imageUrl)
        assertFalse(reply.current.isAttaching)
        testScheduler.advanceUntilIdle()
        assertEquals(gallery, ComposeReplyModel(app.env, key, parent).also { testScheduler.advanceUntilIdle() }.current.imageUrl, "saved with the draft like an uploaded one")
        reply.setText("Nice post")
        // a second pick replaces it, as RN's one image
        reply.pickUploaded(url)
        assertEquals(url, reply.current.imageUrl)
        // only a clean https address goes into a body
        reply.pickUploaded("http://images.ecency.com/x.jpg")
        reply.pickUploaded("https://images.ecency.com/a b.jpg")
        reply.pickUploaded("https://images.ecency.com/x.jpg)<script>")
        assertEquals(url, reply.current.imageUrl)
        // an older upload on another host is the gallery's too (the editor inserts it as well)
        reply.pickUploaded("https://img.esteem.app/old.gif")
        assertEquals("https://img.esteem.app/old.gif", reply.current.imageUrl)
        reply.pickUploaded(url)
        // not while a picked image is still uploading: the upload's answer would replace it
        val upload = CompletableDeferred<String?>()
        app.uploads { upload.await() }
        reply.attach(WaveImageSource.GALLERY)
        testScheduler.advanceUntilIdle()
        reply.pickUploaded(gallery)
        assertEquals(url, reply.current.imageUrl)
        upload.complete(null)
        testScheduler.advanceUntilIdle()
        reply.pickUploaded(gallery)
        reply.send()
        testScheduler.advanceUntilIdle()
        assertEquals("Nice post\n\n ![]($gallery)", app.sentBody(), "sent as RN writes a reply image")
    }

    @Test
    fun anUploadsGalleryPickIsTheComposersOwnersOnly() = runTest {
        val app = signedIn()
        val reply = ComposeReplyModel(app.env, key, parent)
        testScheduler.advanceUntilIdle()
        app.signIn("spike-bob")
        app.env.session.switchTo("spike-bob")
        testScheduler.advanceUntilIdle()
        // a sheet left open across a switch: another account's gallery image never lands in this account's reply
        reply.pickUploaded(url)
        assertNull(reply.current.imageUrl)
        assertEquals(ComposeReplyModel.ACCOUNT_CHANGED, reply.current.error?.message)
    }

    @Test
    fun anImageAloneIsAReplyAndRemovingItLeavesNothingToSend() = runTest {
        val app = signedIn()
        app.uploads { url }
        val reply = app.env.replyModel(key, parent)
        assertFalse(reply.current.canSend)
        reply.attach(WaveImageSource.GALLERY)
        testScheduler.advanceUntilIdle()
        assertTrue(reply.current.canSend, "RN: the body is the image line, which is not empty")
        reply.removeImage()
        assertNull(reply.current.imageUrl)
        assertFalse(reply.current.canSend)
        // a cancelled picker attaches nothing
        app.uploads { null }
        reply.attach(WaveImageSource.FILES)
        testScheduler.advanceUntilIdle()
        assertNull(reply.current.imageUrl)
        assertFalse(reply.current.isAttaching)
    }

    @Test
    fun theClipboardChipPastesOnceAndStaysClosed() = runTest {
        val app = signedIn()
        val asked = app.uploads { url }
        val reply = app.env.replyModel(key, parent)
        reply.setClipboardHasImage(true)
        assertTrue(reply.current.clipboardChip)
        reply.pasteClipboardImage()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(TestApp.USER to WaveImageSource.CLIPBOARD), asked)
        assertEquals(url, reply.current.imageUrl)
        assertFalse(reply.current.clipboardChip)
        reply.setClipboardHasImage(true)
        assertFalse(reply.current.clipboardChip, "RN dismissedClipboardRef: once used it does not come back")
    }

    @Test
    fun theImageSheetsTilesAttachThroughTheSameUploadAsTheEditorsSheetOffers() = runTest {
        val app = signedIn()
        val asked = app.uploads { url }
        val reply = app.env.replyModel(key, parent)
        reply.setClipboardHasImage(true)
        // the editor's sheet tiles, in the order it shows them
        for (source in MediaSourceMenus.editorUploads(camera = true, paste = true).map { it.source }) {
            reply.attachFrom(source)
            testScheduler.advanceUntilIdle()
        }
        assertEquals(
            listOf(WaveImageSource.GALLERY, WaveImageSource.FILES, WaveImageSource.CAMERA, WaveImageSource.CLIPBOARD).map { TestApp.USER to it },
            asked,
        )
        assertFalse(reply.current.clipboardChip, "the paste tile uses the clipboard as the chip does, and the chip goes")
        // a link is not a tile of this sheet: nothing is attached for it
        reply.attachFrom(MediaSource.LINK)
        testScheduler.advanceUntilIdle()
        assertEquals(4, asked.size)
    }

    @Test
    fun dictationAndAiAssistWriteIntoTheReplyAsInRn() = runTest {
        val app = signedIn()
        val reply = app.env.replyModel(key, parent)
        assertEquals(listOf("improve", "check_grammar", "summarize"), reply.aiActions, "RN quick reply supportedActions")
        assertEquals(TestApp.USER, reply.aiOwner)
        assertEquals(LocalDrafts.reply("alice", "root"), reply.paidScope, "the editor's reply mode pays in the same scope")
        reply.setText("hello")
        assertEquals("hello", reply.aiText)
        val seq = reply.current.prefillSeq
        assertTrue(reply.insertDictation("world"))
        assertEquals("hello world", reply.current.text, "the transcript after one space")
        assertTrue(reply.current.prefillSeq > seq, "the text field takes the new text")
        assertTrue(reply.applyAiResult("improve", "Hello, world."))
        assertEquals("Hello, world.", reply.current.text)
        assertFalse(reply.applyAiResult(AiAssistModel.RECAP_ACTION, "recap"), "a recap is copy only")
        assertFalse(reply.applyAiResult("title", "A title"), "not one of the reply's actions")
        assertEquals("Hello, world.", reply.current.text)
    }

    @Test
    fun expandCarriesTheImageIntoTheFullEditorAsRnDoes() = runTest {
        val app = signedIn()
        app.uploads { url }
        val reply = app.env.replyModel(key, parent)
        reply.setText("half a thought")
        reply.attach(WaveImageSource.GALLERY)
        testScheduler.advanceUntilIdle()
        var args: EditorArgs? = null
        reply.expand { args = it }
        testScheduler.advanceUntilIdle()
        assertEquals(EditorKind.REPLY, args?.kind)
        // RN editorContainer: replyMediaUrls go into the reply's body as ` ![](url)` after a blank line
        assertEquals("half a thought\n\n ![]($url)", reply.current.text)
        assertNull(reply.current.imageUrl)
        val stored = app.env.localDrafts.load(TestApp.USER, LocalDrafts.reply("alice", "root"))
        assertEquals("half a thought\n\n ![]($url)", stored?.body)
    }

    @Test
    fun anAttachedImageSurvivesARestartWithTheDraftUntilItIsRemovedOrSent() = runTest {
        val app = signedIn()
        app.uploads { url }
        val slot = LocalDrafts.reply("alice", "root")
        val reply = app.env.replyModel(key, parent)
        reply.setText("Nice post")
        reply.attach(WaveImageSource.GALLERY)
        testScheduler.advanceUntilIdle()
        // the app is closed and opened again: a new composer over the same device storage
        val reopened = ComposeReplyModel(app.env, key, parent)
        testScheduler.advanceUntilIdle()
        assertEquals("Nice post", reopened.current.text)
        assertEquals(url, reopened.current.imageUrl, "the uploaded image is part of the saved reply draft")
        reopened.removeImage()
        testScheduler.advanceUntilIdle()
        assertNull(app.env.localDrafts.load(TestApp.USER, slot)?.replyImage, "removing the image updates the saved draft")
        assertNull(ComposeReplyModel(app.env, key, parent).also { testScheduler.advanceUntilIdle() }.current.imageUrl)
        // an image alone is a draft too
        reopened.setText("")
        reopened.attach(WaveImageSource.CAMERA)
        testScheduler.advanceUntilIdle()
        val imageOnly = ComposeReplyModel(app.env, key, parent)
        testScheduler.advanceUntilIdle()
        assertEquals(url, imageOnly.current.imageUrl)
        assertTrue(imageOnly.current.canSend)
        imageOnly.send()
        testScheduler.advanceUntilIdle()
        assertEquals(com.ecency.core.api.waves.WavePublish.body("", url), app.sentBody())
        assertNull(app.env.localDrafts.load(TestApp.USER, slot), "a sent reply leaves no draft, image included")
    }

    @Test
    fun aTextOnlyReplyDraftFromAnEarlierBuildStillOpens() = runTest {
        val app = signedIn()
        val slot = LocalDrafts.reply("alice", "root")
        app.env.localDrafts.saveRaw(TestApp.USER, slot, """{"title":"","body":"old words","tags":[],"updated":1,"description":"","thumb":"","reblog":false}""")
        val reply = ComposeReplyModel(app.env, key, parent)
        testScheduler.advanceUntilIdle()
        assertEquals("old words", reply.current.text)
        assertNull(reply.current.imageUrl)
        assertFalse("replyImage" in LocalDraft(body = "x").encode(), "a draft without an image is written as before")
    }

    @Test
    fun expandWaitsForARunningUploadSoTheImageIsNotLost() = runTest {
        val app = signedIn()
        val upload = CompletableDeferred<String?>()
        app.uploads { upload.await() }
        val reply = app.env.replyModel(key, parent)
        reply.setText("half a thought")
        reply.attach(WaveImageSource.GALLERY)
        testScheduler.advanceUntilIdle()
        var args: EditorArgs? = null
        reply.expand { args = it }
        testScheduler.advanceUntilIdle()
        assertNull(args, "the editor does not open while the image is uploading")
        assertFalse(reply.current.isKept)
        assertEquals("half a thought", reply.current.text)
        upload.complete(url)
        testScheduler.advanceUntilIdle()
        assertEquals(url, reply.current.imageUrl, "the upload still lands in the reply")
        reply.expand { args = it }
        testScheduler.advanceUntilIdle()
        assertEquals(EditorKind.REPLY, args?.kind)
        assertEquals("half a thought\n\n ![]($url)", reply.current.text)
    }

    /** The text is only in memory then: the sheet says it, and does not hand over to an editor that would read an older one. */
    @Test
    fun aReplyTheDeviceDoesNotKeepIsSaidAndStaysInItsSheet() = runTest {
        val app = signedIn()
        val disk = InMemoryDraftStorage()
        var full = false
        app.env.draftStorage = object : DraftStorage by disk {
            override fun write(account: String, slot: String, value: String?) = if (full) error("no room") else disk.write(account, slot, value)
        }
        val reply = app.env.replyModel(key, parent)
        reply.setText("kept")
        testScheduler.advanceUntilIdle()
        assertFalse(reply.current.notKept)
        assertTrue(reply.current.isKept)
        full = true
        reply.setText("kept, and more")
        testScheduler.advanceUntilIdle()
        assertTrue(reply.current.notKept)
        assertFalse(reply.current.isKept, "a screen chosen elsewhere leaves it in front")
        var args: EditorArgs? = null
        reply.expand { args = it }
        testScheduler.advanceUntilIdle()
        assertNull(args, "the editor would open with the older text")
        assertEquals("kept, and more", reply.current.text)
        full = false
        reply.expand { args = it }
        testScheduler.advanceUntilIdle()
        assertFalse(reply.current.notKept)
        assertEquals("kept, and more", app.env.localDrafts.load(TestApp.USER, LocalDrafts.reply(key.author, key.permlink))?.body)
        assertEquals(EditorKind.REPLY, args?.kind)
    }

    /** The editor saved the shared slot: a composer uploading an image, or with a change not saved yet, keeps its own. */
    @Test
    fun aDraftSavedElsewhereNeverReplacesAnUploadOrUnsavedTyping() = runTest {
        val app = signedIn()
        val upload = CompletableDeferred<String?>()
        app.uploads { upload.await() }
        val reply = app.env.replyModel(key, parent)
        reply.setText("half")
        reply.attach(WaveImageSource.GALLERY)
        testScheduler.advanceUntilIdle()
        assertTrue(reply.current.isAttaching)
        val slot = LocalDrafts.reply("alice", "root")
        app.env.localDrafts.save(TestApp.USER, slot, LocalDraft(body = "from the editor", updated = 1))
        app.env.replyDraftWrittenElsewhere(key)
        testScheduler.advanceUntilIdle()
        assertEquals("half", reply.current.text, "not while the image uploads")
        upload.complete(url)
        testScheduler.advanceUntilIdle()
        assertEquals(url, reply.current.imageUrl, "the upload still lands")

        reply.setText("half, typed on")
        app.env.localDrafts.save(TestApp.USER, slot, LocalDraft(body = "from the editor", updated = 2))
        app.env.replyDraftWrittenElsewhere(key)
        testScheduler.advanceUntilIdle()
        assertEquals("half, typed on", reply.current.text, "not while a change typed here waits to be saved")

        app.env.localDrafts.save(TestApp.USER, slot, LocalDraft(body = "from the editor", updated = 3))
        app.env.replyDraftWrittenElsewhere(key)
        testScheduler.advanceUntilIdle()
        assertEquals("from the editor", reply.current.text, "otherwise the saved draft is read again")
        assertNull(reply.current.imageUrl, "with its image: none")
    }

    /** Review of #3756: a read that brings nothing back keeps the sheet; an echo of the model's own text saves nothing. */
    @Test
    fun aReloadKeepsTheSheetOnAFailedReadAndAnEchoNeverBlocksTheNext() = runTest {
        val app = signedIn()
        val reply = app.env.replyModel(key, parent)
        testScheduler.advanceUntilIdle()
        reply.setText("mine")
        testScheduler.advanceUntilIdle()
        val slot = LocalDrafts.reply("alice", "root")
        // nothing read back (a failed read; the editor just saved): the sheet keeps its text
        app.env.localDrafts.delete(TestApp.USER, slot)
        app.env.replyDraftWrittenElsewhere(key)
        testScheduler.advanceUntilIdle()
        assertEquals("mine", reply.current.text)
        // a stale error goes with a reload
        reply.setText("")
        testScheduler.advanceUntilIdle()
        reply.send()
        assertNotNull(reply.current.error)
        app.env.localDrafts.save(TestApp.USER, slot, LocalDraft(body = "from the editor", updated = 1))
        app.env.replyDraftWrittenElsewhere(key)
        testScheduler.advanceUntilIdle()
        assertEquals("from the editor", reply.current.text)
        assertNull(reply.current.error, "the error was about the text the reload replaced")
        // iOS sets its field from prefillSeq and echoes the text back: no save starts, so the next editor save applies
        reply.setText("from the editor")
        app.env.localDrafts.save(TestApp.USER, slot, LocalDraft(body = "newer from the editor", updated = 2))
        app.env.replyDraftWrittenElsewhere(key)
        testScheduler.advanceUntilIdle()
        assertEquals("newer from the editor", reply.current.text)
    }
}
