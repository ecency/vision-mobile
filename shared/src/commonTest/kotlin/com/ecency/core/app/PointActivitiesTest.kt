package com.ecency.core.app

import com.ecency.core.api.FakeTransport
import com.ecency.core.api.Fixtures.entry
import com.ecency.core.api.rpc.HttpResult
import com.ecency.core.auth.SignedBroadcast
import com.ecency.core.auth.SigningMethod
import com.ecency.core.secure.AuthType
import com.ecency.core.secure.KeyVault
import com.ecency.core.secure.PinLock
import com.ecency.core.secure.VaultAccount
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Points earning reports (RN useUserActivityMutation, the adapter's recordActivity): the SDK's request, three tries,
 * parked and replayed for the account that acted, and the broadcasts that report.
 */
class PointActivitiesTest {
    private val alice = "spike-alice"
    private val bob = "spike-bob"
    private var activityStatus = 200
    private var broadcastDown = false

    /** What `get_content` answers per "author/permlink" (a reply that landed). */
    private val onChain = mutableMapOf<String, String>()

    private fun TestScope.app(): TestApp {
        val app = TestApp(this) { req ->
            when (req.method) {
                "condenser_api.get_accounts" -> FakeTransport.result(req, listOf(alice, bob).filter { "\"$it\"" in req.body }.joinToString(",", "[", "]") { AppTestKeys.accountJson(it) })
                "condenser_api.broadcast_transaction" -> if (broadcastDown) HttpResult(503, "down") else FakeTransport.result(req, "null")
                "database_api.find_comments" -> {
                    val (a, l) = TestApp.commentAsked(req)
                    TestApp.comments(req, onChain["$a/$l"])
                }
                "bridge.get_post" -> FakeTransport.result(req, entry("someone", "root"))
                else -> TestApp.chain(req) ?: HttpResult(500, "")
            }
        }
        val vault = KeyVault(app.store)
        listOf(bob, alice).forEach { vault.save(VaultAccount(it, AuthType.POSTING_KEY, postingKey = AppTestKeys.wif(it, com.ecency.core.hive.KeyRole.POSTING), accessToken = "access-$it")) }
        vault.setCurrentUsername(alice)
        app.authBackend.rest = { r -> if (r.url.endsWith("/private-api/usr-activity")) HttpResult(activityStatus, "{}") else null }
        app.env.session.start()
        app.env.appLock.start()
        testScheduler.advanceUntilIdle()
        return app
    }

    private fun TestApp.types() = reports().map { it.getValue("ty").toString().toInt() }

    private fun TestApp.txs() = reports().map { it["tx"]?.toString()?.trim('"') }

    private fun TestApp.reports() = authBackend.sent.filter { it.url.endsWith("/private-api/usr-activity") }.map { Json.parseToJsonElement(it.body!!).jsonObject }

    @Test
    fun aReportIsTheSdksRequestAndRefreshesTheQuestsAMinuteLater() = runTest {
        val app = app()
        val due = mutableListOf<String>()
        backgroundScope.launch(app.main) { app.env.questRefreshes.due.collect { due += it } }
        app.env.pointActivities.recordBroadcast(alice, PointActivity.VOTE, SignedBroadcast(SigningMethod.KEY, "abc123", 77L))
        testScheduler.runCurrent()
        assertEquals(listOf(Json.parseToJsonElement("""{"ty":120,"bl":77,"tx":"abc123","code":"access-spike-alice"}""")), app.reports())
        testScheduler.advanceTimeBy(QuestRefreshes.DELAY_MILLIS + 1)
        assertEquals(listOf(alice), due)
    }

    /** #3770: an edit earns nothing; a broadcast without a transaction id cannot be reported, and says so (web 2.10.0 `missing-tx-id`). */
    @Test
    fun anEditReportsNothingAndABroadcastWithoutATransactionIdIsALostActivity() = runTest {
        val app = app()
        val reporter = RecordingReporter()
        app.env.crashReporter = reporter
        app.env.pointActivities.recordBroadcast(alice, PointActivity.content("parent", isUpdate = true), SignedBroadcast(SigningMethod.KEY, "t1"))
        assertTrue(lost(reporter).isEmpty(), "an edit earns nothing, so nothing is lost")
        app.env.pointActivities.recordBroadcast(alice, PointActivity.VOTE, SignedBroadcast(SigningMethod.HIVEAUTH, null))
        app.env.pointActivities.recordBroadcast(alice, PointActivity.REBLOG, SignedBroadcast(SigningMethod.HIVESIGNER_TOKEN, ""))
        testScheduler.advanceUntilIdle()
        assertTrue(app.reports().isEmpty())
        assertEquals(listOf("missing-tx-id/120", "missing-tx-id/130"), lost(reporter).map { "${it.tags["points.reason"]}/${it.tags["points.type"]}" })
        assertTrue(app.env.pointActivities.pending(alice).isEmpty())
        assertEquals(PointActivity.POST, PointActivity.content("", isUpdate = false))
        assertEquals(PointActivity.COMMENT, PointActivity.content("parent", isUpdate = false))
    }

    @Test
    fun aFailingReportIsTriedThreeTimesThenParkedAndReplayedForItsAccount() = runTest {
        val app = app()
        activityStatus = 500
        app.env.pointActivities.record(alice, PointActivity.REBLOG, "tx-1", 5L)
        testScheduler.advanceUntilIdle()
        assertEquals(3, app.reports().size, "one try and React Query's two retries")
        assertEquals(listOf(PointActivities.Parked(app.env.pointActivities.pending(alice).single().id, 130, "tx-1", 5L)), app.env.pointActivities.pending(alice))

        // replayed for the signed-in account only
        activityStatus = 200
        app.env.session.switchTo(bob)
        testScheduler.runCurrent()
        app.env.pointActivities.replayPending()
        testScheduler.advanceUntilIdle()
        assertEquals(3, app.reports().size)
        app.env.session.switchTo(alice)
        testScheduler.runCurrent()
        // the start and the foreground at once, with a slow answer: each parked report is sent once
        val slow = kotlinx.coroutines.CompletableDeferred<Unit>()
        app.authBackend.gate = { r -> if (r.url.endsWith("/usr-activity")) slow.await() }
        app.env.pointActivities.replayPending()
        testScheduler.advanceTimeBy(1_000)
        app.env.pointActivities.replayPending()
        testScheduler.advanceTimeBy(PointActivities.REPLAY_DELAY_MILLIS - 1_001)
        assertEquals(3, app.reports().size, "3 s after the start")
        testScheduler.advanceTimeBy(5_000)
        slow.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertEquals(4, app.reports().size)
        assertEquals(Json.parseToJsonElement("""{"ty":130,"bl":5,"tx":"tx-1","code":"access-spike-alice"}"""), app.reports().last())
        assertTrue(app.env.pointActivities.pending(alice).isEmpty())
    }

    @Test
    fun parkedReportsGoWithAWipeAndStayBounded() = runTest {
        val app = app()
        activityStatus = 500
        repeat(PointActivities.MAX_PARKED + 3) { app.env.pointActivities.record(alice, PointActivity.VOTE, "tx-$it") }
        testScheduler.advanceUntilIdle()
        val parked = app.env.pointActivities.pending(alice)
        assertEquals(PointActivities.MAX_PARKED, parked.size)
        assertEquals("tx-3", parked.first().txId, "the oldest give way")
        assertTrue(PointActivities.key(alice) in app.env.prefs.keys())
        AccountPrefs.clear(app.env.prefs)
        assertTrue(app.env.pointActivities.pending(alice).isEmpty(), "the key names the account: a wipe removes it")
    }

    /** #3634: an account signed out (not a wipe) takes its parked reports with it; the others' stay. */
    @Test
    fun parkedReportsGoWithTheirAccountOnSignOut() = runTest {
        val app = app()
        activityStatus = 500
        app.env.pointActivities.record(alice, PointActivity.VOTE, "tx-a")
        app.env.pointActivities.record(bob, PointActivity.VOTE, "tx-b")
        testScheduler.advanceUntilIdle()
        assertEquals(1, app.env.pointActivities.pending(alice).size)
        assertEquals(1, app.env.pointActivities.pending(bob).size)
        app.env.accountsLeft(listOf(alice), forget = false) {}
        assertTrue(app.env.pointActivities.pending(alice).isEmpty(), "gone with the account")
        assertEquals(1, app.env.pointActivities.pending(bob).size)
        assertFalse(PointActivities.key(alice) in app.env.prefs.keys())
    }

    /** Review: a report still being tried when its account signs out is not parked again afterwards. */
    @Test
    fun aReportInFlightAtSignOutIsNotParkedAgain() = runTest {
        val app = app()
        activityStatus = 500
        app.env.pointActivities.record(alice, PointActivity.VOTE, "tx-a")
        testScheduler.runCurrent()
        assertEquals(1, app.reports().size, "the first try failed, the retry waits")
        // the sign-out: the account leaves the vault, then its data
        KeyVault(app.store).remove(alice)
        app.env.accountsLeft(listOf(alice), forget = false) {}
        testScheduler.advanceUntilIdle()
        assertTrue(app.env.pointActivities.pending(alice).isEmpty())
        assertFalse(PointActivities.key(alice) in app.env.prefs.keys())
        // signed in again: a new report parks as before
        KeyVault(app.store).save(VaultAccount(alice, AuthType.POSTING_KEY, postingKey = AppTestKeys.wif(alice, com.ecency.core.hive.KeyRole.POSTING), accessToken = "access-$alice"))
        app.env.pointActivities.record(alice, PointActivity.VOTE, "tx-b")
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("tx-b"), app.env.pointActivities.pending(alice).map { it.txId })
    }

    /** Review: a broadcast that started before the sign-out and reports after it parks nothing for the account. */
    @Test
    fun aReportFromABroadcastThatEndsAfterTheSignOutIsNotParked() = runTest {
        val app = app()
        // the app lock hides the app, so the report cannot go now and would be parked
        PinLock(KeyVault(app.store), 16).setPin("1234")
        app.env.appLock.refresh()
        testScheduler.advanceUntilIdle()
        app.env.appLock.lockIfEnabled()
        testScheduler.advanceUntilIdle()
        assertTrue(app.env.appLock.current.hidesContent)
        KeyVault(app.store).remove(alice)
        app.env.accountsLeft(listOf(alice), forget = false) {}
        // the vote's broadcast went through only now, after the account left
        app.env.pointActivities.record(alice, PointActivity.VOTE, "tx-late")
        testScheduler.advanceUntilIdle()
        assertTrue(app.env.pointActivities.pending(alice).isEmpty())
        assertFalse(PointActivities.key(alice) in app.env.prefs.keys())
    }

    @Test
    fun anAccountWithoutAnEcencySessionParksNothing() = runTest {
        val app = app()
        KeyVault(app.store).save(VaultAccount("spike-nocode", AuthType.POSTING_KEY, postingKey = AppTestKeys.wif("spike-nocode", com.ecency.core.hive.KeyRole.POSTING)))
        var result: Boolean? = null
        app.env.pointActivities.record("spike-nocode", PointActivity.VOTE, "t") { result = it }
        testScheduler.advanceUntilIdle()
        assertEquals(false, result)
        assertTrue(app.env.pointActivities.pending("spike-nocode").isEmpty())
    }

    @Test
    fun aVoteReportsWithItsTransaction() = runTest {
        val app = app()
        app.env.votes.vote("someone", "root", 10000)
        testScheduler.advanceUntilIdle()
        val report = app.reports().single()
        assertEquals("120", report.getValue("ty").toString())
        val tx = report.getValue("tx").toString().trim('"')
        assertEquals(40, tx.length, "the signed transaction's id")
    }

    @Test
    fun aKeyLoginReportsTheLogin() = runTest {
        val app = app()
        app.env.session.logout(alice)
        testScheduler.advanceUntilIdle()
        app.env.session.loginWithKey(alice, AppTestKeys.wif(alice, com.ecency.core.hive.KeyRole.POSTING))
        testScheduler.advanceUntilIdle()
        val ty = app.reports().map { it.getValue("ty").toString() }
        assertTrue("20" in ty, "$ty")
    }

    // ---- one replay at a time, the lock ----

    @Test
    fun overlappingReplaysSendEachParkedReportOnce() = runTest {
        val app = app()
        activityStatus = 500
        app.env.pointActivities.record(alice, PointActivity.VOTE, "tx-1", 1L)
        app.env.pointActivities.record(alice, PointActivity.VOTE, "tx-2", 2L)
        testScheduler.advanceUntilIdle()
        val before = app.reports().size
        activityStatus = 200
        // the first replay's first entry is slow; a second replay (a start and a foreground at once) overlaps it
        val slow = kotlinx.coroutines.CompletableDeferred<Unit>()
        var held = false
        app.authBackend.gate = { r -> if (r.url.endsWith("/usr-activity") && !held) { held = true; slow.await() } }
        app.env.pointActivities.replayPending()
        app.env.pointActivities.replayPending()
        testScheduler.advanceTimeBy(PointActivities.REPLAY_DELAY_MILLIS + 1)
        testScheduler.runCurrent()
        slow.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("tx-1", "tx-2"), app.txs().drop(before), "each parked report once")
        assertTrue(app.env.pointActivities.pending(alice).isEmpty())
    }

    @Test
    fun aFinishedReplayLetsTheNextOneRun() = runTest {
        val app = app()
        activityStatus = 500
        app.env.pointActivities.record(alice, PointActivity.VOTE, "tx-1")
        testScheduler.advanceUntilIdle()
        activityStatus = 200
        app.env.pointActivities.replayPending()
        testScheduler.advanceUntilIdle()
        activityStatus = 500
        app.env.pointActivities.record(alice, PointActivity.VOTE, "tx-2")
        testScheduler.advanceUntilIdle()
        activityStatus = 200
        app.env.pointActivities.replayPending()
        testScheduler.advanceUntilIdle()
        assertEquals("tx-2", app.txs().last(), "the second replay ran")
        assertTrue(app.env.pointActivities.pending(alice).isEmpty())
    }

    @Test
    fun aReportWhileTheLockHidesTheAppIsParkedAndSentAfterTheUnlock() = runTest {
        val app = app()
        app.env.pointActivities.start()
        PinLock(KeyVault(app.store), 16).setPin("1234")
        app.env.appLock.refresh()
        testScheduler.advanceUntilIdle()
        app.env.appLock.lockIfEnabled()
        testScheduler.advanceUntilIdle()
        assertTrue(app.env.appLock.current.hidesContent)
        app.env.pointActivities.record(alice, PointActivity.VOTE, "tx-locked")
        testScheduler.advanceUntilIdle()
        assertTrue(app.reports().isEmpty(), "nothing is sent while the lock hides the app")
        assertEquals(listOf("tx-locked"), app.env.pointActivities.pending(alice).map { it.txId })
        "1234".forEach { app.env.appLock.enterDigit(it - '0') }
        testScheduler.advanceUntilIdle()
        assertTrue(!app.env.appLock.current.hidesContent)
        assertEquals(listOf("tx-locked"), app.txs(), "the unlock replays it")
        assertTrue(app.env.pointActivities.pending(alice).isEmpty())
    }

    // ---- what each broadcast reports ----

    private fun TestScope.ensure(app: TestApp) {
        testScheduler.advanceUntilIdle()
        assertTrue(app.txs().all { it != null && it.length == 40 }, "${app.txs()}")
    }

    @Test
    fun aNewReplyReportsACommentAndItsEditNothing() = runTest {
        val app = app()
        val root = com.ecency.core.api.model.PostKey("someone", "root")
        val reply = app.env.replyModel(root, com.ecency.core.api.model.Post("someone", "root"))
        reply.setText("first")
        reply.send()
        ensure(app)
        assertEquals(listOf(110), app.types())

        // a second reply whose first send failed and landed anyway: the chosen update is an edit and reports nothing
        val other = app.env.replyModel(root, com.ecency.core.api.model.Post("someone", "root"))
        other.setText("second")
        broadcastDown = true
        other.send()
        testScheduler.advanceUntilIdle()
        broadcastDown = false
        val link = other.current.draftPermlink!!
        onChain["$alice/$link"] = """{"author":"$alice","permlink":"$link","parent_author":"someone","parent_permlink":"root","title":"","body":"second","json_metadata":"{}","created":"2026-10-06T11:59:00"}"""
        other.setText("second, edited")
        other.send()
        testScheduler.advanceUntilIdle()
        assertTrue(other.current.conflict, "asks: update or new")
        other.resolveConflict(true)
        ensure(app)
        assertEquals(listOf(110), app.types(), "the edit reported nothing")
        reply.close()
        other.close()
    }

    @Test
    fun aReblogAndItsUndoReportAReblogEach() = runTest {
        val app = app()
        val post = com.ecency.core.api.model.Post("someone", "root")
        app.env.postActions.select(PostMenuItem.REBLOG, post)
        ensure(app)
        app.env.postActions.select(PostMenuItem.UNDO_REBLOG, post)
        ensure(app)
        assertEquals(listOf(130, 130), app.types())
        assertEquals(2, app.txs().toSet().size)
    }

    @Test
    fun aCrossPostReportsAReblog() = runTest {
        val app = app()
        val cross = app.env.crossPostModel(com.ecency.core.api.model.Post("someone", "root", title = "Root"), "4.0.0")
        cross.select(com.ecency.core.api.SubscribedCommunity("hive-100001", "Test"))
        cross.publish()
        ensure(app)
        assertEquals("hive-100001", cross.current.published)
        assertEquals(listOf(130), app.types())
        cross.close()
    }

    /** #3770: a report the server refused (a 4xx other than 401 and 429, a redirect) can never go through: one try, not parked, reported with its status. */
    @Test
    fun aRefusedReportIsTriedOnceNotParkedAndReportedWithItsStatus() = runTest {
        for (status in listOf(400, 403, 302)) {
            val app = app()
            val reporter = RecordingReporter()
            app.env.crashReporter = reporter
            activityStatus = status
            app.env.pointActivities.recordBroadcast(alice, PointActivity.POST, SignedBroadcast(SigningMethod.KEY, "tx-$status", 9L))
            testScheduler.advanceUntilIdle()
            assertEquals(1, app.reports().size, "one try ($status)")
            assertTrue(app.env.pointActivities.pending(alice).isEmpty(), "not parked ($status)")
            val report = lost(reporter).single()
            assertEquals(mapOf("points.reason" to "request-failed", "points.type" to "100", "points.status" to "$status", "points.parked" to "false"), report.tags.filterKeys { it.startsWith("points.") })
            assertEquals("points-activity: request-failed/100", report.message)
            assertEquals(listOf("points-activity", "request-failed"), report.fingerprint)
        }
    }

    /** #3770: a 5xx or a 429 may go through later: retried, parked, and the give-up names it. */
    @Test
    fun aReportThatMayGoThroughLaterIsStillRetriedAndParked() = runTest {
        for (status in listOf(503, 429)) {
            val app = app()
            val reporter = RecordingReporter()
            app.env.crashReporter = reporter
            activityStatus = status
            app.env.pointActivities.record(alice, PointActivity.COMMENT, "tx-$status", 3L)
            testScheduler.advanceUntilIdle()
            assertEquals(PointActivities.ATTEMPTS, app.reports().size, "retried ($status)")
            assertEquals(listOf("tx-$status"), app.env.pointActivities.pending(alice).map { it.txId }, "parked ($status)")
            assertEquals(1, lost(reporter).size, "the give-up is reported ($status)")
            val report = lost(reporter).single()
            assertEquals(mapOf("points.reason" to "request-failed", "points.type" to "110", "points.status" to "$status", "points.parked" to "true"), report.tags.filterKeys { it.startsWith("points.") })

            // a replay that fails again keeps it parked and reports nothing new: it was reported when it was parked
            app.env.pointActivities.replayPending()
            testScheduler.advanceUntilIdle()
            assertEquals(1, lost(reporter).size, "one report per lost activity ($status)")
            assertEquals(1, app.env.pointActivities.pending(alice).size)

            // refused on a replay: it can never go through, so it leaves the device, reported
            activityStatus = 400
            app.env.pointActivities.replayPending()
            testScheduler.advanceUntilIdle()
            assertTrue(app.env.pointActivities.pending(alice).isEmpty(), "a refused replay is dropped ($status)")
            assertEquals(listOf("true", "false"), lost(reporter).map { it.tags["points.parked"] })
            assertEquals("400", lost(reporter).last().tags["points.status"])
        }
    }

    /**
     * #3770: a lost connection (status 0) is retried and parked without a report, as is a 401 the private API could not
     * renew (not sent again now: the renewal already resent it); both are replayed later.
     */
    @Test
    fun aLostConnectionOrARefusedSessionIsParkedUnreported() = runTest {
        for (status in listOf(0, 401)) {
            val app = app()
            val reporter = RecordingReporter()
            app.env.crashReporter = reporter
            activityStatus = status
            app.env.pointActivities.record(alice, PointActivity.VOTE, "tx-$status", 3L)
            testScheduler.advanceUntilIdle()
            val sent = app.reports().size
            assertEquals(if (status == 0) PointActivities.ATTEMPTS else 1, sent, "a lost connection is retried, a 401 parked at once ($status)")
            assertEquals(listOf("tx-$status"), app.env.pointActivities.pending(alice).map { it.txId }, "parked ($status)")
            assertTrue(lost(reporter).isEmpty(), "not reported ($status): ${lost(reporter).map { it.message }}")
            if (status == 401) {
                activityStatus = 200
                app.env.pointActivities.replayPending()
                testScheduler.advanceUntilIdle()
                assertEquals(sent + 1, app.reports().size)
                assertTrue(app.env.pointActivities.pending(alice).isEmpty(), "replayed once the session works")
            }
        }
    }

    /** #3770: a report the device could not keep (its preferences write failed) would never be replayed: it is reported lost. */
    @Test
    fun aReportTheDeviceCouldNotKeepIsReported() = runTest {
        val app = app()
        val reporter = RecordingReporter()
        app.env.crashReporter = reporter
        val real = app.env.prefs
        app.env.prefs = object : Prefs {
            override fun getString(key: String) = real.getString(key)
            override fun putString(key: String, value: String?) = if (key.startsWith(PointActivities.KEY_PREFIX)) throw IllegalStateException("disk full") else real.putString(key, value)
            override fun keys() = real.keys()
        }
        activityStatus = 0
        app.env.pointActivities.record(alice, PointActivity.VOTE, "tx-full", 3L)
        testScheduler.advanceUntilIdle()
        assertTrue(app.env.pointActivities.pending(alice).isEmpty())
        assertEquals(listOf(mapOf("points.reason" to "request-failed", "points.type" to "120", "points.status" to "0", "points.parked" to "false")), lost(reporter).map { r -> r.tags.filterKeys { it.startsWith("points.") } })
    }

    /** #3770: as web, only broadcast activities (with a transaction id) are reported lost: a refused login or check-in is not. */
    @Test
    fun aRefusedLoginOrCheckInIsNotReported() = runTest {
        val app = app()
        val reporter = RecordingReporter()
        app.env.crashReporter = reporter
        activityStatus = 400
        app.env.pointActivities.record(alice, PointActivity.LOGIN)
        app.env.pointActivities.record(alice, PointActivity.CHECKIN)
        testScheduler.advanceUntilIdle()
        assertEquals(2, app.reports().size, "one try each")
        assertTrue(app.env.pointActivities.pending(alice).isEmpty())
        assertTrue(lost(reporter).isEmpty())
    }

    /** #3770: a refusing backend or an outage sends at most [PointActivities.MAX_LOST_REPORTS] reports in a run. */
    @Test
    fun lostActivityReportsAreCappedPerRun() = runTest {
        val app = app()
        val reporter = RecordingReporter()
        app.env.crashReporter = reporter
        activityStatus = 400
        repeat(PointActivities.MAX_LOST_REPORTS + 5) { app.env.pointActivities.record(alice, PointActivity.VOTE, "tx-$it") }
        testScheduler.advanceUntilIdle()
        assertEquals(PointActivities.MAX_LOST_REPORTS, lost(reporter).size)
    }

    /** #3770: the cap on parked reports drops the oldest, and each one dropped is a lost activity. */
    @Test
    fun aParkedReportDroppedByTheCapIsReported() = runTest {
        val app = app()
        val reporter = RecordingReporter()
        app.env.crashReporter = reporter
        activityStatus = 0 // parked without a report of its own
        repeat(PointActivities.MAX_PARKED) { app.env.pointActivities.record(alice, PointActivity.VOTE, "tx-$it") }
        testScheduler.advanceUntilIdle()
        assertTrue(lost(reporter).none { it.tags["points.reason"] == "parked-dropped" })
        app.env.pointActivities.record(alice, PointActivity.REBLOG, "tx-new")
        testScheduler.advanceUntilIdle()
        val dropped = lost(reporter).filter { it.tags["points.reason"] == "parked-dropped" }
        assertEquals(listOf("120"), dropped.map { it.tags["points.type"] }, "the oldest (a vote) gave way")
        assertEquals("tx-1", app.env.pointActivities.pending(alice).first().txId)
    }

    private fun lost(reporter: RecordingReporter) = reporter.reports.filter { it.message.startsWith("points-activity: ") }
}
