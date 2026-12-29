package com.ecency.core.app

import com.ecency.core.api.ecency.RecapUnavailableReason
import com.ecency.core.api.rpc.HttpResult
import com.ecency.core.auth.AuthHttpRequest
import com.ecency.core.render.ImageProxy
import com.ecency.core.secure.AuthType
import com.ecency.core.secure.KeyVault
import com.ecency.core.secure.VaultAccount
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The year recap (#3811): who sees what, the hide switch, the story, publishing, the banner and community recaps. */
class YearRecapModelTest {
    private val alice = "spike-alice"
    private val bob = "spike-bob"
    private val writer = "recap-writer"

    private fun recapJson(account: String, year: Int = 2026, light: Boolean = false, extra: String = "") = """
        {"account":"$account","year":$year,"light":$light,"persona":"builder","posts":325,"comments":12445,"waves":0,
         "words":243086,"ecency_posts":325,"active_days":348,"longest_streak":1,"votes_cast":12456,"new_followers":425,
         "quests_done":552,"first_day":"2026-01-01","member_since":"2017-05-06","busiest_month":4,"busiest_weekday":2,
         "months":[1,2,3,4,5,6,7,8,9,10,11,12],"previous_year_posts":100,"top_percent":{"posts":4,"comments":30},
         "top_posts":[{"permlink":"a-walk","title":"A walk to the [old] market","image":null,"community":"hive-100001","created":"2026-08-30T04:12:36","votes":1100,"comments":21}],
         "supporters":[{"account":"recap-fan","votes":312,"replies":316}],"supported":[],
         "communities":[{"community":"hive-100001","posts":146,"comments":1695,"authors":999,"author_rank":4}]$extra}
    """.trimIndent()

    private fun meta(year: Int = 2026) = """{"year":$year,"computed_at":"2026-12-17T04:24:01Z","final":false}"""

    private fun publicAnswer(account: String, year: Int = 2026, light: Boolean = false) =
        HttpResult(200, """{"meta":${meta(year)},"recap":${recapJson(account, year, light)}}""")

    private fun ownerAnswer(account: String) = HttpResult(
        200,
        """{"meta":${meta()},"hidden":false,"recap":${recapJson(account, extra = ""","rewards":{"author_hp":1234.567,"author_hbd":0,"author_hive":0,"curation_hp":456.25},"points_activity":9876.5,"points_delegation":1000""")}}""",
    )

    /** Answers first, by URL; then the accounts' own recaps. */
    private var routes: (AuthHttpRequest) -> HttpResult? = { null }

    /** The chain's `created` per account and `created_at` per community; any other reads as unknown. */
    private var created: Map<String, String> = emptyMap()

    /** Holds the community's creation-date read until completed. */
    private var communityGate: CompletableDeferred<Unit>? = null

    private fun TestScope.app(now: Long = DEC_20): TestApp {
        val app = appWithAccounts(this, before = { req ->
            when (req.method) {
                "condenser_api.get_accounts" -> created.entries.firstOrNull { "\"${it.key}\"" in req.body }?.let { (name, at) ->
                    com.ecency.core.api.FakeTransport.result(req, """[{"name":"$name","created":"$at","post_count":1,"reputation":0,"json_metadata":"","posting_json_metadata":""}]""")
                }
                "bridge.get_community" -> communityGate?.await().let { created.entries }.firstOrNull { "\"${it.key}\"" in req.body }?.let { (name, at) ->
                    com.ecency.core.api.FakeTransport.result(req, """{"id":1,"name":"$name","title":"A community","created_at":"$at","subscribers":1,"team":[]}""")
                }
                else -> null
            }
        })
        app.now = now
        val vault = KeyVault(app.store)
        listOf(bob, alice).forEach { vault.save(VaultAccount(it, AuthType.POSTING_KEY, postingKey = AppTestKeys.wif(it, com.ecency.core.hive.KeyRole.POSTING), accessToken = "access-$it")) }
        vault.setCurrentUsername(alice)
        app.authBackend.rest = { r ->
            routes(r) ?: when {
                r.url == "https://ecency.com/dmca/dmca-posts.json" -> HttpResult(200, """{"posts":[]}""")
                r.url.endsWith("/private-api/recap/owner") -> {
                    val code = Json.parseToJsonElement(r.body!!).jsonObject["code"]!!.jsonPrimitive.content
                    ownerAnswer(code.removePrefix("access-"))
                }
                r.url.endsWith("/private-api/recap/2026/$writer") -> publicAnswer(writer)
                r.url.endsWith("/private-api/recap/2025/$writer") -> publicAnswer(writer, 2025, light = true)
                r.url.endsWith("/private-api/recap/2026/$alice") -> publicAnswer(alice)
                r.url.endsWith("/private-api/recap/2026/$bob") -> publicAnswer(bob)
                else -> null
            }
        }
        app.env.session.start()
        app.env.appLock.start()
        testScheduler.advanceUntilIdle()
        return app
    }

    private fun TestScope.recap(app: TestApp, account: String, year: Int = 0) = app.env.yearRecapModel(account, year).also {
        it.start()
        testScheduler.advanceUntilIdle()
    }

    private fun TestApp.recapCalls() = authBackend.sent.filter { "/private-api/recap" in it.url }

    @Test
    fun theSeasonOpensOnTheFifteenthOfDecemberAndTheBannerShowsToMidJanuary() {
        assertEquals(2025, RecapSeason.latestYear(DEC_14_END))
        assertEquals(2026, RecapSeason.latestYear(DEC_15))
        assertEquals(2026, RecapSeason.latestYear(JAN_15_LATE))
        assertEquals((2026 downTo 2020).toList(), RecapSeason.years(DEC_20))
        assertEquals((2025 downTo 2020).toList(), RecapSeason.years(OCT_6))
        assertEquals(listOf(2026, 2025, 2024, 2023), RecapSeason.yearsSince("2023-05-06T10:00:00", DEC_20))
        assertEquals((2026 downTo 2020).toList(), RecapSeason.yearsSince("", DEC_20), "no readable creation date: every year")
        assertEquals((2026 downTo 2020).toList(), RecapSeason.yearsSince("2016-03-30T18:30:18", DEC_20), "Hive's first recap year is 2020")
        assertEquals(listOf(2026), RecapSeason.yearsSince("2027-01-02T00:00:00", DEC_20), "nothing left: the latest year only")
        assertFalse(RecapSeason.isSeason(DEC_14_END))
        assertTrue(RecapSeason.isSeason(DEC_15))
        assertTrue(RecapSeason.isSeason(JAN_15_LATE))
        assertFalse(RecapSeason.isSeason(JAN_16))
    }

    /** The API's own answer for a year with no recap is a 404 naming a reason, on the owner's route too (Sentry, 4.0.3). */
    @Test
    fun theOwnersYearWithNoRecapIsNoRecapNotALoadError() = runTest {
        val app = app()
        routes = { r -> if (r.url.endsWith("/private-api/recap/owner")) HttpResult(404, """{"reason":"not_found"}""") else null }
        val model = recap(app, alice, 2021)
        val s = model.current
        assertTrue(s.isOwner)
        assertNull(s.error, "no Retry and no error report for a year without a recap")
        assertEquals(RecapUnavailableReason.NOT_FOUND, s.unavailable)
        assertNotNull(s.unavailableText)

        // the account reasons the API gives (too_few_posts is a community's)
        routes = { r -> if (r.url.endsWith("/private-api/recap/owner")) HttpResult(404, """{"reason":"not_eligible"}""") else null }
        val early = recap(app, alice, 2026)
        assertEquals(RecapUnavailableReason.NOT_ELIGIBLE, early.current.unavailable)
        assertEquals("No 2026 recap here yet.", early.current.unavailableText?.first)

        // the owner reads a hidden recap with a 200 and the switch; a "hidden" 404 here would lock them out of it
        routes = { r -> if (r.url.endsWith("/private-api/recap/owner")) HttpResult(404, """{"reason":"hidden"}""") else null }
        val hidden = recap(app, alice, 2024)
        assertNull(hidden.current.unavailable)
        assertNotNull(hidden.current.error)

        // a 404 that names no reason is still a failure
        routes = { r -> if (r.url.endsWith("/private-api/recap/owner")) HttpResult(404, "Not Found") else null }
        val broken = recap(app, alice, 2023)
        assertNotNull(broken.current.error)
        assertNull(broken.current.unavailable)
    }

    @Test
    fun aVisitorSeesThePublicRecapInTheThirdPersonWithoutMoney() = runTest {
        val app = app()
        val model = recap(app, "@Recap-Writer")
        val s = model.current
        assertFalse(s.isOwner)
        assertNull(s.rewards)
        assertEquals(listOf(RecapChapter.INTRO, RecapChapter.WRITING, RecapChapter.PEOPLE, RecapChapter.PERSONA, RecapChapter.SHARE), s.chapters)
        val call = app.recapCalls().single()
        assertEquals("GET", call.method)
        assertEquals("https://ecency.com/private-api/recap/2026/recap-writer", call.url)
        assertNull(call.body, "a public read sends no code")
        val intro = s.pages.first() as RecapPage.Intro
        assertEquals("@recap-writer's 2026 on Hive.", intro.title)
        val share = s.pages.last() as RecapPage.Share
        assertFalse(share.canPublish)
        assertFalse(share.showsVisibility)
        assertEquals("https://ecency.com/recap-card/recap-writer/2026/feed.png", share.cardUrl)
        assertEquals("https://ecency.com/recap-card/recap-writer/2026/story.png", share.storyUrl)
        assertEquals("https://ecency.com/@recap-writer/recap/2026", share.link)
        assertNull(model.publish(), "a visitor cannot publish")
        assertTrue(s.pages.none { it is RecapPage.Rewards })
    }

    @Test
    fun theOwnerSeesRewardsWithPointsFromActivityAndFromDelegationApart() = runTest {
        val app = app()
        val s = recap(app, alice).current
        assertTrue(s.isOwner)
        assertEquals(listOf(RecapChapter.INTRO, RecapChapter.WRITING, RecapChapter.PEOPLE, RecapChapter.REWARDS, RecapChapter.PERSONA, RecapChapter.SHARE), s.chapters)
        val call = app.recapCalls().single()
        assertEquals("POST", call.method)
        assertEquals("https://ecency.com/private-api/recap/owner", call.url)
        val body = Json.parseToJsonElement(call.body!!).jsonObject
        assertEquals("access-spike-alice", body["code"]!!.jsonPrimitive.content)
        assertEquals("2026", body["year"]!!.jsonPrimitive.content)
        val rewards = s.pages.filterIsInstance<RecapPage.Rewards>().single()
        assertEquals("1,235 HP", rewards.hero)
        assertEquals("from your posts.", rewards.heroLine)
        assertEquals(
            listOf("Curation rewards" to "456 HP", "Votes cast" to "12,456", "Points from activity" to "9,877", "Points from delegation" to "1,000", "Quests done" to "552"),
            rewards.figures.map { it.label to it.value },
        )
        assertEquals("Your 2026 on Hive, with Ecency.", (s.pages.first() as RecapPage.Intro).title)
        val share = s.pages.last() as RecapPage.Share
        assertTrue(share.canPublish)
        assertTrue(share.showsVisibility)
    }

    @Test
    fun theOwnersDataIsGoneAfterAnAccountSwitchAndAfterLogout() = runTest {
        val app = app()
        val model = recap(app, alice)
        assertNotNull(model.current.rewards)
        app.env.session.switchTo(bob)
        testScheduler.advanceUntilIdle()
        assertFalse(model.current.isOwner)
        assertNull(model.current.rewards)
        assertEquals(alice, model.current.recap?.account, "alice's public recap, now for bob")
        assertTrue(model.current.chapters.none { it == RecapChapter.REWARDS })

        val own = recap(app, bob)
        assertNotNull(own.current.rewards)
        app.env.session.logoutAll()
        testScheduler.advanceUntilIdle()
        assertNull(own.current.rewards)
        assertFalse(own.current.isOwner)
    }

    @Test
    fun anOwnerAnswerHeldOverASwitchNeverShowsForTheNextAccount() = runTest {
        val app = app()
        val gate = CompletableDeferred<Unit>()
        // a transport that still answers after the switch cancelled its caller: the cancelled read never applies it
        // (the model's own account check is a second line, for an answer already on its way at the switch)
        app.authBackend.gate = { r -> if (r.url.endsWith("/recap/owner")) kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { gate.await() } }
        val model = app.env.yearRecapModel(alice, 0).also { it.start() }
        // held well within the private API's own timeout, so the answer does arrive, late
        testScheduler.advanceTimeBy(1_000)
        testScheduler.runCurrent()
        assertTrue(model.current.isLoading)
        app.env.session.switchTo(bob)
        testScheduler.advanceTimeBy(1_000)
        testScheduler.runCurrent()
        gate.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertNull(model.current.rewards)
        assertFalse(model.current.isOwner)
        assertEquals(alice, model.current.recap?.account, "the public recap read for bob")
    }

    @Test
    fun theHideSwitchSendsTheYearAndShowsOnlyTheSavedValue() = runTest {
        val app = app()
        var answer = HttpResult(200, """{"hidden":true}""")
        routes = { r -> if (r.url.endsWith("/private-api/recap/visibility")) answer else null }
        val model = recap(app, alice)
        assertFalse(model.current.hidden)
        model.setVisible(false)
        assertTrue(model.current.savingVisibility)
        assertFalse(model.current.hidden, "flips only when the API confirms")
        // the server may have hidden it already: no post of a card that may be gone
        assertFalse((model.current.pages.last() as RecapPage.Share).canPublish, "no Publish while the save is on its way")
        assertNull(model.publish(), "nor staged then")
        testScheduler.advanceUntilIdle()
        val body = Json.parseToJsonElement(app.recapCalls().last().body!!).jsonObject
        assertEquals("2026", body["year"]!!.jsonPrimitive.content)
        assertEquals("true", body["hidden"]!!.jsonPrimitive.content)
        assertEquals("access-spike-alice", body["code"]!!.jsonPrimitive.content)
        assertTrue(model.current.hidden)
        assertFalse(model.current.savingVisibility)
        assertNull((model.current.pages.last() as RecapPage.Share).cardUrl, "a hidden recap has no public card to share")
        assertFalse((model.current.pages.last() as RecapPage.Share).canPublish, "a post of a hidden recap would show a card that is not there")
        assertNull(model.publish(), "nor can it be staged")

        answer = HttpResult(500, "{}")
        model.setVisible(true)
        testScheduler.advanceUntilIdle()
        assertTrue(model.current.hidden, "a failed save leaves it as it was")
        assertTrue(model.current.visibilityFailed)
        assertEquals("Could not save. Please try again.", RecapText.HIDE_FAILED)
    }

    @Test
    fun aVisitorNeverGetsTheHideSwitch() = runTest {
        val app = app()
        val model = recap(app, writer)
        model.setVisible(false)
        assertFalse(model.current.savingVisibility, "nothing to save for someone else's recap")
        testScheduler.advanceUntilIdle()
        assertTrue(app.recapCalls().none { it.url.endsWith("/visibility") })
        assertFalse(model.current.visibilityFailed)
    }

    @Test
    fun aQuietYearIsTheShortVersion() = runTest {
        val app = app()
        val model = recap(app, writer, 2025)
        assertEquals(2025, model.current.year)
        assertEquals(listOf(RecapChapter.YEAR, RecapChapter.SHARE), model.current.chapters)
        val year = model.current.pages.first() as RecapPage.Year
        assertEquals("A quiet year on Hive.", year.title)
        assertNull(year.next, "only the owner is told about next year")
    }

    @Test
    fun noFigureIsAZero() = runTest {
        val app = app()
        val writing = recap(app, writer).current.pages.filterIsInstance<RecapPage.Writing>().single()
        // waves 0 and a one-day streak are left out
        assertEquals(listOf("Posts" to "325", "Comments" to "12,445"), writing.figures.map { it.label to it.value })
        assertEquals("243,086", writing.hero)
        assertEquals("About a 972-page book.", writing.bookLine)
        assertEquals("Busiest month: April. Most of their writing landed on Wednesdays.", writing.busiest)
    }

    /** A year of ones: every count reads in the singular, no amount reads 0, and no book of 0 pages. */
    private fun onesJson(account: String, hp: Double) = recapJson(
        account,
        extra = ""","rewards":{"author_hp":$hp,"author_hbd":42.5,"author_hive":0.2,"curation_hp":0},"points_activity":0,"points_delegation":0""",
    )
        .replace("\"posts\":325", "\"posts\":1").replace("\"comments\":12445", "\"comments\":1").replace("\"waves\":0", "\"waves\":1")
        .replace("\"words\":243086", "\"words\":120").replace("\"active_days\":348", "\"active_days\":1").replace("\"new_followers\":425", "\"new_followers\":1")
        .replace("\"votes\":1100,\"comments\":21", "\"votes\":1,\"comments\":1").replace("\"votes\":312,\"replies\":316", "\"votes\":1,\"replies\":1")
        .replace("\"posts\":146,\"comments\":1695,\"authors\":999,\"author_rank\":4", "\"posts\":1,\"comments\":1")

    @Test
    fun onesReadInTheSingularAndNoAmountReadsZero() = runTest {
        val app = app()
        var hp = 1234.5
        routes = { r -> if (r.url.endsWith("/private-api/recap/owner")) HttpResult(200, """{"meta":${meta()},"hidden":false,"recap":${onesJson(alice, hp)}}""") else null }
        val model = recap(app, alice)
        val pages = model.current.pages
        val writing = pages.filterIsInstance<RecapPage.Writing>().single()
        assertEquals("1 vote · 1 comment", writing.topPost?.detail)
        val people = pages.filterIsInstance<RecapPage.People>().single()
        assertEquals("1 new follower. These people showed up most.", people.line)
        assertEquals("1 vote · 1 reply", people.people.single().detail)
        assertEquals("1 post · 1 comment", people.places.single().detail)
        val rewards = pages.filterIsInstance<RecapPage.Rewards>().single()
        assertEquals("from your posts, plus 43 HBD.", rewards.heroLine, "no \"and 0 HIVE\"")
        model.publish()
        val editor = app.env.editorModel(EditorArgs(EditorKind.NEW_POST)).also { it.start() }
        testScheduler.advanceUntilIdle()
        val lines = editor.current.body.lines().filter { it.startsWith("- ") }
        assertEquals(listOf("- 120 words", "- 1 post", "- 1 comment", "- 1 Wave", "- 1 active day", "- 1 new follower"), lines, "no 0-page book")
        // under half an HP is no hero of 0 HP
        hp = 0.4
        model.selectYear(2025)
        model.selectYear(2026)
        testScheduler.advanceUntilIdle()
        val small = model.current.pages.filterIsInstance<RecapPage.Rewards>().single()
        assertNull(small.hero)
        // and no line under a figure that is not there ("from your posts, plus 43 HBD." alone); web leaves out both
        assertNull(small.heroLine)
    }

    @Test
    fun aMonthWithoutItsWeekdaySaysTheMonthOnly() = runTest {
        val app = app()
        routes = { r ->
            if (r.url.endsWith("/private-api/recap/2026/$writer")) {
                HttpResult(200, """{"meta":${meta()},"recap":${recapJson(writer).replace("\"busiest_weekday\":2", "\"busiest_weekday\":null").replace("\"longest_streak\":1", "\"longest_streak\":9")}}""")
            } else {
                null
            }
        }
        val writing = recap(app, writer).current.pages.filterIsInstance<RecapPage.Writing>().single()
        assertEquals("Busiest month: April.", writing.busiest, "no sentence ending in \"on s.\"")
        assertEquals("9 days", writing.figures.single { it.label == "Longest streak" }.value)
    }

    @Test
    fun theStoryStopsAtBothEnds() {
        assertEquals(1, RecapStory.next(0, 3))
        assertEquals(2, RecapStory.next(2, 3))
        assertEquals(0, RecapStory.previous(0, 3))
        assertEquals(1, RecapStory.previous(2, 3))
        // the rewards chapter went with the session: the story stays on a chapter that exists
        assertEquals(4, RecapStory.clamp(5, 5))
        assertEquals(4, RecapStory.next(5, 5))
    }

    @Test
    fun hiddenNotEligibleAndFailedReadsAreStates() = runTest {
        val app = app()
        routes = { r ->
            when {
                r.url.endsWith("/recap/2026/recap-hidden") -> HttpResult(404, """{"reason":"hidden"}""")
                r.url.endsWith("/recap/2026/recap-quiet") -> HttpResult(404, """{"reason":"not_eligible"}""")
                r.url.endsWith("/recap/2026/recap-down") -> HttpResult(500, "{}")
                else -> null
            }
        }
        val hidden = recap(app, "recap-hidden").current
        assertEquals(RecapUnavailableReason.HIDDEN, hidden.unavailable)
        assertEquals("@recap-hidden keeps their 2026 recap private.", hidden.unavailableText?.first)
        assertEquals(RecapUnavailableReason.NOT_ELIGIBLE, recap(app, "recap-quiet").current.unavailable)
        val down = recap(app, "recap-down")
        assertNotNull(down.current.error)
        assertTrue(down.current.error!!.retryable)
        routes = { r -> if (r.url.endsWith("/recap/2026/recap-down")) publicAnswer("recap-down") else null }
        down.retry()
        testScheduler.advanceUntilIdle()
        assertNull(down.current.error)
        assertEquals("recap-down", down.current.recap?.account)
    }

    @Test
    fun publishingStagesThePostForTheEditorWithoutPosting() = runTest {
        val app = app()
        val model = recap(app, alice)
        val screen = model.publish()
        assertEquals(AppScreen.Editor(EditorArgs(EditorKind.NEW_POST, staged = true)), screen)
        val editor = app.env.editorModel(EditorArgs(EditorKind.NEW_POST)).also { it.start() }
        testScheduler.advanceUntilIdle()
        val e = editor.current
        assertEquals("My 2026 on Hive, with Ecency", e.title)
        assertTrue(e.body.startsWith("![Recap card of @spike-alice for 2026](https://ecency.com/recap-card/spike-alice/2026/feed.png)\n"), e.body)
        assertTrue("My top post: [A walk to the \\[old\\] market](https://ecency.com/@spike-alice/a-walk)" in e.body, e.body)
        assertTrue("https://ecency.com/@spike-alice/recap/2026" in e.body)
        assertFalse(" HP" in e.body || "Points" in e.body, "no rewards in a public post")
        assertEquals(listOf("recap", "recap2026", "hive", "ecency"), e.tags)
        assertTrue(app.broadcasts().isEmpty(), "nothing is posted")
        assertNull(app.env.takePostPrefill(alice), "taken once")
    }

    @Test
    fun onlyAPlainNewPostTakesTheStagedPostAndAtOnce() = runTest {
        val app = app()
        val recapTitle = "My 2026 on Hive, with Ecency"
        recap(app, alice).publish()
        // a saved draft or a template opened next never gets it
        val draft = app.env.editorModel(EditorArgs(EditorKind.NEW_POST, draftId = "d1")).also { it.start() }
        val template = app.env.editorModel(EditorArgs(EditorKind.NEW_POST, templateId = "t1")).also { it.start() }
        testScheduler.advanceUntilIdle()
        assertFalse(draft.current.title == recapTitle, "a saved draft keeps its own content")
        assertFalse(template.current.title == recapTitle, "a template keeps its own content")
        // the editor Publish opened takes it as it starts, so closing it before its draft is read leaves nothing behind
        val editor = app.env.editorModel(EditorArgs(EditorKind.NEW_POST)).also { it.start() }
        assertNull(app.env.postPrefill, "taken at once")
        editor.close()
        testScheduler.advanceUntilIdle()
        val next = app.env.editorModel(EditorArgs(EditorKind.NEW_POST)).also { it.start() }
        testScheduler.advanceUntilIdle()
        assertFalse(next.current.title == recapTitle, "nothing left for a later post")
    }

    @Test
    fun theStagedPostIsTheOwnersAndOnlyForTenMinutes() = runTest {
        val app = app()
        val recapTitle = "My 2026 on Hive, with Ecency"
        // the monotonic clock: a wall clock set back or forward does not stretch or cut it
        recap(app, alice).publish()
        app.monotonic += PostPrefill.TTL_MILLIS + 1
        val late = app.env.editorModel(EditorArgs(EditorKind.NEW_POST)).also { it.start() }
        testScheduler.advanceUntilIdle()
        assertFalse(late.current.title == recapTitle, "stale after ten minutes")
        late.close()
        // another account's editor neither gets it nor takes it away from its owner
        recap(app, alice).publish()
        app.env.session.switchTo(bob)
        testScheduler.advanceUntilIdle()
        val bobs = app.env.editorModel(EditorArgs(EditorKind.NEW_POST)).also { it.start() }
        testScheduler.advanceUntilIdle()
        assertFalse(bobs.current.title == recapTitle, "another account's editor never gets it")
        app.env.session.switchTo(alice)
        testScheduler.advanceUntilIdle()
        val alices = app.env.editorModel(EditorArgs(EditorKind.NEW_POST)).also { it.start() }
        testScheduler.advanceUntilIdle()
        assertEquals(recapTitle, alices.current.title, "still the owner's")
    }

    @Test
    fun theBannerShowsInSeasonForAnAccountWithARecapAndClosesPerAccount() = runTest {
        val app = app()
        routes = { r -> if (r.url.endsWith("/recap/2026/$bob")) HttpResult(404, """{"reason":"hidden"}""") else null }
        val banner = app.env.recapBannerModel().also { it.start() }
        testScheduler.advanceUntilIdle()
        assertEquals(2026, banner.current.year)
        assertEquals("Your 2026 on Hive is ready", banner.current.title)
        banner.dismiss()
        assertNull(banner.current.year)
        assertEquals("2026", app.env.prefs.getString(RecapBannerModel.key(alice)))
        app.env.session.switchTo(bob)
        testScheduler.advanceUntilIdle()
        assertEquals(2026, banner.current.year, "a hidden recap is still the owner's to open; the dismissal was alice's")
        assertEquals(bob, banner.current.account)
        app.env.session.switchTo(alice)
        testScheduler.advanceUntilIdle()
        assertNull(banner.current.year)
    }

    @Test
    fun aBannerClosedWhileARefreshReadsStaysClosed() = runTest {
        val app = app()
        val banner = app.env.recapBannerModel().also { it.start() }
        testScheduler.advanceUntilIdle()
        assertEquals(2026, banner.current.year)
        val gate = CompletableDeferred<Unit>()
        app.authBackend.gate = { r -> if (r.url.endsWith("/recap/2026/$alice")) gate.await() }
        banner.refresh()
        testScheduler.advanceTimeBy(1_000)
        testScheduler.runCurrent()
        banner.dismiss()
        gate.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertNull(banner.current.year, "the answer of the refresh does not bring it back")
    }

    @Test
    fun theLastAccountsBannerGoesAtTheSwitchNotWhenTheNextAnswers() = runTest {
        val app = app()
        val banner = app.env.recapBannerModel().also { it.start() }
        testScheduler.advanceUntilIdle()
        assertEquals(alice, banner.current.account)
        val gate = CompletableDeferred<Unit>()
        app.authBackend.gate = { r -> if (r.url.endsWith("/recap/2026/$bob")) gate.await() }
        app.env.session.switchTo(bob)
        testScheduler.advanceTimeBy(1_000)
        testScheduler.runCurrent()
        assertNull(banner.current.account, "no 'Open my recap' to alice's year while bob's answer is on the way")
        gate.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertEquals(bob, banner.current.account)
    }

    @Test
    fun noBannerOutOfSeasonOrWithoutARecap() = runTest {
        val out = app(now = JAN_16)
        val banner = out.env.recapBannerModel().also { it.start() }
        testScheduler.advanceUntilIdle()
        assertNull(banner.current.year)
        assertTrue(out.recapCalls().isEmpty())

        val app = app()
        routes = { r -> if (r.url.endsWith("/recap/2026/$alice")) HttpResult(404, """{"reason":"not_eligible"}""") else null }
        val none = app.env.recapBannerModel().also { it.start() }
        testScheduler.advanceUntilIdle()
        assertNull(none.current.year)
    }

    @Test
    fun aReadThatOutlastsTheSeasonShowsNoBanner() = runTest {
        val app = app(now = JAN_15_LATE)
        val gate = CompletableDeferred<Unit>()
        app.authBackend.gate = { r -> if (r.url.endsWith("/recap/2026/$alice")) gate.await() }
        val banner = app.env.recapBannerModel().also { it.start() }
        testScheduler.advanceTimeBy(1_000)
        testScheduler.runCurrent()
        // asked on the season's last evening, answered after midnight
        app.now = JAN_16
        gate.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertNull(banner.current.year, "the season ended while it read")
    }

    @Test
    fun aCommunityRecapPicksItsYearAndSaysWhenThereWereTooFewPosts() = runTest {
        val app = app()
        routes = { r ->
            when {
                r.url.endsWith("/recap/2026/community/hive-100001") -> HttpResult(404, """{"reason":"too_few_posts","posts":3}""")
                r.url.endsWith("/recap/2025/community/hive-100001") -> HttpResult(
                    200,
                    """{"meta":${meta(2025)},"recap":{"community":"hive-100001","year":2025,"posts":1200,"comments":0,"active_authors":310,"first_time_authors":41,"commenters":800,"busiest_month":11,"months":[1,1,1,1,1,1,1,1,1,1,1,1],"top_posts":[],"top_authors":[{"account":"recap-writer","posts":146},{"account":"recap-fan","posts":1}],"most_replies":[{"account":"recap-fan","comments":1}]}}""",
                )
                else -> null
            }
        }
        val model = app.env.communityRecapModel("hive-100001").also { it.start() }
        testScheduler.advanceUntilIdle()
        assertEquals((2026 downTo 2020).toList(), model.current.years)
        assertEquals(RecapUnavailableReason.TOO_FEW_POSTS, model.current.unavailable)
        assertEquals("A community recap needs at least 10 posts in the year. This community had 3.", model.current.unavailableText?.second)
        model.selectYear(2025)
        testScheduler.advanceUntilIdle()
        val view = model.current.view!!
        assertEquals("2025 in this community", view.title)
        assertEquals(listOf("posts", "active authors", "first-time authors", "commenters"), view.figures.map { it.label })
        assertEquals("Busiest month: November.", view.busiest)
        // whole plural messages, never a number glued to a label
        assertEquals(listOf("146 posts", "1 post"), view.topAuthors.map { it.detail })
        assertEquals(listOf("1 comment"), view.mostReplies.map { it.detail })
    }

    /** A post's picture is named by its author: a recap shows it from the image server, at the size of the post's card. */
    @Test
    fun aRecapsPostPicturesComeFromTheImageServer() = runTest {
        val picture = "https://author.example/a.jpg"
        val shown = ImageProxy(TestApp.PROXY).proxify(picture, 600, 500)
        fun HttpResult.pictured() = copy(body = body.replace(""""image":null""", """"image":"$picture""""))
        val app = app()
        routes = { r ->
            when {
                r.url.endsWith("/recap/owner") -> ownerAnswer(alice).pictured()
                r.url.endsWith("/recap/2026/$writer") -> publicAnswer(writer).pictured()
                r.url.endsWith("/recap/2025/$writer") -> publicAnswer(writer, 2025, light = true).pictured()
                r.url.endsWith("/recap/2026/community/hive-100001") -> HttpResult(
                    200,
                    """{"meta":${meta()},"recap":{"community":"hive-100001","year":2026,"posts":1200,"comments":5,"active_authors":310,"first_time_authors":41,"commenters":800,"busiest_month":11,"months":[1,1,1,1,1,1,1,1,1,1,1,1],"top_posts":[{"author":"recap-writer","permlink":"a-walk","title":"A walk","image":"$picture","votes":2,"comments":1},{"author":"recap-fan","permlink":"none","title":"No picture","image":null,"votes":1,"comments":1}],"top_authors":[],"most_replies":[]}}""",
                )
                else -> null
            }
        }
        for ((account, year) in listOf(alice to 2026, writer to 2026, writer to 2025)) {
            val pages = recap(app, account, year).current.pages
            val post = pages.firstNotNullOf { (it as? RecapPage.Writing)?.topPost ?: (it as? RecapPage.Year)?.topPost }
            assertEquals(shown, post.image, "$account $year")
        }
        val community = app.env.communityRecapModel("hive-100001").also { it.start() }
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(shown, null), community.current.view!!.topPosts.map { it.image })
    }

    @Test
    fun aRecapLinkOpensTheProfileOnTheRecapTabAndYear() {
        val (tabs, selected) = ProfileTab.forSection(own = false, section = "recap/2025")
        assertEquals(ProfileTab.RECAP, tabs[selected])
        assertEquals(2025, ProfileTab.recapYear("recap/2025"))
        assertEquals(0, ProfileTab.recapYear("recap"))
        assertEquals(0, ProfileTab.recapYear("wallet"))
    }

    @Test
    fun theYearChipsStartAtTheAccountsCreation() = runTest {
        created = mapOf(writer to "2023-05-06T10:00:00", "recap-old" to "2018-01-01T00:00:00")
        val app = app()
        assertEquals(listOf(2026, 2025, 2024, 2023), recap(app, writer).current.years)
        // a link to a year before the account existed opens the latest one instead
        val linked = recap(app, writer, 2021)
        assertEquals(2026, linked.current.year)
        assertEquals((2026 downTo 2020).toList(), recap(app, "recap-old").current.years)
        assertEquals((2026 downTo 2020).toList(), recap(app, "recap-unknown").current.years, "no readable creation date: every year")
    }

    @Test
    fun aCommunitysYearChipsStartAtItsCreation() = runTest {
        created = mapOf("hive-100001" to "2024-02-01T00:00:00")
        routes = { r -> if ("/community/" in r.url) HttpResult(404, """{"reason":"not_found"}""") else null }
        val app = app()
        val model = app.env.communityRecapModel("hive-100001").also { it.start() }
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(2026, 2025, 2024), model.current.years)
    }

    @Test
    fun aYearMovedByTheCreationDateNeverShowsTheEarlierYearsFigures() = runTest {
        created = mapOf("hive-125125" to "2024-02-01T00:00:00")
        val lookup = CompletableDeferred<Unit>().also { communityGate = it }
        routes = { r ->
            Regex("""/recap/(\d{4})/community/hive-125125$""").find(r.url)?.groupValues?.get(1)?.let { y ->
                HttpResult(200, """{"meta":${meta(y.toInt())},"recap":{"community":"hive-125125","year":$y,"posts":1200,"comments":5,"active_authors":310,"first_time_authors":41,"commenters":800,"busiest_month":11,"months":[1,1,1,1,1,1,1,1,1,1,1,1],"top_posts":[],"top_authors":[],"most_replies":[]}}""")
            }
        }
        val app = app()
        val model = app.env.communityRecapModel("hive-125125").also { it.start() }
        // a year from before the community, picked while its creation date is read, has its figures shown
        model.selectYear(2021)
        testScheduler.advanceTimeBy(1_000)
        testScheduler.runCurrent()
        assertEquals(2021, model.current.year)
        assertNotNull(model.current.view, app.recapCalls().map { it.url }.toString())
        // the creation date moves it to the latest year: 2021's figures go at once, not when 2026 answers
        val latest = CompletableDeferred<Unit>()
        app.authBackend.gate = { r -> if (r.url.endsWith("/2026/community/hive-125125")) latest.await() }
        lookup.complete(Unit)
        testScheduler.advanceTimeBy(1_000)
        testScheduler.runCurrent()
        assertEquals(2026, model.current.year)
        assertNull(model.current.view, "no 2021 figures under the 2026 chip")
        latest.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertNotNull(model.current.view)
    }

    @Test
    fun theDmcaListIsReadOnceAndLeavesListedPostsOutOfTopPosts() = runTest {
        val app = app()
        routes = { r -> if (r.url == "https://ecency.com/dmca/dmca-posts.json") HttpResult(200, """{"posts":["@recap-writer/a-walk"]}""") else null }
        assertTrue(recap(app, writer).current.recap!!.topPosts.isEmpty())
        recap(app, writer)
        assertEquals(1, app.authBackend.sent.count { it.url.endsWith("/dmca-posts.json") })
    }

    private companion object {
        const val DEC_14_END = 1_797_292_799_000L
        const val DEC_15 = 1_797_292_800_000L
        const val DEC_20 = 1_797_768_000_000L
        const val JAN_15_LATE = 1_800_054_000_000L
        const val JAN_16 = 1_800_057_600_000L
        const val OCT_6 = 1_791_244_800_000L
    }
}
