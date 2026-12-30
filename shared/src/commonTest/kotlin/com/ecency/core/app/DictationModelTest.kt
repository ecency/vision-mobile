package com.ecency.core.app

import com.ecency.core.api.rpc.HttpResult
import com.ecency.core.auth.AuthHttpRequest
import com.ecency.core.editor.TextSelection
import com.ecency.core.hive.GoldenVectors
import com.ecency.core.secure.AuthType
import com.ecency.core.secure.KeyVault
import com.ecency.core.secure.PinLock
import com.ecency.core.secure.VaultAccount
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Dictation against a fake recorder and a scripted transcription endpoint: no microphone, no audio sent anywhere. */
class DictationModelTest {
    private val user = TestApp.USER
    private val other = "spike-other"

    private class FakeRecorder : DictationRecorder {
        var permission = true
        var startFails = false
        var recording = false
        var clips = 0
        val files = mutableMapOf<String, ByteArray>()
        val events = mutableListOf<String>()

        override fun hasPermission() = permission

        var tag = ""

        override fun start(ownerTag: String): Boolean {
            if (startFails || !DictationClips.isTag(ownerTag)) return false
            tag = ownerTag
            recording = true
            events += "start"
            return true
        }

        override fun stop(): String? {
            if (!recording) return null
            recording = false
            val path = "${tag}_clip-${++clips}.m4a"
            files[path] = "audio-$clips".encodeToByteArray()
            events += "stop"
            return path
        }

        override fun cancel() {
            if (recording) events += "cancel"
            recording = false
        }

        var unreadable = false

        override fun read(path: String): ByteArray? = if (unreadable) null else files[path]

        override fun delete(path: String) {
            files.remove(path)
        }

        override fun clipNames(): List<String> = files.keys.toList()
    }

    private inner class World(val scope: TestScope, val storage: InMemoryDraftStorage = InMemoryDraftStorage(), val recorder: FakeRecorder = FakeRecorder()) {
        /** Every upload that reached the endpoint: the raw multipart body. */
        val uploads = mutableListOf<String>()
        val answers = ArrayDeque<() -> HttpResult>()
        var transcript = "Hello from the microphone."
        var freeUnits = 0
        var unitCost = 15
        var priceDown = false
        var keys = 0
        val app = TestApp(scope) { TestApp.chain(it) ?: HttpResult(500, "") }

        init {
            app.env.draftStorage = storage
            app.env.dictationRecorder = recorder
            app.env.idempotencyKey = { "key-${++keys}-abcdef" }
            app.authBackend.privateApi = { r -> answer(r) }
            listOf(user, other).forEach { name ->
                KeyVault(app.store).save(VaultAccount(name, AuthType.POSTING_KEY, postingKey = GoldenVectors.WIF, accessToken = "token-$name"))
            }
            KeyVault(app.store).setCurrentUsername(user)
            PinLock(KeyVault(app.store), 16).setPin("1234")
            app.env.session.start()
            app.env.appLock.start()
            idle()
            unlock()
        }

        fun unlock() {
            "1234".forEach { app.env.appLock.enterDigit(it.digitToInt()) }
            idle()
        }

        private fun answer(r: AuthHttpRequest): HttpResult = when (r.url.substringAfter("/private-api/")) {
            "ai-transcribe-price" -> if (priceDown) HttpResult(500, "") else HttpResult(200, """{"unit_seconds":30,"unit_cost":$unitCost,"free_limit":0,"free_remaining":$freeUnits,"max_seconds":300,"max_bytes":26214400}""")
            "points" -> HttpResult(200, """{"points":"500.000"}""")
            "ai-transcribe" -> {
                assertTrue(r.contentType!!.startsWith("multipart/form-data; boundary="))
                uploads += r.bytes!!.decodeToString()
                answers.removeFirstOrNull()?.invoke() ?: HttpResult(200, """{"text":${kotlinx.serialization.json.JsonPrimitive(transcript)},"units":1,"cost":15}""")
            }
            "drafts-add" -> HttpResult(200, """{"drafts":[$DRAFT]}""")
            "drafts" -> HttpResult(200, "[$DRAFT]")
            else -> HttpResult(200, "{}")
        }

        fun idle() = scope.testScheduler.advanceUntilIdle()

        /** The phone's clocks move with the scheduler. */
        fun pass(millis: Long) {
            var left = millis
            while (left > 0) {
                val step = minOf(left, DictationModel.TICK_MILLIS)
                app.now += step
                app.monotonic += step
                scope.testScheduler.advanceTimeBy(step)
                scope.testScheduler.runCurrent()
                left -= step
            }
        }

        fun editor(text: String = "Typed first.", args: EditorArgs = EditorArgs(EditorKind.NEW_POST)): EditorModel {
            val m = app.env.editorModel(args)
            m.start()
            idle()
            m.setBody(text, TextSelection(text.length))
            idle()
            return m
        }

        val sheets = mutableListOf<DictationModel>()

        fun sheet(editor: AiTextTarget): DictationModel {
            val m = app.env.dictationModel(editor)
            sheets += m
            m.start()
            scope.testScheduler.runCurrent()
            return m
        }

        fun field(upload: String, name: String): String = upload.substringAfter("name=\"$name\"\r\n\r\n").substringBefore("\r\n--")
    }

    private companion object {
        const val DRAFT = """{"_id":"d9","title":"","body":"Typed first.","tags":"","modified":"2026-10-06T11:00:00.000Z"}"""
    }

    private fun down(): HttpResult = throw IllegalStateException("connection lost")

    /** Runs [block] and closes every sheet afterwards, also after a failed assertion (a recording left running ticks forever). */
    private fun world(block: suspend TestScope.(World) -> Unit) = runTest {
        val w = World(this)
        try {
            block(w)
        } finally {
            w.sheets.forEach { runCatching { it.close() } }
        }
    }

    @Test
    fun theRateShowsBeforeRecordingAndTheStopButtonStatesTheCost() = world { w ->
        val m = w.sheet(w.editor())
        assertEquals("15 Points per 30 seconds", m.current.costLine)
        assertEquals("Balance: 500.000 POINTS", m.current.balanceLine)
        assertEquals("Record", m.current.mainLabel)
        assertEquals("Stop to transcribe and add it to your post. Up to 5 minutes.", m.current.hintLine)
        m.main()
        assertEquals(DictationPhase.RECORDING, m.current.phase)
        w.pass(1_000)
        assertEquals("0:01", m.current.clock)
        assertEquals("15 Points so far", m.current.costLine)
        assertEquals("Stop (15 Points)", m.current.mainLabel)
        w.pass(30_000)
        assertEquals("Stop (30 Points)", m.current.mainLabel, "a started unit is a billed unit")
        assertTrue(w.uploads.isEmpty(), "nothing is uploaded or charged while recording")
        m.interrupt()
    }

    @Test
    fun stopUploadsTheClipOnceAndTheTranscriptGoesInAtTheCaret() = runTest {
        val w = World(this)
        val editor = w.editor("Typed first.")
        val m = w.sheet(editor)
        m.main()
        w.pass(4_300)
        m.main()
        w.idle()
        val upload = w.uploads.single()
        assertEquals("token-$user", w.field(upload, "code"))
        assertEquals("4300", w.field(upload, "duration_ms"))
        assertEquals("key-1-abcdef", w.field(upload, "idempotency_key"))
        assertTrue("name=\"audio\"; filename=\"dictation.m4a\"\r\nContent-Type: audio/m4a\r\n\r\naudio-1\r\n--" in upload)
        assertFalse("name=\"us\"" in upload, "the server takes the account from the code")
        assertEquals("Typed first. Hello from the microphone.", editor.current.body)
        assertEquals(1, m.current.segments)
        assertEquals("Record more", m.current.mainLabel)
        // the sheet has no Done button: the hint says how it closes
        assertEquals("Added to your post. Record more, or swipe down to close.", m.current.hintLine)
        assertTrue(w.recorder.files.isEmpty(), "the clip is deleted once its transcript arrived")
        assertNull(w.app.env.paidIntents.load(user, DictationModel.KIND, "new"))
        // the next segment is a new clip with a new key; no space is doubled after whitespace
        editor.setBody(editor.current.body + "\n", TextSelection(editor.current.body.length + 1))
        m.main()
        w.pass(1_000)
        m.main()
        w.idle()
        assertEquals("Typed first. Hello from the microphone.\nHello from the microphone.", editor.current.body)
        assertEquals(listOf("key-1-abcdef", "key-2-abcdef"), w.uploads.map { w.field(it, "idempotency_key") })
    }

    @Test
    fun theTranscriptReplacesTheSelection() = runTest {
        val w = World(this)
        val editor = w.editor("one two three")
        editor.setSelection(TextSelection(4, 7))
        w.transcript = "2"
        val m = w.sheet(editor)
        m.main()
        w.pass(500)
        m.main()
        w.idle()
        assertEquals("one 2 three", editor.current.body)
        assertEquals(TextSelection(5), editor.current.selection)
    }

    @Test
    fun withoutThePermissionNothingRecords() = world { w ->
        w.recorder.permission = false
        val m = w.sheet(w.editor())
        m.main()
        assertTrue(m.current.askPermission)
        assertEquals(DictationPhase.IDLE, m.current.phase)
        m.permissionAnswered(false)
        assertTrue(m.current.denied)
        assertTrue(w.recorder.events.isEmpty())
        m.main()
        w.recorder.permission = true
        m.permissionAnswered(true)
        assertEquals(DictationPhase.RECORDING, m.current.phase)
        assertFalse(m.current.denied)
        m.interrupt()
        // a recorder that refuses to start says so and can be tried again
        w.recorder.startFails = true
        m.main()
        assertTrue(m.current.recorderFailed)
        assertEquals(DictationPhase.IDLE, m.current.phase)
    }

    @Test
    fun aLostAnswerKeepsTheClipAndCheckAgainSendsItWithTheSameKey() = runTest {
        val w = World(this)
        val editor = w.editor()
        val m = w.sheet(editor)
        w.answers += ::down
        m.main()
        w.pass(2_000)
        m.main()
        w.idle()
        w.pass(5 * 60_000)
        assertEquals(1, w.uploads.size, "no second upload by itself")
        assertEquals(DictationState.Retry.CHECK, m.current.retry)
        assertEquals("Check again", m.current.mainLabel)
        assertEquals(1, w.recorder.files.size, "the clip waits for its result")
        assertEquals("Typed first.", editor.current.body)
        m.main()
        w.idle()
        assertEquals(2, w.uploads.size)
        for (name in listOf("code", "duration_ms", "idempotency_key")) assertEquals(w.field(w.uploads[0], name), w.field(w.uploads[1], name), name)
        assertEquals("key-1-abcdef", w.field(w.uploads[1], "idempotency_key"))
        assertTrue(w.uploads.all { "\r\n\r\naudio-1\r\n--" in it }, "the same clip")
        assertEquals("Typed first. Hello from the microphone.", editor.current.body)
        assertTrue(w.recorder.files.isEmpty())
        assertEquals(listOf("start", "stop"), w.recorder.events, "nothing was recorded again")
    }

    /** The clip may be paid for: a refusal of the second request drops neither it nor its key, and never says "not charged". */
    @Test
    fun aClipThatMayHaveBeenChargedOutlivesARefusalOfItsSecondRequest() = runTest {
        val w = World(this)
        val m = w.sheet(w.editor())
        w.answers += ::down
        m.main()
        w.pass(2_000)
        m.main()
        w.idle()
        for (status in listOf(400, 402, 413, 429)) {
            w.answers += { HttpResult(status, "<html>") }
            m.main()
            w.idle()
            assertEquals(1, w.recorder.files.size, "$status")
            assertEquals(DictationState.Retry.CHECK, m.current.retry, "$status")
            assertNotNull(m.current.alert)
            m.clearAlert()
        }
        m.main()
        w.idle()
        assertEquals(setOf("key-1-abcdef"), w.uploads.map { w.field(it, "idempotency_key") }.toSet())
        assertEquals(1, m.current.segments)
        assertTrue(w.recorder.files.isEmpty())
    }

    /** Its text can no longer be fetched: the recording stays, and goes out again only as the new request the button says. */
    @Test
    fun aClipWhoseTextCanNoLongerBeFetchedStaysForAnotherTry() = runTest {
        val w = World(this)
        val m = waiting(w)
        w.app.now += PaidIntent.MAX_AGE_MILLIS + 1
        w.app.monotonic += PaidIntent.MAX_AGE_MILLIS + 1
        m.main()
        w.idle()
        assertEquals(1, w.uploads.size, "nothing was sent")
        // now, and when the sheet is opened again: what it says of points is true
        val again = w.sheet(w.editor())
        for (sheet in listOf(m, again)) {
            assertEquals(PaidCopy.TOO_OLD, sheet.current.alert)
            assertNull(sheet.current.alertTitle)
            assertNull(sheet.current.notice)
            assertEquals(DictationState.Retry.CONFIRM, sheet.current.retry)
            assertTrue(sheet.current.mainLabel.startsWith("Transcribe ("), sheet.current.mainLabel)
            assertEquals(PaidCopy.GIVE_UP_CONFIRM, sheet.current.giveUpConfirm)
        }
        assertEquals(1, w.recorder.files.size)
        again.clearAlert()
        again.main()
        w.idle()
        assertEquals(2, w.uploads.map { w.field(it, "idempotency_key") }.toSet().size)
        assertEquals(1, again.current.segments)
    }

    /** A clip whose paid request has no answer: the stored request and the file both wait. */
    private fun waiting(w: World): DictationModel {
        val m = w.sheet(w.editor())
        w.answers += ::down
        m.main()
        w.pass(2_000)
        m.main()
        w.idle()
        assertEquals(DictationState.Retry.CHECK, m.current.retry)
        assertEquals(1, w.recorder.files.size)
        assertEquals(1, w.storage.values.keys.count { it.startsWith("draft/$user/paid:") }, "the request is stored under its account")
        return m
    }

    @Test
    fun aSignedOutAccountLeavesNoClipAndNoPaidRequestAndWritesNeitherAgain() = world { w ->
        // the sheet was closed with its request unanswered: the clip waits on the device, held by no model
        waiting(w).close()
        assertEquals(1, w.recorder.files.size)
        w.storage.values[LocalDrafts.key(other, LocalDrafts.NEW_POST)] = "theirs"
        w.app.env.session.logout(user)
        w.idle()
        assertEquals(setOf(LocalDrafts.key(other, LocalDrafts.NEW_POST)), w.storage.values.keys.toSet(), "the one teardown path removes the stored request")
        assertTrue(w.recorder.files.isEmpty(), "and the clip")
        val (_, stored) = w.app.env.paidIntents.begin(user, DictationModel.KIND, "new", kotlinx.serialization.json.buildJsonObject { })
        assertFalse(stored, "a paid request of an account that left is not written")
        assertFalse(w.app.env.localDrafts.saveRaw(user, "paid:image:standalone", "{}"))
        assertEquals(setOf(LocalDrafts.key(other, LocalDrafts.NEW_POST)), w.storage.values.keys.toSet())
    }

    @Test
    fun anotherAccountLeavingKeepsThisAccountsWaitingClipAndItsRetryUsesTheSameKey() = world { w ->
        val m = waiting(w)
        val clip = w.recorder.files.keys.single()
        assertEquals(DictationClips.tag(user), DictationClips.tagOf(clip), "the clip's name carries its owner's tag, not the name")
        assertFalse(user in clip)
        // bob has a clip of his own waiting, and there is one from a build that did not tag them
        val bobs = "${DictationClips.tag(other)}_theirs.m4a"
        w.recorder.files[bobs] = byteArrayOf(1)
        w.recorder.files["untagged.m4a"] = byteArrayOf(2)
        w.storage.values[LocalDrafts.key(other, "paid:${DictationModel.KIND}:new")] = "{}"
        w.app.env.session.logout(other)
        w.idle()
        assertEquals(setOf(clip), w.recorder.files.keys.toSet(), "bob's clip and the untagged one go, alice's stays")
        assertEquals(1, w.storage.values.keys.count { it.startsWith("draft/$user/paid:") }, "her paid request stays")
        assertTrue(w.storage.values.keys.none { it.startsWith("draft/$other/") })
        assertEquals(DictationState.Retry.CHECK, m.current.retry)
        // "Check again": the same clip under the same key, no second charge
        m.main()
        w.idle()
        assertEquals(2, w.uploads.size)
        for (name in listOf("code", "duration_ms", "idempotency_key")) assertEquals(w.field(w.uploads[0], name), w.field(w.uploads[1], name), name)
        assertNull(m.current.alert, "no lost clip")
        assertTrue(w.recorder.files.isEmpty(), "delivered: the clip is gone")
    }

    @Test
    fun aSheetTidiesOnlyItsOwnAccountsClips() = world { w ->
        val bobs = "${DictationClips.tag(other)}_theirs.m4a"
        w.recorder.files[bobs] = byteArrayOf(1)
        w.recorder.files["${DictationClips.tag(user)}_stray.m4a"] = byteArrayOf(2)
        val m = w.sheet(w.editor())
        w.idle()
        assertEquals(setOf(bobs), w.recorder.files.keys.toSet(), "this account's stray clip goes when its sheet opens, another account's does not")
        m.close()
        assertEquals(setOf(bobs), w.recorder.files.keys.toSet())
    }

    @Test
    fun aClipHeldInMemoryForAnAccountThatLeftIsNotKeptWhenItsSheetCloses() = world { w ->
        val m = waiting(w)
        // the account left without the recorder being purged (a teardown step that failed): the sheet itself lets go
        w.app.env.dictationRecorder = null
        w.app.env.session.logout(user)
        w.app.env.dictationRecorder = w.recorder
        w.idle()
        assertTrue(w.recorder.files.isEmpty(), "the session change deletes the clip of the account that left")
        w.recorder.files["${DictationClips.tag(user)}_stray.m4a"] = byteArrayOf(1)
        m.close()
        w.idle()
        assertTrue(w.recorder.files.isEmpty())
    }

    @Test
    fun aWipeRemovesEveryClipAndPaidRequest() = world { w ->
        waiting(w).close()
        assertEquals(1, w.recorder.files.size)
        w.app.env.resetAfterWipe()
        w.idle()
        assertTrue(w.storage.values.isEmpty())
        assertTrue(w.recorder.files.isEmpty())
        assertFalse(w.app.env.localDrafts.saveRaw(user, "paid:${DictationModel.KIND}:new", "{}"))
        assertFalse(w.app.env.localDrafts.saveRaw(other, "paid:assist:new", "{}"), "a wipe: every account left")
    }

    @Test
    fun anUnfinishedClipSurvivesTheAppBeingKilled() = runTest {
        val storage = InMemoryDraftStorage()
        val recorder = FakeRecorder()
        val first = World(this, storage, recorder)
        val m = first.sheet(first.editor())
        first.answers += ::down
        m.main()
        first.pass(2_000)
        m.main()
        first.idle()
        val second = World(this, storage, recorder)
        second.keys = 40
        val editor = second.editor("After the restart.")
        val again = second.sheet(editor)
        second.idle()
        assertEquals(DictationState.Retry.CHECK, again.current.retry)
        assertEquals(PaidCopy.RESTORED, again.current.notice)
        again.main()
        second.idle()
        assertEquals("key-1-abcdef", second.field(second.uploads.single(), "idempotency_key"))
        assertEquals("After the restart. Hello from the microphone.", editor.current.body)
        // a stored request whose clip is gone cannot be asked for again and is dropped
        second.answers += ::down
        again.main()
        second.pass(1_000)
        again.main()
        second.idle()
        assertEquals(DictationState.Retry.CHECK, again.current.retry)
        recorder.files.clear()
        val third = World(this, storage, recorder)
        val gone = third.sheet(third.editor())
        third.idle()
        assertEquals(DictationModel.CLIP_LOST, gone.current.alert, "a paid clip that is gone is said, not dropped silently")
        assertNull(gone.current.retry)
        assertNull(third.app.env.paidIntents.load(user, DictationModel.KIND, "new"))
    }

    @Test
    fun aClipThatCannotBeReadIsNeverAPaidRequest() = runTest {
        val w = World(this)
        val editor = w.editor()
        val m = w.sheet(editor)
        // too large or unreadable right after Stop: nothing is sent, nothing is stored, and it says so
        w.recorder.unreadable = true
        m.main()
        w.pass(1_000)
        m.main()
        w.idle()
        assertEquals(DictationModel.NOT_READ, m.current.alert)
        assertNull(m.current.retry, "no endless Check again for something that never left the device")
        assertTrue(w.uploads.isEmpty())
        assertNull(w.app.env.paidIntents.load(user, DictationModel.KIND, "new"))
        // a clip that was sent, got no answer, and is gone at Check again: the charge is possible, the transcript is not
        w.recorder.unreadable = false
        m.clearAlert()
        w.answers += ::down
        m.main()
        w.pass(1_000)
        m.main()
        w.idle()
        assertEquals(DictationState.Retry.CHECK, m.current.retry)
        w.recorder.files.clear()
        m.main()
        w.idle()
        assertEquals(DictationModel.CLIP_LOST, m.current.alert)
        assertNull(m.current.retry)
        assertEquals(1, w.uploads.size)
        assertNull(w.app.env.paidIntents.load(user, DictationModel.KIND, "new"))
    }

    @Test
    fun aClipStoppedAsFreeWhosePriceCannotBeReadWaitsForAYesToItsCost() = world { w ->
        w.freeUnits = 2
        val m = w.sheet(w.editor())
        w.idle()
        w.app.monotonic += 5 * 60_000
        m.main()
        w.pass(50_000)
        assertEquals("Stop (Free)", m.current.mainLabel)
        w.priceDown = true
        m.main()
        w.idle()
        assertTrue(w.uploads.isEmpty(), "never free on a guess")
        assertEquals("Could not load transcription pricing.", m.current.alert)
        assertEquals("Transcribe (30 Points)", m.current.mainLabel)
        assertEquals(1, w.recorder.files.size)
    }

    @Test
    fun aClipStoppedAsFreeThatIsNoLongerFreeWaitsForAYesToItsCost() = world { w ->
        w.freeUnits = 2
        val editor = w.editor()
        val m = w.sheet(editor)
        w.idle()
        // the price was read a while ago
        w.app.monotonic += 5 * 60_000
        m.main()
        // a long pause before recording ends: the price on screen is minutes old, and the free units went elsewhere
        w.pass(50_000)
        assertEquals("Stop (Free)", m.current.mainLabel)
        w.freeUnits = 0
        m.main()
        w.idle()
        assertTrue(w.uploads.isEmpty(), "nothing is uploaded under a label that is no longer true")
        assertEquals("This recording is no longer free today. It costs 30 Points.", m.current.alert)
        assertEquals("Transcribe (30 Points)", m.current.mainLabel)
        assertEquals(1, w.recorder.files.size)
        m.clearAlert()
        m.main()
        w.idle()
        assertEquals(1, w.uploads.size)
        assertEquals("Typed first. Hello from the microphone.", editor.current.body)
        // the same, declined: the clip is thrown away and nothing is charged
        w.freeUnits = 2
        m.reloadPrice()
        w.idle()
        w.app.monotonic += 5 * 60_000
        m.main()
        w.pass(50_000)
        w.freeUnits = 0
        m.main()
        w.idle()
        // "Give up" on a clip that never left the device must not talk about spent points
        assertEquals(DictationModel.GIVE_UP_NOT_SENT, m.current.giveUpConfirm)
        assertFalse("spent" in m.current.giveUpConfirm)
        m.giveUp()
        w.idle()
        assertEquals(PaidCopy.GIVE_UP_CONFIRM, m.current.giveUpConfirm, "the generic text is for requests that did go out")
        assertEquals(1, w.uploads.size)
        assertTrue(w.recorder.files.isEmpty())
        assertNull(m.current.retry)
        // a fresh price that still says free goes straight out
        w.freeUnits = 5
        m.reloadPrice()
        w.idle()
        m.main()
        w.pass(50_000)
        m.main()
        w.idle()
        assertEquals(2, w.uploads.size)
    }

    @Test
    fun aClipThatCostsMoreByNowWaitsForAYesToItsCost() = world { w ->
        val editor = w.editor()
        val m = w.sheet(editor)
        w.idle()
        w.app.monotonic += 5 * 60_000
        m.main()
        w.pass(50_000)
        assertEquals("Stop (30 Points)", m.current.mainLabel)
        w.unitCost = 20
        m.main()
        w.idle()
        assertTrue(w.uploads.isEmpty(), "nobody said yes to the new price")
        assertEquals("This costs more now: 40 POINTS.", m.current.alert)
        assertEquals("Transcribe (40 Points)", m.current.mainLabel)
        assertEquals(DictationModel.GIVE_UP_NOT_SENT, m.current.giveUpConfirm)
        assertEquals(1, w.recorder.files.size)
        // it waits for an hour, and costs more once again
        m.clearAlert()
        w.app.monotonic += 60 * 60_000
        w.unitCost = 25
        m.main()
        w.idle()
        assertTrue(w.uploads.isEmpty())
        assertEquals("Transcribe (50 Points)", m.current.mainLabel)
        m.main()
        w.idle()
        assertEquals(1, w.uploads.size)
        assertEquals("Typed first. Hello from the microphone.", editor.current.body)
        // a price that fell needs no second tap
        w.unitCost = 5
        w.app.monotonic += 5 * 60_000
        m.main()
        w.pass(1_000)
        m.main()
        w.idle()
        assertEquals(2, w.uploads.size)
        // a request the server refused uncharged goes out again only for what the sheet says
        w.answers += { HttpResult(429, """{"error":"rate_limited"}""") }
        m.main()
        w.pass(1_000)
        m.main()
        w.idle()
        assertEquals("Try again", m.current.mainLabel)
        m.clearAlert()
        w.unitCost = 9
        m.main()
        w.idle()
        assertEquals(3, w.uploads.size)
        assertEquals("This costs more now: 9 POINTS.", m.current.alert)
        assertEquals("9 Points per 30 seconds", m.current.costLine)
        m.main()
        w.idle()
        assertEquals(4, w.uploads.size)
        assertEquals(1, w.uploads.takeLast(2).map { w.field(it, "idempotency_key") }.toSet().size)
    }

    /** The clock passed into the next unit between the last look at it and the tap: the button named one unit less. */
    @Test
    fun aClipThatEndsInTheNextUnitWaitsForAYesToItsCost() = world { w ->
        val m = w.sheet(w.editor())
        w.idle()
        m.main()
        w.pass(30_000)
        assertEquals("Stop (15 Points)", m.current.mainLabel)
        w.app.monotonic += 100
        m.main()
        w.idle()
        assertTrue(w.uploads.isEmpty(), "nobody said yes to a second unit")
        assertEquals("This costs more now: 30 POINTS.", m.current.alert)
        assertEquals("Transcribe (30 Points)", m.current.mainLabel)
        m.main()
        w.idle()
        assertEquals(1, w.uploads.size)
        assertEquals("30100", w.field(w.uploads[0], "duration_ms"))
    }

    /** The price is read again at Stop, which takes a moment: nothing is paid for behind the lock or for somebody else. */
    @Test
    fun aClipWaitsWhenTheAppLocksOrTheAccountChangesWhileItsPriceIsRead() = world { w ->
        for (locks in listOf(true, false)) {
            val m = w.sheet(w.editor())
            w.idle()
            w.app.monotonic += 5 * 60_000
            m.main()
            w.pass(3_000)
            val price = CompletableDeferred<Unit>()
            w.app.authBackend.gate = { r -> if (r.url.endsWith("ai-transcribe-price")) price.await() }
            m.main()
            testScheduler.runCurrent()
            assertEquals(DictationPhase.TRANSCRIBING, m.current.phase)
            if (locks) w.app.env.appLock.lockIfEnabled() else w.app.env.session.switchTo(other)
            testScheduler.runCurrent()
            price.complete(Unit)
            w.app.authBackend.gate = null
            w.idle()
            assertTrue(w.uploads.isEmpty(), "locks: $locks")
            assertEquals(DictationState.Retry.CONFIRM, m.current.retry, "it was never sent")
            assertEquals(if (locks) DictationModel.HELD_LOCKED else DictationModel.HELD_ACCOUNT, m.current.alert)
            assertEquals(1, w.recorder.files.size)
            if (locks) w.unlock() else w.app.env.session.switchTo(user)
            w.idle()
            assertEquals("Transcribe (15 Points)", m.current.mainLabel)
            m.main()
            w.idle()
            assertEquals(1, w.uploads.size)
            w.uploads.clear()
        }
    }

    /** A clip the server refused uncharged is paid for only when it goes through: another account's tap never sends it, and its button stays what it was. */
    @Test
    fun aRefusedClipIsNotSentForAnotherAccount() = world { w ->
        val m = w.sheet(w.editor())
        w.idle()
        w.answers += { HttpResult(429, """{"error":"rate_limited"}""") }
        m.main()
        w.pass(1_000)
        m.main()
        w.idle()
        assertEquals(DictationState.Retry.TRY, m.current.retry)
        w.app.env.session.switchTo(other)
        w.idle()
        w.app.monotonic += 5 * 60_000
        for (n in 1..2) {
            m.clearAlert()
            m.main()
            w.idle()
            assertEquals(1, w.uploads.size)
            assertEquals(PaidCopy.otherAccount(user), m.current.alert)
            assertEquals(DictationState.Retry.TRY, m.current.retry, "nothing was charged for it, so nothing is there to check")
        }
        w.app.env.session.switchTo(user)
        w.idle()
        m.main()
        w.idle()
        assertEquals(2, w.uploads.size)
    }

    /** The price could not be read when the sheet opened: a tap reads it, and only the next one, on a button with the cost, sends. */
    @Test
    fun aWaitingClipWithoutAKnownPriceShowsItBeforeItIsSent() = world { w ->
        val editor = w.editor()
        w.sheet(editor).run {
            main()
            w.pass(2_000)
            close()
        }
        w.idle()
        w.priceDown = true
        val m = w.sheet(editor)
        w.idle()
        assertEquals("Transcribe", m.current.mainLabel)
        m.clearAlert()
        m.main()
        w.idle()
        assertTrue(w.uploads.isEmpty(), "nobody saw what it costs")
        assertEquals("Could not load transcription pricing.", m.current.alert)
        assertEquals(DictationState.Retry.CONFIRM, m.current.retry, "the button tries again")
        assertEquals(1, w.recorder.files.size)
        w.priceDown = false
        m.clearAlert()
        m.main()
        w.idle()
        assertTrue(w.uploads.isEmpty())
        assertNull(m.current.alert)
        assertEquals("Transcribe (15 Points)", m.current.mainLabel)
        m.main()
        w.idle()
        assertEquals(1, w.uploads.size)
    }

    @Test
    fun aRecordingStopsOnLockAndWaitsUnsentForTheUsersYes() = world { w ->
        val m = w.sheet(w.editor())
        m.main()
        w.pass(3_000)
        assertTrue(w.recorder.recording)
        w.app.env.appLock.lockIfEnabled()
        testScheduler.runCurrent()
        assertFalse(w.recorder.recording, "the microphone is off behind the lock screen")
        assertEquals(DictationPhase.IDLE, m.current.phase)
        assertEquals(listOf("start", "stop"), w.recorder.events, "stopped, the clip kept")
        assertEquals(DictationState.Retry.CONFIRM, m.current.retry)
        assertEquals(DictationModel.HELD_LOCKED, m.current.alert)
        assertEquals(DictationModel.HELD_TITLE, m.current.alertTitle)
        assertNull(m.current.hintLine, "it is stopped already: nothing says to stop it")
        assertFalse(w.app.env.dictationSessions.isRecording, "the background session and its notification went")
        w.idle()
        assertTrue(w.uploads.isEmpty(), "nothing is sent behind the lock")
        // and nothing is sent or started while locked
        m.main()
        w.idle()
        assertTrue(w.uploads.isEmpty())
        assertFalse(w.recorder.recording)
        w.unlock()
        assertEquals("Transcribe (15 Points)", m.current.mainLabel)
        m.main()
        w.idle()
        assertEquals(1, w.uploads.size, "sent once the user said yes, unlocked")
        assertTrue(w.recorder.files.isEmpty())
    }

    @Test
    fun aClipHeldByTheLockOutlivesItsSheetAndTheNextSheetOfThatEditorTakesItBack() = world { w ->
        val editor = w.editor()
        val m = w.sheet(editor)
        m.main()
        w.pass(5_000)
        w.app.env.appLock.lockIfEnabled()
        testScheduler.runCurrent()
        // Android leaves the composer out behind the lock cover: the sheet closes
        m.close()
        w.idle()
        assertEquals(1, w.recorder.files.size, "the held clip stays on the device")
        w.unlock()
        val again = w.sheet(editor)
        w.idle()
        assertEquals(DictationState.Retry.CONFIRM, again.current.retry)
        assertEquals(DictationModel.HELD_LOCKED, again.current.alert)
        assertEquals("0:05", again.current.clock)
        again.main()
        w.idle()
        assertEquals(1, w.uploads.size)
        assertEquals("5000", w.field(w.uploads[0], "duration_ms"))
        assertTrue(w.recorder.files.isEmpty())
    }

    @Test
    fun aSheetClosedByTheLockBeforeTheLocksCollectorRanStillHoldsTheClip() = world { w ->
        val editor = w.editor()
        val m = w.sheet(editor)
        m.main()
        w.pass(3_000)
        w.app.env.appLock.lockIfEnabled()
        // no dispatch in between: the platform closed the sheet first
        m.close()
        w.idle()
        assertEquals(listOf("start", "stop"), w.recorder.events)
        assertEquals(1, w.recorder.files.size)
        w.unlock()
        val again = w.sheet(editor)
        w.idle()
        assertEquals(DictationState.Retry.CONFIRM, again.current.retry)
        assertTrue(w.uploads.isEmpty())
    }

    @Test
    fun withoutItsBackgroundNotificationARecordingIsHeldOnLeavingTheForeground() = world { w ->
        w.app.env.dictationSessions.host = object : DictationHost {
            override fun recordingStarted() = false // notifications off, the service refused
            override fun recordingEnded() {}
        }
        val m = w.sheet(w.editor())
        m.main()
        w.pass(2_000)
        assertTrue(w.recorder.recording, "in front it records as before")
        w.app.env.isForeground = false
        w.app.env.appLock.onBackground()
        testScheduler.runCurrent()
        assertFalse(w.recorder.recording)
        assertEquals(DictationState.Retry.CONFIRM, m.current.retry)
        assertEquals(DictationModel.HELD_NO_BACKGROUND, m.current.alert)
        assertTrue(w.uploads.isEmpty())
        w.app.env.isForeground = true
    }

    @Test
    fun aServiceRefusedWhileInTheBackgroundHoldsAtOnce() = world { w ->
        val m = w.sheet(w.editor())
        m.main()
        w.pass(1_000)
        w.app.env.isForeground = false
        w.pass(1_000)
        assertTrue(w.recorder.recording)
        w.app.env.dictationSessions.backgroundUnavailable()
        testScheduler.runCurrent()
        assertFalse(w.recorder.recording)
        assertEquals(DictationModel.HELD_NO_BACKGROUND, m.current.alert)
        w.app.env.isForeground = true
    }

    @Test
    fun aHeldClipGoesWithItsAccount() = world { w ->
        val m = w.sheet(w.editor())
        m.main()
        w.pass(2_000)
        w.app.env.appLock.lockIfEnabled()
        testScheduler.runCurrent()
        m.close()
        w.unlock()
        w.app.env.session.logout(user)
        w.idle()
        assertTrue(w.recorder.files.isEmpty())
        assertTrue(w.storage.values.keys.none { it.startsWith("draft/$user/") }, "and so does its request")
    }

    @Test
    fun aClipHeldByTheLockCanBeGivenUpForFree() = world { w ->
        val m = w.sheet(w.editor())
        m.main()
        w.pass(2_000)
        w.app.env.appLock.lockIfEnabled()
        testScheduler.runCurrent()
        w.unlock()
        assertEquals(DictationModel.GIVE_UP_NOT_SENT, m.current.giveUpConfirm)
        m.giveUp()
        w.idle()
        assertNull(m.current.retry)
        assertTrue(w.recorder.files.isEmpty(), "the held clip is deleted")
        assertTrue(w.uploads.isEmpty())
    }

    @Test
    fun aRecordingGoesOnInTheBackgroundAndTheNotificationStopHoldsItUnsent() = world { w ->
        val host = object : DictationHost {
            val calls = mutableListOf<String>()
            override fun recordingStarted(): Boolean { calls += "started"; return true }
            override fun recordingEnded() { calls += "ended" }
        }
        w.app.env.dictationSessions.host = host
        val m = w.sheet(w.editor())
        m.main()
        assertEquals(listOf("started"), host.calls, "the platform's background session starts with the recording")
        assertTrue(w.app.env.dictationSessions.isRecording)
        w.app.env.isForeground = false
        w.app.env.appLock.onBackground()
        w.pass(20_000)
        assertTrue(w.recorder.recording, "leaving the foreground does not stop it")
        assertEquals(DictationPhase.RECORDING, m.current.phase)
        assertEquals("0:20", m.current.clock)
        w.app.env.dictationSessions.stopFromNotification()
        w.idle()
        assertEquals(listOf("started", "ended"), host.calls)
        assertTrue(w.uploads.isEmpty(), "a Stop on the lock screen spends nothing")
        assertEquals(DictationState.Retry.CONFIRM, m.current.retry)
        assertEquals(DictationModel.HELD_STOPPED, m.current.alert)
        assertEquals(DictationModel.HELD_TITLE, m.current.alertTitle, "a clip the user stopped is not a failure")
        assertFalse(w.app.env.dictationSessions.isRecording)
        // a second Stop from a stale notification does nothing
        w.app.env.dictationSessions.stopFromNotification()
        w.idle()
        assertTrue(w.uploads.isEmpty())
        // back in the app the user confirms the cost
        w.app.env.isForeground = true
        assertEquals("Transcribe (15 Points)", m.current.mainLabel)
        m.main()
        w.idle()
        assertEquals(1, w.uploads.size)
    }

    @Test
    fun aCallTakingTheMicrophoneKeepsTheClipUnsent() = world { w ->
        val m = w.sheet(w.editor())
        m.main()
        w.pass(4_000)
        w.app.env.dictationSessions.systemInterrupted()
        w.idle()
        assertEquals(DictationState.Retry.CONFIRM, m.current.retry)
        assertEquals(DictationModel.HELD_INTERRUPTED, m.current.alert)
        assertEquals(DictationModel.HELD_TITLE, m.current.alertTitle)
        assertTrue(w.uploads.isEmpty())
        assertEquals(1, w.recorder.files.size)
    }

    @Test
    fun aLostAudioFocusHoldsTheClipAndSaysSo() = world { w ->
        val m = w.sheet(w.editor())
        m.main()
        w.pass(2_000)
        w.app.env.dictationSessions.audioFocusLost()
        w.idle()
        assertEquals(DictationState.Retry.CONFIRM, m.current.retry)
        assertEquals(DictationModel.HELD_FOCUS_LOST, m.current.alert)
        assertEquals(DictationModel.HELD_TITLE, m.current.alertTitle)
        assertTrue(w.uploads.isEmpty())
    }

    @Test
    fun logoutStopsABackgroundRecordingAndItsNotification() = world { w ->
        val ended = mutableListOf<String>()
        w.app.env.dictationSessions.host = object : DictationHost {
            override fun recordingStarted() = true
            override fun recordingEnded() { ended += "ended" }
        }
        val m = w.sheet(w.editor())
        m.main()
        w.app.env.isForeground = false
        w.pass(2_000)
        w.app.env.session.logout(user)
        w.idle()
        assertFalse(w.recorder.recording)
        assertEquals(DictationPhase.IDLE, m.current.phase)
        assertEquals(listOf("ended"), ended)
        assertTrue(w.uploads.isEmpty(), "thrown away, never charged")
        w.app.env.isForeground = true
    }

    @Test
    fun anotherAccountLeavingKeepsTheCurrentRecording() = world { w ->
        val m = w.sheet(w.editor())
        m.main()
        w.pass(1_000)
        w.app.env.session.logout(other)
        // not idle: the recording's clock ticks for as long as it runs
        w.pass(2_000)
        assertTrue(w.recorder.recording)
        assertEquals(DictationPhase.RECORDING, m.current.phase)
        m.interrupt()
    }

    @Test
    fun nothingRecordsInTheBackgroundOrForAnotherAccount() = world { w ->
        val m = w.sheet(w.editor())
        w.app.env.isForeground = false
        m.main()
        assertEquals(DictationPhase.IDLE, m.current.phase)
        // the permission prompt answered after the app left the foreground does not start one either
        w.app.env.isForeground = true
        w.recorder.permission = false
        m.main()
        w.app.env.isForeground = false
        m.permissionAnswered(true)
        assertEquals(DictationPhase.IDLE, m.current.phase)
        w.app.env.isForeground = true
        w.recorder.permission = true
        m.main()
        w.pass(2_000)
        assertTrue(w.recorder.recording)
        w.app.env.session.switchTo(other)
        testScheduler.runCurrent()
        assertFalse(w.recorder.recording, "an account change ends the recording")
        m.main()
        assertEquals(DictationPhase.IDLE, m.current.phase)
        assertTrue(w.uploads.isEmpty())
        // what was said so far is the owner's: it waits, unsent, until the owner is back
        assertEquals(1, w.recorder.files.size)
        assertEquals(DictationState.Retry.CONFIRM, m.current.retry)
        w.app.env.session.switchTo(user)
        w.idle()
        m.main()
        w.idle()
        assertEquals("token-$user", w.field(w.uploads.single(), "code"))
    }

    @Test
    fun closingTheSheetStopsTheMicrophoneAndRemovesStrayClips() = runTest {
        val w = World(this)
        w.recorder.files["${DictationClips.tag(user)}_stray.m4a"] = byteArrayOf(1)
        val m = w.sheet(w.editor())
        w.idle()
        assertTrue(w.recorder.files.isEmpty(), "this account's stray clips go when the sheet opens")
        m.main()
        w.pass(1_000)
        m.close()
        assertFalse(w.recorder.recording)
        w.idle()
        assertTrue(w.uploads.isEmpty())
    }

    /** [editor]'s next sheet offers the recording again, unsent. */
    private fun World.offered(editor: AiTextTarget, why: String): DictationModel {
        val m = sheet(editor)
        idle()
        assertEquals(DictationState.Retry.CONFIRM, m.current.retry, why)
        assertEquals("Transcribe (15 Points)", m.current.mainLabel, why)
        assertEquals("0:03", m.current.clock, why)
        assertEquals(1, recorder.files.size, why)
        assertTrue(uploads.isEmpty(), "nothing is sent without the tap that names the cost")
        return m
    }

    @Test
    fun aRecordingWaitsUntilTheUserDecidesHoweverOftenItsSheetCloses() = world { w ->
        val editor = w.editor()
        val m = w.sheet(editor)
        m.main()
        w.pass(3_000)
        w.app.env.dictationSessions.systemInterrupted()
        w.idle()
        m.close()
        w.idle()
        w.offered(editor, "after the call").close()
        w.idle()
        // behind the lock, or with a swipe: the user has still not decided
        w.offered(editor, "the sheet closed again").close()
        w.idle()
        // and in a new process
        val next = World(this, w.storage, w.recorder)
        next.keys = 60
        // days later: it was never sent, so no answer can have run out
        next.app.now += 3 * PaidIntent.MAX_AGE_MILLIS
        val typed = next.editor("After the restart.")
        val again = next.offered(typed, "after a restart")
        again.main()
        next.idle()
        assertEquals("After the restart. Hello from the microphone.", typed.current.body)
        assertTrue(w.recorder.files.isEmpty())
        again.close()
    }

    @Test
    fun aRecordingInProgressIsKeptWhenItsSheetCloses() = world { w ->
        val editor = w.editor()
        val m = w.sheet(editor)
        m.main()
        w.pass(3_000)
        m.close()
        w.idle()
        val again = w.offered(editor, "closed while it recorded")
        again.giveUp()
        w.idle()
        assertTrue(w.recorder.files.isEmpty(), "only Give up deletes it")
        assertNull(again.current.retry)
    }

    @Test
    fun aRecordingThatIsNoLongerFreeIsKeptWhenItsSheetCloses() = world { w ->
        w.freeUnits = 2
        val editor = w.editor()
        val m = w.sheet(editor)
        w.idle()
        w.app.monotonic += 5 * 60_000
        m.main()
        w.pass(3_000)
        w.freeUnits = 0
        m.main()
        // closed while the price is read again, and once more under the question
        m.close()
        w.idle()
        w.offered(editor, "closed before the price was read").close()
        w.idle()
        w.offered(editor, "closed under the question")
    }

    @Test
    fun aRecordingAnUnansweredRequestNeedsStaysWhereverDictationIsUsedNext() = world { w ->
        val editor = w.editor()
        val first = w.sheet(editor)
        w.answers += ::down
        first.main()
        w.pass(2_000)
        first.main()
        w.idle()
        first.close()
        w.idle()
        val clip = w.recorder.files.keys.single()
        // a wave: opened, used until its transcript is in, refused once, closed
        val wave = w.app.env.waves.composer()
        val second = w.sheet(wave)
        w.idle()
        assertTrue(clip in w.recorder.files, "another sheet opened")
        second.main()
        w.pass(1_000)
        second.main()
        w.idle()
        assertEquals("Hello from the microphone.", wave.current.text)
        assertEquals(setOf(clip), w.recorder.files.keys.toSet(), "its own clip went, the other one did not")
        w.answers += { HttpResult(400, """{"error":"audio_too_long"}""") }
        second.main()
        w.pass(1_000)
        second.main()
        w.idle()
        second.close()
        w.idle()
        assertEquals(setOf(clip), w.recorder.files.keys.toSet())
        // back in the post: what was paid for is fetched, with its own key
        val again = w.sheet(editor)
        w.idle()
        assertEquals("Check again", again.current.mainLabel)
        again.main()
        w.idle()
        assertEquals("Typed first. Hello from the microphone.", editor.current.body)
        assertEquals(w.field(w.uploads.first(), "idempotency_key"), w.field(w.uploads.last(), "idempotency_key"))
        assertTrue(w.recorder.files.isEmpty())
    }

    /** The device cannot say right now which recordings are needed: none is thrown away. */
    @Test
    fun aListThatCannotBeReadDeletesNoRecording() = world { w ->
        val editor = w.editor()
        w.recorder.files["${DictationClips.tag(user)}_waits.m4a"] = byteArrayOf(1)
        w.app.env.draftStorage = object : DraftStorage by w.storage {
            override fun read(account: String, slot: String): String? = if (slot == "paidSlots") throw IllegalStateException("busy") else w.storage.read(account, slot)
        }
        w.sheet(editor)
        w.idle()
        assertEquals(1, w.recorder.files.size)
    }

    /** A version that kept no list of its requests left this one: its recording stays when the editor opens again. */
    @Test
    fun aRequestThatIsInNoListKeepsItsRecording() = world { w ->
        val reply = EditorArgs(EditorKind.REPLY, "alice", "a-post")
        val editor = w.editor(args = reply)
        val m = w.sheet(editor)
        w.answers += ::down
        m.main()
        w.pass(2_000)
        m.main()
        w.idle()
        m.close()
        w.idle()
        val clip = w.recorder.files.keys.single()
        assertTrue(w.storage.values.remove("draft/$user/paidSlots") != null, "${w.storage.values.keys}")
        val again = w.sheet(editor)
        w.idle()
        assertEquals("Check again", again.current.mainLabel)
        assertEquals(setOf(clip), w.recorder.files.keys.toSet())
        // nor does the sheet of another post take it
        again.close()
        w.idle()
        w.sheet(w.editor("Another post."))
        w.idle()
        assertEquals(setOf(clip), w.recorder.files.keys.toSet())
    }

    /** One request cannot be read right now: what it needs is not known, so no recording goes. */
    @Test
    fun noRecordingGoesWhileARequestCannotBeRead() = world { w ->
        val m = w.sheet(w.editor(args = EditorArgs(EditorKind.REPLY, "alice", "a-post")))
        w.answers += ::down
        m.main()
        w.pass(2_000)
        m.main()
        w.idle()
        m.close()
        w.idle()
        val clip = w.recorder.files.keys.single()
        val slot = w.storage.values.keys.single { "/paid:" in it }.substringAfter("draft/$user/")
        w.app.env.draftStorage = object : DraftStorage by w.storage {
            override fun read(account: String, slot: String) = if (slot == refused) error("the device refused") else w.storage.read(account, slot)
            val refused = slot
        }
        w.sheet(w.editor("Another post."))
        w.idle()
        assertEquals(setOf(clip), w.recorder.files.keys.toSet())
    }

    @Test
    fun aRequestGoesWithThePostThatBecameADraft() = world { w ->
        val editor = w.editor()
        val m = w.sheet(editor)
        w.answers += ::down
        m.main()
        w.pass(2_000)
        m.main()
        w.idle()
        m.close()
        // leaving saves the post as a draft
        editor.leave()
        editor.close()
        w.idle()
        val next = w.sheet(w.editor("Another post."))
        w.idle()
        assertNull(next.current.retry, "the next new post is not asked about it")
        assertNull(next.current.alert)
        next.close()
        w.idle()
        val draft = w.app.env.editorModel(EditorArgs(EditorKind.NEW_POST, draftId = "d9"))
        draft.start()
        w.idle()
        val again = w.sheet(draft)
        w.idle()
        assertEquals("Check again", again.current.mainLabel)
        again.main()
        w.idle()
        assertEquals("Typed first. Hello from the microphone.", draft.current.body)
        assertEquals(1, w.uploads.map { w.field(it, "idempotency_key") }.toSet().size)
    }

    @Test
    fun aTranscriptTheTextCannotTakeNowCanBeFetchedAgain() = world { w ->
        val target = object : AiTextTarget {
            var takes = false
            var text = ""
            override val aiOwner = user
            override val paidScope = "wave"
            override val aiText get() = text
            override val aiActions = emptyList<String>()
            override fun applyAiResult(action: String, text: String, tags: List<String>) = false
            override fun insertDictation(text: String): Boolean {
                if (takes) this.text += text
                return takes
            }
        }
        val m = w.sheet(target)
        m.main()
        w.pass(2_000)
        m.main()
        w.idle()
        assertEquals("Check again", m.current.mainLabel)
        assertEquals(1, w.recorder.files.size)
        target.takes = true
        m.main()
        w.idle()
        assertEquals("Hello from the microphone.", target.text)
        assertEquals(1, w.uploads.map { w.field(it, "idempotency_key") }.toSet().size)
        assertNull(m.current.retry)
        assertTrue(w.recorder.files.isEmpty())
    }

    @Test
    fun theRecordingStopsItselfBeforeTheServersLimit() = runTest {
        val w = World(this)
        val m = w.sheet(w.editor())
        m.main()
        w.pass(299_000)
        w.idle()
        assertFalse(w.recorder.recording)
        assertEquals("299000", w.field(w.uploads.single(), "duration_ms"))
    }

    /** A double tap on Record ends in Stop: there is nothing to transcribe, so nothing is paid for. */
    @Test
    fun aClipTooShortToHoldAWordIsNotSent() = world { w ->
        val m = w.sheet(w.editor())
        m.main()
        w.pass(300)
        m.main()
        w.idle()
        assertEquals(0, w.uploads.size)
        assertEquals(DictationModel.EMPTY, m.current.alert)
        assertEquals("Dictate", m.current.alertTitle, "nothing failed")
        assertEquals(DictationPhase.IDLE, m.current.phase)
        assertNull(m.current.retry)
        assertTrue(w.recorder.files.isEmpty())
        // stopped by a call at once: it is not offered for Points either
        m.main()
        w.pass(300)
        w.app.env.dictationSessions.systemInterrupted()
        w.idle()
        assertNull(m.current.retry)
        assertTrue(w.recorder.files.isEmpty())
        assertNull(w.app.env.paidIntents.load(user, DictationModel.KIND, "new"))
        // the next one is as always
        m.main()
        w.pass(1_000)
        m.main()
        w.idle()
        assertEquals(1, w.uploads.size)
    }

    /** The phone's clock is set back while somebody speaks: what was said is no empty clip, and no shorter one. */
    @Test
    fun aClockSetBackWhileRecordingLosesNoClip() = world { w ->
        val m = w.sheet(w.editor())
        m.main()
        w.pass(20_000)
        w.app.now -= 19_900
        m.main()
        w.idle()
        assertEquals("20000", w.field(w.uploads.single(), "duration_ms"))
        assertNull(m.current.alert)
    }

    @Test
    fun refusalsAndSilentClips() = runTest {
        val w = World(this)
        val editor = w.editor()
        val m = w.sheet(editor)
        fun clip() {
            m.main()
            w.pass(1_000)
            m.main()
            w.idle()
        }
        // RN keeps the clip and its key after 402 and 429: "Try again"
        w.answers += { HttpResult(429, """{"error":"rate_limited"}""") }
        clip()
        assertEquals("Too many recordings for now. Please try again shortly.", m.current.alert)
        assertEquals("Try again", m.current.mainLabel)
        assertEquals(DictationModel.GIVE_UP_NOT_CHARGED, m.current.giveUpConfirm, "a refusal charged nothing")
        assertEquals(1, w.recorder.files.size)
        m.clearAlert()
        m.main()
        w.idle()
        assertEquals(listOf("key-1-abcdef", "key-1-abcdef"), w.uploads.map { w.field(it, "idempotency_key") })
        assertEquals(1, m.current.segments)
        // too long, refunded failures: the clip is dropped
        w.answers += { HttpResult(400, """{"error":"audio_too_long"}""") }
        clip()
        assertEquals("That recording is too long to transcribe.", m.current.alert)
        assertNull(m.current.retry)
        assertTrue(w.recorder.files.isEmpty())
        w.answers += { HttpResult(500, """{"error":"transcription_failed"}""") }
        clip()
        assertEquals(DictationModel.FAILED, m.current.alert)
        // the server failed and charged nothing: the recording stays (RN), and goes out again as a new request
        assertEquals("Try again", m.current.mainLabel)
        assertEquals(DictationModel.GIVE_UP_NOT_CHARGED, m.current.giveUpConfirm)
        m.main()
        w.idle()
        assertEquals(2, m.current.segments)
        assertEquals(2, w.uploads.takeLast(2).map { w.field(it, "idempotency_key") }.toSet().size)
        assertTrue(w.recorder.files.isEmpty())
        // a silent clip was charged: it is said, and nothing is inserted
        val before = editor.current.body
        w.transcript = "   "
        clip()
        assertEquals(DictationModel.EMPTY, m.current.alert)
        assertEquals(before, editor.current.body)
        // in progress on the server: asked again with the same key
        w.transcript = "Later."
        w.answers += { HttpResult(409, """{"error":"in_progress","retry_after":5}""") }
        clip()
        assertTrue(editor.current.body.endsWith("Later."))
        val keys = w.uploads.map { w.field(it, "idempotency_key") }
        assertEquals(keys[keys.size - 2], keys.last())
        // giving up drops clip and key
        w.answers += ::down
        clip()
        assertNotNull(m.current.retry)
        m.giveUp()
        w.idle()
        assertNull(m.current.retry)
        assertTrue(w.recorder.files.isEmpty())
        assertNull(w.app.env.paidIntents.load(user, DictationModel.KIND, "new"))
    }

    @Test
    fun aFailureAlertKeepsTheFailTitleAndAHeldClipGetsItsOwn() {
        assertNull(
            DictationState(alert = DictationModel.NOT_READ).alertTitle,
            "a failure keeps the generic title",
        )
        assertNull(DictationState().alertTitle)
        val later = DictationState(alert = DictationModel.NOT_READ, heldAlert = DictationModel.HELD_STOPPED)
        assertNull(later.alertTitle, "a failure after a held clip keeps the generic title")
        for (held in listOf(DictationModel.HELD_LOCKED, DictationModel.HELD_NO_BACKGROUND, DictationModel.HELD_STOPPED,
            DictationModel.HELD_FOCUS_LOST, DictationModel.HELD_INTERRUPTED)) {
            val state = DictationState(alert = held, heldAlert = held)
            assertEquals(DictationModel.HELD_TITLE, state.alertTitle, held)
        }
        assertEquals("Recording stopped", DictationModel.HELD_TITLE)
    }

    @Test
    fun aHeldClipKeepsItsTitleAfterTheLanguageChanges() = world { w ->
        val m = w.sheet(w.editor())
        m.main()
        w.pass(4_000)
        w.app.env.dictationSessions.stopFromNotification()
        w.idle()
        try {
            // the stored message stays English while the app now speaks German
            com.ecency.core.l10n.L10n.setLanguage("de-DE")
            assertEquals(
                DictationModel.HELD_TITLE,
                m.current.alertTitle,
                "a held clip is not a failure in any language",
            )
        } finally {
            com.ecency.core.l10n.L10n.setLanguage(com.ecency.core.l10n.L10n.SOURCE)
        }
    }
}
