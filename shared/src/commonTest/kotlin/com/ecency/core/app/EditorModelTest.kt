package com.ecency.core.app

import com.ecency.core.api.AccountPostsSort
import com.ecency.core.api.FakeTransport
import com.ecency.core.api.repository.FeedSource
import com.ecency.core.api.Sent
import com.ecency.core.api.broadcast.ChainRefusal
import com.ecency.core.api.ecency.ImageUploadTransport
import com.ecency.core.api.rpc.HttpResult
import com.ecency.core.auth.AuthHttpRequest
import com.ecency.core.auth.HiveSignerMessages
import com.ecency.core.editor.BeneficiaryRoute
import com.ecency.core.editor.EditorFormats
import com.ecency.core.editor.EditorMeta
import com.ecency.core.editor.EditorTags
import com.ecency.core.editor.MediaInsert
import com.ecency.core.editor.MediaInsertStatus
import com.ecency.core.editor.PollDraft
import com.ecency.core.editor.RewardType
import com.ecency.core.editor.TextSelection
import com.ecency.core.hive.GoldenVectors
import com.ecency.core.l10n.L
import com.ecency.core.l10n.LocaleFormat
import com.ecency.core.secure.AuthType
import com.ecency.core.secure.KeyVault
import com.ecency.core.secure.VaultAccount
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The editor, drafts, uploads and snippets models against a scripted node, Ecency API and image host. */
class EditorModelTest {
    private val user = TestApp.USER
    private val other = "spike-other"

    /** A scripted world: posts on chain, drafts on the server, and switches for failures. */
    private inner class World(scope: TestScope, val storage: InMemoryDraftStorage = InMemoryDraftStorage()) {
        val posts = mutableMapOf<String, String>()
        val drafts = mutableListOf<JsonObject>()
        val schedules = mutableListOf<JsonObject>()
        val api = mutableListOf<Pair<String, JsonObject>>()
        var broadcastAnswer: suspend (Sent) -> HttpResult = { FakeTransport.result(it, "{}") }

        /** What `bridge.get_discussion` answers. */
        var threadAnswer: (() -> String)? = null

        /** While true no post and no discussion can be read. */
        var readsDown = false

        /** Overrides every `database_api.find_comments` answer (null: the post from [posts], else no post). */
        var contentAnswer: (suspend (Sent) -> HttpResult)? = null
        var supportPercent = 0
        var apiDown = false

        /** When set, the schedules list fails (a 503) while the rest answers. */
        var schedulesDown = false

        /** When set, the drafts list has a second page (offset 20) holding these. */
        var olderDrafts: List<JsonObject>? = null

        /** When set, every drafts and schedules page is the first one again, with a next page always offered. */
        var repeatingPages = false

        /** When set, `drafts-update` answers this status whatever the id (a server failure, not a gone draft). */
        var draftUpdateStatus: Int? = null

        /** When set, `drafts-add` answers this status (a failed replacement). */
        var draftAddStatus: Int? = null

        /** When set, the whole body of the unpaged `drafts` list (a malformed answer). */
        var draftsListBody: String? = null

        /** When set, the unpaged `drafts` list fails (a 503) while the rest answers. */
        var draftsListDown = false

        /** When set, `drafts-update` stores what it was sent, with this as the server's `modified` time. */
        var updateModified: String? = null

        /** While set, the community read (`bridge.get_community`) waits for it. */
        var communityGate: CompletableDeferred<Unit>? = null
        var postingAuths = """[["ecency.app",1]]"""
        var accountsDown = false

        /** `bridge.get_account_posts` answers by account (hivemind's blog and posts lists); none: an empty list. */
        val accountPosts = mutableMapOf<String, List<String>>()

        /** Per account and sort ("blog", "posts"), over [accountPosts]: hivemind can answer one list before another. */
        val accountPostsBySort = mutableMapOf<Pair<String, String>, List<String>>()

        /** Holds every bridge.get_account_posts page after the first until completed. */
        var pageGate: CompletableDeferred<Unit>? = null

        /** Keys ("author/permlink") the chain has but hivemind has not indexed yet. */
        val hivemindLags = mutableSetOf<String>()

        /** From the second get_accounts answer on, the posting authority lists this extra account. */
        var secondReadAdds: String? = null

        /** The posting account auths by read number (0 based), for reads that differ in more than names. */
        var postingAuthsByRead: ((Int) -> String)? = null
        var accountReads = 0

        /** What the first server makes of the account row, each time it is asked; the others give it as it is. */
        var firstServerSays: (String) -> String = { it }

        /** The node accepted [req]: what the chain holds follows the first operation, json_metadata as sent. */
        fun land(req: Sent) {
            val op = req.params.jsonArray.single().jsonObject["operations"]!!.jsonArray[0].jsonArray[1].jsonObject
            val link = op["permlink"]!!.jsonPrimitive.content
            posts["$user/$link"] = JsonObject(
                op + mapOf(
                    "category" to op.getValue("parent_permlink"), "created" to kotlinx.serialization.json.JsonPrimitive("2026-10-06T12:00:00"),
                    "updated" to kotlinx.serialization.json.JsonPrimitive("2026-10-06T12:00:00"), "depth" to kotlinx.serialization.json.JsonPrimitive(if (op["parent_author"]!!.jsonPrimitive.content.isEmpty()) 0 else 1),
                ),
            ).toString()
        }
        var stripped = false

        /** While true the lists answer 20 rows from the offset asked for, as the server pages them. */
        var paged = false
        val images = mutableListOf<JsonObject>()
        val snippets = mutableListOf<JsonObject>()

        /** While set, the read of a post (`bridge.get_post`) waits for it. */
        var postGate: CompletableDeferred<Unit>? = null

        /** Holds the editor's RC read (the last part of its load) until completed. */
        var rcGate: CompletableDeferred<Unit>? = null

        val app = TestApp(scope) { req ->
            when (req.method) {
                "rc_api.find_rc_accounts" -> {
                    rcGate?.await()
                    if (rcGate != null) FakeTransport.result(req, """{"rc_accounts":[]}""") else TestApp.chain(req) ?: HttpResult(500, "")
                }
                "rc_api.get_rc_stats" -> if (rcGate != null) FakeTransport.result(req, """{"rc_stats":{}}""") else HttpResult(500, "")
                "condenser_api.broadcast_transaction" -> broadcastAnswer(req)
                "bridge.get_discussion" -> if (readsDown) HttpResult(503, "") else FakeTransport.result(req, threadAnswer?.invoke() ?: "null")
                "bridge.get_post" -> if (readsDown) HttpResult(503, "") else {
                    postGate?.await()
                    val p = req.params.jsonObject
                    val k = "${p["author"]!!.jsonPrimitive.content}/${p["permlink"]!!.jsonPrimitive.content}"
                    posts[k]?.takeIf { k !in hivemindLags }?.let { FakeTransport.result(req, it) } ?: FakeTransport.result(req, "null")
                }
                "database_api.find_comments" -> {
                    val (a, l) = TestApp.commentAsked(req)
                    contentAnswer?.invoke(req) ?: TestApp.comments(req, posts["$a/$l"])
                }
                "condenser_api.get_accounts" -> if (accountsDown) HttpResult(500, "") else if (stripped) FakeTransport.result(
                    req, """[{"name":"$user","posting":{"weight_threshold":1,"account_auths":[],"key_auths":[["${GoldenVectors.PUBLIC_KEY}",1]]},"memo_key":"${GoldenVectors.PUBLIC_KEY}","json_metadata":""}]""",
                ) else FakeTransport.result(
                    req,
                    """[{"name":"$user","posting":{"weight_threshold":1,"account_auths":${postingAuthsByRead?.let { it(accountReads++) } ?: (if (accountReads++ > 0 && secondReadAdds != null) """[["$secondReadAdds",1]]""" else postingAuths)},"key_auths":[["${GoldenVectors.PUBLIC_KEY}",1]]},"active":{"weight_threshold":1,"account_auths":[],"key_auths":[["${GoldenVectors.PUBLIC_KEY}",1]]},"owner":{"weight_threshold":1,"account_auths":[],"key_auths":[["${GoldenVectors.PUBLIC_KEY}",1]]},"memo_key":"${GoldenVectors.PUBLIC_KEY}","json_metadata":"{\"legacy\":true}"}]""".let { if (req.node == com.ecency.core.api.NODES[0]) firstServerSays(it) else it },
                )
                "bridge.get_account_posts" -> {
                    val p = req.params.jsonObject
                    // one page: a cursor asks past the end
                    val account = p["account"]!!.jsonPrimitive.content
                    if (p["start_permlink"] != null) pageGate?.await()
                    val rows = if (p["start_permlink"] != null) emptyList()
                    else accountPostsBySort[account to p["sort"]!!.jsonPrimitive.content] ?: accountPosts[account].orEmpty()
                    FakeTransport.result(req, rows.joinToString(",", "[", "]"))
                }
                "condenser_api.lookup_accounts" -> FakeTransport.result(req, """["bob","bobby","carol"]""")
                "bridge.get_community" -> communityGate?.await().let { _ -> FakeTransport.result(req, """{"name":"hive-125125","title":"Ecency","type_id":1,"context":{"role":"guest","subscribed":true}}""") }
                else -> TestApp.chain(req) ?: HttpResult(500, "")
            }
        }

        init {
            app.env.draftStorage = storage
            app.env.imageHost = "https://images.example"
            app.env.randomString = { "rnd1" }
            app.authBackend.privateApi = { r -> answer(r) }
            listOf(user, other).forEach { name ->
                KeyVault(app.store).save(VaultAccount(name, AuthType.POSTING_KEY, postingKey = GoldenVectors.WIF, accessToken = "token-$name"))
            }
            KeyVault(app.store).setCurrentUsername(user)
            app.env.session.start()
            // the lock's settings read (no PIN): nothing private is sent while they are unread
            app.env.appLock.start()
        }

        private fun answer(r: AuthHttpRequest): HttpResult {
            if (apiDown) return HttpResult(503, "{}")
            val path = r.url.substringAfter("/private-api/")
            val body = Json.parseToJsonElement(r.body ?: "{}").jsonObject
            api += path to body
            fun wrapped(items: List<JsonObject>) = HttpResult(200, """{"data":${JsonArray(items)},"pagination":{"total":${items.size},"limit":20,"offset":0,"has_next":false}}""")
            fun row(rows: MutableList<JsonObject>) = rows.removeAll { it["_id"]!!.jsonPrimitive.content == body["id"]!!.jsonPrimitive.content }
            return when {
                paged && "offset=" in path -> {
                    val rows = if (path.startsWith("drafts?")) drafts else if (path.startsWith("schedules?")) schedules else if (path.startsWith("fragments?")) snippets else images
                    val offset = path.substringAfter("offset=").substringBefore("&").toInt()
                    val page = rows.drop(offset).take(20)
                    HttpResult(200, """{"data":${JsonArray(page)},"pagination":{"total":${rows.size},"limit":20,"offset":$offset,"has_next":${offset + 20 < rows.size}}}""")
                }
                paged && path == "images-delete" -> HttpResult(200, "{}").also { row(images) }
                paged && path == "fragments-delete" -> HttpResult(200, "{}").also { row(snippets) }
                path.startsWith("drafts?") && repeatingPages ->
                    HttpResult(200, """{"data":${JsonArray(drafts)},"pagination":{"total":99,"limit":20,"offset":0,"has_next":true}}""")
                path.startsWith("schedules?") && repeatingPages ->
                    HttpResult(200, """{"data":${JsonArray(schedules)},"pagination":{"total":99,"limit":20,"offset":0,"has_next":true}}""")
                path.startsWith("drafts?") && olderDrafts != null -> if ("offset=0" in path) {
                    HttpResult(200, """{"data":${JsonArray(drafts)},"pagination":{"total":40,"limit":20,"offset":0,"has_next":true}}""")
                } else {
                    HttpResult(200, """{"data":${JsonArray(olderDrafts!!)},"pagination":{"total":40,"limit":20,"offset":20,"has_next":false}}""")
                }
                path.startsWith("drafts?") -> wrapped(drafts)
                path == "drafts" -> if (draftsListDown) HttpResult(503, "{}") else HttpResult(200, draftsListBody ?: JsonArray(drafts).toString())
                path == "drafts-add" && draftAddStatus != null -> HttpResult(draftAddStatus!!, "{}")
                path == "drafts-add" -> {
                    val d = Json.parseToJsonElement("""{"_id":"d${drafts.size + 1}","modified":"2026-10-06T11:00:00.000Z","created":"2026-10-06T11:00:00.000Z"}""").jsonObject
                    val full = JsonObject(d + body.filterKeys { it != "code" })
                    drafts += full
                    HttpResult(200, """{"drafts":[$full]}""")
                }
                // the private API passes the store's 404 through for a draft id it no longer has
                path == "drafts-update" && draftUpdateStatus != null -> HttpResult(draftUpdateStatus!!, "{}")
                path == "drafts-update" -> {
                    val i = drafts.indexOfFirst { it["_id"]!!.jsonPrimitive.content == body["id"]!!.jsonPrimitive.content }
                    if (i < 0) {
                        HttpResult(404, "Not found")
                    } else {
                        updateModified?.let { at ->
                            drafts[i] = JsonObject(drafts[i] + body.filterKeys { it in setOf("title", "body", "tags") } + ("modified" to kotlinx.serialization.json.JsonPrimitive(at)))
                        }
                        HttpResult(200, "{}")
                    }
                }
                path == "drafts-delete" -> {
                    drafts.removeAll { it["_id"]!!.jsonPrimitive.content == body["id"]!!.jsonPrimitive.content }
                    HttpResult(200, "{}")
                }
                path.startsWith("schedules?") && schedulesDown -> HttpResult(503, "{}")
                path.startsWith("schedules?") -> wrapped(schedules)
                path == "schedules-add" -> HttpResult(200, "{}")
                path == "schedules-delete" || path == "schedules-move" -> {
                    schedules.removeAll { it["_id"]!!.jsonPrimitive.content == body["id"]!!.jsonPrimitive.content }
                    HttpResult(200, "{}")
                }
                path == "support-settings" -> HttpResult(200, """{"beneficiary_percent":$supportPercent,"curation_percent":0}""")
                path.startsWith("images?") -> wrapped(emptyList())
                path.startsWith("fragments?") -> wrapped(emptyList())
                else -> HttpResult(200, "{}")
            }
        }

        /** The points reports (`usr-activity`): type and transaction id. */
        fun activities() = api.filter { it.first == "usr-activity" }.map { it.second["ty"]!!.jsonPrimitive.content.toInt() to it.second["tx"]?.jsonPrimitive?.content }

        fun ops() = app.broadcasts().map { it.params.jsonArray.single().jsonObject["operations"]!!.jsonArray }

        fun toasts() = generateSequence { app.env.ui.current.toast?.also { app.env.ui.dismiss(it.id) }?.text }.toList()

        /** A started new post editor with a title, a body and two tags. */
        fun newPost(scope: TestScope, args: EditorArgs = EditorArgs(EditorKind.NEW_POST)): EditorModel {
            val m = app.env.editorModel(args)
            m.start()
            scope.testScheduler.advanceUntilIdle()
            return m
        }

        fun fill(m: EditorModel, scope: TestScope, title: String = "My first post", body: String = "Hello world") {
            m.setTitle(title)
            m.setBody(body, TextSelection(body.length))
            m.setTagInput("ecency test ")
            scope.testScheduler.advanceUntilIdle()
        }
    }

    private fun entry(author: String, permlink: String, title: String, body: String, extra: String = "") =
        """{"author":"$author","permlink":"$permlink","category":"ecency","parent_permlink":"ecency","title":${Json.encodeToString(title)},"body":${Json.encodeToString(body)},"json_metadata":{"tags":["ecency","old"],"app":"peakd/1","format":"markdown"},"created":"2026-10-01T00:00:00","updated":"2026-10-01T00:00:00","depth":0$extra}"""

    /** The just-published post as the chain holds it: [body], and the json_metadata the publish sent, [change]d. */
    private fun chainCopy(w: World, body: String, change: (JsonObject) -> JsonObject = { it }): String {
        val sent = Json.parseToJsonElement(field(w.ops().first(), 0, "json_metadata")).jsonObject
        return entry(user, "my-first-post", "My first post", body)
            .replace("\"json_metadata\":{\"tags\":[\"ecency\",\"old\"],\"app\":\"peakd/1\",\"format\":\"markdown\"}", "\"json_metadata\":${Json.encodeToString(change(sent).toString())}")
    }

    private val longText = "The quick brown fox jumps over the lazy dog. ".repeat(20).trim()

    private fun opNames(ops: JsonArray) = ops.map { it.jsonArray[0].jsonPrimitive.content }

    private fun field(ops: JsonArray, index: Int, name: String) = ops[index].jsonArray[1].jsonObject[name]!!.jsonPrimitive.content

    // ---- new post ----

    /** What was recorded or paid for in a post and not used by the time it went out is offered in the next new post. */
    @Test
    fun aRequestThatIsLeftWhenItsPostGoesOutWaitsInTheNextNewPost() = runTest {
        val w = World(this)
        val m = w.newPost(this)
        w.fill(m, this)
        m.saveDraft()
        testScheduler.advanceUntilIdle()
        val what = kotlinx.serialization.json.buildJsonObject { put("clip", kotlinx.serialization.json.JsonPrimitive("one.m4a")) }
        val left = w.app.env.paidIntents.hold(user, DictationModel.KIND, m.paidScope, what, "closed")
        m.submit()
        testScheduler.advanceUntilIdle()
        assertEquals(1, w.ops().size)
        val next = w.newPost(this)
        assertEquals(left.key, w.app.env.paidIntents.load(user, DictationModel.KIND, next.paidScope)?.key)
        assertEquals(1, w.storage.values.count { it.value.contains(left.key) }, "in one place only")
    }

    /** The system ended the app over a post that was saved: the editor comes back on that post. */
    @Test
    fun aSavedPostOpensAgainOnItsDraft() = runTest {
        val w = World(this)
        val m = w.newPost(this)
        assertEquals(m.args, m.reopenArgs)
        w.fill(m, this)
        m.saveDraft()
        testScheduler.advanceUntilIdle()
        val id = m.current.draftId!!
        assertEquals(EditorArgs(EditorKind.NEW_POST, draftId = id), m.reopenArgs)
        m.setBody("Typed after the save.", TextSelection(21))
        testScheduler.advanceUntilIdle()
        val again = w.app.env.editorModel(m.reopenArgs)
        again.start()
        testScheduler.advanceUntilIdle()
        assertEquals("Typed after the save.", again.current.body)
        assertEquals(m.current.title, again.current.title)
        assertEquals(again.args, again.reopenArgs)
        // emptied, it is another new post, which has no draft
        m.clear()
        assertEquals(m.args, m.reopenArgs)
    }

    @Test
    fun aStagedPostStartsCleanAndNeverTouchesTheUnfinishedNewPost() = runTest {
        val w = World(this)
        w.app.env.localDrafts.save(user, LocalDrafts.NEW_POST, LocalDraft(title = "Half written", body = "my own words", tags = listOf("mine"), updated = 1))
        // the year recap's post (web: a hand-off of its own, never the composer's draft)
        w.app.env.stagePostPrefill(user, "My 2026 on Hive", "the recap body", listOf("recap", "hive"))
        val m = w.newPost(this)
        assertEquals("My 2026 on Hive", m.current.title)
        assertEquals("the recap body", m.current.body, "the unfinished post's words stay out of it")
        assertEquals(listOf("recap", "hive"), m.current.tags)
        m.setBody("the recap body, edited", TextSelection(22))
        testScheduler.advanceUntilIdle()
        val kept = w.app.env.localDrafts.load(user, LocalDrafts.NEW_POST)
        assertEquals("my own words", kept?.body, "typing in the recap post never writes over it")
        m.submit()
        testScheduler.advanceUntilIdle()
        assertEquals(1, w.ops().size, "the recap post went out")
        assertEquals("my own words", w.app.env.localDrafts.load(user, LocalDrafts.NEW_POST)?.body, "and the unfinished post is still there")
        // the next plain new post opens it again
        val plain = w.newPost(this)
        assertEquals("Half written", plain.current.title)
        // and a paid request (an AI tool, dictation) of one is never restored in the other
        assertEquals(LocalDrafts.STAGED, m.paidScope)
        assertEquals(LocalDrafts.NEW_POST, plain.paidScope)
    }

    /** A saved draft on the server, as the drafts screen opens it. */
    private fun savedDraft(id: String, title: String, body: String = "body of $title", tags: String = "ecency", meta: String = "{}") =
        Json.parseToJsonElement("""{"_id":"$id","title":"$title","body":"$body","tags":"$tags","created":"2026-10-06T10:00:00.000Z","modified":"2026-10-06T11:00:00.000Z","meta":$meta}""").jsonObject

    private fun template(id: String, body: String = "template text", tags: String = "weekly", meta: String = "") =
        savedDraft(id, "Template $id", body, tags, """{"postTemplate":true,"templateName":"Weekly"$meta}""")

    @Test
    fun aSavedDraftThatGoesOutLeavesTheUnfinishedNewPostOnTheDevice() = runTest {
        for (scheduled in listOf(false, true)) {
            val w = World(this)
            w.app.env.localDrafts.save(user, LocalDrafts.NEW_POST, LocalDraft(title = "Half written", body = "my own words", updated = 1))
            w.drafts += savedDraft("d9", "Saved draft")
            val m = w.newPost(this, EditorArgs(EditorKind.NEW_POST, draftId = "d9"))
            if (scheduled) m.setSchedule("2026-11-01T10:00:00+00:00")
            m.submit()
            testScheduler.advanceUntilIdle()
            assertEquals(if (scheduled) EditorDone.Scheduled else EditorDone.Published(user, "saved-draft", "d9"), m.current.done, w.toasts().toString())
            assertEquals("my own words", w.app.env.localDrafts.load(user, LocalDrafts.NEW_POST)?.body, "scheduled: $scheduled")
            assertNull(w.app.env.localDrafts.load(user, LocalDrafts.draft("d9")), "the draft's own copy goes")
        }
    }

    @Test
    fun aPostWrittenFromATemplateComesBackAsItWasLeft() = runTest {
        val w = World(this)
        w.drafts += template("t1", meta = ""","ai_tools":{"writing_edit":true}""")
        w.app.env.localDrafts.save(user, LocalDrafts.NEW_POST, LocalDraft(title = "Half written", body = "my own words", updated = 1))
        val args = EditorArgs(EditorKind.NEW_POST, templateId = "t1")
        val m = w.newPost(this, args)
        assertEquals("template text", m.current.body)
        assertEquals("my own words", w.app.env.localDrafts.load(user, LocalDrafts.NEW_POST)?.body, "a template opened never writes over the unfinished post")
        m.setBody("template text and a week of news", TextSelection(32))
        testScheduler.advanceUntilIdle()
        m.close()
        testScheduler.advanceUntilIdle()
        // the screen is built again from the same address (the app lock, or a new process)
        w.app.env.ui.clear()
        val again = w.newPost(this, args)
        assertEquals("template text and a week of news", again.current.body, "never the template over what was written")
        assertNull(w.app.env.ui.current.toast, "the template is not applied a second time")
        assertEquals("my own words", w.app.env.localDrafts.load(user, LocalDrafts.NEW_POST)?.body, "typing never writes over it either")
        // what the template said about AI tools goes out with the post
        again.submit()
        testScheduler.advanceUntilIdle()
        assertEquals("""{"writing_edit":true}""", Json.parseToJsonElement(field(w.ops().single(), 0, "json_metadata")).jsonObject["ai_tools"].toString())
        assertEquals("my own words", w.app.env.localDrafts.load(user, LocalDrafts.NEW_POST)?.body, "nor does publishing it")
        // it went out: the template starts the next post
        assertEquals("template text", w.newPost(this, args).current.body)
    }

    @Test
    fun aTemplateThatCannotBeReadNeverWritesOverTheUnfinishedNewPost() = runTest {
        val w = World(this)
        w.app.env.localDrafts.save(user, LocalDrafts.NEW_POST, LocalDraft(title = "Half written", body = "my own words", updated = 1))
        w.draftsListDown = true
        val args = EditorArgs(EditorKind.NEW_POST, templateId = "t1")
        val m = w.newPost(this, args)
        assertEquals("", m.current.body)
        m.setBody("typed instead", TextSelection(13))
        testScheduler.advanceUntilIdle()
        assertEquals("my own words", w.app.env.localDrafts.load(user, LocalDrafts.NEW_POST)?.body)
        // the template can be read again: what was typed still comes first
        w.draftsListDown = false
        w.drafts += template("t1")
        assertEquals("typed instead", w.newPost(this, args).current.body)
    }

    @Test
    fun aPostFromATemplateThatCouldNotBeSavedShowsAmongTheDraftsAndOpensAgain() = runTest {
        val w = World(this)
        w.drafts += template("t1")
        w.drafts += template("t2")
        // a template only looked at is no unfinished post
        w.newPost(this, EditorArgs(EditorKind.NEW_POST, templateId = "t2")).close()
        val args = EditorArgs(EditorKind.NEW_POST, templateId = "t1")
        val m = w.newPost(this, args)
        w.app.now += 1000
        m.setBody("template text and a week of news", TextSelection(32))
        testScheduler.advanceUntilIdle()
        // left without a connection: the save fails, the text stays on the device
        w.apiDown = true
        m.leave()
        m.close()
        testScheduler.advanceUntilIdle()
        w.app.env.localDrafts.save(user, LocalDrafts.NEW_POST, LocalDraft(title = "Half written", body = "my own words", updated = 1))
        // still without one: neither the templates nor the drafts can be read
        val list = w.app.env.draftsModel(0)
        list.start()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("template text and a week of news", "my own words"), list.current.unsynced.map { it.draft.body }, "newest first")
        assertEquals(listOf(args, EditorArgs(EditorKind.NEW_POST)), list.current.unsynced.map { it.args }, "each opens its own editor")
        assertFalse(list.current.showsEmpty)
        // opened from there and saved: it is a saved draft now
        w.apiDown = false
        val again = w.newPost(this, list.current.unsynced.first().args)
        assertEquals("template text and a week of news", again.current.body)
        again.leave()
        testScheduler.advanceUntilIdle()
        list.refreshLocalDraft()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("my own words"), list.current.unsynced.map { it.draft.body })
        assertEquals("template text and a week of news", w.api.last { it.first == "drafts-add" }.second["body"]!!.jsonPrimitive.content)
        list.close()
    }

    @Test
    fun aNewPostGoesOutAsCommentAndCommentOptionsAndClearsTheLocalDraft() = runTest {
        val w = World(this)
        val m = w.newPost(this)
        w.fill(m, this)
        assertTrue(w.storage.values.containsKey(LocalDrafts.key(user, LocalDrafts.NEW_POST)), "typed text is on the device 300 ms later")
        assertEquals(listOf("ecency", "test"), m.current.tags)
        assertTrue(m.current.canSubmit)
        m.setReward(RewardType.POWER_UP)
        m.submit()
        testScheduler.advanceUntilIdle()
        val ops = w.ops().single()
        assertEquals(listOf("comment", "comment_options"), opNames(ops))
        assertEquals("my-first-post", field(ops, 0, "permlink"))
        assertEquals("ecency", field(ops, 0, "parent_permlink"))
        assertEquals("", field(ops, 0, "parent_author"))
        assertEquals("0", field(ops, 1, "percent_hbd"))
        val meta = Json.parseToJsonElement(field(ops, 0, "json_metadata")).jsonObject
        assertEquals(listOf("links", "type", "tags", "app", "format"), meta.keys.toList())
        assertEquals(EditorDone.Published(user, "my-first-post", null), m.current.done)
        assertEquals(listOf(100), w.activities().map { it.first }, "a new post reports a post (SDK useComment)")
        assertEquals(40, w.activities().single().second?.length)
        assertFalse(w.storage.values.containsKey(LocalDrafts.key(user, LocalDrafts.NEW_POST)), "published: no ghost draft")
        assertEquals(listOf("Success! Content submitted!"), w.toasts())
        // a late autosave or leaving must not bring the post back as a draft, locally or on the server
        m.setBody("Hello world!", TextSelection(0))
        m.leave()
        testScheduler.advanceUntilIdle()
        assertTrue(w.storage.values.isEmpty())
        assertTrue(w.api.none { it.first == "drafts-add" })
    }

    /**
     * Live test: after a publish the author's profile opened on older posts only, and two pulls later still did
     * (hivemind lags the chain). The post just published leads the author's own blog and posts lists until hivemind
     * lists it, never twice, never on another account's lists, and not after it was deleted.
     */
    @Test
    fun aNewPostLeadsTheAuthorsOwnListsUntilHivemindHasIt() = runTest {
        val w = World(this)
        val older = entry(user, "older-post", "Older", "older body")
        w.accountPosts[user] = listOf(older)
        w.accountPosts[other] = listOf(entry(other, "theirs", "Theirs", "their body"))
        // the own profile's blog, already open (a profile kept on the stack)
        val open = w.app.env.feedModel(FeedSource.Account(user, AccountPostsSort.BLOG))
        open.start()
        testScheduler.advanceUntilIdle()
        val m = w.newPost(this)
        w.fill(m, this)
        m.submit()
        testScheduler.advanceUntilIdle()
        assertEquals(EditorDone.Published(user, "my-first-post", null), m.current.done)
        assertEquals(listOf("my-first-post", "older-post"), open.current.items.map { it.key.permlink }, "an open list shows it at once")
        open.close()

        val blog = w.app.env.feedModel(FeedSource.Account(user, AccountPostsSort.BLOG))
        val posts = w.app.env.feedModel(FeedSource.Account(user, AccountPostsSort.POSTS))
        val comments = w.app.env.feedModel(FeedSource.Account(user, AccountPostsSort.COMMENTS))
        val theirs = w.app.env.feedModel(FeedSource.Account(other, AccountPostsSort.BLOG))
        listOf(blog, posts, comments, theirs).forEach { it.start() }
        testScheduler.advanceUntilIdle()
        fun keys(f: FeedModel) = f.current.items.map { it.key.permlink }
        assertEquals(listOf("my-first-post", "older-post"), keys(blog), "the new post on top while hivemind lags")
        assertEquals("My first post", blog.current.items.first().title)
        assertEquals(listOf("my-first-post", "older-post"), keys(posts))
        assertEquals(listOf("older-post"), keys(comments), "a post is not a comment")
        assertEquals(listOf("theirs"), keys(theirs), "only the publishing account's lists")
        blog.refresh()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("my-first-post", "older-post"), keys(blog), "a pull while hivemind still lags keeps it")

        // hivemind has it now: its copy, once
        w.accountPosts[user] = listOf(entry(user, "my-first-post", "My first post", "Hello world"), older)
        blog.refresh()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("my-first-post", "older-post"), keys(blog), "never twice")
        // a node behind the others answers without it again: the copy still stands in, for its time at most
        w.accountPosts[user] = listOf(older)
        blog.refresh()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("my-first-post", "older-post"), keys(blog), "a lagging answer never hides it (its time: DiscussionTest)")
        listOf(blog, posts, comments, theirs).forEach { it.close() }
    }

    @Test
    fun anEditOfTheLocalCopyRefusesTagsChangedElsewhere() = runTest {
        // review: only title and body were compared, so tags changed on another client were written over
        val w = World(this)
        w.hivemindLags += "$user/my-first-post"
        val m = w.newPost(this)
        w.fill(m, this)
        m.submit()
        testScheduler.advanceUntilIdle()
        val edit = w.newPost(this, EditorArgs(EditorKind.EDIT_POST, user, "my-first-post"))
        // same title and body, other tags (the fixture's "ecency", "old" against the published "ecency", "test")
        w.posts["$user/my-first-post"] = entry(user, "my-first-post", "My first post", "Hello world")
        edit.setBody("Hello world, fixed", TextSelection(0))
        w.app.env.ui.clear()
        edit.submit()
        testScheduler.advanceUntilIdle()
        assertEquals(L.native.editor.thisPostWasChanged, w.app.env.ui.current.toast?.text)
    }

    @Test
    fun anEditOfTheLocalCopyRefusesOtherMetadataChangedElsewhere() = runTest {
        // review: title, body and tags alike, but another client changed the description: never written over
        val w = World(this)
        w.hivemindLags += "$user/my-first-post"
        val m = w.newPost(this)
        w.fill(m, this)
        m.submit()
        testScheduler.advanceUntilIdle()
        val edit = w.newPost(this, EditorArgs(EditorKind.EDIT_POST, user, "my-first-post"))
        w.posts["$user/my-first-post"] = chainCopy(w, "Hello world") { JsonObject(it + ("description" to kotlinx.serialization.json.JsonPrimitive("Changed elsewhere"))) }
        edit.setBody("Hello world, fixed", TextSelection(0))
        w.app.env.ui.clear()
        edit.submit()
        testScheduler.advanceUntilIdle()
        assertEquals(L.native.editor.thisPostWasChanged, w.app.env.ui.current.toast?.text)
    }

    @Test
    fun anEditOfTheLocalCopyIsNotRefusedForDuplicateTagsTheChainKept() = runTest {
        // review: a post published with a repeated tag (from a draft); the local copy's tags drop the repeat, the
        // chain keeps it: the same post, not a change made elsewhere
        val w = World(this)
        w.hivemindLags += "$user/my-first-post"
        val m = w.newPost(this)
        w.fill(m, this)
        m.submit()
        testScheduler.advanceUntilIdle()
        val edit = w.newPost(this, EditorArgs(EditorKind.EDIT_POST, user, "my-first-post"))
        val sent = Json.parseToJsonElement(field(w.ops().first(), 0, "json_metadata")).jsonObject
        val tags = sent["tags"]!!.jsonArray
        w.posts["$user/my-first-post"] = chainCopy(w, "Hello world")
        // the local copy as it would be from a publish whose tags repeated one: same metadata, tags read without the repeat
        val repeated = JsonObject(sent + ("tags" to JsonArray(tags + tags.first())))
        w.app.env.api.posts.updateLocalPost(w.app.env.api.posts.getPost(user, "my-first-post", user, refresh = true)!!.let {
            it.copy(metadata = com.ecency.core.api.model.PostMetadata.parse(repeated))
        })
        w.posts["$user/my-first-post"] = chainCopy(w, "Hello world") { repeated }
        val reopened = w.newPost(this, EditorArgs(EditorKind.EDIT_POST, user, "my-first-post"))
        reopened.setBody("Hello world, fixed", TextSelection(0))
        w.app.env.ui.clear()
        reopened.submit()
        testScheduler.advanceUntilIdle()
        assertNull(w.app.env.ui.current.toast?.takeIf { it.text == L.native.editor.thisPostWasChanged }, "the same post")
        edit.close()
    }

    @Test
    fun oneListThatHasTheNewPostNeverHidesItFromAnotherStillBehind() = runTest {
        // review: the first list whose answer held the post forgot the shared copy for every other list
        val w = World(this)
        w.accountPosts[user] = listOf(entry(user, "older-post", "Older", "older body"))
        val m = w.newPost(this)
        w.fill(m, this)
        m.submit()
        testScheduler.advanceUntilIdle()
        val posts = w.app.env.feedModel(FeedSource.Account(user, AccountPostsSort.POSTS))
        posts.start()
        testScheduler.advanceUntilIdle()
        // the blog's answer has it already, the posts list's answer is still behind
        w.accountPostsBySort[user to "blog"] = listOf(entry(user, "my-first-post", "My first post", "Hello world"), entry(user, "older-post", "Older", "older body"))
        val blog = w.app.env.feedModel(FeedSource.Account(user, AccountPostsSort.BLOG))
        blog.start()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("my-first-post", "older-post"), blog.current.items.map { it.key.permlink })
        posts.refresh()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("my-first-post", "older-post"), posts.current.items.map { it.key.permlink }, "still behind: the local copy")
        listOf(blog, posts).forEach { it.close() }
    }

    @Test
    fun aPostPublishedWhileAPageLoadsShowsWhenThePageIsIn() = runTest {
        // review: a publish while a page loads must still show the post (the publish's own update supersedes the page)
        val w = World(this)
        w.accountPosts[user] = (1..20).map { entry(user, "older-$it", "Older $it", "older body") }
        val blog = w.app.env.feedModel(FeedSource.Account(user, AccountPostsSort.BLOG))
        blog.start()
        testScheduler.advanceUntilIdle()
        w.pageGate = CompletableDeferred()
        blog.loadMore()
        testScheduler.runCurrent()
        assertTrue(blog.current.isLoadingMore, "the next page is being read")
        val m = w.newPost(this)
        w.fill(m, this)
        m.submit()
        testScheduler.advanceUntilIdle()
        assertNotNull(m.current.done, "published while the page was being read")
        w.pageGate!!.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertEquals("my-first-post", blog.current.items.first().key.permlink)
        blog.close()
    }

    @Test
    fun anEditOfANewPostHivemindHasNotListedShowsTheEdit() = runTest {
        val w = World(this)
        w.accountPosts[user] = listOf(entry(user, "older-post", "Older", "older body"))
        val m = w.newPost(this)
        w.fill(m, this)
        m.submit()
        testScheduler.advanceUntilIdle()
        // hivemind has not indexed it: the editor opens the local copy
        val edit = w.newPost(this, EditorArgs(EditorKind.EDIT_POST, user, "my-first-post"))
        assertEquals("Hello world", edit.current.body)
        edit.setTitle("My first post, fixed")
        edit.setBody("Hello world, fixed", TextSelection(0))
        edit.submit()
        testScheduler.advanceUntilIdle()
        assertEquals(EditorDone.Edited(com.ecency.core.api.model.PostKey(user, "my-first-post")), edit.current.done)
        val blog = w.app.env.feedModel(FeedSource.Account(user, AccountPostsSort.BLOG))
        blog.start()
        testScheduler.advanceUntilIdle()
        val top = blog.current.items.first()
        assertEquals("my-first-post", top.key.permlink)
        assertEquals("My first post, fixed", top.title, "not the text that was published first")
        blog.close()
    }

    @Test
    fun anEditOpenedFromTheLocalCopyIsNotRefusedWhenHivemindCatchesUp() = runTest {
        // review: the local copy carries the device's clock as `updated`, hivemind the block time; the same post
        // indexed while the editor is open is no change made elsewhere
        val w = World(this)
        w.hivemindLags += "$user/my-first-post"
        val m = w.newPost(this)
        w.fill(m, this)
        m.submit()
        testScheduler.advanceUntilIdle()
        val edit = w.newPost(this, EditorArgs(EditorKind.EDIT_POST, user, "my-first-post"))
        assertEquals("Hello world", edit.current.body, "opened from the local copy")
        // hivemind indexes the same post, with the block's time
        w.posts["$user/my-first-post"] = chainCopy(w, "Hello world")
        w.hivemindLags -= "$user/my-first-post"
        edit.setBody("Hello world, fixed", TextSelection(0))
        w.app.env.ui.clear()
        edit.submit()
        testScheduler.advanceUntilIdle()
        assertNull(w.app.env.ui.current.toast, "not refused as changed elsewhere")
        assertEquals(EditorDone.Edited(com.ecency.core.api.model.PostKey(user, "my-first-post")), edit.current.done)
    }

    @Test
    fun anEditStillRefusesAPostChangedElsewhere() = runTest {
        val w = World(this)
        w.hivemindLags += "$user/my-first-post"
        val m = w.newPost(this)
        w.fill(m, this)
        m.submit()
        testScheduler.advanceUntilIdle()
        val edit = w.newPost(this, EditorArgs(EditorKind.EDIT_POST, user, "my-first-post"))
        // another client changed the body meanwhile
        w.posts["$user/my-first-post"] = entry(user, "my-first-post", "My first post", "Changed elsewhere")
        w.hivemindLags -= "$user/my-first-post"
        edit.setBody("Hello world, fixed", TextSelection(0))
        w.app.env.ui.clear()
        edit.submit()
        testScheduler.advanceUntilIdle()
        assertEquals(L.native.editor.thisPostWasChanged, w.app.env.ui.current.toast?.text)
        assertNull(edit.current.done)
    }

    @Test
    fun aDeletedNewPostDoesNotStayOnTheAuthorsLists() = runTest {
        val w = World(this)
        w.accountPosts[user] = listOf(entry(user, "older-post", "Older", "older body"))
        val m = w.newPost(this)
        w.fill(m, this)
        m.submit()
        testScheduler.advanceUntilIdle()
        val local = com.ecency.core.api.model.Post(user, "my-first-post", category = "ecency", title = "My first post", body = "Hello world")
        val confirm = assertIs<PostMenuEffect.Confirm>(w.app.env.postActions.select(PostMenuItem.DELETE, local))
        w.app.env.postActions.confirm(confirm.item, local, confirm.user)
        testScheduler.advanceUntilIdle()
        val blog = w.app.env.feedModel(FeedSource.Account(user, AccountPostsSort.BLOG))
        blog.start()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("older-post"), blog.current.items.map { it.key.permlink }, "a list opened after the delete")
        blog.close()
    }

    @Test
    fun aTakenPermlinkGetsRnsRandomSuffix() = runTest {
        val w = World(this)
        w.posts["$user/my-first-post"] = entry(user, "my-first-post", "Older", "older body")
        val m = w.newPost(this)
        w.fill(m, this)
        m.submit()
        testScheduler.advanceUntilIdle()
        assertEquals("my-first-post-rnd1", field(w.ops().single(), 0, "permlink"))
    }

    /**
     * Review of the delete filter: a post deleted here a moment ago is gone from the chain, but hivemind and this
     * device still hold it for a while, so its permlink counts as taken: the same title published again gets RN's
     * suffix instead of coming back under the deleted post's address.
     */
    @Test
    fun aPermlinkDeletedHereLatelyIsTakenToo() = runTest {
        val w = World(this)
        w.app.env.api.posts.forgetLocal(com.ecency.core.api.model.PostKey(user, "my-first-post"))
        val m = w.newPost(this)
        w.fill(m, this)
        m.submit()
        testScheduler.advanceUntilIdle()
        assertEquals("my-first-post-rnd1", field(w.ops().single(), 0, "permlink"))
    }

    @Test
    fun aFailedPublishKeepsEverythingAndTheRetrySendsTheSameTransaction() = runTest {
        val w = World(this)
        w.broadcastAnswer = { throw IllegalStateException("connection reset") }
        val m = w.newPost(this)
        w.fill(m, this)
        m.submit()
        testScheduler.advanceUntilIdle()
        assertNull(m.current.done)
        assertFalse(m.current.isSending)
        assertEquals("My first post", m.current.title)
        assertEquals("Hello world", m.current.body)
        // #3660: the connection, said once, and that retrying is safe
        assertEquals(listOf(AppError.MAY_HAVE_LANDED_MESSAGE), w.toasts())
        val saved = LocalDraft.decode(w.storage.values[LocalDrafts.key(user, LocalDrafts.NEW_POST)])!!
        assertEquals("my-first-post", saved.pending?.permlink, "the permlink that may be on chain is remembered on disk")
        val sentBefore = w.app.broadcasts().map { it.params.toString() }.distinct()
        // the node answers again and the post did not land: the same signed transaction goes out
        w.broadcastAnswer = { FakeTransport.result(it, "{}") }
        m.submit()
        testScheduler.advanceUntilIdle()
        assertEquals(sentBefore.single(), w.app.broadcasts().last().params.toString(), "same transaction, so the chain can never hold it twice")
        assertEquals(EditorDone.Published(user, "my-first-post", null), m.current.done)
    }

    /**
     * Review of the delete filter (greptile): a publish whose answer was lost keeps its permlink for the retry. Deleted
     * here since (it had landed), that permlink is hidden for a while, so the retry is a new post under another one.
     */
    @Test
    fun aRetryOfAPublishDeletedHereSinceTakesANewPermlink() = runTest {
        val w = World(this)
        w.broadcastAnswer = { throw IllegalStateException("connection reset") }
        val m = w.newPost(this)
        w.fill(m, this)
        m.submit()
        testScheduler.advanceUntilIdle()
        assertEquals("my-first-post", field(w.ops().last(), 0, "permlink"))
        // it had landed; the user deleted it here (the chain no longer has it)
        w.app.env.api.posts.forgetLocal(com.ecency.core.api.model.PostKey(user, "my-first-post"))
        w.broadcastAnswer = { FakeTransport.result(it, "{}") }
        m.submit()
        testScheduler.advanceUntilIdle()
        assertEquals("my-first-post-rnd1", field(w.ops().last(), 0, "permlink"))
    }

    @Test
    fun aPermlinkDeletedHereWhileItsLookupIsOutIsNotTaken() = runTest {
        val w = World(this)
        val held = kotlinx.coroutines.CompletableDeferred<Unit>()
        var asked = false
        w.contentAnswer = { req ->
            // the first chain lookup of the new slug stays out while the post under it is deleted here
            if (!asked && TestApp.commentAsked(req) == (user to "my-first-post")) { asked = true; held.await() }
            TestApp.comments(req, null)
        }
        val m = w.newPost(this)
        w.fill(m, this)
        m.submit()
        // no time passes while the lookup is out (advancing it would time the request out to the next node)
        testScheduler.runCurrent()
        assertTrue(asked)
        w.app.env.api.posts.forgetLocal(com.ecency.core.api.model.PostKey(user, "my-first-post"))
        held.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertEquals("my-first-post-rnd1", field(w.ops().last(), 0, "permlink"))
    }

    @Test
    fun aRefusedPublishIsOneHandledReportAtEditorPublish() = runTest {
        val w = World(this)
        val reporter = RecordingReporter()
        w.app.env.crashReporter = reporter
        w.broadcastAnswer = { FakeTransport.error(it, -32000, "Assert Exception: body is too odd") }
        val m = w.newPost(this)
        w.fill(m, this)
        m.submit()
        testScheduler.advanceUntilIdle()
        // the fixture's unanswered side reads report quietly; the failure the screen shows is one handled report
        val r = reporter.reports.filter { it.tags["quiet"] == null }.single()
        // issue #3660: the node's reason, once (never "Something went wrong" twice), and the code its report carries,
        // shown long enough to read
        val toast = w.app.env.ui.current.toast!!
        val code = r.tags["error_code"]!!
        assertEquals(L.native.chainRefusal.refusedWith(reason = "Assert Exception: body is too odd") + "\n" + L.native.appError.errorCode(code = code), toast.text)
        assertEquals(UiMessage.ERROR_TOAST_MILLIS, toast.durationMillis)
        assertEquals("editor.publish", r.tags["where"])
        assertEquals("rejected", r.tags["error.kind"])
        assertEquals(listOf("handled", "editor.publish", "rejected"), r.fingerprint.take(3))
    }

    @Test
    fun aTitleTheChainRefusesShowsOnlyWhyAndHowToFixIt() = runTest {
        val w = World(this)
        w.broadcastAnswer = { FakeTransport.error(it, -32000, "Assert Exception: Title size limit exceeded.") }
        val m = w.newPost(this)
        w.fill(m, this)
        m.submit()
        testScheduler.advanceUntilIdle()
        val toast = w.app.env.ui.current.toast!!
        assertEquals(ChainRefusal.TITLE_TOO_LONG.message, toast.text)
        assertEquals(UiMessage.TOAST_MILLIS, toast.durationMillis, "an ordinary refusal has no code to read")
    }

    @Test
    fun aTitleOverTheChainsByteLimitIsRefusedBeforeAnythingIsSigned() = runTest {
        val w = World(this)
        val m = w.newPost(this)
        // 70 emoji: 140 characters, 280 bytes
        w.fill(m, this, title = "🌞".repeat(70))
        assertTrue(m.current.canSubmit, "the button stays on: the reason is told on tap")
        m.submit()
        testScheduler.advanceUntilIdle()
        assertTrue(w.app.broadcasts().isEmpty())
        assertEquals(listOf(L.native.chainRefusal.titleBytes(size = LocaleFormat.integer(280), max = LocaleFormat.integer(EditorMeta.MAX_TITLE_BYTES.toLong()))), w.toasts())
        assertFalse(m.current.isSending)
    }

    /**
     * Sentry ECENCY-MOBILE-3SV, 3VB: a post's first tag is its parent_permlink, which hived allows only as a-z, 0-9
     * and "-"; a tag like "español" went out and came back as "Invalid permlink character". It is refused before
     * anything is signed, for a scheduled post too (Ecency publishes it later with the same tag). Other tags only go
     * in json_metadata, which the chain takes as it is (RN), so they never block.
     */
    @Test
    fun aFirstTagTheChainCannotTakeIsRefusedBeforeAnythingIsSigned() = runTest {
        for (scheduled in listOf(false, true)) {
            val w = World(this)
            val m = w.newPost(this)
            w.fill(m, this)
            m.removeTag("ecency")
            m.removeTag("test")
            m.setTagInput("español test ")
            testScheduler.advanceUntilIdle()
            assertEquals(listOf("español", "test"), m.current.tags)
            if (scheduled) m.setSchedule("2026-11-01T10:00:00+02:00")
            m.submit()
            testScheduler.advanceUntilIdle()
            assertTrue(w.app.broadcasts().isEmpty(), "nothing signed (scheduled=$scheduled)")
            assertTrue(w.app.authBackend.sent.none { "schedule" in it.url }, "nothing scheduled")
            assertEquals(listOf(L.editor.limitedCharacters), w.toasts(), "scheduled=$scheduled")
            assertFalse(m.current.isSending)
            assertNull(m.current.done)
        }
    }

    /**
     * PR review (#3773): after a lost answer the post may be on chain already. A first tag the chain cannot take does
     * not hide that: the user is still asked, an update keeps the parent the chain holds, and only a new post is
     * refused, before anything is signed.
     */
    @Test
    fun aFirstTagTheChainCannotTakeStillOffersToUpdateAPostAlreadyOut() = runTest {
        for (update in listOf(true, false)) {
            val w = World(this)
            val m = lostAnswer(w, this)
            m.removeTag("ecency")
            m.removeTag("test")
            m.setTagInput("español test ")
            testScheduler.advanceUntilIdle()
            val sent = w.app.broadcasts().size
            m.submit()
            testScheduler.advanceUntilIdle()
            assertTrue(m.current.publishConflict, "already out, the tags changed: the user is asked (update=$update)")
            assertTrue(w.toasts().none { it == L.editor.limitedCharacters }, "update=$update")
            m.resolvePublishConflict(update = update)
            testScheduler.advanceUntilIdle()
            if (update) {
                assertEquals(sent + 1, w.app.broadcasts().size)
                assertEquals("ecency", field(w.ops().last(), 0, "parent_permlink"), "the parent the chain holds")
                assertEquals("ecency", w.app.env.api.posts.localPost(com.ecency.core.api.model.PostKey(user, "my-first-post"))?.category, "the local copy keeps that parent")
            } else {
                assertEquals(sent, w.app.broadcasts().size, "a new post with that first tag is never signed")
                assertEquals(L.editor.limitedCharacters, w.toasts().last())
                assertFalse(m.current.isSending)
            }
        }
    }

    /**
     * PR review (#3773): a token account without the posting grant is offered the grant only when something will be
     * sent. A retry whose new post the first tag rules out asks about the post already out first, and refusing the
     * new post never asks for a grant.
     */
    @Test
    fun aRetryWithAFirstTagTheChainCannotTakeAsksForNoGrantBeforeTheChainCheck() = runTest {
        val w = World(this)
        val m = lostAnswer(w, this)
        // the same account, now signing with a token and without the posting grant
        w.postingAuths = "[]"
        KeyVault(w.app.store).save(VaultAccount(user, AuthType.HIVE_SIGNER, accessToken = "token-$user"))
        m.removeTag("ecency")
        m.removeTag("test")
        m.setTagInput("español test ")
        testScheduler.advanceUntilIdle()
        val sent = w.app.broadcasts().size
        m.submit()
        testScheduler.advanceUntilIdle()
        assertFalse(m.current.authorityPrompt, "no grant offered before the chain says what would be sent")
        assertTrue(m.current.publishConflict)
        m.resolvePublishConflict(update = false)
        testScheduler.advanceUntilIdle()
        assertFalse(m.current.authorityPrompt, "a new post the first tag rules out asks for no grant")
        assertNull(w.app.env.signing.current.prompt)
        assertEquals(sent, w.app.broadcasts().size)
        assertEquals(L.editor.limitedCharacters, w.toasts().last())
    }

    /** PR review (#3773): "publish as new" on a token account asks for the grant, then publishes under a new permlink. */
    @Test
    fun aNewPostChosenOverAPostAlreadyOutIsOfferedTheGrantAndKeepsANewPermlink() = runTest {
        val w = World(this)
        val m = lostAnswer(w, this)
        w.postingAuths = "[]"
        KeyVault(w.app.store).save(VaultAccount(user, AuthType.HIVE_SIGNER, accessToken = "token-$user"))
        m.setBody("Another body", TextSelection(0))
        val sent = w.app.broadcasts().size
        m.submit()
        testScheduler.advanceUntilIdle()
        assertTrue(m.current.publishConflict)
        m.resolvePublishConflict(update = false)
        testScheduler.advanceUntilIdle()
        assertTrue(m.current.authorityPrompt, "the grant is offered for the new post")
        assertEquals(sent, w.app.broadcasts().size)
        m.answerAuthorityPrompt(grant = false)
        testScheduler.advanceUntilIdle()
        assertFalse(m.current.publishConflict, "the choice was kept: not asked again")
        val done = m.current.done as EditorDone.Published
        assertTrue(done.permlink != "my-first-post", "a new permlink, never the post already out: ${done.permlink}")
    }

    @Test
    fun aLaterTagTheChainNeverReadsDoesNotBlockThePublish() = runTest {
        val w = World(this)
        val m = w.newPost(this)
        w.fill(m, this)
        m.setTagInput("café ")
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("ecency", "test", "café"), m.current.tags)
        m.submit()
        testScheduler.advanceUntilIdle()
        assertEquals("ecency", field(w.ops().first(), 0, "parent_permlink"))
        assertEquals(EditorDone.Published(user, "my-first-post", null), m.current.done)
    }

    @Test
    fun aPublishWhoseAnswerWasLostIsNotPostedAgain() = runTest {
        val w = World(this)
        val m = w.newPost(this)
        w.fill(m, this)
        // the node takes the transaction, the answer never arrives
        w.broadcastAnswer = { req ->
            w.land(req)
            throw IllegalStateException("timeout")
        }
        m.submit()
        testScheduler.advanceUntilIdle()
        assertNull(m.current.done)
        val sent = w.app.broadcasts().size
        w.broadcastAnswer = { FakeTransport.result(it, "{}") }
        m.submit()
        testScheduler.advanceUntilIdle()
        assertEquals(sent, w.app.broadcasts().size, "the post is on chain already: nothing is sent, and no second permlink is made")
        assertEquals(EditorDone.Published(user, "my-first-post", null), m.current.done)
    }

    /** Publishes "My first post" on a node that takes the transaction and loses the answer. */
    private fun lostAnswer(w: World, scope: TestScope): EditorModel {
        val m = w.newPost(scope)
        w.fill(m, scope)
        w.broadcastAnswer = { req ->
            w.land(req)
            throw IllegalStateException("timeout")
        }
        m.submit()
        scope.testScheduler.advanceUntilIdle()
        w.broadcastAnswer = { req ->
            // what the node holds follows what it accepts
            w.land(req)
            FakeTransport.result(req, "{}")
        }
        return m
    }

    @Test
    fun aRetryThatFindsThePostKeepsTheChainsMetadataForItsLocalCopy() = runTest {
        // review: the local copy of a post a retry found on chain took metadata made again (an image ratio can be
        // lost after a restart), so an edit of that copy read the chain's metadata as changed elsewhere
        val w = World(this)
        w.hivemindLags += "$user/my-first-post"
        val m = lostAnswer(w, this)
        val key = "$user/my-first-post"
        val held = Json.parseToJsonElement(w.posts.getValue(key)).jsonObject
        val chainMeta = JsonObject(Json.parseToJsonElement(held["json_metadata"]!!.jsonPrimitive.content).jsonObject + ("image_ratios" to JsonArray(listOf(kotlinx.serialization.json.JsonPrimitive(1.5)))))
        w.posts[key] = JsonObject(held + ("json_metadata" to kotlinx.serialization.json.JsonPrimitive(chainMeta.toString()))).toString()
        m.submit()
        testScheduler.advanceUntilIdle()
        assertEquals(EditorDone.Published(user, "my-first-post", null), m.current.done)
        val edit = w.newPost(this, EditorArgs(EditorKind.EDIT_POST, user, "my-first-post"))
        edit.setBody("Hello world, fixed", TextSelection(0))
        w.app.env.ui.clear()
        edit.submit()
        testScheduler.advanceUntilIdle()
        assertEquals(EditorDone.Edited(com.ecency.core.api.model.PostKey(user, "my-first-post")), edit.current.done, "the same post: no conflict")
    }

    @Test
    fun aTypoFixAfterALostAnswerAsksAndUpdatesThePostWhenChosen() = runTest {
        val w = World(this)
        val m = lostAnswer(w, this)
        m.setTitle("A better title")
        m.setBody("Hello world, fixed", TextSelection(0))
        val sent = w.app.broadcasts().size
        m.submit()
        testScheduler.advanceUntilIdle()
        assertTrue(m.current.publishConflict, "already published and changed: the user is asked")
        assertEquals(sent, w.app.broadcasts().size, "nothing is sent before the answer")
        assertNull(m.current.done)
        m.resolvePublishConflict(update = true)
        testScheduler.advanceUntilIdle()
        val ops = w.ops().last()
        assertEquals(listOf("comment"), opNames(ops), "comment_options is create-only on chain")
        assertEquals("my-first-post", field(ops, 0, "permlink"))
        assertEquals("A better title", field(ops, 0, "title"))
        assertEquals(EditorDone.Published(user, "my-first-post", null), m.current.done)
    }

    @Test
    fun aTypoFixAfterALostAnswerCanGoOutAsANewPostInstead() = runTest {
        val w = World(this)
        val m = lostAnswer(w, this)
        m.setBody("Hello world, fixed", TextSelection(0))
        m.submit()
        testScheduler.advanceUntilIdle()
        assertTrue(m.current.publishConflict)
        m.dismissPublishConflict()
        assertFalse(m.current.publishConflict)
        assertEquals("Hello world, fixed", m.current.body, "closing the question keeps everything")
        m.submit()
        testScheduler.advanceUntilIdle()
        m.resolvePublishConflict(update = false)
        testScheduler.advanceUntilIdle()
        val ops = w.ops().last()
        assertEquals(listOf("comment", "comment_options"), opNames(ops))
        assertEquals("my-first-post-rnd1", field(ops, 0, "permlink"), "a new post gets a new permlink")
        assertTrue(w.posts.getValue("$user/my-first-post").contains("\"body\":\"Hello world\""), "the first post is untouched")
    }

    @Test
    fun clearingTheEditorAfterALostAnswerNeverOverwritesThePublishedPost() = runTest {
        val w = World(this)
        val m = lostAnswer(w, this)
        // the user sees the post on their profile, clears the editor and writes something unrelated
        m.clear()
        testScheduler.advanceUntilIdle()
        w.fill(m, this, title = "Holiday photos", body = "Unrelated content")
        m.submit()
        testScheduler.advanceUntilIdle()
        assertFalse(m.current.publishConflict)
        val ops = w.ops().last()
        assertEquals(listOf("comment", "comment_options"), opNames(ops))
        assertEquals("holiday-photos", field(ops, 0, "permlink"))
        assertTrue(w.posts.getValue("$user/my-first-post").contains("\"body\":\"Hello world\""), "the first post still holds its own text")
        assertEquals(EditorDone.Published(user, "holiday-photos", null), m.current.done)
    }

    @Test
    fun retypedTextAfterProcessDeathNeverSilentlyEditsThePublishedPost() = runTest {
        val w = World(this)
        lostAnswer(w, this).close()
        testScheduler.advanceUntilIdle()
        // a new process restores the draft with its pending publish; the user replaces the text
        val again = w.newPost(this)
        assertEquals("My first post", again.current.title)
        again.setTitle("Holiday photos")
        again.setBody("Unrelated content", TextSelection(0))
        val sent = w.app.broadcasts().size
        again.submit()
        testScheduler.advanceUntilIdle()
        assertTrue(again.current.publishConflict, "asked, never edited silently")
        assertEquals(sent, w.app.broadcasts().size)
        again.resolvePublishConflict(update = false)
        testScheduler.advanceUntilIdle()
        assertEquals("holiday-photos", field(w.ops().last(), 0, "permlink"))
        assertTrue(w.posts.getValue("$user/my-first-post").contains("\"body\":\"Hello world\""))
    }

    @Test
    fun aPendingPostThatWasChangedElsewhereAsksInsteadOfMakingADuplicate() = runTest {
        val w = World(this)
        val m = lostAnswer(w, this)
        // the post that landed is edited from another device: the chain no longer holds anything sent from here
        w.posts["$user/my-first-post"] = entry(user, "my-first-post", "My first post", "edited on the web")
        val sent = w.app.broadcasts().size
        m.submit()
        testScheduler.advanceUntilIdle()
        assertTrue(m.current.publishConflict, "asked: neither a silent duplicate nor a silent overwrite")
        assertTrue(m.current.conflictChangedElsewhere)
        assertEquals(sent, w.app.broadcasts().size)
        m.resolvePublishConflict(update = false)
        testScheduler.advanceUntilIdle()
        assertEquals("my-first-post-rnd1", field(w.ops().last(), 0, "permlink"))
        assertTrue(w.posts.getValue("$user/my-first-post").contains("edited on the web"))
    }

    @Test
    fun publishAsNewNeverLandsOnThePendingPermlinkWhileHivemindLags() = runTest {
        val w = World(this)
        val m = lostAnswer(w, this)
        // hivemind has not indexed the post yet; the title (and so the slug) is unchanged
        w.hivemindLags += "$user/my-first-post"
        m.setBody("Hello world, another take", TextSelection(0))
        m.submit()
        testScheduler.advanceUntilIdle()
        assertTrue(m.current.publishConflict)
        m.resolvePublishConflict(update = false)
        testScheduler.advanceUntilIdle()
        val ops = w.ops().last()
        assertEquals("my-first-post-rnd1", field(ops, 0, "permlink"), "never the permlink of the post the user declined to change")
        assertEquals(listOf("comment", "comment_options"), opNames(ops))
        assertTrue(w.posts.getValue("$user/my-first-post").contains("\"body\":\"Hello world\""))
    }

    @Test
    fun aTakenPermlinkIsDecidedByTheChainNotByHivemind() = runTest {
        val w = World(this)
        w.posts["$user/my-first-post"] = entry(user, "my-first-post", "Older", "older body")
        w.hivemindLags += "$user/my-first-post"
        val m = w.newPost(this)
        w.fill(m, this)
        m.submit()
        testScheduler.advanceUntilIdle()
        assertEquals("my-first-post-rnd1", field(w.ops().single(), 0, "permlink"))
    }

    @Test
    fun aTagsOnlyChangeAfterALostAnswerIsNotDroppedSilently() = runTest {
        val w = World(this)
        val m = lostAnswer(w, this)
        m.setTagInput("extra ")
        val sent = w.app.broadcasts().size
        m.submit()
        testScheduler.advanceUntilIdle()
        assertTrue(m.current.publishConflict, "the tags differ from what is on chain: asked, not counted as published")
        assertFalse(m.current.conflictChangedElsewhere)
        assertEquals(sent, w.app.broadcasts().size)
        m.resolvePublishConflict(update = true)
        testScheduler.advanceUntilIdle()
        val meta = Json.parseToJsonElement(field(w.ops().last(), 0, "json_metadata")).jsonObject
        assertEquals(listOf("ecency", "test", "extra"), meta["tags"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("my-first-post", field(w.ops().last(), 0, "permlink"))
    }

    @Test
    fun aResendWithChangedTextThatLostTheRaceToTheFirstAttemptIsReported() = runTest {
        val w = World(this)
        w.broadcastAnswer = { throw IllegalStateException("timeout") } // sent, not (yet) on chain
        val m = w.newPost(this)
        w.fill(m, this)
        m.submit()
        testScheduler.advanceUntilIdle()
        val first = w.app.broadcasts().last()
        // within the landing window the user fixes the text and retries: the same permlink goes out again
        m.setBody("Hello world, fixed", TextSelection(0))
        w.broadcastAnswer = { req ->
            w.land(first) // the node took this one, and then the first attempt after it
            FakeTransport.result(req, "{}")
        }
        m.submit()
        testScheduler.advanceUntilIdle()
        assertEquals("my-first-post", field(w.ops().last(), 0, "permlink"))
        assertNull(m.current.done, "the chain holds the older text: not reported as published")
        assertTrue(m.current.publishConflict)
        assertTrue(w.toasts().any { it.contains("earlier attempt") })
    }

    @Test
    fun aClockSteppingBackwardsKeepsThePublishPending() = runTest {
        val w = World(this)
        val m = lostAnswer(w, this)
        m.setBody("Hello world, changed", TextSelection(0))
        w.app.now -= 3 * 24 * 60 * 60 * 1000L
        m.submit()
        testScheduler.advanceUntilIdle()
        assertTrue(m.current.publishConflict, "a negative age is not 'older than a day'")
    }

    @Test
    fun aPendingPublishOlderThanADayIsForgotten() = runTest {
        val w = World(this)
        val m = lostAnswer(w, this)
        m.setBody("Hello world, much later", TextSelection(0))
        w.app.now += PendingPublish.MAX_AGE_MILLIS + 1
        m.submit()
        testScheduler.advanceUntilIdle()
        assertFalse(m.current.publishConflict)
        assertEquals("my-first-post-rnd1", field(w.ops().last(), 0, "permlink"))
    }

    @Test
    fun thePendingPermlinkSurvivesProcessDeath() = runTest {
        val w = World(this)
        val m = w.newPost(this)
        w.fill(m, this)
        w.broadcastAnswer = { req ->
            w.land(req)
            throw IllegalStateException("timeout")
        }
        m.submit()
        testScheduler.advanceUntilIdle()
        m.close()
        // a new process: a fresh model over the same storage
        val again = w.newPost(this)
        assertEquals("My first post", again.current.title)
        assertEquals("Hello world", again.current.body)
        assertEquals(listOf("ecency", "test"), again.current.tags)
        val sent = w.app.broadcasts().size
        w.broadcastAnswer = { FakeTransport.result(it, "{}") }
        again.submit()
        testScheduler.advanceUntilIdle()
        assertEquals(sent, w.app.broadcasts().size)
        assertEquals(EditorDone.Published(user, "my-first-post", null), again.current.done)
    }

    @Test
    fun aStagedPostWhosePublishMayHaveGoneOutIsReopenedNotSentTwice() = runTest {
        val w = World(this)
        // Publish is tapped with the account loaded
        w.app.env.session.awaitLoaded()
        w.app.env.stagePostPrefill(user, "My first post", "the recap body", listOf("ecency", "test"))
        val m = w.newPost(this)
        assertEquals("the recap body", m.current.body)
        m.setBody("the recap body, edited", TextSelection(22))
        testScheduler.advanceUntilIdle()
        w.broadcastAnswer = { req ->
            w.land(req)
            throw IllegalStateException("timeout")
        }
        m.submit()
        testScheduler.advanceUntilIdle()
        m.close()
        // Publish on the recap again: the post that may be out already, not a fresh one under a new permlink
        w.app.env.stagePostPrefill(user, "My first post", "the recap body", listOf("ecency", "test"))
        val again = w.newPost(this)
        assertEquals("the recap body, edited", again.current.body)
        val sent = w.app.broadcasts().size
        w.broadcastAnswer = { FakeTransport.result(it, "{}") }
        again.submit()
        testScheduler.advanceUntilIdle()
        assertEquals(sent, w.app.broadcasts().size, "found on chain, not sent again")
        assertEquals(EditorDone.Published(user, "my-first-post", null), again.current.done)
    }

    @Test
    fun aStagedPostComesBackAfterProcessDeathNotTheUnfinishedOne() = runTest {
        val w = World(this)
        w.app.env.session.awaitLoaded()
        w.app.env.localDrafts.save(user, LocalDrafts.NEW_POST, LocalDraft(title = "Half written", body = "my own words", updated = 1))
        w.app.env.stagePostPrefill(user, "My 2026 on Hive", "the recap body", listOf("recap"))
        // Publish opens a staged editor (YearRecapModel.publish), saved with the navigation as such
        val args = EditorArgs(EditorKind.NEW_POST, staged = true)
        val screen = NavState.decodeScreen(NavState.encodeScreen(AppScreen.Editor(args)))
        assertEquals(AppScreen.Editor(args), screen, "staged survives the saved navigation")
        val m = w.newPost(this, args)
        m.setBody("the recap body, edited", TextSelection(22))
        testScheduler.advanceUntilIdle()
        m.close()
        testScheduler.advanceUntilIdle()
        // a new process: the restored editor, with nothing staged any more
        val restored = w.newPost(this, args)
        assertEquals("My 2026 on Hive", restored.current.title)
        assertEquals("the recap body, edited", restored.current.body, "the recap post, not the unfinished one")
    }

    @Test
    fun aRecapPostThatCouldNotBeSavedIsFoundAgainAndNeverReplaced() = runTest {
        val w = World(this)
        w.app.env.session.awaitLoaded()
        val args = EditorArgs(EditorKind.NEW_POST, staged = true)
        for (edited in listOf(true, false)) {
            w.app.env.stagePostPrefill(user, "My 2026 on Hive", "the recap of today", listOf("recap"))
            val m = w.newPost(this, args)
            if (edited) m.setBody("the recap of today, and what it meant to me", TextSelection(0))
            testScheduler.advanceUntilIdle()
            // left without a connection: it stays on the device
            w.apiDown = true
            m.leave()
            m.close()
            testScheduler.advanceUntilIdle()
            w.apiDown = false
            val list = w.app.env.draftsModel(0)
            list.start()
            testScheduler.advanceUntilIdle()
            assertEquals(listOf(args), list.current.unsynced.map { it.args }, "it has a row, edited: $edited")
            list.close()
            // Publish on the recap again, some days later
            w.app.env.stagePostPrefill(user, "My 2026 on Hive", "the recap of a later day", listOf("recap"))
            val again = w.newPost(this, args)
            assertEquals(if (edited) "the recap of today, and what it meant to me" else "the recap of a later day", again.current.body)
            again.leave()
            testScheduler.advanceUntilIdle()
        }
    }

    @Test
    fun aStagedPublishOlderThanADayIsNotReopened() = runTest {
        val w = World(this)
        w.app.env.session.awaitLoaded()
        w.app.env.stagePostPrefill(user, "My first post", "last year's text", listOf("ecency", "test"))
        val m = w.newPost(this, EditorArgs(EditorKind.NEW_POST, staged = true))
        w.broadcastAnswer = { req ->
            w.land(req)
            throw IllegalStateException("timeout")
        }
        m.submit()
        testScheduler.advanceUntilIdle()
        m.close()
        testScheduler.advanceUntilIdle()
        w.app.now += PendingPublish.MAX_AGE_MILLIS + 1
        w.app.env.stagePostPrefill(user, "My first post", "this year's text", listOf("ecency", "test"))
        val again = w.newPost(this, EditorArgs(EditorKind.NEW_POST, staged = true))
        assertEquals("this year's text", again.current.body, "a day on, the new staged post")
    }

    @Test
    fun aStagedPostSavedAsADraftIsOfferedAfterProcessDeath() = runTest {
        val w = World(this)
        w.app.env.session.awaitLoaded()
        w.app.env.localDrafts.save(user, LocalDrafts.NEW_POST, LocalDraft(title = "Half written", body = "my own words", updated = 1))
        w.app.env.stagePostPrefill(user, "My 2026 on Hive", "the recap body", listOf("recap"))
        val args = EditorArgs(EditorKind.NEW_POST, staged = true)
        val m = w.newPost(this, args)
        m.saveDraft()
        testScheduler.advanceUntilIdle()
        assertEquals("d1", m.current.draftId)
        m.close()
        testScheduler.advanceUntilIdle()
        // a new process: the restored editor's route has no draft id, and its own slot went with the save
        val restored = w.newPost(this, args)
        assertEquals("", restored.current.body, "never the unfinished post")
        assertTrue(restored.current.recentDraftAvailable, "the saved recap post is offered, as for a plain new post")
        restored.loadRecentDraft()
        testScheduler.advanceUntilIdle()
        assertEquals("the recap body", restored.current.body)
    }

    @Test
    fun aDraftSaveKeepsTheRecordOfAPublishThatMayHaveGoneOut() = runTest {
        // the process dies right after the save that made the draft, the one that updated it, or the one leaving made;
        // the server's copy may also be newer than the device's (its clock, or a phone clock behind it)
        for (way in listOf("save", "update", "leave")) for (serverNewer in listOf(false, true)) {
            val w = World(this)
            val m = w.newPost(this)
            w.fill(m, this)
            w.broadcastAnswer = { req ->
                w.land(req)
                throw IllegalStateException("timeout")
            }
            m.submit()
            testScheduler.advanceUntilIdle()
            // the reader saves it as a draft instead
            when (way) {
                "save" -> m.saveDraft()
                "update" -> repeat(2) {
                    m.saveDraft()
                    testScheduler.advanceUntilIdle()
                }
                else -> m.leave()
            }
            testScheduler.advanceUntilIdle()
            assertEquals("d1", w.drafts.single()["_id"]!!.jsonPrimitive.content, way)
            assertEquals(way == "update", w.api.any { it.first == "drafts-update" }, way)
            if (serverNewer) w.drafts[0] = JsonObject(w.drafts[0] + ("modified" to kotlinx.serialization.json.JsonPrimitive("2099-01-01T00:00:00.000Z")))
            // a new process (the old editor never closed): the draft opened from Drafts and published finds the post
            // on chain, never sends it twice
            val again = w.newPost(this, EditorArgs(EditorKind.NEW_POST, draftId = "d1"))
            val sent = w.app.broadcasts().size
            w.broadcastAnswer = { FakeTransport.result(it, "{}") }
            again.submit()
            testScheduler.advanceUntilIdle()
            assertEquals(sent, w.app.broadcasts().size, "found on chain, not sent again ($way, server newer: $serverNewer)")
            assertEquals(EditorDone.Published(user, "my-first-post", "d1"), again.current.done)
            m.close()
            again.close()
        }
    }

    @Test
    fun theOfferedDraftHasItsPublishRecordBeforeItsTextShows() = runTest {
        val w = World(this)
        val m = w.newPost(this)
        m.setTitle("My first post")
        m.setBody("Hello world", TextSelection(11))
        m.setTagInput("hive-125125 test ")
        testScheduler.advanceUntilIdle()
        w.broadcastAnswer = { req ->
            w.land(req)
            throw IllegalStateException("timeout")
        }
        m.submit()
        testScheduler.advanceUntilIdle()
        m.leave()
        testScheduler.advanceUntilIdle()
        m.close()
        w.drafts[0] = JsonObject(w.drafts[0] + ("modified" to kotlinx.serialization.json.JsonPrimitive("2099-01-01T00:00:00.000Z")))
        // the next new post offers that draft; its community is read after its text shows
        val again = w.newPost(this)
        assertTrue(again.current.recentDraftAvailable)
        val gate = CompletableDeferred<Unit>()
        w.communityGate = gate
        again.loadRecentDraft()
        testScheduler.runCurrent()
        assertEquals("Hello world", again.current.body)
        val sent = w.app.broadcasts().size
        w.broadcastAnswer = { FakeTransport.result(it, "{}") }
        again.submit()
        testScheduler.runCurrent()
        gate.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertEquals(sent, w.app.broadcasts().size, "found on chain, not sent again")
    }

    @Test
    fun deletingADraftFromTheListDropsItsDeviceCopy() = runTest {
        val w = World(this)
        w.drafts += Json.parseToJsonElement("""{"_id":"d1","title":"One","body":"b","tags":"a","modified":"2026-10-01T11:00:00.000Z","meta":{}}""").jsonObject
        w.drafts += Json.parseToJsonElement("""{"_id":"d2","title":"Two","body":"b","tags":"a","modified":"2026-10-01T11:00:00.000Z","meta":{}}""").jsonObject
        val pending = PendingPublish("one", listOf("h"), TestApp.NOW)
        listOf("d1", "d2").forEach { w.app.env.localDrafts.save(user, LocalDrafts.draft(it), LocalDraft(title = it, body = "kept", updated = TestApp.NOW, draftId = it, pending = pending)) }
        val m = w.app.env.draftsModel(0)
        m.start()
        testScheduler.advanceUntilIdle()
        m.deleteDraft("d1")
        testScheduler.advanceUntilIdle()
        assertFalse(w.storage.values.containsKey(LocalDrafts.key(user, LocalDrafts.draft("d1"))), "no copy of a gone draft left on the device")
        m.toggleSelected("d2")
        m.deleteSelected()
        testScheduler.advanceUntilIdle()
        assertTrue(w.storage.values.isEmpty(), "nor of one deleted with the selection")
    }

    @Test
    fun aCopyKeptForItsPublishRecordNeverHidesNewerServerEdits() = runTest {
        val w = World(this)
        val m = w.newPost(this)
        w.fill(m, this)
        w.broadcastAnswer = { req ->
            w.land(req)
            throw IllegalStateException("timeout")
        }
        m.submit()
        testScheduler.advanceUntilIdle()
        // typing while the save that made the draft ran: the device copy is ahead of the server
        val gate = CompletableDeferred<Unit>()
        w.app.authBackend.gate = { r -> if (r.url.endsWith("/private-api/drafts-add")) gate.await() }
        m.saveDraft()
        repeat(5) { testScheduler.runCurrent() }
        m.setBody("Hello world, more", TextSelection(17))
        testScheduler.advanceTimeBy(1_000)
        testScheduler.runCurrent()
        gate.complete(Unit)
        testScheduler.advanceUntilIdle()
        // the next save catches the server up; its answer comes a while later
        val answer = CompletableDeferred<Unit>()
        w.app.authBackend.gate = { r -> if (r.url.endsWith("/private-api/drafts-update")) answer.await() }
        m.saveDraft()
        repeat(5) { testScheduler.runCurrent() }
        val written = LocalDraft.decode(w.storage.values[LocalDrafts.key(user, LocalDrafts.draft("d1"))])!!
        assertTrue(written.aheadOfServer)
        w.app.now += 60_000
        answer.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertTrue(m.current.isDraftSaved)
        val kept = LocalDraft.decode(w.storage.values[LocalDrafts.key(user, LocalDrafts.draft("d1"))])!!
        assertFalse(kept.aheadOfServer)
        assertEquals(written.copy(aheadOfServer = false), kept, "only the flag changes: not its time, options or record")
        m.close()
        testScheduler.advanceUntilIdle()
        // edited on the web afterwards
        w.drafts[0] = JsonObject(
            w.drafts[0] + mapOf(
                "body" to kotlinx.serialization.json.JsonPrimitive("edited on the web"),
                "modified" to kotlinx.serialization.json.JsonPrimitive("2099-01-01T00:00:00.000Z"),
            ),
        )
        val again = w.newPost(this, EditorArgs(EditorKind.NEW_POST, draftId = "d1"))
        assertEquals("edited on the web", again.current.body, "the server's newer text, not the copy kept for its record")
    }

    @Test
    fun theOfferedDraftsUnreadableDeviceCopyIsNeverReplaced() = runTest {
        val w = World(this)
        w.drafts += Json.parseToJsonElement("""{"_id":"d1","title":"One","body":"server text","tags":"a","modified":"2026-10-01T11:00:00.000Z","meta":{}}""").jsonObject
        w.app.env.localDrafts.save(user, LocalDrafts.draft("d1"), LocalDraft(title = "One", body = "device text", updated = TestApp.NOW, draftId = "d1", aheadOfServer = true, pending = PendingPublish("one", listOf("h"), TestApp.NOW)))
        val before = w.storage.values[LocalDrafts.key(user, LocalDrafts.draft("d1"))]
        var unreadable = true
        w.app.env.draftStorage = object : DraftStorage by w.storage {
            override fun read(account: String, slot: String): String? {
                if (unreadable && slot == LocalDrafts.draft("d1")) throw IllegalStateException("storage busy")
                return w.storage.read(account, slot)
            }
        }
        val m = w.newPost(this)
        assertTrue(m.current.recentDraftAvailable)
        m.loadRecentDraft()
        testScheduler.advanceUntilIdle()
        assertEquals("", m.current.body, "no server text over a copy that may hold the record")
        assertTrue(m.current.recentDraftAvailable, "offered again")
        assertEquals(before, w.storage.values[LocalDrafts.key(user, LocalDrafts.draft("d1"))])
        unreadable = false
        m.loadRecentDraft()
        testScheduler.advanceUntilIdle()
        assertEquals("device text", m.current.body)
    }

    @Test
    fun typingWhileTheOfferedDraftFailsToReadIsNeverReplacedByIt() = runTest {
        val w = World(this)
        w.drafts += Json.parseToJsonElement("""{"_id":"d1","title":"One","body":"server text","tags":"a","modified":"2026-10-01T11:00:00.000Z","meta":{}}""").jsonObject
        w.app.env.draftStorage = object : DraftStorage by w.storage {
            override fun read(account: String, slot: String): String? {
                if (slot == LocalDrafts.draft("d1")) throw IllegalStateException("storage busy")
                return w.storage.read(account, slot)
            }
        }
        val m = w.newPost(this)
        assertTrue(m.current.recentDraftAvailable)
        m.loadRecentDraft()
        // the editor is that draft's only once its device copy is read: an autosave during the read writes no copy of it
        assertNull(m.current.draftId, "not linked before the read")
        // typed before the read answered
        m.setBody("my own words", TextSelection(12))
        testScheduler.advanceUntilIdle()
        assertFalse(m.current.recentDraftAvailable, "no offer over typed text")
        assertEquals("my own words", m.current.body)
        assertNull(m.current.draftId, "the typed text is not the unopened draft")
        m.leave()
        testScheduler.advanceUntilIdle()
        assertTrue(w.api.none { it.first == "drafts-update" }, "nothing sent over the unopened draft")
        assertFalse(w.storage.values.containsKey(LocalDrafts.key(user, LocalDrafts.draft("d1"))), "nor written into its device copy")
    }

    /** Draft storage over [w]'s whose reads of [slot] fail while [unreadable] says so (the storage refused). */
    private fun refusing(w: World, slot: String, unreadable: () -> Boolean) {
        w.app.env.draftStorage = object : DraftStorage by w.storage {
            override fun read(account: String, slot2: String): String? {
                if (unreadable() && slot2 == slot) throw IllegalStateException("storage busy")
                return w.storage.read(account, slot2)
            }
        }
    }

    @Test
    fun aPostFromATemplateThatCannotBeReadIsNeverWrittenOverByTheTemplate() = runTest {
        val w = World(this)
        w.drafts += template("t1")
        val slot = LocalDrafts.template("t1")
        w.app.env.localDrafts.save(user, slot, LocalDraft(title = "Week 40", body = "a week of news", updated = 1))
        var unreadable = true
        refusing(w, slot) { unreadable }
        val m = w.newPost(this, EditorArgs(EditorKind.NEW_POST, templateId = "t1"))
        assertTrue(m.current.showsLoadError, "the load error with Retry, not the template")
        unreadable = false
        m.retryLoad()
        testScheduler.advanceUntilIdle()
        assertEquals("a week of news", m.current.body)
        // the list such posts are found by cannot be read or written: the text is kept all the same, and the editor says so
        refusing(w, "ownSlots") { true }
        m.setBody("a week of news, and more", TextSelection(24))
        testScheduler.advanceUntilIdle()
        assertTrue(m.current.localSaveFailed)
        assertEquals("a week of news, and more", w.app.env.localDrafts.load(user, slot)?.body)
    }

    @Test
    fun typingWhileTheOfferedDraftIsReadKeepsTheTypedText() = runTest {
        val w = World(this)
        w.drafts += Json.parseToJsonElement("""{"_id":"d1","title":"One","body":"server text","tags":"a","modified":"2026-10-01T11:00:00.000Z","meta":{}}""").jsonObject
        val m = w.newPost(this)
        assertTrue(m.current.recentDraftAvailable)
        m.loadRecentDraft()
        // typed before the read answered: the draft no longer goes into this editor
        m.setBody("my own words", TextSelection(12))
        testScheduler.advanceUntilIdle()
        assertEquals("my own words", m.current.body, "the typed text stays")
        assertNull(m.current.draftId, "and is no edit of that draft")
        // a tag half typed, or words typed and deleted again, are edits too
        m.close()
        for (edit in listOf<(EditorModel) -> Unit>({ it.setTagInput("pho") }, { it.setBody("x", TextSelection(1)); it.setBody("", TextSelection(0)) })) {
            val fresh = World(this)
            fresh.drafts += Json.parseToJsonElement("""{"_id":"d1","title":"One","body":"server text","tags":"a","modified":"2026-10-01T11:00:00.000Z","meta":{}}""").jsonObject
            val other = fresh.newPost(this)
            assertTrue(other.current.recentDraftAvailable)
            other.loadRecentDraft()
            edit(other)
            testScheduler.advanceUntilIdle()
            assertNull(other.current.draftId, "no draft over an editor edited during the read")
            assertEquals("", other.current.title)
            other.close()
        }
    }

    @Test
    fun aNewPostsDeviceCopyThatCannotBeReadIsALoadError() = runTest {
        val w = World(this)
        w.app.env.localDrafts.save(user, LocalDrafts.NEW_POST, LocalDraft(title = "Mine", body = "device text", updated = TestApp.NOW, pending = PendingPublish("mine", listOf("h"), TestApp.NOW)))
        val before = w.storage.values[LocalDrafts.key(user, LocalDrafts.NEW_POST)]
        var unreadable = true
        refusing(w, LocalDrafts.NEW_POST) { unreadable }
        val m = w.newPost(this)
        assertTrue(m.current.showsLoadError, "its publish record may be in it: no empty editor over it")
        assertFalse(m.current.recentDraftAvailable)
        assertEquals(before, w.storage.values[LocalDrafts.key(user, LocalDrafts.NEW_POST)])
        unreadable = false
        m.retryLoad()
        testScheduler.advanceUntilIdle()
        assertEquals("device text", m.current.body)
    }

    @Test
    fun aReplysDeviceCopyThatCannotBeReadIsALoadError() = runTest {
        val w = World(this)
        w.posts["alice/root"] = entry("alice", "root", "Root", "root body")
        val slot = LocalDrafts.reply("alice", "root")
        w.app.env.localDrafts.save(user, slot, LocalDraft(body = "my reply", updated = TestApp.NOW, pending = PendingPublish("re-root", listOf("h"), TestApp.NOW)))
        val before = w.storage.values[LocalDrafts.key(user, slot)]
        var unreadable = true
        refusing(w, slot) { unreadable }
        val m = w.newPost(this, EditorArgs(EditorKind.REPLY, "alice", "root"))
        assertTrue(m.current.showsLoadError, "no empty reply over a copy that may hold the record")
        assertEquals(before, w.storage.values[LocalDrafts.key(user, slot)])
        unreadable = false
        m.retryLoad()
        testScheduler.advanceUntilIdle()
        assertEquals("my reply", m.current.body)
    }

    @Test
    fun aRestoredStagedEditorsRetryNeverTakesARecapStagedForAnother() = runTest {
        val w = World(this)
        w.app.env.session.awaitLoaded()
        w.app.env.localDrafts.save(user, LocalDrafts.STAGED, LocalDraft(title = "Last year", body = "my recap post", updated = 1))
        var unreadable = true
        refusing(w, LocalDrafts.STAGED) { unreadable }
        // restored after process death: nothing staged when it started
        val m = w.newPost(this, EditorArgs(EditorKind.NEW_POST, staged = true))
        assertTrue(m.current.showsLoadError)
        // meanwhile Publish on a recap stages text for the editor it opens
        w.app.env.stagePostPrefill(user, "My 2026 on Hive", "the new recap", listOf("recap"))
        unreadable = false
        m.retryLoad()
        testScheduler.advanceUntilIdle()
        assertEquals("my recap post", m.current.body, "the restored editor's own post")
        assertNotNull(w.app.env.takePostPrefill(user), "the staged text stays for the editor it was staged for")
    }

    @Test
    fun aDraftsDeviceCopyThatCannotBeReadIsNoMissingOne() = runTest {
        val w = World(this)
        w.drafts += Json.parseToJsonElement("""{"_id":"d1","title":"One","body":"server text","tags":"a","modified":"2026-10-01T11:00:00.000Z","meta":{}}""").jsonObject
        w.app.env.localDrafts.save(user, LocalDrafts.draft("d1"), LocalDraft(title = "One", body = "device text", updated = TestApp.NOW, draftId = "d1", pending = PendingPublish("one", listOf("h"), TestApp.NOW)))
        var unreadable = true
        w.app.env.draftStorage = object : DraftStorage by w.storage {
            override fun read(account: String, slot: String): String? {
                if (unreadable && slot == LocalDrafts.draft("d1")) throw IllegalStateException("storage busy")
                return w.storage.read(account, slot)
            }
        }
        val m = w.newPost(this, EditorArgs(EditorKind.NEW_POST, draftId = "d1"))
        assertTrue(m.current.showsLoadError, "its publish record may be in it: no server text over it")
        unreadable = false
        m.retryLoad()
        testScheduler.advanceUntilIdle()
        assertEquals("device text", m.current.body)
    }

    @Test
    fun aDraftsDeviceCopyHoldingNoDraftOpensTheServerDraft() = runTest {
        val w = World(this)
        w.drafts += Json.parseToJsonElement("""{"_id":"d1","title":"One","body":"server text","tags":"a","modified":"2026-10-01T11:00:00.000Z","meta":{}}""").jsonObject
        w.storage.write(user, LocalDrafts.draft("d1"), "{not a draft")
        val m = w.newPost(this, EditorArgs(EditorKind.NEW_POST, draftId = "d1"))
        assertFalse(m.current.showsLoadError)
        assertEquals("server text", m.current.body)
    }

    @Test
    fun aPublishRecordOlderThanADayNoLongerKeepsDeviceCopies() = runTest {
        val w = World(this)
        val m = w.newPost(this)
        w.fill(m, this)
        w.broadcastAnswer = { req ->
            w.land(req)
            throw IllegalStateException("timeout")
        }
        m.submit()
        testScheduler.advanceUntilIdle()
        w.app.now += PendingPublish.MAX_AGE_MILLIS + 1
        repeat(2) {
            m.saveDraft()
            testScheduler.advanceUntilIdle()
        }
        assertTrue(m.current.isDraftSaved)
        assertTrue(w.storage.values.isEmpty(), "a day on, the saved draft keeps no device copy")
        m.close()
    }

    @Test
    fun aStagedSlotHoldingNoDraftIsReplacedByTheStagedText() = runTest {
        val w = World(this)
        w.app.env.session.awaitLoaded()
        w.storage.write(user, LocalDrafts.STAGED, "{not a draft")
        w.app.env.stagePostPrefill(user, "My 2026 on Hive", "the recap body", listOf("recap"))
        val m = w.newPost(this)
        assertFalse(m.current.showsLoadError, "no Retry that fails the same way for good")
        assertEquals("the recap body", m.current.body)
    }

    @Test
    fun aStagedSlotThatCannotBeReadIsNeverWrittenOver() = runTest {
        val w = World(this)
        w.app.env.session.awaitLoaded()
        val pending = PendingPublish("my-2026-on-hive", listOf("h"), w.app.env.nowMillis())
        w.app.env.localDrafts.save(user, LocalDrafts.STAGED, LocalDraft(title = "My 2026 on Hive", body = "edited and sent", updated = 1, pending = pending))
        val before = w.storage.values[LocalDrafts.key(user, LocalDrafts.STAGED)]
        var unreadable = true
        w.app.env.draftStorage = object : DraftStorage by w.storage {
            override fun read(account: String, slot: String): String? {
                if (unreadable && slot == LocalDrafts.STAGED) throw IllegalStateException("storage busy")
                return w.storage.read(account, slot)
            }
        }
        w.app.env.stagePostPrefill(user, "My 2026 on Hive", "the recap body", listOf("recap"))
        val m = w.newPost(this)
        assertTrue(m.current.showsLoadError, "a read that failed is no empty slot")
        assertEquals("", m.current.body, "the recap text is not put over it")
        testScheduler.advanceUntilIdle()
        assertEquals(before, w.storage.values[LocalDrafts.key(user, LocalDrafts.STAGED)], "the post that may be out stays")
        unreadable = false
        m.retryLoad()
        testScheduler.advanceUntilIdle()
        assertEquals("edited and sent", m.current.body, "Retry opens the post that may be out")
    }

    @Test
    fun retryAfterAnUnreadableStagedSlotStillHasTheStagedText() = runTest {
        val w = World(this)
        w.app.env.session.awaitLoaded()
        var unreadable = true
        w.app.env.draftStorage = object : DraftStorage by w.storage {
            override fun read(account: String, slot: String): String? {
                if (unreadable && slot == LocalDrafts.STAGED) throw IllegalStateException("storage busy")
                return w.storage.read(account, slot)
            }
        }
        w.app.env.stagePostPrefill(user, "My 2026 on Hive", "the recap body", listOf("recap"))
        val m = w.newPost(this)
        assertTrue(m.current.showsLoadError)
        unreadable = false
        m.retryLoad()
        testScheduler.advanceUntilIdle()
        assertEquals("the recap body", m.current.body, "the staged text was taken once, and kept for Retry")
    }

    // ---- account ownership ----

    @Test
    fun anEditorNeverPublishesAsAnotherAccount() = runTest {
        val w = World(this)
        val m = w.newPost(this)
        w.fill(m, this)
        w.app.env.session.switchTo(other)
        testScheduler.advanceUntilIdle()
        assertEquals(other, w.app.env.session.current.username)
        m.submit()
        testScheduler.advanceUntilIdle()
        assertTrue(w.app.broadcasts().isEmpty(), "nothing is broadcast after an account switch")
        assertNull(m.current.done)
        assertEquals(user, m.current.owner)
        assertTrue(w.toasts().any { it.contains("@$user") })
        // leaving saves the draft for the account that wrote it, with that account's code
        m.leave()
        testScheduler.advanceUntilIdle()
        val add = w.api.last { it.first == "drafts-add" }.second
        assertEquals("token-$user", add["code"]!!.jsonPrimitive.content)
    }

    @Test
    fun aLocalDraftIsNeverShownToAnotherAccount() = runTest {
        val w = World(this)
        w.apiDown = true // the server save on leaving fails, so the draft stays on the device
        val m = w.newPost(this)
        w.fill(m, this, title = "Private thoughts", body = "for my eyes only")
        m.leave()
        testScheduler.advanceUntilIdle()
        m.close()
        assertTrue(w.storage.values.keys.all { it.startsWith("draft/$user/") })
        w.app.env.session.switchTo(other)
        testScheduler.advanceUntilIdle()
        val theirs = w.newPost(this)
        assertEquals(other, theirs.current.owner)
        assertEquals("", theirs.current.title)
        assertEquals("", theirs.current.body)
        // and it is back for its owner
        w.app.env.session.switchTo(user)
        testScheduler.advanceUntilIdle()
        val mine = w.newPost(this)
        assertEquals("Private thoughts", mine.current.title)
        assertEquals("for my eyes only", mine.current.body)
    }

    // ---- edits ----

    @Test
    fun anEditSendsThePatchKeepsTheOldAppAndNeverSendsOptions() = runTest {
        val w = World(this)
        val old = "The quick brown fox jumps over the lazy dog. ".repeat(20)
        w.posts["$user/golden-post"] = entry(user, "golden-post", "Old title", old)
        val m = w.newPost(this, EditorArgs(EditorKind.EDIT_POST, user, "golden-post"))
        assertEquals(EditorKind.EDIT_POST, m.current.kind)
        assertEquals("Old title", m.current.title)
        assertEquals(listOf("ecency", "old"), m.current.tags)
        assertFalse(m.leavingLosesChanges)
        val edited = old + "One more sentence."
        m.setBody(edited, TextSelection(edited.length))
        assertTrue(m.leavingLosesChanges)
        m.submit()
        testScheduler.advanceUntilIdle()
        val ops = w.ops().single()
        assertEquals(listOf("comment"), opNames(ops))
        assertTrue(field(ops, 0, "body").startsWith("@@ -"), "a patch, since it is shorter than the old body")
        assertEquals("ecency", field(ops, 0, "parent_permlink"))
        val meta = Json.parseToJsonElement(field(ops, 0, "json_metadata")).jsonObject
        assertEquals("peakd/1", meta["app"]!!.jsonPrimitive.content, "an edit keeps the app the post was written with")
        assertEquals(EditorDone.Edited(com.ecency.core.api.model.PostKey(user, "golden-post")), m.current.done)
        assertTrue(w.activities().isEmpty(), "an edit earns nothing")
    }

    /** This device holds the only copy of an edit until the chain has it. */
    @Test
    fun anEditWhoseAnswerWasLostKeepsItsTextUntilItIsSentAgain() = runTest {
        val w = World(this)
        w.app.clocksOnTestTime()
        w.posts["$user/golden-post"] = entry(user, "golden-post", "Title", "the old text")
        val m = w.newPost(this, EditorArgs(EditorKind.EDIT_POST, user, "golden-post"))
        m.setBody("written anew from the first word", TextSelection(0))
        w.broadcastAnswer = { kotlinx.coroutines.awaitCancellation() }
        m.submit()
        testScheduler.advanceUntilIdle()
        assertNull(m.current.done)
        suspend fun kept() = w.app.env.localDrafts.load(user, LocalDrafts.edit(user, "golden-post"))?.body
        assertEquals("written anew from the first word", kept())
        fun sent() = w.app.broadcasts().map { it.params.toString() }.distinct().size
        assertEquals(1, sent())

        // the connection is back: the chain cannot say yet whether the first one went in
        w.broadcastAnswer = { FakeTransport.result(it, "{}") }
        w.app.txStatus = { "unknown" }
        testScheduler.advanceTimeBy(50_000)
        m.submit()
        testScheduler.advanceUntilIdle()
        assertNull(m.current.done, "the post is on chain with its old text: that is no answer")
        assertEquals("written anew from the first word", kept())
        assertEquals(1, sent())

        // it did not go in: sent again, and only then the copy goes
        w.app.txStatus = { "expired_irreversible" }
        testScheduler.advanceTimeBy(20_000)
        m.submit()
        testScheduler.advanceUntilIdle()
        assertEquals(2, sent())
        assertEquals("written anew from the first word", field(w.ops().last(), 0, "body"))
        assertEquals(EditorDone.Edited(com.ecency.core.api.model.PostKey(user, "golden-post")), m.current.done)
        assertNull(kept())
    }

    /** The other end of a lost answer: the edit is in, so the post "changed" since the editor opened, into exactly this. */
    @Test
    fun anEditThatWentInWithItsAnswerLostIsDone() = runTest {
        for (fromLocalCopy in listOf(false, true)) for (asPatch in listOf(false, true)) {
            val w = World(this)
            val old = if (asPatch) "The quick brown fox jumps over the lazy dog. ".repeat(20).trim() else "the old text"
            if (fromLocalCopy) {
                w.hivemindLags += "$user/my-first-post"
                val first = w.newPost(this)
                w.fill(first, this, body = old)
                w.broadcastAnswer = { w.land(it); FakeTransport.result(it, "{}") }
                first.submit()
                testScheduler.advanceUntilIdle()
            } else {
                w.posts["$user/my-first-post"] = entry(user, "my-first-post", "My first post", old)
            }
            val m = w.newPost(this, EditorArgs(EditorKind.EDIT_POST, user, "my-first-post"))
            assertEquals(old, m.current.body)
            val edited = if (asPatch) "$old One more sentence.\n" else "written anew from the first word"
            m.setBody(edited, TextSelection(0))
            w.broadcastAnswer = { req ->
                w.land(req)
                val key = "$user/my-first-post"
                w.posts[key] = JsonObject(Json.parseToJsonElement(w.posts.getValue(key)).jsonObject + ("body" to kotlinx.serialization.json.JsonPrimitive(edited.trim()))).toString()
                throw IllegalStateException("connection reset by peer")
            }
            m.submit()
            testScheduler.advanceUntilIdle()
            val case = "from the local copy: $fromLocalCopy, patch: $asPatch"
            assertNull(m.current.done, case)
            assertEquals(asPatch, field(w.ops().last(), 0, "body").startsWith("@@ -"), case)
            val sent = w.app.broadcasts().size
            w.app.env.ui.clear()
            m.submit()
            testScheduler.advanceUntilIdle()
            assertEquals(EditorDone.Edited(com.ecency.core.api.model.PostKey(user, "my-first-post")), m.current.done, "$case: ${w.app.env.ui.current.toast?.text}")
            assertEquals(sent, w.app.broadcasts().size, "$case: nothing is sent a second time")
        }
    }

    /**
     * The answer to an edit was lost and its author corrects a word: whichever text the chain holds by now, the
     * corrected one goes whole. A patch is made for one text, and on the other it can leave a paragraph in twice.
     */
    @Test
    fun anEditCorrectedAfterItsAnswerWasLostIsSentWhole() = runTest {
        for (wentIn in listOf(false, true)) {
            val w = World(this)
            val old = "The quick brown fox jumps over the lazy dog. ".repeat(20).trim()
            val key = "$user/my-first-post"
            w.posts[key] = entry(user, "my-first-post", "My first post", old)
            val m = w.newPost(this, EditorArgs(EditorKind.EDIT_POST, user, "my-first-post"))
            val first = "$old One more sentense."
            m.setBody(first, TextSelection(0))
            w.broadcastAnswer = { req ->
                if (wentIn) {
                    w.land(req)
                    w.posts[key] = JsonObject(Json.parseToJsonElement(w.posts.getValue(key)).jsonObject + ("body" to kotlinx.serialization.json.JsonPrimitive(first))).toString()
                }
                throw IllegalStateException("connection reset by peer")
            }
            m.submit()
            testScheduler.advanceUntilIdle()
            assertNull(m.current.done)
            assertTrue(field(w.ops().last(), 0, "body").startsWith("@@ -"))
            w.broadcastAnswer = { FakeTransport.result(it, "{}") }
            val corrected = "$old One more sentence."
            m.setBody(corrected, TextSelection(0))
            m.submit()
            testScheduler.advanceUntilIdle()
            assertEquals(corrected, field(w.ops().last(), 0, "body"), "went in: $wentIn")
            assertEquals(EditorDone.Edited(com.ecency.core.api.model.PostKey(user, "my-first-post")), m.current.done, "went in: $wentIn")
        }
    }

    private val sentense = "One more sentense. https://ecency.com/@alice/theirs"

    /** An edit of a long post, with [sentense] at its end, whose update got no answer. */
    private fun TestScope.triedEdit(w: World): EditorModel {
        w.posts["$user/my-first-post"] = entry(user, "my-first-post", "My first post", longText)
        val m = w.newPost(this, EditorArgs(EditorKind.EDIT_POST, user, "my-first-post"))
        m.setBody("$longText $sentense", TextSelection(0))
        w.broadcastAnswer = { throw IllegalStateException("connection reset by peer") }
        m.submit()
        testScheduler.advanceUntilIdle()
        assertNull(m.current.done)
        w.broadcastAnswer = { FakeTransport.result(it, "{}") }
        w.app.env.ui.clear()
        return m
    }

    /** The same edit again is the same transaction, though the title of a post it links to can only be read now: the chain takes it once. */
    @Test
    fun anEditSentAgainAfterALostAnswerIsTheSameTransaction() = runTest {
        val w = World(this)
        val m = triedEdit(w)
        val first = w.app.broadcasts().last().params
        assertTrue(field(w.ops().last(), 0, "body").startsWith("@@ -"))
        w.posts["alice/theirs"] = entry("alice", "theirs", "Theirs", "body")
        m.submit()
        testScheduler.advanceUntilIdle()
        assertEquals(first, w.app.broadcasts().last().params)
        assertEquals(EditorDone.Edited(com.ecency.core.api.model.PostKey(user, "my-first-post")), m.current.done)
    }

    /** The post service is behind and shows the text from before: what another device wrote meanwhile stays. */
    @Test
    fun anEditIsNotSentOverATextWrittenElsewhereAfterItsAnswerWasLost() = runTest {
        for (corrected in listOf(false, true)) {
            val w = World(this)
            val m = triedEdit(w)
            val sent = w.app.broadcasts().size
            w.contentAnswer = { TestApp.comments(it, entry(user, "my-first-post", "My first post", "$longText Written elsewhere.")) }
            if (corrected) m.setBody("$longText One more sentence.", TextSelection(0))
            val text = m.current.body
            m.submit()
            testScheduler.advanceUntilIdle()
            assertEquals(sent, w.app.broadcasts().size, "corrected: $corrected")
            assertTrue(w.toasts().single().contains("changed elsewhere"))
            assertNull(m.current.done)
            assertEquals(text, m.current.body)
        }
    }

    @Test
    fun anEditWaitsWhileNobodyCanSayWhatBecameOfTheOneBefore() = runTest {
        val changed = entry(user, "my-first-post", "My first post", "$longText Written elsewhere.").replace("\"updated\":\"2026-10-01T00:00:00\"", "\"updated\":\"2026-10-09T00:00:00\"")
        val unsure = listOf<(World) -> Unit>(
            { w -> w.contentAnswer = { HttpResult(503, "") } },
            { w -> w.readsDown = true },
            // the post service knows of a change that the server asked for the text has not seen yet
            { w -> w.contentAnswer = { TestApp.comments(it, entry(user, "my-first-post", "My first post", longText)) }; w.posts["$user/my-first-post"] = changed },
            // the same after the lost edit went in
            { w ->
                val op = w.ops().last()[0].jsonArray[1].jsonObject
                val mine = JsonObject(op + ("body" to kotlinx.serialization.json.JsonPrimitive("$longText $sentense"))).toString()
                w.contentAnswer = { TestApp.comments(it, mine) }
                w.posts["$user/my-first-post"] = changed
            },
        )
        for ((i, way) in unsure.withIndex()) {
            val w = World(this)
            val m = triedEdit(w)
            val sent = w.app.broadcasts().size
            way(w)
            m.setBody("$longText One more sentence.", TextSelection(0))
            m.submit()
            testScheduler.advanceUntilIdle()
            assertEquals(sent, w.app.broadcasts().size, "case $i")
            assertEquals(listOf(L.native.editor.couldNotCheckWhether), w.toasts(), "case $i")
            assertNull(m.current.done, "case $i")
            assertEquals("$longText One more sentence.", m.current.body)
            // everything answers again
            w.contentAnswer = null
            w.readsDown = false
            w.posts["$user/my-first-post"] = entry(user, "my-first-post", "My first post", longText)
            m.submit()
            testScheduler.advanceUntilIdle()
            assertEquals("$longText One more sentence.", field(w.ops().last(), 0, "body"), "case $i")
            assertNotNull(m.current.done, "case $i")
        }
    }

    /** A signing window its writer closed sent nothing; only HiveSigner's own page may have sent the edit before it was closed. */
    @Test
    fun anEditAfterAClosedSigningWindowIsAPatchUnlessItMayHaveGoneOut() = runTest {
        for (page in listOf(false, true)) for (corrected in listOf(false, true)) {
            val w = World(this)
            w.posts["$user/my-first-post"] = entry(user, "my-first-post", "My first post", longText)
            // no token to post with
            w.app.authBackend.refuse = true
            val vault = KeyVault(w.app.store)
            vault.save(if (page) VaultAccount(user, AuthType.HIVE_SIGNER) else VaultAccount(user, AuthType.ACTIVE_KEY, activeKey = GoldenVectors.WIF))
            val m = w.newPost(this, EditorArgs(EditorKind.EDIT_POST, user, "my-first-post"))
            m.setBody("$longText One more sentense.", TextSelection(0))
            m.submit()
            testScheduler.advanceUntilIdle()
            val case = "page: $page, corrected: $corrected"
            assertEquals(page, w.app.env.signing.current.prompt is SigningPrompt.HiveSignerHot, case)
            assertNotNull(w.app.env.signing.current.prompt, case)
            w.app.env.signing.cancel()
            testScheduler.advanceUntilIdle()
            assertNull(m.current.done, case)
            assertFalse(m.current.isSending, case)
            vault.save(VaultAccount(user, AuthType.POSTING_KEY, postingKey = GoldenVectors.WIF, accessToken = "token-$user"))
            if (corrected) m.setBody("$longText One more sentence.", TextSelection(0))
            m.submit()
            testScheduler.advanceUntilIdle()
            assertEquals(!page, field(w.ops().last(), 0, "body").startsWith("@@ -"), case)
            assertNotNull(m.current.done, case)
        }
    }

    /** Refused, the edit is not on chain: the next one is a patch again, which costs less. */
    @Test
    fun anEditCorrectedAfterARefusalIsStillAPatch() = runTest {
        val w = World(this)
        val old = "The quick brown fox jumps over the lazy dog. ".repeat(20).trim()
        w.posts["$user/my-first-post"] = entry(user, "my-first-post", "My first post", old)
        val m = w.newPost(this, EditorArgs(EditorKind.EDIT_POST, user, "my-first-post"))
        m.setBody("$old One more sentense.", TextSelection(0))
        w.broadcastAnswer = { FakeTransport.error(it, -32000, "Assert Exception: body is too odd") }
        m.submit()
        testScheduler.advanceUntilIdle()
        assertNull(m.current.done)
        w.broadcastAnswer = { FakeTransport.result(it, "{}") }
        m.setBody("$old One more sentence.", TextSelection(0))
        m.submit()
        testScheduler.advanceUntilIdle()
        assertTrue(field(w.ops().last(), 0, "body").startsWith("@@ -"))
        assertNotNull(m.current.done)
    }

    @Test
    fun anEditOfSomeoneElsesPostIsRefusedAndAReplyEditHasNoTitle() = runTest {
        val w = World(this)
        w.posts["alice/theirs"] = entry("alice", "theirs", "Theirs", "body")
        val m = w.newPost(this, EditorArgs(EditorKind.EDIT_POST, "alice", "theirs"))
        assertNotNull(m.current.error)
        assertFalse(m.current.canSubmit)

        w.posts["$user/re-alice-1"] = entry(user, "re-alice-1", "", "my reply", ""","parent_author":"alice"""").replace("\"depth\":0", "\"depth\":1").replace("\"parent_permlink\":\"ecency\"", "\"parent_permlink\":\"theirs\"")
        val r = w.newPost(this, EditorArgs(EditorKind.EDIT_POST, user, "re-alice-1"))
        assertEquals(EditorKind.EDIT_REPLY, r.current.kind)
        r.setBody("my reply, edited", TextSelection(0))
        assertTrue(r.current.canSubmit, "a reply needs no title")
        r.submit()
        testScheduler.advanceUntilIdle()
        val ops = w.ops().single()
        assertEquals(listOf("comment"), opNames(ops))
        assertEquals("alice", field(ops, 0, "parent_author"))
        assertEquals("theirs", field(ops, 0, "parent_permlink"))
        assertEquals("", field(ops, 0, "title"))
        assertTrue(w.activities().isEmpty(), "a reply edit earns nothing")
    }

    @Test
    fun aThreadShowsAnEditedReplyBeforeTheNodesHaveTheEdit() = runTest {
        val w = World(this)
        val root = entry("alice", "theirs", "Theirs", "body")
        val before = entry(user, "re-alice-1", "", "my reply", ""","parent_author":"alice"""").replace("\"depth\":0", "\"depth\":1").replace("\"parent_permlink\":\"ecency\"", "\"parent_permlink\":\"theirs\"")
        w.posts["alice/theirs"] = root
        w.posts["$user/re-alice-1"] = before
        var answer = before
        w.threadAnswer = { """{"alice/theirs":$root,"$user/re-alice-1":$answer}""" }
        suspend fun shown() = w.app.env.api.posts.getDiscussion("alice", "theirs", user, refresh = true).entries.values.associate { it.permlink to it.body }

        val m = w.newPost(this, EditorArgs(EditorKind.EDIT_POST, user, "re-alice-1"))
        m.setBody("my reply, edited", TextSelection(0))
        m.submit()
        testScheduler.advanceUntilIdle()
        assertNotNull(m.current.done)
        assertEquals(mapOf("theirs" to "body", "re-alice-1" to "my reply, edited"), shown(), "the node still answers the old text")

        // a node that has the edit, or a later one from another device, is taken at its word
        answer = before.replace("my reply", "edited elsewhere").replace(Regex("\"updated\":\"[^\"]*\""), "\"updated\":\"2099-01-01T00:00:00\"")
        assertEquals("edited elsewhere", shown()["re-alice-1"])
    }

    /** What the chain holds after the edit sent last, in a block of [updated]. */
    private fun landEdit(w: World, body: String, updated: String) {
        val op = w.ops().last()[0].jsonArray[1].jsonObject
        val key = "$user/${op["permlink"]!!.jsonPrimitive.content}"
        val text = { value: String -> kotlinx.serialization.json.JsonPrimitive(value) }
        w.posts[key] = JsonObject(
            Json.parseToJsonElement(w.posts.getValue(key)).jsonObject +
                mapOf("title" to op.getValue("title"), "body" to text(body), "json_metadata" to op.getValue("json_metadata"), "updated" to text(updated)),
        ).toString()
    }

    /** RN caches the edited post for its screen (postCachePrimer): the nodes have it seconds later. */
    @Test
    fun thePostsOwnScreenShowsAnEditBeforeTheNodesHaveIt() = runTest {
        val w = World(this)
        val key = "$user/golden-post"
        w.posts[key] = entry(user, "golden-post", "Old title", "the old text")
        w.threadAnswer = { "{\"$key\":${w.posts[key]}}" }
        val screen = w.app.env.postModel(user, "golden-post")
        screen.start()
        testScheduler.advanceUntilIdle()
        fun shown() = listOf(screen.current.post?.title, screen.current.post?.body, screen.current.card?.title)
        assertEquals("Old title", screen.current.card?.title)

        val m = w.newPost(this, EditorArgs(EditorKind.EDIT_POST, user, "golden-post"))
        m.setTitle("New title")
        m.setBody("written anew", TextSelection(0))
        m.submit()
        testScheduler.advanceUntilIdle()
        assertNotNull(m.current.done)
        val edited = listOf("New title", "written anew", "New title")
        assertEquals(edited, shown(), "the nodes still answer the old text")
        assertTrue("written anew" in screen.current.body.toString(), "drawn again")
        screen.refresh()
        testScheduler.advanceUntilIdle()
        assertEquals(edited, shown(), "after a pull")
        val again = w.app.env.postModel(user, "golden-post")
        again.start()
        testScheduler.advanceUntilIdle()
        assertEquals("written anew", again.current.post?.body, "the screen opened again")
        again.close()

        // a node that has the edit, or a later one from another device, is taken at its word
        landEdit(w, "edited elsewhere since", "2026-10-06T12:30:00")
        screen.refresh()
        testScheduler.advanceUntilIdle()
        assertEquals("edited elsewhere since", screen.current.post?.body)
        screen.close()
    }

    /** The screen of a comment shows its edit at once, also when nothing can be read then. */
    @Test
    fun aCommentsOwnScreenShowsItsEditWhileTheNodesCannotBeRead() = runTest {
        val w = World(this)
        val key = "$user/re-alice-1"
        w.posts["alice/theirs"] = entry("alice", "theirs", "Theirs", "body")
        w.posts[key] = entry(user, "re-alice-1", "", "my reply", ""","parent_author":"alice"""").replace("\"depth\":0", "\"depth\":1").replace("\"parent_permlink\":\"ecency\"", "\"parent_permlink\":\"theirs\"")
        w.threadAnswer = { "{\"$key\":${w.posts[key]}}" }
        val screen = w.app.env.postModel(user, "re-alice-1")
        screen.start()
        testScheduler.advanceUntilIdle()
        val m = w.newPost(this, EditorArgs(EditorKind.EDIT_POST, user, "re-alice-1"))
        m.setBody("my reply, edited", TextSelection(0))
        w.broadcastAnswer = { req -> w.readsDown = true; FakeTransport.result(req, "{}") }
        m.submit()
        testScheduler.advanceUntilIdle()
        assertNotNull(m.current.done)
        assertEquals("my reply, edited", screen.current.post?.body)
        screen.close()
    }

    /** The next edit starts from the last one, never from the older text a node still answers: a patch of that would undo it. */
    @Test
    fun aSecondEditStartsFromTheFirstAndIsNotRefused() = runTest {
        val w = World(this)
        val old = "The quick brown fox jumps over the lazy dog. ".repeat(20)
        w.posts["$user/golden-post"] = entry(user, "golden-post", "Title", old)
        val first = w.newPost(this, EditorArgs(EditorKind.EDIT_POST, user, "golden-post"))
        first.setBody(old + "One more sentence.\n", TextSelection(0))
        first.submit()
        testScheduler.advanceUntilIdle()
        assertNotNull(first.current.done)

        val second = w.newPost(this, EditorArgs(EditorKind.EDIT_POST, user, "golden-post"))
        assertEquals(old + "One more sentence.", second.current.body, "as the chain has it")
        second.setBody(second.current.body + " And another.", TextSelection(0))
        // meanwhile the node has the first one, with its block's time
        landEdit(w, old + "One more sentence.", "2026-10-06T12:00:03")
        w.app.env.ui.clear()
        second.submit()
        testScheduler.advanceUntilIdle()
        assertEquals(EditorDone.Edited(com.ecency.core.api.model.PostKey(user, "golden-post")), second.current.done, w.app.env.ui.current.toast?.text)
        // the node's copy of the first edit is not the post any more
        val shown = w.app.env.api.posts.getPost(user, "golden-post", user, refresh = true)
        assertEquals(old + "One more sentence. And another.", shown?.body)
        // and one changed elsewhere is still refused
        val third = w.newPost(this, EditorArgs(EditorKind.EDIT_POST, user, "golden-post"))
        third.setBody(third.current.body + " Mine.", TextSelection(0))
        landEdit(w, "changed elsewhere", "2026-10-06T12:10:00")
        w.app.env.ui.clear()
        third.submit()
        testScheduler.advanceUntilIdle()
        assertNull(third.current.done)
        assertEquals(L.native.editor.thisPostWasChanged, w.app.env.ui.current.toast?.text)
    }

    /** A new post opened from this device's copy and edited: hivemind indexes the first text only afterwards. */
    @Test
    fun anEditOfANewPostStaysWhenHivemindListsItsFirstText() = runTest {
        val w = World(this)
        w.hivemindLags += "$user/my-first-post"
        val m = w.newPost(this)
        w.fill(m, this)
        m.submit()
        testScheduler.advanceUntilIdle()
        w.posts["$user/my-first-post"] = chainCopy(w, "Hello world").replace("\"updated\":\"2026-10-01T00:00:00\"", "\"updated\":\"2099-01-01T00:00:00\"")
        val edit = w.newPost(this, EditorArgs(EditorKind.EDIT_POST, user, "my-first-post"))
        edit.setBody("Hello world, fixed", TextSelection(0))
        edit.submit()
        testScheduler.advanceUntilIdle()
        assertNotNull(edit.current.done)
        w.hivemindLags -= "$user/my-first-post"
        assertEquals("Hello world, fixed", w.app.env.api.posts.getPost(user, "my-first-post", user, refresh = true)?.body)
    }

    // ---- replies ----

    @Test
    fun aReplyFromTheEditorKeepsItsPermlinkAcrossARetry() = runTest {
        val w = World(this)
        w.posts["alice/root"] = entry("alice", "root", "Root", "root body")
        val m = w.newPost(this, EditorArgs(EditorKind.REPLY, "alice", "root"))
        assertEquals("root body", m.current.parentSummary)
        m.setBody("Nice post https://img.io/a.png", TextSelection(0))
        w.broadcastAnswer = { throw IllegalStateException("offline") }
        m.submit()
        testScheduler.advanceUntilIdle()
        assertNull(m.current.done)
        val first = w.ops().last()
        w.broadcastAnswer = { FakeTransport.result(it, "{}") }
        m.submit()
        testScheduler.advanceUntilIdle()
        val second = w.ops().last()
        assertEquals(listOf("comment"), opNames(second))
        assertEquals(field(first, 0, "permlink"), field(second, 0, "permlink"))
        assertEquals("root", field(second, 0, "parent_permlink"))
        val meta = Json.parseToJsonElement(field(second, 0, "json_metadata")).jsonObject
        assertEquals("comment", meta["type"]!!.jsonPrimitive.content)
        assertEquals(listOf("ecency", "old"), meta["tags"]!!.jsonArray.map { it.jsonPrimitive.content }, "the parent's tags")
        assertTrue(m.current.done is EditorDone.Replied)
        assertEquals(listOf(110), w.activities().map { it.first }, "a new reply reports a comment, once (the failed send reported nothing)")
        assertEquals(40, w.activities().single().second?.length)
        assertTrue(w.storage.values.isEmpty())
    }

    /** The same for a reply deleted here after a send whose answer was lost. */
    @Test
    fun aRetryOfAReplyDeletedHereSinceTakesANewPermlink() = runTest {
        val w = World(this)
        w.posts["alice/root"] = entry("alice", "root", "Root", "root body")
        val m = w.newPost(this, EditorArgs(EditorKind.REPLY, "alice", "root"))
        m.setBody("Nice post", TextSelection(0))
        w.broadcastAnswer = { throw IllegalStateException("offline") }
        m.submit()
        testScheduler.advanceUntilIdle()
        val first = field(w.ops().last(), 0, "permlink")
        w.app.env.api.posts.forgetLocal(com.ecency.core.api.model.PostKey(user, first))
        w.app.now += 1_000
        w.broadcastAnswer = { FakeTransport.result(it, "{}") }
        m.submit()
        testScheduler.advanceUntilIdle()
        assertNotEquals(first, field(w.ops().last(), 0, "permlink"))
    }

    @Test
    fun aQuickReplysSavedImageOpensInTheReplyEditorsBody() = runTest {
        val w = World(this)
        w.posts["alice/root"] = entry("alice", "root", "Root", "root body")
        val image = "https://images.ecency.com/DQmReply/photo.jpg"
        // the quick reply sheet kept its uploaded image apart from the text; the post menu opens the editor on the same slot
        w.app.env.localDrafts.save(user, LocalDrafts.reply("alice", "root"), LocalDraft(body = "Half a reply", replyImage = image))
        val m = w.newPost(this, EditorArgs(EditorKind.REPLY, "alice", "root"))
        assertEquals("Half a reply\n\n ![]($image)", m.current.body, "the image continues in the body, as expand writes it")
    }

    @Test
    fun theReplyAccountTileHandsTheReplyToTheAccountSwitchedTo() = runTest {
        val w = World(this)
        w.posts["alice/root"] = entry("alice", "root", "Root", "root body")
        val args = EditorArgs(EditorKind.REPLY, "alice", "root")
        val m = w.newPost(this, args)
        m.setBody("Half a reply", TextSelection(12))
        val handoff = w.app.env.replyHandoff
        handoff.begin(m)
        assertTrue(handoff.current.askAccounts, "RN changeUser: the accounts sheet")
        handoff.sheetShown()
        assertFalse(handoff.current.askAccounts)
        testScheduler.advanceUntilIdle()
        // the switch: the editor goes with the other gated screens, then comes back for the new account
        val before = NavState().push(AppScreen.Post("alice", "root")).push(AppScreen.Editor(args))
        w.app.env.session.switchTo(other)
        testScheduler.advanceUntilIdle()
        val after = handoff.reopen(before.afterAccountChange(), other)
        assertEquals(listOf<AppScreen>(AppScreen.Post("alice", "root"), AppScreen.Editor(args)), after.screens)
        val next = w.newPost(this, args)
        assertEquals(other, next.current.owner)
        assertEquals("Half a reply", next.current.body, "the text carries over")
        // the first account's draft stays its own
        assertEquals("Half a reply", w.app.env.localDrafts.load(user, LocalDrafts.reply("alice", "root"))?.body)
        // used once: a later change reopens nothing
        assertEquals(NavState(), handoff.reopen(NavState(), user))
    }

    @Test
    fun aCarriedReplyStaysWithTheReopenedEditorThroughAFailedLoadAndNoOtherEditorTakesIt() = runTest {
        val w = World(this)
        w.posts["alice/root"] = entry("alice", "root", "Root", "root body")
        val args = EditorArgs(EditorKind.REPLY, "alice", "root")
        val m = w.newPost(this, args)
        m.setBody("Half a reply", TextSelection(12))
        w.app.env.replyHandoff.begin(m)
        testScheduler.advanceUntilIdle()
        w.app.env.session.switchTo(other)
        testScheduler.advanceUntilIdle()
        w.app.env.replyHandoff.reopen(NavState(), other)
        // the parent cannot be read for a moment: the reopened editor fails to load
        w.posts.remove("alice/root")
        w.app.env.api.posts.invalidate(com.ecency.core.api.model.PostKey("alice", "root"))
        val reopened = w.newPost(this, args)
        assertNotNull(reopened.current.error)
        w.posts["alice/root"] = entry("alice", "root", "Root", "root body")
        // no other editor can take the text, even for the same reply
        val other = w.newPost(this, args)
        assertEquals("", other.current.body, "the first account's text stays its own draft")
        // the reopened editor itself still has it when its load is retried
        reopened.retryLoad()
        testScheduler.advanceUntilIdle()
        assertNull(reopened.current.error)
        assertEquals("Half a reply", reopened.current.body)
    }

    @Test
    fun aRetriedLoadIsTheEditorsAccountsAndNeverRunsNextToTheFailedOne() = runTest {
        val w = World(this)
        val args = EditorArgs(EditorKind.REPLY, "alice", "root")
        val gate = CompletableDeferred<Unit>()
        w.rcGate = gate
        val m = w.app.env.editorModel(args)
        m.start()
        testScheduler.runCurrent() // the parent is missing: the load fails, its RC read is still held
        assertNotNull(m.current.error)
        assertFalse(m.current.loading)
        w.posts["alice/root"] = entry("alice", "root", "Root", "root body")
        m.retryLoad()
        testScheduler.runCurrent()
        assertNull(m.current.error)
        assertEquals("root body", m.current.parentSummary)
        gate.complete(Unit)
        testScheduler.advanceUntilIdle()
        // the failed load was cancelled: only the retry went on to its second RC read
        assertEquals(1, w.app.transport.sent.count { it.method == "rc_api.get_rc_stats" })
    }

    @Test
    fun aRetriedLoadIsRefusedForAnotherAccount() = runTest {
        val w = World(this)
        val m = w.newPost(this, EditorArgs(EditorKind.REPLY, "alice", "root"))
        assertNotNull(m.current.error)
        w.posts["alice/root"] = entry("alice", "root", "Root", "root body")
        w.app.env.session.switchTo(other)
        testScheduler.advanceUntilIdle()
        m.retryLoad()
        testScheduler.advanceUntilIdle()
        assertNotNull(m.current.error, "the editor belongs to the first account: nothing loads for the second")
        assertEquals(null, m.current.parentSummary)
    }

    @Test
    fun theTileHandsNothingOverWithoutASwitchOrForAnEdit() = runTest {
        val w = World(this)
        w.posts["alice/root"] = entry("alice", "root", "Root", "root body")
        val m = w.newPost(this, EditorArgs(EditorKind.REPLY, "alice", "root"))
        m.setBody("Text", TextSelection(4))
        val handoff = w.app.env.replyHandoff
        handoff.begin(m)
        // the sheet closed and the same account stays (or signs out): nothing comes back
        assertEquals(NavState(), handoff.reopen(NavState(), user))
        handoff.begin(m)
        assertEquals(NavState(), handoff.reopen(NavState(), null))
        // too late to count as the tile's switch
        handoff.begin(m)
        w.app.now += ReplyAccountHandoff.WINDOW_MILLIS + 1
        assertEquals(NavState(), handoff.reopen(NavState(), other))
        // a new post has no tile
        val post = w.newPost(this)
        handoff.sheetShown()
        handoff.begin(post)
        assertFalse(handoff.current.askAccounts)
    }

    @Test
    fun theQuickReplySheetAndTheEditorShareOneReplyDraft() = runTest {
        val w = World(this)
        w.posts["alice/root"] = entry("alice", "root", "Root", "root body")
        testScheduler.advanceUntilIdle()
        val parent = w.app.env.api.posts.getPost("alice", "root")!!
        val quick = w.app.env.replyModel(parent.key, parent)
        quick.setText("half a thought")
        testScheduler.advanceUntilIdle()
        val m = w.newPost(this, EditorArgs(EditorKind.REPLY, "alice", "root"))
        assertEquals("half a thought", m.current.body)
    }

    /** Android report on 4.0.0: a reply continued in the editor came back empty (or older) in the quick reply sheet. */
    @Test
    fun theQuickReplySheetShowsWhatTheEditorWroteAfterIt() = runTest {
        val w = World(this)
        w.posts["alice/root"] = entry("alice", "root", "Root", "root body")
        testScheduler.advanceUntilIdle()
        val parent = w.app.env.api.posts.getPost("alice", "root")!!
        for (start in listOf("", "one")) {
            val quick = w.app.env.replyModel(parent.key, parent)
            quick.setText(start)
            testScheduler.advanceUntilIdle()
            var args: EditorArgs? = null
            quick.expand { args = it }
            testScheduler.advanceUntilIdle()
            val m = w.newPost(this, args!!)
            val body = "$start two".trim()
            m.setBody(body, TextSelection(body.length))
            // the first saved by the editor's autosave, the second by leaving before it ran
            if (start.isEmpty()) testScheduler.advanceUntilIdle() else testScheduler.runCurrent()
            m.leave()
            m.close()
            testScheduler.advanceUntilIdle()
            val again = w.app.env.replyModel(parent.key, parent)
            testScheduler.advanceUntilIdle()
            assertSame(quick, again, "read again in place: a sheet showing it stays alive")
            assertEquals(body, again.current.text, "the quick reply continues what the editor wrote (started with '$start')")
            // typing on keeps the editor's text instead of writing the stale copy over it
            again.setText("$body three")
            testScheduler.advanceUntilIdle()
            assertEquals("$body three", w.newPost(this, EditorArgs(EditorKind.REPLY, "alice", "root")).current.body)
            again.setText("")
            testScheduler.advanceUntilIdle()
        }
    }

    @Test
    fun aQuickReplyBeingSentKeepsItsModelWhenTheEditorSaves() = runTest {
        val w = World(this)
        w.posts["alice/root"] = entry("alice", "root", "Root", "root body")
        testScheduler.advanceUntilIdle()
        val parent = w.app.env.api.posts.getPost("alice", "root")!!
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        w.broadcastAnswer = { gate.await(); FakeTransport.result(it, "{}") }
        val quick = w.app.env.replyModel(parent.key, parent)
        quick.setText("on its way")
        quick.send()
        testScheduler.runCurrent()
        assertTrue(quick.current.isSending)
        val m = w.app.env.editorModel(EditorArgs(EditorKind.REPLY, "alice", "root"))
        m.start()
        testScheduler.advanceTimeBy(100)
        testScheduler.runCurrent()
        m.setBody("another go", TextSelection(10))
        // the editor's autosave runs, the send still waits (a run to idle would time the broadcast out)
        testScheduler.advanceTimeBy(EditorModel.LOCAL_SAVE_DELAY_MILLIS + 100)
        testScheduler.runCurrent()
        assertTrue(quick.current.isSending)
        assertEquals("on its way", quick.current.text, "a reply on its way is not read again under its send")
        assertTrue(w.app.env.replyModel(parent.key, parent) === quick, "the sending sheet keeps its model")
        gate.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertNotNull(quick.current.sent, "the send was not cancelled")
    }

    @Test
    fun editingAReplyLeavesTheQuickRepliesToItAlone() = runTest {
        val w = World(this)
        w.posts["$user/re-alice-1"] = replyEntry("re-alice-1", "my reply")
        testScheduler.advanceUntilIdle()
        val mine = w.app.env.api.posts.getPost(user, "re-alice-1")!!
        val quick = w.app.env.replyModel(mine.key, mine)
        quick.setText("an answer to my own reply")
        testScheduler.advanceUntilIdle()
        val seq = quick.current.prefillSeq
        val edit = w.newPost(this, EditorArgs(EditorKind.EDIT_POST, user, "re-alice-1"))
        assertEquals(EditorKind.EDIT_REPLY, edit.current.kind)
        edit.setBody("my reply, edited", TextSelection(0))
        testScheduler.advanceUntilIdle()
        edit.leave()
        edit.close()
        testScheduler.advanceUntilIdle()
        assertEquals(seq, quick.current.prefillSeq, "an edit writes its own slot: the quick reply under it is not read again")
        assertEquals("an answer to my own reply", quick.current.text)
    }

    /**
     * One composer per reply (#3755, CodeRabbit on #3759): an editor kept under another screen (a link from its
     * preview opened the post) reads the draft again when it shows again, so the quick reply saved meanwhile is what
     * it continues, not what its next save writes over. Typing not saved yet in it is kept.
     */
    @Test
    fun anEditorShownAgainContinuesTheQuickReplySavedMeanwhile() = runTest {
        val w = World(this)
        w.posts["alice/root"] = entry("alice", "root", "Root", "root body")
        testScheduler.advanceUntilIdle()
        val parent = w.app.env.api.posts.getPost("alice", "root")!!
        val editor = w.newPost(this, EditorArgs(EditorKind.REPLY, "alice", "root"))
        editor.setBody("from the editor", TextSelection(15))
        testScheduler.advanceUntilIdle()
        // the editor is under the post now; its quick reply continues the draft
        val quick = w.app.env.replyModel(parent.key, parent)
        testScheduler.advanceUntilIdle()
        assertEquals("from the editor", quick.current.text)
        quick.setText("from the editor, then the sheet")
        testScheduler.advanceUntilIdle()
        // back to the editor: its screen starts it again
        editor.start()
        testScheduler.advanceUntilIdle()
        assertEquals("from the editor, then the sheet", editor.current.body)
        editor.setBody("from the editor, then the sheet, then the editor", TextSelection(0))
        testScheduler.advanceUntilIdle()
        assertEquals("from the editor, then the sheet, then the editor", w.app.env.localDrafts.load(user, LocalDrafts.reply("alice", "root"))?.body)
        // typing not saved yet is never replaced
        quick.setText("the sheet again")
        testScheduler.advanceUntilIdle()
        editor.setBody("typed, not saved yet", TextSelection(0))
        editor.start()
        testScheduler.advanceUntilIdle()
        assertEquals("typed, not saved yet", editor.current.body)
    }

    /** Draft storage that refuses reply slot writes while [refuse] is set (a full disk). */
    private class RefusingDrafts : DraftStorage {
        val inner = InMemoryDraftStorage()
        var refuse = false
        var refuseReads = false
        /** Run once, at the next write, before it (something the user does while that write is on its way). */
        var duringWrite: (() -> Unit)? = null
        override fun read(account: String, slot: String): String? {
            if (refuseReads && slot.startsWith("reply:")) throw IllegalStateException("unreadable")
            return inner.read(account, slot)
        }
        override fun write(account: String, slot: String, value: String?) {
            duringWrite?.also { duringWrite = null }?.invoke()
            if (refuse && slot.startsWith("reply:")) throw IllegalStateException("disk full")
            inner.write(account, slot, value)
        }
        override fun clear(account: String) = inner.clear(account)
        override fun clearAll(except: Set<String>) = inner.clearAll(except)
    }

    /** Greptile and CodeRabbit on #3759: a read that fails when the editor shows again is no deleted draft: nothing is cleared. */
    @Test
    fun aFailedReadWhenTheEditorShowsAgainKeepsItsReply() = runTest {
        val w = World(this)
        val drafts = RefusingDrafts()
        w.app.env.draftStorage = drafts
        w.posts["alice/root"] = entry("alice", "root", "Root", "root body")
        testScheduler.advanceUntilIdle()
        val editor = w.newPost(this, EditorArgs(EditorKind.REPLY, "alice", "root"))
        editor.setBody("kept", TextSelection(4))
        testScheduler.advanceUntilIdle()
        drafts.refuseReads = true
        editor.start()
        testScheduler.advanceUntilIdle()
        assertEquals("kept", editor.current.body)
        // a draft confirmed gone (the quick reply sent it) does clear it
        drafts.refuseReads = false
        w.app.env.localDrafts.delete(user, LocalDrafts.reply("alice", "root"))
        editor.start()
        testScheduler.advanceUntilIdle()
        assertEquals("", editor.current.body)
    }

    /** CodeRabbit on #3759: an edit discarded while its autosave is being written is not written back by the close. */
    @Test
    fun anEditDiscardedDuringItsAutosaveIsNotWrittenBack() = runTest {
        val w = World(this)
        val drafts = RefusingDrafts()
        w.app.env.draftStorage = drafts
        w.posts["$user/re-alice-1"] = replyEntry("re-alice-1", "my reply")
        testScheduler.advanceUntilIdle()
        val edit = w.newPost(this, EditorArgs(EditorKind.EDIT_POST, user, "re-alice-1"))
        drafts.duringWrite = { edit.leave(); edit.close() }
        edit.setBody("my reply, discarded", TextSelection(0))
        testScheduler.advanceUntilIdle()
        assertNull(w.app.env.localDrafts.load(user, LocalDrafts.edit(user, "re-alice-1")), "the discarded edit's recovery copy is gone")
    }

    /** Greptile on #3759: text whose autosave failed is still unsaved, so leaving the editor writes it. */
    @Test
    fun textWhoseAutosaveFailedIsWrittenOnLeaving() = runTest {
        val w = World(this)
        val drafts = RefusingDrafts()
        w.app.env.draftStorage = drafts
        w.posts["alice/root"] = entry("alice", "root", "Root", "root body")
        testScheduler.advanceUntilIdle()
        val editor = w.newPost(this, EditorArgs(EditorKind.REPLY, "alice", "root"))
        drafts.refuse = true
        editor.setBody("only in memory", TextSelection(14))
        testScheduler.advanceUntilIdle()
        assertTrue(editor.current.localSaveFailed)
        drafts.refuse = false
        editor.leave()
        editor.close()
        testScheduler.advanceUntilIdle()
        assertEquals("only in memory", w.app.env.localDrafts.load(user, LocalDrafts.reply("alice", "root"))?.body)
    }

    /** The app goes to the background while the device refuses the text: the editor says so on return and writes it next time. */
    @Test
    fun textTheDeviceRefusedInTheBackgroundIsSaidAndWrittenNextTime() = runTest {
        val w = World(this)
        val drafts = RefusingDrafts()
        w.app.env.draftStorage = drafts
        w.posts["alice/root"] = entry("alice", "root", "Root", "root body")
        testScheduler.advanceUntilIdle()
        val editor = w.newPost(this, EditorArgs(EditorKind.REPLY, "alice", "root"))
        drafts.refuse = true
        editor.setBody("only in memory", TextSelection(14))
        editor.flush()
        testScheduler.advanceUntilIdle()
        assertTrue(editor.current.localSaveFailed)
        drafts.refuse = false
        editor.flush()
        testScheduler.advanceUntilIdle()
        assertEquals("only in memory", w.app.env.localDrafts.load(user, LocalDrafts.reply("alice", "root"))?.body)
        assertFalse(editor.current.localSaveFailed)
    }

    /** Greptile on #3756: the editor's send whose answer was lost is asked about from the sheet, never sent again. */
    @Test
    fun aReplyTheEditorSentIsNeverSentAgainFromTheSheet() = runTest {
        val w = World(this)
        w.posts["alice/root"] = entry("alice", "root", "Root", "root body")
        testScheduler.advanceUntilIdle()
        val parent = w.app.env.api.posts.getPost("alice", "root")!!
        val quick = w.app.env.replyModel(parent.key, parent)
        quick.setText("first thought")
        testScheduler.advanceUntilIdle()
        val editor = w.newPost(this, EditorArgs(EditorKind.REPLY, "alice", "root"))
        assertEquals("first thought", editor.current.body)
        // the answer is lost and the node does not show the reply yet: the editor says it failed
        w.broadcastAnswer = { throw IllegalStateException("timeout") }
        editor.submit()
        testScheduler.advanceUntilIdle()
        assertNull(editor.current.done, "the editor's send failed")
        val link = field(w.ops().last(), 0, "permlink")
        // it had landed: the node shows it now
        w.posts["$user/$link"] = replyEntry(link, "first thought")
        editor.leave()
        editor.close()
        testScheduler.advanceUntilIdle()
        w.broadcastAnswer = { FakeTransport.result(it, "{}") }
        val sent = w.app.broadcasts().size
        quick.send()
        testScheduler.advanceUntilIdle()
        assertEquals(sent, w.app.broadcasts().size, "the reply is on chain under the editor's permlink: nothing sent again")
        assertEquals(link, quick.current.sent?.permlink)
    }

    /** The sheet's own save, typed while the editor's send failed, keeps the editor's permlink instead of none. */
    @Test
    fun theSheetsOwnSaveKeepsThePermlinkTheEditorSentUnder() = runTest {
        val w = World(this)
        w.posts["alice/root"] = entry("alice", "root", "Root", "root body")
        testScheduler.advanceUntilIdle()
        val parent = w.app.env.api.posts.getPost("alice", "root")!!
        val quick = w.app.env.replyModel(parent.key, parent)
        quick.setText("first thought")
        testScheduler.advanceUntilIdle()
        val editor = w.newPost(this, EditorArgs(EditorKind.REPLY, "alice", "root"))
        w.broadcastAnswer = { throw IllegalStateException("timeout") }
        // typed in the sheet (another pane) just before: its save is still waiting when the editor's send fails
        quick.setText("first thought, more")
        editor.submit()
        testScheduler.advanceUntilIdle()
        assertNull(editor.current.done, "the editor's send failed")
        val link = field(w.ops().last(), 0, "permlink")
        w.posts["$user/$link"] = replyEntry(link, "first thought")
        w.broadcastAnswer = { FakeTransport.result(it, "{}") }
        val sent = w.app.broadcasts().size
        quick.send()
        testScheduler.advanceUntilIdle()
        assertEquals(sent, w.app.broadcasts().size, "asked about first, never a second reply under a new permlink")
        assertTrue(quick.current.conflict, "the text changed since: the user chooses")
    }

    /** Greptile and CodeRabbit on #3756: the sheet learns the editor's permlink when it is saved, before the broadcast. */
    @Test
    fun theSheetKnowsTheEditorsPermlinkBeforeItsBroadcastAnswers() = runTest {
        val w = World(this)
        w.posts["alice/root"] = entry("alice", "root", "Root", "root body")
        testScheduler.advanceUntilIdle()
        val parent = w.app.env.api.posts.getPost("alice", "root")!!
        val quick = w.app.env.replyModel(parent.key, parent)
        quick.setText("first thought")
        testScheduler.advanceUntilIdle()
        val editor = w.newPost(this, EditorArgs(EditorKind.REPLY, "alice", "root"))
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        w.broadcastAnswer = { gate.await(); FakeTransport.result(it, "{}") }
        editor.submit()
        testScheduler.advanceTimeBy(1_000)
        testScheduler.runCurrent()
        val link = field(w.ops().last(), 0, "permlink")
        assertEquals(link, quick.current.draftPermlink, "the permlink reached the sheet with its save")
        gate.complete(Unit)
        testScheduler.advanceUntilIdle()
    }

    /** CodeRabbit on #3756: Send right after the editor's failed send, while the sheet's own save still waits. */
    @Test
    fun aSendWhileTheSheetsSaveWaitsAsksAboutTheEditorsPermlinkFirst() = runTest {
        val w = World(this)
        w.posts["alice/root"] = entry("alice", "root", "Root", "root body")
        testScheduler.advanceUntilIdle()
        val parent = w.app.env.api.posts.getPost("alice", "root")!!
        val quick = w.app.env.replyModel(parent.key, parent)
        quick.setText("first thought")
        testScheduler.advanceUntilIdle()
        val editor = w.newPost(this, EditorArgs(EditorKind.REPLY, "alice", "root"))
        w.broadcastAnswer = { throw IllegalStateException("timeout") }
        // typed in the sheet (another pane): its save waits while the editor's send fails, and Send comes before it
        quick.setText("first thought, more")
        editor.submit()
        testScheduler.advanceTimeBy(EditorModel.LOCAL_SAVE_DELAY_MILLIS / 2)
        testScheduler.runCurrent()
        assertFalse(editor.current.isSending, "the editor's send is over")
        assertNull(editor.current.done, "the editor's send failed")
        val link = field(w.ops().last(), 0, "permlink")
        w.posts["$user/$link"] = replyEntry(link, "first thought")
        w.broadcastAnswer = { FakeTransport.result(it, "{}") }
        val sent = w.app.broadcasts().size
        quick.send()
        testScheduler.advanceUntilIdle()
        assertEquals(sent, w.app.broadcasts().size, "asked about the editor's permlink, never sent under a new one")
        assertTrue(quick.current.conflict)
    }

    /** CodeRabbit on #3756: a reload of a draft saved without a permlink keeps the one the sheet's failed send left. */
    @Test
    fun aReloadKeepsThePermlinkOfTheSheetsFailedSend() = runTest {
        val w = World(this)
        w.posts["alice/root"] = entry("alice", "root", "Root", "root body")
        testScheduler.advanceUntilIdle()
        val parent = w.app.env.api.posts.getPost("alice", "root")!!
        val quick = w.app.env.replyModel(parent.key, parent)
        quick.setText("first thought")
        w.broadcastAnswer = { throw IllegalStateException("timeout") }
        quick.send()
        testScheduler.advanceUntilIdle()
        val link = assertNotNull(quick.current.draftPermlink, "the failed send left its permlink")
        // the draft as a writer from before that send saved it: no permlink
        w.app.env.localDrafts.save(user, LocalDrafts.reply("alice", "root"), LocalDraft(body = "first thought", updated = 1))
        w.app.env.replyDraftWrittenElsewhere(parent.key)
        testScheduler.advanceUntilIdle()
        assertEquals(link, quick.current.draftPermlink, "kept until a send settles it")
    }

    // ---- fields ----

    @Test
    fun tagsFollowRnsRules() = runTest {
        val w = World(this)
        val m = w.newPost(this)
        m.setTagInput("Photo,")
        assertEquals(listOf("photo"), m.current.tags)
        m.setTagInput("#bees photo hive-125125 ")
        assertEquals(listOf("hive-125125", "photo", "bees"), m.current.tags, "the community tag goes first")
        assertEquals(listOf(EditorTags.DUPLICATE, EditorTags.COMMUNITY_SELECTED), w.toasts())
        testScheduler.advanceUntilIdle()
        assertEquals("Ecency", m.current.community?.title)
        m.setTagInput("un")
        assertEquals("un", m.current.tagInput)
        m.endTagEditing()
        assertEquals("un", m.current.tags.last())
        m.setTagInput("a-b-c ")
        assertEquals("Use one dash in each tag", m.current.tagWarning)
        m.removeTag("a-b-c")
        assertNull(m.current.tagWarning)
        m.setTagInput((1..8).joinToString(" ") { "t$it" } + " ")
        assertEquals("Only 10 tags allowed, remove some", m.current.tagWarning)
        m.setTitle("T")
        m.setBody("B", TextSelection(1))
        assertFalse(m.current.isFormValid, "more than 10 tags")
        m.removeTag("t8")
        m.removeTag("t7")
        assertTrue(m.current.isFormValid)
        // "My Blog" drops the community tag
        m.selectCommunity(null)
        assertFalse(m.current.tags.contains("hive-125125"))
    }

    @Test
    fun aDuplicatePastedAfterTheFieldClearedToastsOnce() = runTest {
        val w = World(this)
        val m = w.newPost(this)
        m.setTagInput("a ")
        assertEquals(emptyList(), w.toasts())
        // the field shows the cleared text: the next "a " is the user's, a real duplicate
        m.tagFieldShown("")
        m.setTagInput("a ")
        assertEquals(listOf(EditorTags.DUPLICATE), w.toasts())
        assertEquals("", m.current.tagInput)
        // a field still showing old text (not yet cleared) does not reset the guard
        m.setTagInput("b ")
        m.tagFieldShown("b ")
        m.setTagInput("b c")
        assertEquals("c", m.current.tagInput)
        assertEquals(emptyList(), w.toasts())
    }

    @Test
    fun aTagThatBecameAChipLeavesTheFieldAndIsNeverParsedAgain() = runTest {
        val w = World(this)
        val m = w.newPost(this)
        val before = m.current.tags
        m.setTagInput("a ")
        assertEquals("", m.current.tagInput)
        // the field still showed "a " when "b" was typed (it applies the cleared text a frame later)
        m.setTagInput("a b")
        assertEquals("b", m.current.tagInput)
        m.setTagInput("b ")
        assertEquals(before + listOf("a", "b"), m.current.tags)
        assertEquals(emptyList(), w.toasts(), "no duplicate toast for normal typing")
        // a removed tag pasted again right away is a new tag, not stale text
        m.removeTag("a")
        m.setTagInput("a ")
        assertEquals(before + listOf("b", "a"), m.current.tags)
        // a real duplicate: one toast, nothing added, the field cleared
        m.setTagInput("b")
        m.setTagInput("b ")
        assertEquals(listOf(EditorTags.DUPLICATE), w.toasts())
        assertEquals(before + listOf("b", "a"), m.current.tags)
        assertEquals("", m.current.tagInput)
        m.setTagInput("lastone")
        m.endTagEditing()
        assertEquals("lastone", m.current.tags.last())
        assertEquals("", m.current.tagInput)
    }

    /** Two places changed by the model before the field took over either (two pictures that arrived together): keys between them stay there. */
    @Test
    fun whatIsTypedBetweenTwoChangesOfTheModelStaysBetweenThem() = runTest {
        val w = World(this)
        val m = w.newPost(this)
        m.setBody("one two three", TextSelection(0, 3))
        val shown = m.current.bodyRevision
        m.bold()
        m.setSelection(TextSelection(12, 17))
        m.bold()
        assertEquals("**one** two **three**", m.current.body)
        m.setBody("one two! three", TextSelection(8), shown)
        assertEquals("**one** two! **three**", m.current.body)
        assertEquals(TextSelection(12), m.current.selection)
        // more keys than the bodies that are remembered, before the field took anything over
        for (n in 2..20) m.setBody("one two${"!".repeat(n)} three", TextSelection(7 + n), shown)
        assertEquals("**one** two${"!".repeat(20)} **three**", m.current.body)
        m.setBody(m.current.body + ".", TextSelection(m.current.body.length + 1), m.current.bodyRevision)
        assertEquals("**one** two${"!".repeat(20)} **three**.", m.current.body)
    }

    @Test
    fun toolbarActionsEditAtTheSelection() = runTest {
        val w = World(this)
        val m = w.newPost(this)
        m.setBody("hello world", TextSelection(6, 11))
        val revision = m.current.bodyRevision
        m.bold()
        assertEquals("hello **world**", m.current.body)
        assertEquals(TextSelection(15), m.current.selection)
        assertEquals(revision + 1, m.current.bodyRevision, "the field takes the model's text over")
        assertFalse(m.insertLink("x", "not a link", EditorFormats.LinkType.PLAIN))
        assertTrue(m.insertLink("Ecency", "https://ecency.com", EditorFormats.LinkType.PLAIN))
        assertEquals("hello **world**[Ecency](https://ecency.com)", m.current.body)
        m.setBody("hi @bo", TextSelection(6))
        assertEquals("bo", m.mentionQuery)
        m.insertUsername("bob")
        assertEquals("hi @bob ", m.current.body)
        assertEquals(2, m.current.wordsCount)
        m.clear()
        testScheduler.advanceUntilIdle()
        assertEquals("", m.current.body)
        assertTrue(w.storage.values.isEmpty())
    }

    private fun media(status: com.ecency.core.editor.MediaInsertStatus, url: String = "") =
        listOf(com.ecency.core.editor.MediaInsert(url = url, filename = "a.jpg", status = status))

    /** A key can reach the model before the field took over the text the model just wrote: both changes stay. */
    @Test
    fun aKeyThatComesWithAFinishedUploadKeepsThePicture() = runTest {
        val w = World(this)
        val m = w.newPost(this)
        m.setBody("Look: ", TextSelection(6), m.current.bodyRevision)
        m.insertMedia(media(com.ecency.core.editor.MediaInsertStatus.UPLOADING))
        // the field shows the placeholder, then the upload finishes under two keys and a moved caret
        val shown = m.current.bodyRevision
        val field = m.current.body
        m.insertMedia(media(com.ecency.core.editor.MediaInsertStatus.READY, "https://images.example/a.jpg"))
        val done = m.current.body
        assertTrue("https://images.example/a.jpg" in done)
        m.setBody(field + "s", TextSelection(field.length + 1), shown)
        m.setBody(field + "so", TextSelection(field.length + 2), shown)
        assertEquals(done + "so", m.current.body)
        assertEquals(TextSelection(done.length + 2), m.current.selection)
        assertTrue(m.current.bodyRevision > shown + 1, "the field takes both over")
        m.setBody(field + "so", TextSelection(2), shown)
        assertEquals(done + "so", m.current.body, "a caret that moved brings no old text back")
        assertEquals(TextSelection(2), m.current.selection)
        // the field caught up: its text is the text
        m.setBody("all new", TextSelection(7), m.current.bodyRevision)
        assertEquals("all new", m.current.body)
    }

    /** What nothing uploads any more is a broken picture for every reader: publishing asks first. */
    @Test
    fun aTextWithAnUnfinishedUploadIsNotPublishedUnasked() = runTest {
        val w = World(this)
        val m = w.newPost(this)
        w.fill(m, this)
        m.setBody("Before\n![](Uploading... a.jpg)\nafter", TextSelection(0))
        m.submit()
        testScheduler.advanceUntilIdle()
        assertTrue(m.current.uploadUnfinished)
        assertTrue(w.ops().isEmpty())
        m.dismissUploadUnfinished()
        assertFalse(m.current.uploadUnfinished)
        m.submit()
        m.publishWithoutUpload()
        testScheduler.advanceUntilIdle()
        assertFalse(m.current.uploadUnfinished)
        assertEquals("Before\nafter", field(w.ops().single(), 0, "body"))
    }

    private fun poll(end: String) = PollDraft(title = "Q?", choices = listOf("a", "b"), endTime = end)

    private fun pollEnd(ops: JsonArray) = Json.parseToJsonElement(field(ops, 0, "json_metadata")).jsonObject["end_time"]!!.jsonPrimitive.content.toLong()

    /** A poll that would be over when its post goes out asks for a new end; nothing is sent, nothing else changes. */
    @Test
    fun aPollThatWouldBeOverIsNotPublished() = runTest {
        // published now with an end that passed, or cannot be read; planned for a day after the end
        for ((end, planned) in listOf("2026-10-06T11:59:00.000Z" to null, "" to null, "2026-10-13T12:00:00.000Z" to "2026-10-14T10:00:00+02:00")) {
            val w = World(this)
            val m = w.newPost(this)
            w.fill(m, this)
            m.setPoll(poll(end))
            m.setSchedule(planned)
            m.submit()
            testScheduler.advanceUntilIdle()
            assertTrue(m.current.pollEnded, "end $end, planned $planned")
            assertNull(m.current.done)
            assertFalse(m.current.isSending)
            assertTrue(w.ops().isEmpty() && w.api.none { it.first == "schedules-add" })
            m.dismissPollEnded()
            assertFalse(m.current.pollEnded)
            // the sheet opens with a new end, a week after the post goes out; the rest of the poll as it was
            val again = m.current.pollToEdit(w.app.now)!!
            assertEquals(poll(if (planned == null) "2026-10-13T12:00:00.000Z" else "2026-10-21T08:00:00.000Z"), again)
            m.setPoll(again)
            m.submit()
            testScheduler.advanceUntilIdle()
            assertNotNull(m.current.done)
        }
        // a poll that is still open keeps its end
        val w = World(this)
        val m = w.newPost(this)
        w.fill(m, this)
        m.setPoll(poll("2026-10-06T12:30:00.000Z"))
        assertEquals("2026-10-06T12:30:00.000Z", m.current.pollToEdit(w.app.now)?.endTime)
        m.submit()
        testScheduler.advanceUntilIdle()
        assertEquals(1_791_289_800, pollEnd(w.ops().single()))
    }

    /** A post that may be out already is looked for first: the question is only for one that is still to be made. */
    @Test
    fun aPollThatEndedAfterALostAnswerDoesNotHideThePublishedPost() = runTest {
        for (landed in listOf(true, false)) {
            val w = World(this)
            val m = w.newPost(this)
            w.fill(m, this)
            m.setPoll(poll("2026-10-06T12:30:00.000Z"))
            w.broadcastAnswer = { req ->
                if (landed) w.land(req)
                throw IllegalStateException("timeout")
            }
            m.submit()
            testScheduler.advanceUntilIdle()
            assertNull(m.current.done)
            val sent = w.ops().size
            w.app.now += 60 * 60 * 1000
            m.submit()
            testScheduler.advanceUntilIdle()
            assertEquals(!landed, m.current.pollEnded, "landed: $landed")
            assertEquals(landed, m.current.done != null)
            assertEquals(sent, w.ops().size, "no second broadcast")
        }
    }

    /** A template's poll runs as long in the new post as it did in the template. */
    @Test
    fun aTemplatesPollKeepsItsLengthNotItsDate() = runTest {
        fun templateWith(end: String) = template("t1", meta = ""","poll":{"title":"Q?","choices":["a","b"],"endTime":"$end"}""")
        // the template was made on 6 October 2026, 10:00; it is used at 12:00 that day, or a month later
        for ((end, later, expected) in listOf(
            Triple("2026-10-09T10:00:00.000Z", 0L, "2026-10-09T12:00:00.000Z"),
            Triple("2026-10-09T10:00:00.000Z", 30L, "2026-11-08T12:00:00.000Z"),
            // over before the template was made, or no date: the usual week
            Triple("2026-10-01T10:00:00.000Z", 0L, "2026-10-13T12:00:00.000Z"),
            Triple("", 0L, "2026-10-13T12:00:00.000Z"),
        )) {
            val w = World(this)
            w.app.now += later * 24 * 60 * 60 * 1000
            w.drafts += templateWith(end)
            val m = w.newPost(this, EditorArgs(EditorKind.NEW_POST, templateId = "t1"))
            assertEquals(expected, m.current.poll?.endTime, "end $end, $later days later")
            assertEquals("Q?", m.current.poll?.title)
            // a saved draft keeps the date its author chose
            val draft = w.newPost(this, EditorArgs(EditorKind.NEW_POST, draftId = "t1"))
            assertEquals(end, draft.current.poll?.endTime)
        }
    }

    /** Published with "Reblog" on: the post counts as reblogged at once, before a node lists it. */
    @Test
    fun aPostRebloggedWithItsPublishingCountsAsReblogged() = runTest {
        val w = World(this)
        val m = w.newPost(this)
        w.fill(m, this)
        m.selectCommunity(EditorCommunity("hive-100001", "Test Community"))
        m.setReblog(true)
        m.submit()
        testScheduler.advanceUntilIdle()
        val done = m.current.done as EditorDone.Published
        assertEquals(true, w.app.env.recentPostChanges.isReblogged(done.author, com.ecency.core.api.model.PostKey(done.author, done.permlink)))
    }

    /** The trash button leaves an editor as a new one opens: no co-author, poll, planned time or reward of the old post. */
    @Test
    fun aClearedEditorIsAsANewOne() = runTest {
        val w = World(this)
        w.supportPercent = 5
        val m = w.newPost(this)
        testScheduler.advanceUntilIdle()
        val fresh = m.current
        w.fill(m, this)
        m.setReward(RewardType.DECLINE)
        m.setSchedule("2026-11-01T10:00:00+02:00")
        m.setReblog(true)
        m.setDescription("about it")
        m.setThumb("https://images.example/a.jpg")
        m.setPoll(PollDraft(title = "Old question?", choices = listOf("a", "b"), endTime = "2026-10-19T12:00:00.000Z"))
        assertNull(m.addBeneficiary("bob", 50))
        testScheduler.advanceUntilIdle()
        m.clear()
        testScheduler.advanceUntilIdle()
        assertEquals(fresh.copy(bodyRevision = m.current.bodyRevision), m.current)
        assertTrue(w.storage.values.isEmpty())
        w.fill(m, this, title = "Something else", body = "Other text")
        m.submit()
        testScheduler.advanceUntilIdle()
        val ops = w.ops().single()
        assertEquals("1000000.000 HBD", field(ops, 1, "max_accepted_payout"))
        assertEquals("""[[0,{"beneficiaries":[{"account":"ecency","weight":500}]}]]""", ops[1].jsonArray[1].jsonObject["extensions"].toString())
        assertFalse("Old question?" in field(ops, 0, "json_metadata"))
    }

    /** Clear with a saved draft open: the draft stays on the server as it is, what is written next is another post. */
    @Test
    fun whatIsWrittenAfterClearingASavedDraftIsAPostOfItsOwn() = runTest {
        val w = World(this)
        w.drafts += savedDraft("d9", "Saved draft")
        val args = EditorArgs(EditorKind.NEW_POST, draftId = "d9")
        w.app.env.session.awaitLoaded()
        w.app.env.localDrafts.save(user, LocalDrafts.NEW_POST, LocalDraft(title = "Unfinished", body = "my own words", updated = 1))
        val m = w.newPost(this, args)
        m.clear()
        testScheduler.advanceUntilIdle()
        // cleared and left: nothing to keep
        val untouched = w.newPost(this, args)
        assertEquals("body of Saved draft", untouched.current.body)
        untouched.close()
        m.setBody("another post", TextSelection(0))
        testScheduler.advanceUntilIdle()
        // the screen built again (the app lock, a new process) goes on with it
        m.close()
        val again = w.newPost(this, args)
        assertEquals("another post", again.current.body)
        assertNull(again.current.draftId)
        val list = w.app.env.draftsModel(0)
        list.start()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("another post" to args, "my own words" to EditorArgs(EditorKind.NEW_POST)), list.current.unsynced.map { it.draft.body to it.args })
        list.close()
        again.leave()
        testScheduler.advanceUntilIdle()
        again.close()
        assertEquals(listOf("body of Saved draft", "another post"), w.drafts.map { it["body"]!!.jsonPrimitive.content })
        // saved online now: the draft opens as itself, and the unfinished post was never touched
        assertEquals("body of Saved draft", w.newPost(this, args).current.body)
        assertEquals("my own words", w.app.env.localDrafts.load(user, LocalDrafts.NEW_POST)?.body)
    }

    /** Clear while the draft is being saved: that draft keeps the old text, and what is written next stays apart from it. */
    @Test
    fun clearingDuringADraftSaveKeepsWhatIsWrittenNextApart() = runTest {
        for (existing in listOf(false, true)) {
            val w = World(this)
            w.updateModified = "2026-10-06T12:00:00.000Z"
            if (existing) w.drafts += savedDraft("d9", "Saved draft")
            val m = w.newPost(this, EditorArgs(EditorKind.NEW_POST, draftId = if (existing) "d9" else ""))
            if (existing) m.setBody("changed", TextSelection(0)) else w.fill(m, this)
            val gate = CompletableDeferred<Unit>()
            w.app.authBackend.gate = { r -> if ("/drafts-" in r.url) gate.await() }
            m.saveDraft()
            // not until idle: the request would time out
            testScheduler.advanceTimeBy(1_000)
            m.clear()
            m.setBody("another post", TextSelection(0))
            testScheduler.advanceTimeBy(1_000)
            gate.complete(Unit)
            testScheduler.advanceUntilIdle()
            assertNull(m.current.draftId, "existing: $existing")
            assertEquals("another post", m.current.body)
            assertFalse(m.current.isDraftSaving || m.current.isDraftSaved)
            val list = w.app.env.localDrafts.unsynced(user)
            assertEquals(listOf("another post"), list.map { it.draft.body }, "still on the device, existing: $existing")
            assertFalse(list.single().draft.aheadOfServer)
            m.leave()
            testScheduler.advanceUntilIdle()
            assertEquals(listOf(if (existing) "changed" else "Hello world", "another post"), w.drafts.map { it["body"]!!.jsonPrimitive.content })
        }
    }

    /** Cleared during a save and left empty: no empty draft is made. */
    @Test
    fun clearingDuringADraftSaveAndLeavingMakesNoEmptyDraft() = runTest {
        val w = World(this)
        val m = w.newPost(this)
        w.fill(m, this)
        val gate = CompletableDeferred<Unit>()
        w.app.authBackend.gate = { r -> if ("/drafts-" in r.url) gate.await() }
        m.saveDraft()
        testScheduler.advanceTimeBy(1_000)
        m.clear()
        m.leave()
        gate.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("Hello world"), w.drafts.map { it["body"]!!.jsonPrimitive.content })
        // cleared before the save even began
        val w2 = World(this)
        val m2 = w2.newPost(this)
        w2.fill(m2, this)
        m2.saveDraft()
        m2.clear()
        testScheduler.advanceUntilIdle()
        assertTrue(w2.drafts.isEmpty())
        assertFalse(m2.current.isDraftSaving)
    }

    /**
     * A snippet or a link goes in at the caret and the caret ends after it, so what is inserted next (a gallery
     * image, another snippet) goes in after it. RN's applySnippet left the inserted text selected, and the next
     * insert then replaced it: the snippet was gone once an image went in.
     */
    @Test
    fun aSnippetOrALinkLeavesTheCaretAfterItAndTheNextInsertKeepsIt() = runTest {
        val w = World(this)
        val m = w.newPost(this)
        m.setBody("start", TextSelection(5))
        m.insertSnippet("Thanks for reading!")
        assertEquals("start\nThanks for reading!\n", m.current.body)
        assertEquals(TextSelection(m.current.body.length), m.current.selection)
        m.insertMedia(listOf(MediaInsert(url = "https://images.ecency.com/demo/one.jpg", status = MediaInsertStatus.READY)))
        assertEquals("start\nThanks for reading!\n\n![](https://images.ecency.com/demo/one.jpg)\n", m.current.body)
        // over a selection: the snippet replaces it, the caret after it
        m.setBody("one two", TextSelection(4, 7))
        m.insertSnippet("x")
        assertEquals("one \nx\n", m.current.body)
        assertEquals(TextSelection(7), m.current.selection)
        m.setBody("see ", TextSelection(4))
        assertTrue(m.insertLink("Ecency", "https://ecency.com", EditorFormats.LinkType.PLAIN))
        assertEquals(TextSelection(m.current.body.length), m.current.selection)
        m.insertSnippet("end")
        assertEquals("see [Ecency](https://ecency.com)\nend\n", m.current.body)
    }

    // ---- beneficiaries ----

    /** Post options lists every account that gets a share, before anything is signed, and that list goes out. */
    @Test
    fun theSharesShownAreTheSharesPublished() = runTest {
        val w = World(this)
        w.supportPercent = 5
        fun shares(m: EditorModel) = m.current.routes.associate { it.account to it.weight }
        suspend fun published(m: EditorModel): String {
            m.submit()
            testScheduler.advanceUntilIdle()
            return w.ops().single()[1].jsonArray[1].jsonObject["extensions"].toString()
        }
        val m = w.newPost(this)
        w.fill(m, this)
        assertEquals(mapOf("ecency" to 500), shares(m), "the saved support")
        assertEquals(9500, m.current.authorWeight)
        assertTrue(m.current.supportsEcency)
        m.setBody("Watch this: https://play.3speak.tv/embed?v=spike-alice/vid123", TextSelection(0))
        assertEquals(mapOf("threespeakfund" to 1100, "ecency" to 500), shares(m), "and the video service's")
        assertEquals(8400, m.current.authorWeight)
        // what is added joins what is shown
        assertEquals("Invalid percent", m.addBeneficiary("bob", 85), "more than the author has left")
        assertEquals("Beneficiary exists already", m.addBeneficiary("ecency", 1))
        assertNull(m.addBeneficiary("bob", 10))
        assertEquals(mapOf("threespeakfund" to 1100, "ecency" to 500, "bob" to 1000), shares(m))
        assertEquals("""[[0,{"beneficiaries":[{"account":"bob","weight":1000},{"account":"ecency","weight":500},{"account":"threespeakfund","weight":1100}]}]]""", published(m))
        m.close()

        // without the video its share is gone too; taking Ecency's row away leaves the rest
        val w2 = World(this)
        w2.supportPercent = 5
        val m2 = w2.newPost(this)
        w2.fill(m2, this)
        m2.setBody("Watch this: https://play.3speak.tv/embed?v=spike-alice/vid123", TextSelection(0))
        assertNull(m2.addBeneficiary("bob", 10))
        m2.setBody("no video any more", TextSelection(0))
        m2.removeBeneficiary("ecency")
        assertEquals(mapOf("bob" to 1000), shares(m2))
        assertFalse(m2.current.supportsEcency)
        // the chip turned off and on again
        m2.toggleSupport()
        assertEquals(mapOf("bob" to 1000, "ecency" to 500), shares(m2))
        m2.toggleSupport()
        testScheduler.advanceUntilIdle()
        assertEquals(mapOf("bob" to 1000), shares(m2))
        assertEquals(9000, m2.current.authorWeight)
    }

    @Test
    fun anAccountAddedTwiceAtOnceIsListedOnce() = runTest {
        val w = World(this)
        val m = w.newPost(this)
        val first = async { m.addBeneficiary("bob", 10) }
        val second = async { m.addBeneficiary("bob", 10) }
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(null, "Beneficiary exists already"), listOf(first.await(), second.await()))
        assertEquals(listOf(BeneficiaryRoute("bob", 1000)), m.current.beneficiaries)
    }

    /** The saved support could not be read when the editor opened: publishing reads it, as RN did. */
    @Test
    fun aSupportShareThatCouldNotBeReadIsReadWhenPublishing() = runTest {
        val w = World(this)
        w.supportPercent = 5
        w.apiDown = true
        val m = w.newPost(this)
        w.fill(m, this)
        assertTrue(m.current.routes.isEmpty())
        w.apiDown = false
        m.submit()
        testScheduler.advanceUntilIdle()
        assertEquals("""[[0,{"beneficiaries":[{"account":"ecency","weight":500}]}]]""", w.ops().single()[1].jsonArray[1].jsonObject["extensions"].toString())
    }

    @Test
    fun beneficiariesAndTheEcencySupportRoute() = runTest {
        val w = World(this)
        w.supportPercent = 5
        val m = w.newPost(this)
        w.fill(m, this)
        // untouched list: the saved support percent is injected at publish
        m.submit()
        testScheduler.advanceUntilIdle()
        assertEquals("""[[0,{"beneficiaries":[{"account":"ecency","weight":500}]}]]""", w.ops().single()[1].jsonArray[1].jsonObject["extensions"].toString())

        val w2 = World(this)
        w2.supportPercent = 5
        val m2 = w2.newPost(this)
        w2.fill(m2, this)
        assertEquals("Invalid username, please check and try again", m2.addBeneficiary("nobody", 10))
        assertEquals("Invalid percent", m2.addBeneficiary("bob", 0))
        assertEquals("Invalid percent", m2.addBeneficiary("bob", 101))
        assertNull(m2.addBeneficiary("@Bob", 10))
        assertEquals("Beneficiary exists already", m2.addBeneficiary("bob", 5))
        assertEquals("Beneficiary exists already", m2.addBeneficiary(user, 5))
        assertEquals(8500, m2.current.authorWeight)
        m2.removeBeneficiary("bob")
        m2.removeBeneficiary("ecency")
        assertTrue(m2.current.beneficiariesExplicit, "an emptied list is the author's choice")
        m2.submit()
        testScheduler.advanceUntilIdle()
        assertEquals("[]", w2.ops().single()[1].jsonArray[1].jsonObject["extensions"].toString(), "an explicit list is published as is: no injection")
    }

    @Test
    fun aSlowSupportSettingsLookupNeverBlocksPublishing() = runTest {
        val w = World(this)
        val gate = CompletableDeferred<Unit>()
        val m = w.newPost(this)
        w.fill(m, this)
        w.app.authBackend.rest = { r -> if (r.url.endsWith("/private-api/support-settings")) throw IllegalStateException("hangs") else null }
        m.submit()
        testScheduler.advanceUntilIdle()
        gate.complete(Unit)
        assertEquals("[]", w.ops().single()[1].jsonArray[1].jsonObject["extensions"].toString())
        assertNotNull(m.current.done)
    }

    // ---- drafts ----

    @Test
    fun publishWaitsForADraftSaveInFlight() = runTest {
        // RN #3527: a draft save that lands after the publish leaves a stray server draft
        val w = World(this)
        val gate = CompletableDeferred<Unit>()
        w.app.authBackend.gate = { r -> if (r.url.endsWith("/private-api/drafts-add")) gate.await() }
        val m = w.newPost(this)
        w.fill(m, this)
        m.saveDraft()
        // the request timeout runs on virtual time: only run what is due now while the answer is held back
        repeat(5) { testScheduler.runCurrent() }
        assertTrue(m.current.isDraftSaving)
        assertFalse(m.current.canSubmit)
        // review L9: the button says why it waits
        assertEquals(SAVING_DRAFT, m.current.submitLabel)
        m.submit()
        repeat(5) { testScheduler.runCurrent() }
        assertTrue(w.ops().isEmpty(), "nothing published while the save is in flight")
        assertFalse(m.current.isSending)
        gate.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertFalse(m.current.isDraftSaving)
        assertTrue(m.current.canSubmit)
        assertEquals("Publish", m.current.submitLabel)
        m.submit()
        testScheduler.advanceUntilIdle()
        assertEquals(1, w.ops().size)
        assertEquals(1, w.api.count { it.first == "drafts-add" })
    }

    @Test
    fun leavingWhileADraftSaveRunsMakesNoSecondDraft() = runTest {
        // review M4: leave() started its own save next to the running one: two server drafts
        val w = World(this)
        val gate = CompletableDeferred<Unit>()
        w.app.authBackend.gate = { r -> if (r.url.endsWith("/private-api/drafts-add")) gate.await() }
        val m = w.newPost(this)
        w.fill(m, this)
        m.saveDraft()
        repeat(5) { testScheduler.runCurrent() }
        assertTrue(m.current.isDraftSaving)
        m.leave()
        repeat(5) { testScheduler.runCurrent() }
        gate.complete(Unit)
        testScheduler.advanceUntilIdle()
        m.close()
        assertEquals(1, w.api.count { it.first == "drafts-add" }, "one draft")
        assertTrue(w.api.none { it.first == "drafts-update" }, "nothing changed after the save")
    }

    @Test
    fun leavingAfterEditsWhileADraftSaveRunsUpdatesThatDraft() = runTest {
        val w = World(this)
        val gate = CompletableDeferred<Unit>()
        w.app.authBackend.gate = { r -> if (r.url.endsWith("/private-api/drafts-add")) gate.await() }
        val m = w.newPost(this)
        w.fill(m, this)
        m.saveDraft()
        repeat(5) { testScheduler.runCurrent() }
        m.setBody("Hello world, more", TextSelection(17))
        m.leave()
        repeat(5) { testScheduler.runCurrent() }
        gate.complete(Unit)
        testScheduler.advanceUntilIdle()
        m.close()
        assertEquals(1, w.api.count { it.first == "drafts-add" })
        val update = w.api.single { it.first == "drafts-update" }.second
        assertEquals("Hello world, more", update["body"]!!.jsonPrimitive.content)
    }

    @Test
    fun leavingAfterAMetaOnlyChangeWhileADraftSaveRunsUpdatesThatDraft() = runTest {
        // delta review 2: a description, reward or tag change is part of the draft too
        val w = World(this)
        val gate = CompletableDeferred<Unit>()
        w.app.authBackend.gate = { r -> if (r.url.endsWith("/private-api/drafts-add")) gate.await() }
        val m = w.newPost(this)
        w.fill(m, this)
        m.saveDraft()
        repeat(5) { testScheduler.runCurrent() }
        m.setDescription("a new summary")
        m.leave()
        repeat(5) { testScheduler.runCurrent() }
        gate.complete(Unit)
        testScheduler.advanceUntilIdle()
        m.close()
        assertEquals(1, w.api.count { it.first == "drafts-add" })
        val update = w.api.single { it.first == "drafts-update" }.second
        assertEquals("a new summary", update["meta"]!!.jsonObject["description"]!!.jsonPrimitive.content)
    }

    /** #3802: words typed while a draft save runs are kept, and the editor is not said to be saved meanwhile. */
    @Test
    fun typingWhileADraftSaveRunsIsKeptAfterItAnswers() = runTest {
        val w = World(this)
        val gate = CompletableDeferred<Unit>()
        w.app.authBackend.gate = { r -> if (r.url.endsWith("/private-api/drafts-add")) gate.await() }
        val m = w.newPost(this)
        w.fill(m, this)
        m.saveDraft()
        repeat(5) { testScheduler.runCurrent() }
        m.setBody("Hello world, more", TextSelection(17))
        // the autosave writes the newer text on the device while the save is out
        testScheduler.advanceTimeBy(1_000)
        testScheduler.runCurrent()
        gate.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertFalse(m.current.isDraftSaved, "the newer text is not on the server yet")
        val id = m.current.draftId!!
        assertEquals("Hello world, more", w.app.env.localDrafts.load(user, LocalDrafts.draft(id))?.body, "the device copy, in the new draft's slot")
        m.leave()
        testScheduler.advanceUntilIdle()
        m.close()
        val update = w.api.single { it.first == "drafts-update" }.second
        assertEquals("Hello world, more", update["body"]!!.jsonPrimitive.content)
    }

    /** #3802: the same for an update of an open draft: its device copy with the newer words stays, and leaving sends them. */
    @Test
    fun typingWhileADraftUpdateRunsKeepsTheDeviceCopy() = runTest {
        val w = World(this)
        w.drafts += Json.parseToJsonElement("""{"_id":"d9","title":"Saved draft","body":"old body","tags":"a b","modified":"2026-10-06T11:00:00.000Z","meta":{}}""").jsonObject
        val gate = CompletableDeferred<Unit>()
        w.app.authBackend.gate = { r -> if (r.url.endsWith("/private-api/drafts-update")) gate.await() }
        val m = w.newPost(this, EditorArgs(EditorKind.NEW_POST, draftId = "d9"))
        testScheduler.advanceUntilIdle()
        m.setBody("new body", TextSelection(8))
        testScheduler.advanceUntilIdle()
        m.saveDraft()
        repeat(5) { testScheduler.runCurrent() }
        m.setBody("new body, more", TextSelection(14))
        testScheduler.advanceTimeBy(1_000)
        testScheduler.runCurrent()
        gate.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertFalse(m.current.isDraftSaved, "the newer text is not on the server yet")
        assertEquals("new body, more", w.app.env.localDrafts.load(user, LocalDrafts.draft("d9"))?.body, "the device copy")
        m.leave()
        testScheduler.advanceUntilIdle()
        m.close()
        assertEquals("new body, more", w.api.filter { it.first == "drafts-update" }.last().second["body"]!!.jsonPrimitive.content)
    }

    /** #3802: a tag still in the tag field (no space typed after it) is saved with the draft. */
    @Test
    fun aTagLeftInTheTagFieldIsSavedWithTheDraft() = runTest {
        val w = World(this)
        val m = w.newPost(this)
        w.fill(m, this)
        m.setTagInput("photography")
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("ecency", "test", "photography"), w.app.env.localDrafts.load(user, LocalDrafts.NEW_POST)?.tags, "the device copy")
        m.saveDraft()
        testScheduler.advanceUntilIdle()
        assertEquals("ecency test photography", w.api.single { it.first == "drafts-add" }.second["tags"]!!.jsonPrimitive.content)
        // typing on after the saved tag
        m.setTagInput("photography bees")
        m.leave()
        testScheduler.advanceUntilIdle()
        m.close()
        assertEquals("ecency test photography bees", w.api.single { it.first == "drafts-update" }.second["tags"]!!.jsonPrimitive.content)
    }

    /** #3802: Publish takes the tag still in the tag field as a tag. */
    @Test
    fun publishingTakesTheTagLeftInTheTagField() = runTest {
        val w = World(this)
        val m = w.newPost(this)
        w.fill(m, this)
        m.setTagInput("photography")
        m.submit()
        testScheduler.advanceUntilIdle()
        val meta = Json.parseToJsonElement(field(w.ops().single(), 0, "json_metadata")).jsonObject
        assertEquals(listOf("ecency", "test", "photography"), meta["tags"]!!.jsonArray.map { it.jsonPrimitive.content })
    }

    /** #3802: options changed on the load error write nothing, so Retry still finds no copy and shows the error. */
    @Test
    fun optionsChangedOnTheLoadErrorLeaveNoEmptyCopyBehind() = runTest {
        val w = World(this)
        w.draftsListDown = true
        val m = w.newPost(this, EditorArgs(EditorKind.NEW_POST, draftId = "d9"))
        testScheduler.advanceUntilIdle()
        m.setReward(RewardType.POWER_UP)
        m.setDescription("a summary")
        testScheduler.advanceUntilIdle()
        assertEquals("", m.current.description, "nothing changes on the load error")
        assertNull(w.app.env.localDrafts.load(user, LocalDrafts.draft("d9")), "nothing written for the unread draft")
        m.retryLoad()
        testScheduler.advanceUntilIdle()
        assertTrue(m.current.showsLoadError, "still the load error")
        m.close()
    }

    /** #3802 (review): an option changed while the draft still loads is not written when the load then fails. */
    @Test
    fun anOptionChangedWhileTheDraftLoadsIsNotWrittenWhenTheLoadFails() = runTest {
        val w = World(this)
        w.draftsListDown = true
        val m = w.app.env.editorModel(EditorArgs(EditorKind.NEW_POST, draftId = "d9"))
        m.start()
        // before the load has run: the editor still loads
        assertTrue(m.current.loading)
        m.setDescription("a summary")
        assertEquals("a summary", m.current.description)
        testScheduler.advanceUntilIdle()
        assertTrue(m.current.showsLoadError)
        m.leave()
        m.close()
        testScheduler.advanceUntilIdle()
        assertNull(w.app.env.localDrafts.load(user, LocalDrafts.draft("d9")), "nothing written for the unread draft")
    }

    /** #3802: a draft whose read fails opens on the load error, never as an empty editor that leaving writes over it. */
    @Test
    fun aDraftThatFailedToLoadShowsTheErrorAndIsNeverOverwritten() = runTest {
        val w = World(this)
        w.drafts += Json.parseToJsonElement("""{"_id":"d9","title":"Saved draft","body":"old body","tags":"a b","modified":"2026-10-06T11:00:00.000Z","meta":{}}""").jsonObject
        w.draftsListDown = true
        val m = w.newPost(this, EditorArgs(EditorKind.NEW_POST, draftId = "d9"))
        testScheduler.advanceUntilIdle()
        assertTrue(m.current.showsLoadError, "the load error, with Retry")
        m.leave()
        testScheduler.advanceUntilIdle()
        assertTrue(w.api.none { it.first == "drafts-update" || it.first == "drafts-add" }, "${w.api.map { it.first }}")
        w.draftsListDown = false
        m.retryLoad()
        testScheduler.advanceUntilIdle()
        assertFalse(m.current.showsLoadError)
        assertEquals("old body", m.current.body)
        m.close()
    }

    /** #3802 (review): a drafts list that answers but cannot be read is a failed read, never an empty one. */
    @Test
    fun anUnreadableDraftsListShowsTheLoadError() = runTest {
        val w = World(this)
        w.drafts += Json.parseToJsonElement("""{"_id":"d9","title":"Saved draft","body":"old body","tags":"a b","modified":"2026-10-06T11:00:00.000Z","meta":{}}""").jsonObject
        w.draftsListBody = """{"error":"not a list"}"""
        val m = w.newPost(this, EditorArgs(EditorKind.NEW_POST, draftId = "d9"))
        assertTrue(m.current.showsLoadError, "${m.current.error}")
        m.close()
    }

    /** #3802 (review): words a save answered behind win when the draft opens again, whatever the server's time says. */
    @Test
    fun aReopenedDraftKeepsTheWordsASaveAnsweredBehind() = runTest {
        val w = World(this)
        w.drafts += Json.parseToJsonElement("""{"_id":"d9","title":"Saved draft","body":"old body","tags":"a b","modified":"2026-10-06T11:00:00.000Z","meta":{}}""").jsonObject
        w.updateModified = "2099-01-01T00:00:00.000Z"
        val gate = CompletableDeferred<Unit>()
        w.app.authBackend.gate = { r -> if (r.url.endsWith("/private-api/drafts-update")) gate.await() }
        val m = w.newPost(this, EditorArgs(EditorKind.NEW_POST, draftId = "d9"))
        m.setBody("new body", TextSelection(8))
        testScheduler.advanceUntilIdle()
        m.saveDraft()
        repeat(5) { testScheduler.runCurrent() }
        m.setBody("new body, more", TextSelection(14))
        testScheduler.advanceTimeBy(1_000)
        testScheduler.runCurrent()
        gate.complete(Unit)
        testScheduler.advanceUntilIdle()
        // the app is closed without leaving the editor (killed): the device copy is all that holds the newer words
        m.close()
        testScheduler.advanceUntilIdle()
        val again = w.newPost(this, EditorArgs(EditorKind.NEW_POST, draftId = "d9"))
        assertEquals("new body, more", again.current.body)
        again.close()
    }

    /** #3802 (review, Codex): a title-only draft a save answered behind keeps its newer title on reopen. */
    @Test
    fun aTitleOnlyDraftASaveAnsweredBehindKeepsItsTitle() = runTest {
        val w = World(this)
        w.drafts += Json.parseToJsonElement("""{"_id":"d8","title":"Old title","body":"","tags":"a","modified":"2026-10-06T11:00:00.000Z","meta":{}}""").jsonObject
        w.updateModified = "2099-01-01T00:00:00.000Z"
        val gate = CompletableDeferred<Unit>()
        w.app.authBackend.gate = { r -> if (r.url.endsWith("/private-api/drafts-update")) gate.await() }
        val m = w.newPost(this, EditorArgs(EditorKind.NEW_POST, draftId = "d8"))
        m.setTitle("New title")
        testScheduler.advanceUntilIdle()
        m.saveDraft()
        repeat(5) { testScheduler.runCurrent() }
        m.setTitle("Newer title")
        testScheduler.advanceTimeBy(1_000)
        testScheduler.runCurrent()
        gate.complete(Unit)
        testScheduler.advanceUntilIdle()
        m.close()
        testScheduler.advanceUntilIdle()
        val again = w.newPost(this, EditorArgs(EditorKind.NEW_POST, draftId = "d8"))
        assertEquals("Newer title", again.current.title)
        again.close()
    }

    /** #3802 (review, Codex): Publish takes a one-letter tag left in the field, as the draft saved it. */
    @Test
    fun publishingTakesAOneLetterTagLeftInTheField() = runTest {
        val w = World(this)
        val m = w.newPost(this)
        w.fill(m, this)
        m.setTagInput("x")
        m.submit()
        testScheduler.advanceUntilIdle()
        val meta = Json.parseToJsonElement(field(w.ops().single(), 0, "json_metadata")).jsonObject
        assertEquals(listOf("ecency", "test", "x"), meta["tags"]!!.jsonArray.map { it.jsonPrimitive.content })
    }

    /** #3802 (review, Greptile, CodeRabbit): an edit while Publish waits for the community cancels that Publish. */
    @Test
    fun anEditWhileTheCommunityIsReadCancelsPublish() = runTest {
        val w = World(this)
        val m = w.newPost(this)
        m.setTitle("My first post")
        m.setBody("Hello world", TextSelection(11))
        m.setTagInput("hive-125125")
        testScheduler.advanceUntilIdle()
        w.communityGate = CompletableDeferred()
        m.submit()
        repeat(10) { testScheduler.runCurrent() }
        m.setBody("Hello world, edited after Publish", TextSelection(33))
        w.communityGate!!.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertTrue(w.ops().isEmpty(), "what was confirmed changed: nothing is sent")
        m.close()
    }

    /** #3802 (review, owner/Codex): a row whose id is not a string makes an absent draft a failed read, not a blank one. */
    @Test
    fun aRowWithANumberForAnIdMakesAnAbsentDraftAFailedRead() = runTest {
        val w = World(this)
        w.draftsListBody = """[{"_id":123,"title":"Other","body":"x","tags":"","modified":"2026-10-06T11:00:00.000Z"}]"""
        val m = w.newPost(this, EditorArgs(EditorKind.NEW_POST, draftId = "d9"))
        assertTrue(m.current.showsLoadError)
        m.close()
    }

    /** #3802 (review, owner/Codex): a draft cleared while its save ran stays cleared when it opens again. */
    @Test
    fun aDraftClearedWhileItsSaveRanStaysClearedOnReopen() = runTest {
        val w = World(this)
        w.drafts += Json.parseToJsonElement("""{"_id":"d9","title":"Saved draft","body":"old body","tags":"a b","modified":"2026-10-06T11:00:00.000Z","meta":{}}""").jsonObject
        w.updateModified = "2099-01-01T00:00:00.000Z"
        val gate = CompletableDeferred<Unit>()
        w.app.authBackend.gate = { r -> if (r.url.endsWith("/private-api/drafts-update")) gate.await() }
        val m = w.newPost(this, EditorArgs(EditorKind.NEW_POST, draftId = "d9"))
        m.setBody("new body", TextSelection(8))
        testScheduler.advanceUntilIdle()
        m.saveDraft()
        repeat(5) { testScheduler.runCurrent() }
        m.setTitle("")
        m.setBody("", TextSelection(0))
        m.removeTag("a")
        m.removeTag("b")
        testScheduler.advanceTimeBy(1_000)
        testScheduler.runCurrent()
        gate.complete(Unit)
        testScheduler.advanceUntilIdle()
        m.close()
        testScheduler.advanceUntilIdle()
        val again = w.newPost(this, EditorArgs(EditorKind.NEW_POST, draftId = "d9"))
        assertEquals("", again.current.body)
        assertEquals("", again.current.title)
        again.close()
    }

    /** #3802 (review, Codex): a schedule chosen while Publish waits for the community cancels that Publish too. */
    @Test
    fun aScheduleChosenWhileTheCommunityIsReadCancelsPublish() = runTest {
        val w = World(this)
        val m = w.newPost(this)
        m.setTitle("My first post")
        m.setBody("Hello world", TextSelection(11))
        m.setTagInput("hive-125125")
        testScheduler.advanceUntilIdle()
        w.communityGate = CompletableDeferred()
        m.submit()
        repeat(10) { testScheduler.runCurrent() }
        m.setSchedule("2027-01-01T10:00:00")
        w.communityGate!!.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertTrue(w.ops().isEmpty())
        assertTrue(w.api.none { it.first == "schedules-add" }, "${w.api.map { it.first }}")
        m.close()
    }

    /** #3802 (review, CodeRabbit): an unreadable row elsewhere in the list does not block the draft's own row. */
    @Test
    fun anUnreadableRowElsewhereDoesNotBlockTheDraft() = runTest {
        val w = World(this)
        w.draftsListBody = """[null, {"_id":"d9","title":"Saved draft","body":"old body","tags":"a b","modified":"2026-10-06T11:00:00.000Z","meta":{}}]"""
        val m = w.newPost(this, EditorArgs(EditorKind.NEW_POST, draftId = "d9"))
        assertEquals("old body", m.current.body)
        assertFalse(m.current.showsLoadError)
        m.close()
    }

    /** #3802 (review, CodeRabbit): a tag at the field's full length is saved too. */
    @Test
    fun aFullLengthTagLeftInTheFieldIsSaved() = runTest {
        val w = World(this)
        val m = w.newPost(this)
        w.fill(m, this)
        val long = "a".repeat(com.ecency.core.editor.EditorTags.MAX_INPUT_LENGTH)
        m.setTagInput(long)
        m.saveDraft()
        testScheduler.advanceUntilIdle()
        assertEquals("ecency test $long", w.api.single { it.first == "drafts-add" }.second["tags"]!!.jsonPrimitive.content)
        m.close()
    }

    /** #3802 (review): the support chip changes nothing on a draft's load error, the account's default included. */
    @Test
    fun theSupportChipChangesNothingOnALoadError() = runTest {
        val w = World(this)
        w.draftsListDown = true
        val m = w.newPost(this, EditorArgs(EditorKind.NEW_POST, draftId = "d9"))
        assertTrue(m.current.showsLoadError)
        m.toggleSupport()
        testScheduler.advanceUntilIdle()
        assertTrue(w.api.none { it.first == "support-settings-update" }, "${w.api.map { it.first }}")
        m.close()
    }

    /** #3802 (review): a one-letter tag left in the field is saved, as one typed with a space is. */
    @Test
    fun aOneLetterTagLeftInTheFieldIsSaved() = runTest {
        val w = World(this)
        val m = w.newPost(this)
        w.fill(m, this)
        m.setTagInput("x")
        m.saveDraft()
        testScheduler.advanceUntilIdle()
        assertEquals("ecency test x", w.api.single { it.first == "drafts-add" }.second["tags"]!!.jsonPrimitive.content)
        m.close()
    }

    /** #3802 (review): Publish waits for the community of a tag it commits, so the community's rules apply. */
    @Test
    fun publishWaitsForTheCommunityOfATagLeftInTheField() = runTest {
        val w = World(this)
        val m = w.newPost(this)
        m.setTitle("My first post")
        m.setBody("Hello world", TextSelection(11))
        m.setTagInput("hive-125125")
        testScheduler.advanceUntilIdle()
        w.communityGate = CompletableDeferred()
        m.submit()
        repeat(10) { testScheduler.runCurrent() }
        assertTrue(w.ops().isEmpty(), "nothing is sent while the community is read")
        w.communityGate!!.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertEquals("hive-125125", m.current.community?.name)
        assertEquals("hive-125125", field(w.ops().single(), 0, "parent_permlink"))
        m.close()
    }

    /** #3802 (review): a device copy a refused move left behind goes with the next save that answers in step. */
    @Test
    fun aCopyARefusedMoveLeftIsRemovedByTheNextSave() = runTest {
        val w = World(this)
        val gate = CompletableDeferred<Unit>()
        w.app.authBackend.gate = { r -> if (r.url.endsWith("/private-api/drafts-add")) gate.await() }
        val m = w.newPost(this)
        w.fill(m, this)
        m.saveDraft()
        repeat(5) { testScheduler.runCurrent() }
        m.setBody("Hello world, more", TextSelection(17))
        testScheduler.advanceTimeBy(1_000)
        testScheduler.runCurrent()
        var refuse = true
        w.app.env.draftStorage = object : DraftStorage by w.storage {
            override fun write(account: String, slot: String, value: String?) {
                if (refuse && value != null && slot == LocalDrafts.draft("d1")) throw IllegalStateException("disk full")
                w.storage.write(account, slot, value)
            }
        }
        gate.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertEquals("d1", m.current.draftId)
        assertTrue(w.storage.values.containsKey(LocalDrafts.key(user, LocalDrafts.NEW_POST)), "the refused move keeps the old copy")
        refuse = false
        m.saveDraft()
        testScheduler.advanceUntilIdle()
        assertTrue(m.current.isDraftSaved)
        assertFalse(w.storage.values.containsKey(LocalDrafts.key(user, LocalDrafts.NEW_POST)), "the old copy goes with the save in step")
        m.close()
    }

    /** Sentry ECENCY-MOBILE-3R2: saving a draft deleted elsewhere (web, another phone) failed with a 404 every time. */
    @Test
    fun aDraftDeletedElsewhereIsSavedAsANewDraft() = runTest {
        val w = World(this)
        w.drafts += Json.parseToJsonElement("""{"_id":"d9","title":"Saved draft","body":"old body","tags":"a b","modified":"2026-10-06T11:00:00.000Z","meta":{}}""").jsonObject
        val m = w.newPost(this, EditorArgs(EditorKind.NEW_POST, draftId = "d9"))
        w.drafts.clear() // deleted on the web meanwhile
        m.setBody("new body", TextSelection(8))
        testScheduler.advanceUntilIdle()
        w.toasts()
        m.saveDraft()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("Draft Saved"), w.toasts())
        val add = w.api.single { it.first == "drafts-add" }.second
        assertEquals("new body", add["body"]!!.jsonPrimitive.content)
        val created = w.drafts.single()["_id"]!!.jsonPrimitive.content
        assertEquals(created, m.current.draftId, "the next save updates the new draft")
        assertTrue(m.current.isDraftSaved)
        assertTrue(w.storage.values.isEmpty(), "the local copy of the gone draft became the new one")
        // and the next save is an update of it, not one more new draft
        m.setBody("newer body", TextSelection(10))
        testScheduler.advanceUntilIdle()
        m.saveDraft()
        testScheduler.advanceUntilIdle()
        assertEquals(1, w.api.count { it.first == "drafts-add" })
        val update = w.api.last { it.first == "drafts-update" }.second
        assertEquals(created, update["id"]!!.jsonPrimitive.content)
        assertEquals("newer body", update["body"]!!.jsonPrimitive.content)
        m.close()
    }

    /** PR review: a 404 from a broken update route, with the draft still on the server, never makes a second draft. */
    @Test
    fun aBrokenUpdateRouteNeverDuplicatesAnExistingDraft() = runTest {
        val w = World(this)
        w.drafts += Json.parseToJsonElement("""{"_id":"d9","title":"Saved draft","body":"old body","tags":"a b","modified":"2026-10-06T11:00:00.000Z","meta":{}}""").jsonObject
        val m = w.newPost(this, EditorArgs(EditorKind.NEW_POST, draftId = "d9"))
        w.draftUpdateStatus = 404
        w.toasts()
        val shown = listOf("one", "two").map { body ->
            m.setBody(body, TextSelection(body.length))
            testScheduler.advanceUntilIdle()
            m.saveDraft()
            testScheduler.advanceUntilIdle()
            w.toasts()
        }
        assertTrue(w.api.none { it.first == "drafts-add" }, "the draft is still there: no replacement")
        assertEquals(listOf(listOf("Failed to save draft"), listOf("Failed to save draft")), shown)
        assertEquals("d9", m.current.draftId)
        m.close()
    }

    /** PR review: an unreadable drafts list confirms nothing; with the update's 404 the save fails, no second draft. */
    @Test
    fun anUnreadableDraftsListNeverConfirmsADraftGone() = runTest {
        val w = World(this)
        w.drafts += Json.parseToJsonElement("""{"_id":"d9","title":"Saved draft","body":"old body","tags":"a b","modified":"2026-10-06T11:00:00.000Z","meta":{}}""").jsonObject
        val m = w.newPost(this, EditorArgs(EditorKind.NEW_POST, draftId = "d9"))
        w.draftUpdateStatus = 404
        for (body in listOf("not json", "{}", "[null]", "[{\"title\":\"no id\"}]")) {
            w.draftsListBody = body
            m.setBody("text $body", TextSelection(1))
            testScheduler.advanceUntilIdle()
            w.toasts()
            m.saveDraft()
            testScheduler.advanceUntilIdle()
            assertEquals(listOf("Failed to save draft"), w.toasts(), body)
        }
        assertTrue(w.api.none { it.first == "drafts-add" }, "no replacement on an unreadable list")
        m.close()
    }

    /** PR review (P2): a replacement that failed to be created is tried again by the next save. */
    @Test
    fun aFailedReplacementIsTriedAgainByTheNextSave() = runTest {
        val w = World(this)
        w.drafts += Json.parseToJsonElement("""{"_id":"d9","title":"Saved draft","body":"old body","tags":"a b","modified":"2026-10-06T11:00:00.000Z","meta":{}}""").jsonObject
        val m = w.newPost(this, EditorArgs(EditorKind.NEW_POST, draftId = "d9"))
        w.drafts.clear() // deleted on the web
        w.draftAddStatus = 503
        m.setBody("new body", TextSelection(8))
        testScheduler.advanceUntilIdle()
        w.toasts()
        m.saveDraft()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("Failed to save draft"), w.toasts())
        w.draftAddStatus = null // the server is back
        m.saveDraft()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("Draft Saved"), w.toasts())
        assertEquals(1, w.drafts.size)
        assertEquals(w.drafts.single()["_id"]!!.jsonPrimitive.content, m.current.draftId)
        m.close()
    }

    @Test
    fun anotherDraftUpdateFailureIsStillAFailure() = runTest {
        val w = World(this)
        w.drafts += Json.parseToJsonElement("""{"_id":"d9","title":"Saved draft","body":"old body","tags":"a b","modified":"2026-10-06T11:00:00.000Z","meta":{}}""").jsonObject
        val m = w.newPost(this, EditorArgs(EditorKind.NEW_POST, draftId = "d9"))
        w.draftUpdateStatus = 500
        m.setBody("new body", TextSelection(8))
        testScheduler.advanceUntilIdle()
        w.toasts()
        m.saveDraft()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("Failed to save draft"), w.toasts())
        assertTrue(w.api.none { it.first == "drafts-add" }, "a server error never makes a second draft")
        assertEquals("d9", m.current.draftId)
        m.close()
    }

    @Test
    fun aDraftSaveThatFailsAfterALogoutSaysNothing() = runTest {
        // delta review 3: "Failed to save draft" landed on the next screen after a logout
        val w = World(this)
        val gate = CompletableDeferred<Unit>()
        w.app.authBackend.gate = { r -> if (r.url.endsWith("/private-api/drafts-add")) { gate.await(); throw IllegalStateException("gone") } }
        val m = w.newPost(this)
        w.fill(m, this)
        w.toasts()
        m.saveDraft()
        repeat(5) { testScheduler.runCurrent() }
        w.app.env.session.logout(user)
        repeat(5) { testScheduler.runCurrent() }
        gate.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertTrue("Failed to save draft" !in w.toasts())
        m.close()
    }

    @Test
    fun leavingSavesAServerDraftAndOpeningItLoadsItsMeta() = runTest {
        val w = World(this)
        val m = w.newPost(this)
        w.fill(m, this)
        m.setReward(RewardType.DECLINE)
        m.setDescription("short one")
        m.setPoll(PollDraft(title = "Q?", choices = listOf("a", "b"), endTime = "2026-10-19T12:00:00.000Z"))
        assertNull(m.addBeneficiary("bob", 10))
        m.leave()
        testScheduler.advanceUntilIdle()
        m.close()
        val add = w.api.single { it.first == "drafts-add" }.second
        assertEquals("ecency test", add["tags"]!!.jsonPrimitive.content, "tags as RN's space-joined string")
        val meta = add["meta"]!!.jsonObject
        assertEquals("dp", meta["rewardType"]!!.jsonPrimitive.content)
        assertEquals("short one", meta["description"]!!.jsonPrimitive.content)
        assertEquals("Q?", meta["poll"]!!.jsonObject["title"]!!.jsonPrimitive.content)
        assertEquals("""[{"account":"bob","weight":1000}]""", meta["beneficiaries"].toString())
        assertEquals(listOf("Draft Saved"), w.toasts())
        assertTrue(w.storage.values.isEmpty(), "the id-less local copy became the server draft")

        val opened = w.newPost(this, EditorArgs(EditorKind.NEW_POST, draftId = "d1"))
        assertEquals("My first post", opened.current.title)
        assertEquals(RewardType.DECLINE, opened.current.reward)
        assertEquals("short one", opened.current.description)
        assertEquals("Q?", opened.current.poll?.title)
        assertEquals(1000, opened.current.beneficiaries.single().weight)
        assertTrue(opened.current.beneficiariesExplicit)
        // publishing from a saved draft reports its id, so the UI can offer to delete it
        opened.submit()
        testScheduler.advanceUntilIdle()
        assertEquals(EditorDone.Published(user, "my-first-post", "d1"), opened.current.done)
        assertEquals("poll", Json.parseToJsonElement(field(w.ops().single(), 0, "json_metadata")).jsonObject["content_type"]!!.jsonPrimitive.content)
        opened.deletePublishedDraft()
        testScheduler.advanceUntilIdle()
        assertTrue(w.drafts.isEmpty())
    }

    @Test
    fun aSavedDraftOpenedPublishesWithTheBeneficiariesTheAuthorAddedAfterOpeningIt() = runTest {
        val w = World(this)
        w.drafts += Json.parseToJsonElement("""{"_id":"d9","title":"Saved draft","body":"Body with ![](https://images.example/a.jpg) image","tags":"hive-125125 ecency","tags_arr":["hive-125125","ecency"],"created":"2026-10-06T10:00:00.000Z","modified":"2026-10-06T11:00:00.000Z","meta":{"image":["https://images.example/a.jpg"],"tags":"hive-125125 ecency","rewardType":"sp","description":"d","beneficiaries":[]}}""").jsonObject
        val m = w.newPost(this, EditorArgs(EditorKind.NEW_POST, draftId = "d9"))
        assertEquals("Saved draft", m.current.title)
        assertEquals(listOf("hive-125125", "ecency"), m.current.tags)
        assertTrue(m.current.canSubmit)
        assertNull(m.addBeneficiary("bob", 10))
        assertEquals(listOf(BeneficiaryRoute("bob", 1000)), m.current.beneficiaries)
        m.submit()
        testScheduler.advanceUntilIdle()
        assertEquals(EditorDone.Published(user, "saved-draft", "d9"), m.current.done, w.toasts().toString())
        val options = w.ops().single()[1].jsonArray[1].jsonObject["extensions"].toString()
        assertTrue(options.contains("bob"), options)
    }

    @Test
    fun aNewerLocalCopyWinsOverTheServerDraftAndDeadPlaceholdersAreSwept() = runTest {
        val w = World(this)
        w.drafts += Json.parseToJsonElement("""{"_id":"d7","title":"Server","body":"server body","tags":"a b","modified":"2026-10-06T11:00:00.000Z","meta":{}}""").jsonObject
        LocalDrafts(w.storage, w.app.env.dispatchers) { w.app.env.prefs }.save(
            user, LocalDrafts.draft("d7"),
            LocalDraft(title = "Local", body = "typed offline\n![](Uploading... a.jpg)\nmore", tags = listOf("a"), updated = TestApp.NOW, caret = 5),
        )
        val m = w.newPost(this, EditorArgs(EditorKind.NEW_POST, draftId = "d7"))
        assertEquals("Local", m.current.title)
        assertEquals("typed offline\nmore", m.current.body)
        assertEquals(TextSelection(5), m.current.selection, "the caret is restored")
    }

    private val sharedPoll = PollDraft(title = "Tea?", choices = listOf("Yes", "No"), endTime = "2026-10-20T10:00:00.000Z")

    /** The server's draft "d1" with a share of bob's, a poll and an AI disclosure, and a newer copy of it on the device. */
    private fun kotlinx.coroutines.test.TestScope.draftWithShares(copyOf: String?): World = World(this).also { w ->
        val meta = """{"beneficiaries":[{"account":"$user","weight":9000},{"account":"bob","weight":1000}],"poll":${LocalDraft.pollJson(sharedPoll)},"ai_tools":{"writing_edit":true}}"""
        w.drafts += Json.parseToJsonElement("""{"_id":"d1","title":"Server","body":"server body","tags":"a","modified":"2026-10-01T11:00:00.000Z","meta":$meta}""").jsonObject
        w.storage.write(user, LocalDrafts.draft("d1"), LocalDraft(title = "Mine", body = "my newer words", updated = TestApp.NOW, draftId = copyOf).encode())
    }

    /**
     * A copy the update brought from the RN app without the draft's shares and poll ([LocalDraft.draftId] is null): both
     * come from the server's draft with the newer text.
     */
    @Test
    fun aCopyOfTheRnAppKeepsTheServerDraftsSharesAndPoll() = runTest {
        val ways = mapOf<String, (World) -> EditorModel>(
            "opened" to { w -> w.newPost(this, EditorArgs(EditorKind.NEW_POST, draftId = "d1")) },
            "offered" to { w -> w.newPost(this).also { it.loadRecentDraft() } },
        )
        for ((way, how) in ways) {
            val w = draftWithShares(copyOf = null)
            val m = how(w)
            testScheduler.advanceUntilIdle()
            assertEquals("my newer words", m.current.body, way)
            assertEquals(listOf(BeneficiaryRoute("bob", 1000)), m.current.beneficiaries, way)
            assertEquals(sharedPoll, m.current.poll, way)
            m.setTitle("Mine too")
            m.saveLocal()
            val kept = w.app.env.localDrafts.load(user, LocalDrafts.draft("d1"))!!
            assertEquals(listOf<Any?>(listOf(BeneficiaryRoute("bob", 1000)), sharedPoll, listOf("writing_edit"), "d1"), listOf(kept.beneficiaries, kept.poll, kept.aiTools, kept.draftId), way)
            m.close()
            // this app's own copy says what its author chose, also when that is nothing
            val own = how(draftWithShares(copyOf = "d1"))
            testScheduler.advanceUntilIdle()
            assertEquals("my newer words", own.current.body, way)
            assertEquals(emptyList(), own.current.beneficiaries, way)
            assertNull(own.current.poll, way)
            own.close()
        }
    }

    /** The server cannot be asked: the load error with Retry, never the text without its shares, which would pay its author alone. */
    @Test
    fun aCopyOfTheRnAppWaitsForTheServerDraftsShares() = runTest {
        val w = draftWithShares(copyOf = null)
        w.apiDown = true
        val m = w.newPost(this, EditorArgs(EditorKind.NEW_POST, draftId = "d1"))
        testScheduler.advanceUntilIdle()
        assertTrue(m.current.draftLoadFailed)
        w.apiDown = false
        m.retryLoad()
        testScheduler.advanceUntilIdle()
        assertEquals("my newer words", m.current.body)
        assertEquals(listOf(BeneficiaryRoute("bob", 1000)), m.current.beneficiaries)
        m.close()
        // the draft is gone from the server: the copy is all there is
        val gone = draftWithShares(copyOf = null).also { it.drafts.clear() }
        val alone = gone.newPost(this, EditorArgs(EditorKind.NEW_POST, draftId = "d1"))
        testScheduler.advanceUntilIdle()
        assertEquals("my newer words", alone.current.body)
        assertEquals("d1", alone.current.draftId)
        alone.close()
    }

    @Test
    fun anEmptyEditorOffersTheMostRecentDraftButNeverATemplate() = runTest {
        val w = World(this)
        w.drafts += Json.parseToJsonElement("""{"_id":"t1","title":"Template","body":"scaffold","tags":"","modified":"2026-10-06T11:30:00.000Z","meta":{"postTemplate":true,"templateName":"Weekly"}}""").jsonObject
        w.drafts += Json.parseToJsonElement("""{"_id":"d1","title":"Older","body":"older","tags":"","modified":"2026-10-01T11:00:00.000Z","meta":{}}""").jsonObject
        w.drafts += Json.parseToJsonElement("""{"_id":"d2","title":"Newest","body":"newest","tags_arr":["x"],"modified":"2026-10-05T11:00:00.000Z","meta":{}}""").jsonObject
        val m = w.newPost(this)
        assertTrue(m.current.recentDraftAvailable)
        m.loadRecentDraft()
        testScheduler.advanceUntilIdle()
        assertEquals("Newest", m.current.title)
        assertEquals("d2", m.current.draftId)
        // a template starts a new post: no draft id, so saving never overwrites the template
        val fromTemplate = w.newPost(this, EditorArgs(EditorKind.NEW_POST, templateId = "t1"))
        assertEquals("scaffold", fromTemplate.current.body)
        assertNull(fromTemplate.current.draftId)
    }

    @Test
    fun draftsScreenListsDeletesClonesAndMovesSchedules() = runTest {
        val w = World(this)
        w.drafts += Json.parseToJsonElement("""{"_id":"t1","title":"Template","body":"scaffold","tags":"","modified":"2026-10-06T11:30:00.000Z","meta":{"postTemplate":true,"templateName":"Weekly"}}""").jsonObject
        w.drafts += Json.parseToJsonElement("""{"_id":"d1","title":"Draft one","body":"b","tags":"a","modified":"2026-10-01T11:00:00.000Z","meta":{}}""").jsonObject
        w.schedules += Json.parseToJsonElement("""{"_id":"s1","title":"Later","body":"b","permlink":"later","tags_arr":["a"],"schedule":"2026-11-01T10:00:00+00:00","status":1}""").jsonObject
        LocalDrafts(w.storage, w.app.env.dispatchers) { w.app.env.prefs }.save(user, LocalDrafts.NEW_POST, LocalDraft(title = "Unsynced", updated = TestApp.NOW))
        val m = w.app.env.draftsModel(0)
        m.start()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("Draft one"), m.current.drafts.map { it.title })
        assertEquals(listOf("Weekly"), m.current.templates.map { it.templateName })
        assertEquals("Pending", m.current.schedules.single().statusLabel)
        assertEquals("Unsynced", m.current.unsynced.single().draft.title)
        m.cloneDraft("d1")
        testScheduler.advanceUntilIdle()
        assertEquals("Copy of Draft one", w.api.last { it.first == "drafts-add" }.second["title"]!!.jsonPrimitive.content)
        assertEquals(2, m.current.drafts.size)
        m.setTab(1)
        m.moveScheduleToDrafts("s1")
        testScheduler.advanceUntilIdle()
        assertTrue(m.current.schedules.isEmpty())
        assertEquals(listOf("Moved to draft"), w.toasts())
        m.setTab(0)
        m.current.drafts.forEach { m.toggleSelected(it.id) }
        assertTrue(m.current.hasSelection)
        m.deleteSelected()
        testScheduler.advanceUntilIdle()
        assertTrue(m.current.drafts.isEmpty())
        assertEquals(listOf("Success!"), w.toasts())
        // another account sees none of it
        w.app.env.session.switchTo(other)
        testScheduler.advanceUntilIdle()
        assertEquals(other, m.current.username)
        assertTrue(m.current.unsynced.isEmpty())
    }

    /**
     * Tester report: a mention near the 100th character was cut (`@annephilbrick` as `@annephil`) and links showed as
     * raw markdown. Rows show RN's summary (rn-3.x-final src/screens/drafts/screen/draftsScreen.tsx, postBodySummary
     * of 100): plain text, cut at a word.
     */
    @Test
    fun draftRowsShowAPlainTextSummaryCutAtAWord() = runTest {
        val w = World(this)
        val body = "a".repeat(90) + " @annephilbrick and [Ecency](https://ecency.com/some/very/long/path)"
        w.drafts += buildJsonObject { put("_id", "d1"); put("title", "Mentions"); put("body", body); put("tags", ""); put("modified", "2026-10-01T11:00:00.000Z"); put("meta", buildJsonObject {}) }
        val m = w.app.env.draftsModel(0)
        m.start()
        testScheduler.advanceUntilIdle()
        val summary = m.current.summaries[body]
        assertNotNull(summary)
        assertTrue(summary.endsWith("@annephilbrick"), summary)
        assertFalse("](" in summary, summary)
        // a link reads as its text
        val linked = "See [the Ecency site](https://ecency.com/some/very/long/path/that/would/fill/the/row) for @annephilbrick"
        w.drafts += buildJsonObject { put("_id", "d2"); put("title", "Links"); put("body", linked); put("tags", ""); put("modified", "2026-10-02T11:00:00.000Z"); put("meta", buildJsonObject {}) }
        m.refresh()
        testScheduler.advanceUntilIdle()
        assertEquals("See the Ecency site for @annephilbrick", m.current.summaries[linked])
        m.close()
    }

    /**
     * #3782 review: the list pages by itself while its end is in view, so a page that brings nothing new (a server that
     * repeats a page or a cursor) ends it, rather than asking for the same rows again and again.
     */
    @Test
    fun aPageThatBringsNothingNewEndsTheList() = runTest {
        val w = World(this)
        w.drafts += Json.parseToJsonElement("""{"_id":"d1","title":"Draft one","body":"b","tags":"a","modified":"2026-10-01T11:00:00.000Z","meta":{}}""").jsonObject
        w.schedules += Json.parseToJsonElement("""{"_id":"s1","title":"Later","body":"b","permlink":"later","tags_arr":["a"],"schedule":"2026-11-01T10:00:00+00:00","status":1}""").jsonObject
        w.repeatingPages = true
        val m = w.app.env.draftsModel(0)
        m.start()
        testScheduler.advanceUntilIdle()
        assertFalse(m.current.draftsEnd, "the first page offers a next one")
        m.loadMore()
        testScheduler.advanceUntilIdle()
        assertTrue(m.current.draftsEnd, "the next page repeated the rows: the end")
        val asked = w.api.count { it.first.startsWith("drafts?") }
        m.loadMore()
        testScheduler.advanceUntilIdle()
        assertEquals(asked, w.api.count { it.first.startsWith("drafts?") }, "nothing more is asked")
        m.setTab(1)
        m.loadMore()
        testScheduler.advanceUntilIdle()
        assertTrue(m.current.schedulesEnd, "schedules too")
        m.close()
    }

    private fun rows(count: Int, more: String = "") = (1..count).map {
        Json.parseToJsonElement("""{"_id":"r$it","title":"Row $it","body":"b","permlink":"p$it","tags":"a","url":"https://images.example/$it.jpg","schedule":"2026-11-01T10:00:00+00:00","status":1,"modified":"2026-10-01T11:00:00.000Z","meta":{}$more}""").jsonObject
    }

    /** The lists page by offset: what was deleted moved the rest up, and the next page must not skip as many others. */
    @Test
    fun nothingIsMissingFurtherDownAfterRowsWereDeleted() = runTest {
        val w = World(this)
        w.paged = true
        w.drafts += rows(65)
        w.schedules += rows(25)
        w.images += rows(45)
        val m = w.app.env.draftsModel(0)
        m.start()
        testScheduler.advanceUntilIdle()
        m.deleteDraft("r1")
        testScheduler.advanceUntilIdle()
        listOf("r2", "r3").forEach(m::toggleSelected)
        m.deleteSelected()
        testScheduler.advanceUntilIdle()
        m.loadMore()
        testScheduler.advanceUntilIdle()
        assertEquals((4..40).map { "r$it" }, m.current.drafts.map { it.id })
        // everything shown goes: what is behind comes by itself, never "nothing here"
        m.current.drafts.forEach { m.toggleSelected(it.id) }
        m.deleteSelected()
        testScheduler.advanceUntilIdle()
        assertEquals((41..60).map { "r$it" }, m.current.drafts.map { it.id })
        // deleted while the next page is on its way, read before or after it
        val gate = CompletableDeferred<Unit>()
        w.app.authBackend.gate = { r -> if ("offset=" in r.url) gate.await() }
        m.loadMore()
        testScheduler.runCurrent()
        m.deleteDraft("r60")
        testScheduler.runCurrent()
        gate.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertEquals((41..65).map { "r$it" } - "r60", m.current.drafts.map { it.id })
        assertTrue(m.current.draftsEnd)
        m.setTab(1)
        m.deleteSchedule("r2")
        testScheduler.advanceUntilIdle()
        m.loadMore()
        testScheduler.advanceUntilIdle()
        assertEquals((1..25).map { "r$it" } - "r2", m.current.schedules.map { it.id })
        val gallery = w.app.env.uploadsModel(w.newPost(this))
        gallery.start()
        testScheduler.advanceUntilIdle()
        listOf("r1", "r5").forEach(gallery::toggleSelected)
        gallery.deleteSelected()
        testScheduler.advanceUntilIdle()
        repeat(2) {
            gallery.loadMore()
            testScheduler.advanceUntilIdle()
        }
        assertEquals((1..45).map { "r$it" } - "r1" - "r5", gallery.current.images.map { it.id })
        m.close()
    }

    @Test
    fun noSnippetIsMissingFurtherDownAfterSomeWereDeleted() = runTest {
        val w = World(this)
        w.paged = true
        w.snippets += rows(45)
        val m = w.app.env.snippetsModel().also { it.start() }
        testScheduler.advanceUntilIdle()
        listOf("r1", "r2").forEach(m::delete)
        testScheduler.advanceUntilIdle()
        m.loadMore()
        testScheduler.advanceUntilIdle()
        assertEquals((3..42).map { "r$it" }, m.current.snippets.map { it.id })
        // everything shown goes: what is behind comes by itself, never "no snippets"
        m.current.snippets.forEach { m.delete(it.id) }
        testScheduler.advanceUntilIdle()
        assertEquals((43..45).map { "r$it" }, m.current.snippets.map { it.id })
        assertFalse(m.current.showsEmpty)
        m.close()
    }

    /** A snippet's window closes with the server's yes: until then, and after a save that failed, its text is only there. */
    @Test
    fun aSnippetIsSavedOnlyOnceTheServerTookIt() = runTest {
        val w = World(this)
        val snippets = w.app.env.snippetsModel().also { it.start() }
        testScheduler.advanceUntilIdle()
        val answer = CompletableDeferred<Unit>()
        w.app.authBackend.gate = { r -> if ("fragments-add" in r.url) answer.await() }
        var saved = 0
        assertTrue(snippets.save(null, "Footer", "Thanks") { saved++ })
        testScheduler.runCurrent()
        assertEquals(0, saved, "not before the answer")
        assertTrue(snippets.current.saving)
        assertTrue(snippets.save(null, "Footer", "Thanks") { saved++ })
        answer.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertEquals(1, saved)
        assertEquals(1, w.api.count { it.first == "fragments-add" }, "a second tap sends nothing")
        assertFalse(snippets.current.saving)
        w.apiDown = true
        assertTrue(snippets.save("f1", "Footer", "Thanks a lot") { saved++ })
        testScheduler.advanceUntilIdle()
        assertEquals(1, saved, "refused: the window stays with the text")
        assertEquals("Failed to save snippet", w.toasts().single())
        assertFalse(snippets.current.saving)
        assertFalse(snippets.save(null, "", "Thanks") { saved++ }, "a title is missing")
        snippets.close()
    }

    @Test
    fun aSecondTapDeletesNoUploadTwice() = runTest {
        val w = World(this)
        w.paged = true
        w.images += rows(3)
        val gallery = w.app.env.uploadsModel(null).also { it.start() }
        testScheduler.advanceUntilIdle()
        listOf("r1", "r2").forEach(gallery::toggleSelected)
        repeat(2) { gallery.deleteSelected() }
        testScheduler.runCurrent()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("r1", "r2"), w.api.filter { it.first == "images-delete" }.map { it.second["id"]!!.jsonPrimitive.content })
        assertEquals(listOf("r3"), gallery.current.images.map { it.id })
        gallery.toggleSelected("r3")
        gallery.deleteSelected()
        testScheduler.advanceUntilIdle()
        assertEquals(emptyList(), gallery.current.images, "the next delete runs")
        gallery.close()
    }

    /**
     * #3782 review: the drafts list pages as it scrolls and stops for a failed load until Retry; each list stops only
     * for its own failure, so schedules that fail never stop older drafts from loading.
     */
    @Test
    fun aListStopsPagingOnlyForItsOwnFailure() = runTest {
        val w = World(this)
        w.drafts += Json.parseToJsonElement("""{"_id":"d1","title":"Draft one","body":"b","tags":"a","modified":"2026-10-01T11:00:00.000Z","meta":{}}""").jsonObject
        w.olderDrafts = listOf(Json.parseToJsonElement("""{"_id":"d2","title":"Draft two","body":"b","tags":"a","modified":"2026-09-01T11:00:00.000Z","meta":{}}""").jsonObject)
        w.schedulesDown = true
        val m = w.app.env.draftsModel(0)
        m.start()
        testScheduler.advanceUntilIdle()
        assertNotNull(m.current.error, "the schedules failure is shown")
        assertFalse(m.current.loadFailed, "the drafts list loaded: it may still page")
        // older drafts loading after the schedules failed: the error, and with it the Retry, stays
        m.loadMore()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("Draft one", "Draft two"), m.current.drafts.map { it.title })
        assertNotNull(m.current.error, "the Retry stays while the schedules list failed")
        m.setTab(1)
        assertTrue(m.current.loadFailed, "the schedules list waits for Retry")
        w.schedulesDown = false
        m.refresh()
        testScheduler.advanceUntilIdle()
        assertFalse(m.current.loadFailed)
        m.close()
    }

    /** Two planned posts whose titles start alike never share an address: the chain knows neither of them yet. */
    @Test
    fun plannedPostsWithTitlesThatStartAlikeGetAddressesOfTheirOwn() = runTest {
        val w = World(this)
        var made = 0
        w.app.env.randomString = { "rnd${++made}" }
        for (city in listOf("Berlin", "Paris")) {
            val m = w.newPost(this)
            w.fill(m, this)
            m.setTitle("My weekly photo walk in $city")
            m.setSchedule("2026-11-01T10:00:00+02:00")
            m.submit()
            testScheduler.advanceUntilIdle()
            assertEquals(EditorDone.Scheduled, m.current.done)
            m.close()
        }
        val sent = w.api.filter { it.first == "schedules-add" }.map { it.second["permlink"]!!.jsonPrimitive.content }
        assertEquals(2, sent.toSet().size, "$sent")
        assertTrue(sent.all { it.startsWith("my-weekly-photo-walk-in-") }, "$sent")
    }

    @Test
    fun suggestedTagsJoinTheOnesThereAndThePostKeepsItsCommunity() = runTest {
        val w = World(this)
        val m = w.newPost(this)
        m.setTagInput("hive-125125 bees ")
        testScheduler.advanceUntilIdle()
        assertTrue(m.applyAiResult("suggest_tags", "", listOf("travel", "bees", "hive-150000", "photography")))
        assertEquals(listOf("hive-125125", "bees", "travel", "photography"), m.current.tags)
        assertEquals("hive-125125", m.current.community?.name)
        // without a community the author's own list stays without one: where a post goes is the author's choice
        m.selectCommunity(null)
        listOf("travel", "photography").forEach(m::removeTag)
        assertEquals(listOf("bees"), m.current.tags)
        assertTrue(m.applyAiResult("suggest_tags", "", listOf("hive-150000", "travel")))
        assertEquals(listOf("bees", "travel"), m.current.tags)
        assertNull(m.current.community)
        // ten at most, and a full list takes none
        assertTrue(m.applyAiResult("suggest_tags", "", List(20) { "tag$it" }))
        assertEquals(listOf("bees", "travel") + List(8) { "tag$it" }, m.current.tags)
        assertFalse(m.applyAiResult("suggest_tags", "", listOf("another")))
        assertEquals(10, m.current.tags.size)
    }

    @Test
    fun schedulingSendsTheOptionsAndNeedsThePostingAuthority() = runTest {
        val w = World(this)
        val m = w.newPost(this)
        w.fill(m, this)
        m.setSchedule("2026-11-01T10:00:00+02:00")
        assertEquals("Schedule", m.current.submitLabel)
        m.submit()
        testScheduler.advanceUntilIdle()
        assertTrue(w.app.broadcasts().isEmpty(), "a schedule is not a broadcast")
        val add = w.api.single { it.first == "schedules-add" }.second
        assertEquals("my-first-post-rnd1", add["permlink"]!!.jsonPrimitive.content)
        assertEquals("2026-11-01T10:00:00+02:00", add["schedule"]!!.jsonPrimitive.content)
        assertEquals("false", add["reblog"]!!.jsonPrimitive.content)
        assertEquals("1000000.000 HBD", add["options"]!!.jsonObject["max_accepted_payout"]!!.jsonPrimitive.content)
        assertEquals(EditorDone.Scheduled, m.current.done)

        // without the authority nothing is changed before the user said yes
        val w2 = World(this)
        w2.postingAuths = "[]"
        val m2 = w2.newPost(this)
        w2.fill(m2, this)
        m2.setSchedule("2026-11-01T10:00:00+02:00")
        m2.submit()
        testScheduler.advanceUntilIdle()
        assertTrue(m2.current.grantPrompt)
        assertTrue(w2.app.broadcasts().isEmpty())
        assertTrue(w2.api.none { it.first == "schedules-add" })
        // yes: a posting-key account is asked for its active key (auth upgrade) before anything is signed
        m2.confirmPostingGrant()
        testScheduler.advanceUntilIdle()
        val prompt = w2.app.env.signing.current.prompt as SigningPrompt.AuthUpgrade
        assertEquals(com.ecency.core.hive.KeyRole.ACTIVE, prompt.authority)
        assertEquals("account_update", prompt.operation)
        assertTrue(w2.app.broadcasts().isEmpty())
        w2.app.env.signing.cancel()
        testScheduler.advanceUntilIdle()
        assertNull(m2.current.done)
        assertTrue(w2.api.none { it.first == "schedules-add" }, "no grant, no schedule")
    }

    @Test
    fun theGrantKeepsEveryExistingAuthorityAndThenTheScheduleGoesOut() = runTest {
        val w = World(this)
        w.postingAuths = """[["peakd.app",1]]"""
        KeyVault(w.app.store).save(VaultAccount(user, AuthType.MASTER_PASSWORD, postingKey = GoldenVectors.WIF, activeKey = GoldenVectors.WIF, accessToken = "token-$user"))
        w.broadcastAnswer = { req ->
            w.postingAuths = """[["ecency.app",1],["peakd.app",1]]"""
            FakeTransport.result(req, "{}")
        }
        val m = w.newPost(this)
        w.fill(m, this)
        m.setSchedule("2026-11-01T10:00:00+02:00")
        m.submit()
        testScheduler.advanceUntilIdle()
        m.confirmPostingGrant()
        testScheduler.advanceUntilIdle()
        val op = w.ops().single().single().jsonArray
        assertEquals("account_update", op[0].jsonPrimitive.content)
        assertEquals(
            """{"account":"$user","posting":{"weight_threshold":1,"account_auths":[["ecency.app",1],["peakd.app",1]],"key_auths":[["${GoldenVectors.PUBLIC_KEY}",1]]},"memo_key":"${GoldenVectors.PUBLIC_KEY}","json_metadata":"{\"legacy\":true}"}""",
            op[1].toString(),
        )
        assertEquals(1, w.api.count { it.first == "schedules-add" })
        assertEquals(EditorDone.Scheduled, m.current.done)
    }

    @Test
    fun theGrantIsRefusedWhenTheRowLacksTheAccountsOwnPostingKeyOrTwoReadsDisagree() = runTest {
        // (a) a key account whose own posting key is not in the authority a node returned
        val w = World(this)
        w.postingAuths = "[]"
        val otherKey = com.ecency.core.hive.PrivateKey.fromSeed("ecency-native-spike-other-posting-key").toWif()
        KeyVault(w.app.store).save(VaultAccount(user, AuthType.MASTER_PASSWORD, postingKey = otherKey, activeKey = GoldenVectors.WIF, accessToken = "token-$user"))
        val m = w.newPost(this)
        w.fill(m, this)
        m.setSchedule("2026-11-01T10:00:00+02:00")
        m.submit()
        testScheduler.advanceUntilIdle()
        m.confirmPostingGrant()
        testScheduler.advanceUntilIdle()
        assertTrue(w.app.broadcasts().isEmpty())
        assertTrue(w.toasts().single().contains("does not contain your own posting key"))

        // (b) the row read for the grant differs from the authority read a moment before
        val w2 = World(this)
        w2.postingAuths = "[]"
        KeyVault(w2.app.store).save(VaultAccount(user, AuthType.MASTER_PASSWORD, postingKey = GoldenVectors.WIF, activeKey = GoldenVectors.WIF, accessToken = "token-$user"))
        val m2 = w2.newPost(this)
        w2.fill(m2, this)
        m2.setSchedule("2026-11-01T10:00:00+02:00")
        m2.submit()
        testScheduler.advanceUntilIdle()
        // from here: the authority check reads the account as it is, the row for the grant comes back different
        w2.secondReadAdds = "someone.else"
        w2.accountReads = 0
        m2.confirmPostingGrant()
        testScheduler.advanceUntilIdle()
        assertTrue(w2.app.broadcasts().isEmpty())
        assertTrue(w2.toasts().single().contains("disagree"))
        assertNull(m2.current.done)
    }

    @Test
    fun theGrantIsRefusedWhenTheServersAgreeOnNamesButNotOnWeights() = runTest {
        val w = World(this)
        // the same account auth in every read, its weight another one in each
        w.postingAuthsByRead = { n -> """[["peakd.app",${1 + n}]]""" }
        KeyVault(w.app.store).save(VaultAccount(user, AuthType.MASTER_PASSWORD, postingKey = GoldenVectors.WIF, activeKey = GoldenVectors.WIF, accessToken = "token-$user"))
        val m = w.newPost(this)
        w.fill(m, this)
        m.setSchedule("2026-11-01T10:00:00+02:00")
        m.submit()
        testScheduler.advanceUntilIdle()
        m.confirmPostingGrant()
        testScheduler.advanceUntilIdle()
        assertTrue(w.app.broadcasts().isEmpty(), "no authority is rewritten from reads that disagree")
        assertTrue(w.toasts().single().contains("disagree"))
        assertEquals(0, w.api.count { it.first == "schedules-add" })
    }

    /** Schedules a post for an account that can sign the grant and says yes to it, with [firstServerSays] at one server. */
    private fun grantWith(scope: TestScope, firstServerSays: (String) -> String): World {
        val w = World(scope)
        w.postingAuths = """[["peakd.app",1]]"""
        w.firstServerSays = firstServerSays
        KeyVault(w.app.store).save(VaultAccount(user, AuthType.MASTER_PASSWORD, postingKey = GoldenVectors.WIF, activeKey = GoldenVectors.WIF, accessToken = "token-$user"))
        w.broadcastAnswer = { req -> FakeTransport.result(req, "{}") }
        val m = w.newPost(scope)
        w.fill(m, scope)
        m.setSchedule("2026-11-01T10:00:00+02:00")
        m.submit()
        scope.testScheduler.advanceUntilIdle()
        m.confirmPostingGrant()
        scope.testScheduler.advanceUntilIdle()
        return w
    }

    @Test
    fun theGrantNeedsTwoServersThatListTheSameAccounts() = runTest {
        val w = grantWith(this) { it.replace("""["peakd.app",1]""", """["peakd.app",1],["someone.else",1]""") }
        assertTrue(w.app.broadcasts().isEmpty(), w.ops().toString())
        assertTrue(w.toasts().single().contains("disagree"))
        assertEquals(0, w.api.count { it.first == "schedules-add" })
    }

    @Test
    fun theMemoKeyAndTheMetadataOfTheGrantAreWhatTwoServersSay() = runTest {
        val otherKey = com.ecency.core.hive.PrivateKey.fromSeed("ecency-native-spike-other-memo-key").publicKey().toString()
        val answers: List<(String) -> String> = listOf(
            { it.replace(""""memo_key":"${GoldenVectors.PUBLIC_KEY}"""", """"memo_key":"$otherKey"""") },
            { it.replace("""{\"legacy\":true}""", "") },
        )
        for (answer in answers) {
            val op = grantWith(this, answer).ops().single().single().jsonArray
            assertEquals("account_update", op[0].jsonPrimitive.content)
            assertEquals(GoldenVectors.PUBLIC_KEY, op[1].jsonObject["memo_key"]!!.jsonPrimitive.content)
            assertEquals("""{"legacy":true}""", op[1].jsonObject["json_metadata"]!!.jsonPrimitive.content)
            assertEquals("""[["ecency.app",1],["peakd.app",1]]""", op[1].jsonObject["posting"]!!.jsonObject["account_auths"].toString())
        }
    }

    @Test
    fun theGrantFingerprintCoversAllThatIsWrittenBackWhateverTheOrder() {
        fun row(threshold: Int = 1, keys: String = """[["STM1",1],["STM2",1]]""", accounts: String = """[["a",1],["b",2]]""", memo: String = "STMmemo", metadata: String = "{}") =
            Json.parseToJsonElement("""{"name":"x","posting":{"weight_threshold":$threshold,"account_auths":$accounts,"key_auths":$keys},"memo_key":"$memo","json_metadata":"$metadata"}""")
        val grant = com.ecency.core.api.broadcast.PostingGrant
        val base = grant.fingerprint(row())
        assertNotNull(base)
        assertEquals(base, grant.fingerprint(row(keys = """[["STM2",1],["STM1",1]]""", accounts = """[["b",2],["a",1]]""")), "a node's order does not matter")
        assertTrue(base != grant.fingerprint(row(threshold = 2)))
        assertTrue(base != grant.fingerprint(row(keys = """[["STM1",2],["STM2",1]]""")), "a key's weight")
        assertTrue(base != grant.fingerprint(row(accounts = """[["a",1],["b",1]]""")), "an account's weight")
        assertTrue(base != grant.fingerprint(row(memo = "STMother")))
        assertTrue(base != grant.fingerprint(row(metadata = "")), "the metadata is written back too")
        assertTrue(base != grant.fingerprint(row(accounts = """[["a",1]]""")))
        assertNull(grant.fingerprint(Json.parseToJsonElement("""{"name":"x"}""")))
        assertNull(grant.fingerprint(null))
    }

    @Test
    fun aNewPostIsCheckedAgainstTheChainsOwnStateNotHivemind() = runTest {
        // condenser_api.get_content is served by hivemind now (it lags, and asserts on a missing post): never asked
        val w = World(this)
        val m = w.newPost(this)
        w.fill(m, this)
        m.submit()
        testScheduler.advanceUntilIdle()
        assertEquals("my-first-post", field(w.ops().single(), 0, "permlink"))
        assertNotNull(m.current.done)
        assertTrue(w.app.transport.sent.any { it.method == "database_api.find_comments" })
        assertTrue(w.app.transport.sent.none { it.method == "condenser_api.get_content" })
    }

    @Test
    fun aPermlinkCheckTheChainDidNotAnswerNeverPublishes() = runTest {
        val w = World(this)
        // the chain must say "no such post": an error, or an answer without the list, publishes nothing
        for (answer in listOf<(Sent) -> HttpResult>(
            { FakeTransport.error(it, -32602, "Assert Exception:Post someone-else/my-first-post does not exist") },
            { FakeTransport.error(it, -32601, "method not found") },
            { FakeTransport.result(it, "{}") },
            { FakeTransport.result(it, "null") },
        )) {
            w.contentAnswer = { answer(it) }
            val m = w.newPost(this)
            w.fill(m, this)
            m.submit()
            testScheduler.advanceUntilIdle()
            assertTrue(w.app.broadcasts().isEmpty(), "a permlink the chain did not confirm free is never published")
            assertNull(m.current.done)
        }
    }

    @Test
    fun aTitleWhosePermlinksAreAllTakenIsRefusedInsteadOfPublishedOverAnExistingPost() = runTest {
        val w = World(this)
        // the slug and every regenerated permlink (the test's random suffix is constant) exist on chain already
        w.posts["$user/my-first-post"] = entry(user, "my-first-post", "Old", "old body")
        w.posts["$user/my-first-post-rnd1"] = entry(user, "my-first-post-rnd1", "Older", "older body")
        val m = w.newPost(this)
        w.fill(m, this)
        m.submit()
        testScheduler.advanceUntilIdle()
        assertTrue(w.app.broadcasts().isEmpty(), "nothing is sent under a permlink that belongs to another post")
        assertNull(m.current.done)
        assertTrue((w.toasts() + listOfNotNull(m.current.error?.message)).any { "new link" in it }, "the user is told to change the title")
    }

    @Test
    fun aStrippedAccountReadRefusesTheGrant() = runTest {
        val w = World(this)
        w.postingAuths = "[]"
        w.stripped = true
        KeyVault(w.app.store).save(VaultAccount(user, AuthType.MASTER_PASSWORD, postingKey = GoldenVectors.WIF, activeKey = GoldenVectors.WIF, accessToken = "token-$user"))
        val m = w.newPost(this)
        w.fill(m, this)
        m.setSchedule("2026-11-01T10:00:00+02:00")
        m.submit()
        testScheduler.advanceUntilIdle()
        m.confirmPostingGrant()
        testScheduler.advanceUntilIdle()
        assertTrue(w.app.broadcasts().isEmpty(), "a row without an owner authority is not a complete account: nothing is signed")
        assertTrue(w.toasts().single().contains("Could not read your account's current authorities"))
        assertNull(m.current.done)
    }

    // ---- uploads ----

    private class FakeImageHost : ImageUploadTransport {
        val requests = mutableListOf<Triple<String, String, String>>()
        var answers = ArrayDeque<() -> HttpResult>()
        var gate: CompletableDeferred<Unit>? = null

        override suspend fun upload(url: String, authorization: String, file: com.ecency.core.api.ecency.UploadFile, onProgress: (Long, Long) -> Unit): HttpResult {
            requests += Triple(url, authorization, file.name)
            onProgress(file.bytes.size.toLong() / 2, file.bytes.size.toLong())
            gate?.await()
            return (answers.removeFirstOrNull() ?: { HttpResult(200, """{"url":"https://images.example/${file.name}"}""") })()
        }
    }

    private fun image(name: String, size: Int = 10) = PickedImage(ByteArray(size), name, "image/jpeg", 1200, 800)

    @Test
    fun anUploadIsSignedLikeRnInsertsAPlaceholderAndThenTheImage() = runTest {
        val w = World(this)
        val host = FakeImageHost()
        host.gate = CompletableDeferred()
        w.app.env.imageTransport = host
        w.app.env.imageHost = "https://images.example"
        val m = w.newPost(this)
        m.setTitle("With image")
        m.setBody("before after", TextSelection(7))
        val uploads = w.app.env.uploadsModel(m)
        uploads.upload(listOf(image("a.jpg")), insert = true)
        testScheduler.runCurrent() // the host has not answered yet (advancing time would run into the 120 s timeout)
        assertEquals("before \n![](Uploading... a.jpg)\nafter", m.current.body)
        assertEquals(1, m.current.uploading)
        assertFalse(m.current.canSubmit, "publishing waits for uploads")
        assertEquals(0.5f, uploads.current.progress)
        host.gate!!.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertEquals("before \n![](https://images.example/a.jpg)\nafter", m.current.body)
        assertEquals(0, m.current.uploading)
        assertNull(uploads.current.progress)
        val (url, authorization, _) = host.requests.single()
        assertEquals("https://images.example/hs", url)
        val token = authorization.removePrefix("Bearer ")
        assertEquals(HiveSignerMessages.imageUploadToken(user, com.ecency.core.hive.PrivateKey.fromWif(GoldenVectors.WIF), TestApp.NOW), token)
        assertEquals(listOf(user), HiveSignerMessages.decode(token).authors)
        // the size known at upload gives the ratio at publish
        m.submit()
        testScheduler.advanceUntilIdle()
        assertEquals("[1.5]", Json.parseToJsonElement(field(w.ops().single(), 0, "json_metadata")).jsonObject["image_ratios"].toString())
    }

    /** A tester found "no gallery" on comments: a gallery that failed to load or has nothing in it now says so. */
    @Test
    fun theGallerySaysWhenItFailedOrIsEmpty() = runTest {
        val w = World(this)
        var answer = HttpResult(502, "")
        w.app.authBackend.rest = { r -> if ("/private-api/images" in r.url) answer else null }
        val gallery = w.app.env.uploadsModel(w.newPost(this))
        gallery.start()
        testScheduler.advanceUntilIdle()
        assertTrue(gallery.current.showsError, "a failed first page shows its error")
        assertFalse(gallery.current.showsEmpty)
        assertFalse(gallery.current.showsLoadMore, "the error's retry, not a load more under nothing")
        answer = HttpResult(200, """{"data":[],"pagination":{"total":0,"limit":20,"offset":0,"has_next":false}}""")
        gallery.refresh()
        testScheduler.advanceUntilIdle()
        assertFalse(gallery.current.showsError)
        assertTrue(gallery.current.showsEmpty)
        assertEquals("No Existing Uploads...", UploadsCopy.NO_IMAGES)
        // a refresh that fails over images already shown keeps them and still says so, with its retry
        answer = HttpResult(200, """{"data":[{"_id":"i1","url":"https://images.example/one.jpg","created":"2026-10-01"}],"pagination":{"total":1,"limit":20,"offset":0,"has_next":false}}""")
        gallery.refresh()
        testScheduler.advanceUntilIdle()
        assertEquals(1, gallery.current.images.size)
        answer = HttpResult(502, "")
        gallery.refresh()
        testScheduler.advanceUntilIdle()
        assertEquals(1, gallery.current.images.size, "the images stay")
        assertTrue(gallery.current.showsError, "the failed refresh shows its error over the images")
        assertFalse(gallery.current.showsLoadMore)
    }

    @Test
    fun addingToTheGalleryUploadsWithoutTouchingTheBody() = runTest {
        val w = World(this)
        val host = FakeImageHost()
        w.app.env.imageTransport = host
        w.app.env.imageHost = "https://images.example"
        val m = w.newPost(this)
        m.setBody("before after", TextSelection(7))
        val uploads = w.app.env.uploadsModel(m)
        // RN uploads gallery "+" (addToUploads): uploaded, nothing inserted
        uploads.upload(listOf(image("g.jpg")), insert = false)
        testScheduler.advanceUntilIdle()
        assertEquals(1, host.requests.size)
        assertEquals("before after", m.current.body)
        assertEquals(0, m.current.uploading)
    }

    @Test
    fun aFailedOrCancelledUploadLeavesNoPlaceholderAndRetriesOnlyServerHiccups() = runTest {
        val w = World(this)
        val host = FakeImageHost()
        w.app.env.imageTransport = host
        w.app.env.uploadRetryDelay = { 1 }
        val m = w.newPost(this)
        m.setBody("text", TextSelection(4))
        val uploads = w.app.env.uploadsModel(m)
        host.answers.addAll(listOf({ HttpResult(503, "") }, { HttpResult(502, "") }, { HttpResult(200, """{"url":"https://images.example/ok.jpg"}""") }))
        uploads.upload(listOf(image("ok.jpg")), insert = true)
        testScheduler.advanceUntilIdle()
        assertEquals(3, host.requests.size, "two retries after 503 and 502")
        assertTrue(m.current.body.contains("(https://images.example/ok.jpg)"))

        host.requests.clear()
        host.answers.add { HttpResult(413, "") }
        uploads.upload(listOf(image("big.jpg")), insert = true)
        testScheduler.advanceUntilIdle()
        assertEquals(1, host.requests.size, "413 is not retried")
        assertFalse(m.current.body.contains("Uploading..."))
        assertEquals("File size too big, please resize or upload smaller image", uploads.current.alert)
        uploads.clearAlert()

        // over 30 MB never leaves the device
        host.requests.clear()
        uploads.upload(listOf(PickedImage(ByteArray(30_000_001), "huge.jpg", "image/jpeg")), insert = true)
        testScheduler.advanceUntilIdle()
        assertTrue(host.requests.isEmpty())
        assertEquals(UploadsModel.TOO_LARGE, uploads.current.alert)

        host.gate = CompletableDeferred()
        uploads.upload(listOf(image("slow.jpg")), insert = true)
        testScheduler.runCurrent()
        assertTrue(m.current.body.contains("Uploading... slow.jpg"))
        uploads.cancelUploads()
        testScheduler.advanceUntilIdle()
        assertFalse(m.current.body.contains("Uploading..."), "a cancelled upload takes its placeholder with it")
        assertEquals(0, m.current.uploading)
    }

    /** A picture taken in the app is nowhere else: a failed upload keeps it until it is sent again or given up. */
    @Test
    fun aPostWaitsForAPictureThatIsStillBeingRead() = runTest {
        val w = World(this)
        w.app.env.imageTransport = FakeImageHost()
        w.app.env.imageHost = "https://images.example"
        val m = w.newPost(this)
        w.fill(m, this)
        assertTrue(m.current.canSubmit)
        val uploads = w.app.env.uploadsModel(m)
        val read = CompletableDeferred<Unit>()
        uploads.launch {
            read.await()
            uploads.upload(listOf(image("photo.jpg")), insert = true)
        }
        testScheduler.advanceUntilIdle()
        assertFalse(m.current.canSubmit, "it would go out without the picture")
        assertNotNull(m.leavingQuestion(uploads, w.app.env.videoUploadModel(m)))
        read.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertTrue("(https://images.example/photo.jpg)" in m.current.body)
        assertTrue(m.current.canSubmit)
        // one that cannot be read keeps nothing waiting
        uploads.launch { }
        testScheduler.advanceUntilIdle()
        assertTrue(m.current.canSubmit)
        // the iPhone reads its pictures itself, two at a time here
        val readings = List(2) { uploads.reading() }
        assertFalse(m.current.canSubmit)
        readings[0].close()
        readings[0].close()
        assertFalse(m.current.canSubmit, "the other one is not there yet")
        readings[1].close()
        assertTrue(m.current.canSubmit)
    }

    @Test
    fun aPictureWhoseUploadFailedCanBeSentAgain() = runTest {
        val w = World(this)
        val host = FakeImageHost()
        w.app.env.imageTransport = host
        w.app.env.imageHost = "https://images.example"
        w.app.env.uploadRetryDelay = { 1 }
        val m = w.newPost(this)
        m.setBody("text", TextSelection(4))
        val uploads = w.app.env.uploadsModel(m)
        val video = w.app.env.videoUploadModel(m)
        host.answers.add { HttpResult(500, "") }
        uploads.upload(listOf(image("photo.jpg")), insert = true)
        testScheduler.advanceUntilIdle()
        assertNotNull(uploads.current.alert)
        assertTrue(uploads.current.canRetry)
        assertEquals("text", m.current.body.trim())
        assertNotNull(m.leavingQuestion(uploads, video))
        uploads.retry()
        assertNull(uploads.current.alert)
        testScheduler.advanceUntilIdle()
        assertTrue("(https://images.example/photo.jpg)" in m.current.body)
        assertFalse(uploads.current.canRetry)
        assertNull(m.leavingQuestion(uploads, video))
        // one the server cannot take is not offered again; a message that was closed gives the picture up
        host.answers.add { HttpResult(413, "") }
        uploads.upload(listOf(image("big.jpg")), insert = true)
        testScheduler.advanceUntilIdle()
        assertNotNull(uploads.current.alert)
        assertFalse(uploads.current.canRetry)
        host.answers.add { HttpResult(500, "") }
        uploads.upload(listOf(image("c.jpg")), insert = true)
        testScheduler.advanceUntilIdle()
        uploads.clearAlert()
        assertFalse(uploads.current.canRetry)
        assertNull(m.leavingQuestion(uploads, video))
    }

    /** A new start of the app over what [before] left on the device. */
    private fun startedAgain(before: World, scope: TestScope, host: FakeImageHost = FakeImageHost()): World = World(scope, before.storage).also {
        it.drafts += before.drafts
        it.app.env.imageTransport = host
        it.app.env.imageHost = "https://images.example"
        it.app.env.uploadRetryDelay = { 1 }
    }

    /** A photo taken in the app is in no library: until its address is in the text, the next start offers it again. */
    @Test
    fun aPhotoTakenHereWhoseUploadEndedWithTheAppIsOfferedAgain() = runTest {
        val host = FakeImageHost().apply { gate = CompletableDeferred() }
        val first = startedAgain(World(this), this, host)
        val m = first.newPost(this)
        first.fill(m, this, body = "text")
        val running = first.app.env.uploadsModel(m)
        running.uploadTaken(listOf(image("photo.jpg")))
        testScheduler.runCurrent()
        assertEquals(1, host.requests.size)
        m.close()
        running.close()

        val second = startedAgain(first, this)
        val again = second.newPost(this)
        val uploads = second.app.env.uploadsModel(again)
        testScheduler.advanceUntilIdle()
        assertEquals("text", again.current.body.trim())
        assertNotNull(uploads.current.alert)
        assertTrue(uploads.current.canRetry)
        assertNotNull(again.leavingQuestion(uploads, second.app.env.videoUploadModel(again)))
        uploads.retry()
        testScheduler.advanceUntilIdle()
        assertTrue("(https://images.example/photo.jpg)" in again.current.body)

        // in the text, and the text is on the device: it is not offered any more
        val third = startedAgain(second, this)
        val last = third.newPost(this)
        val none = third.app.env.uploadsModel(last)
        testScheduler.advanceUntilIdle()
        assertTrue("(https://images.example/photo.jpg)" in last.current.body)
        assertNull(none.current.alert)
        assertFalse(none.current.canRetry)
    }

    @Test
    fun aPhotoItsWriterGaveUpIsNotOfferedAgain() = runTest {
        val giveUp: List<(EditorModel, UploadsModel) -> Unit> = listOf(
            { _, uploads -> uploads.clearAlert() },
            { m, _ -> m.leave() },
        )
        for (way in giveUp) {
            val host = FakeImageHost()
            val first = startedAgain(World(this), this, host)
            val m = first.newPost(this)
            first.fill(m, this, body = "text")
            val uploads = first.app.env.uploadsModel(m)
            host.answers.add { HttpResult(500, "") }
            uploads.uploadTaken(listOf(image("photo.jpg")))
            testScheduler.advanceUntilIdle()
            assertTrue(uploads.current.canRetry)
            // the message still stands: the next start asks too
            val asked = startedAgain(first, this)
            val offered = asked.app.env.uploadsModel(asked.newPost(this))
            testScheduler.advanceUntilIdle()
            assertTrue(offered.current.canRetry)
            way(m, uploads)
            testScheduler.advanceUntilIdle()
            assertTrue(first.storage.values.keys.none { "photo" in it }, first.storage.values.keys.toString())
        }
        // stopped while it uploads
        val host = FakeImageHost().apply { gate = CompletableDeferred() }
        val w = startedAgain(World(this), this, host)
        val uploads = w.app.env.uploadsModel(w.newPost(this))
        uploads.uploadTaken(listOf(image("photo.jpg")))
        testScheduler.runCurrent()
        assertTrue(w.storage.values.keys.any { "photo" in it })
        uploads.cancelUploads()
        testScheduler.runCurrent()
        assertTrue(w.storage.values.keys.none { "photo" in it }, w.storage.values.keys.toString())
    }

    /** The system may end the app behind the camera: the photo is back before the text it was taken for is read. */
    @Test
    fun aPhotoThatComesBeforeItsTextIsInItOnceTheTextIsThere() = runTest {
        for (kind in listOf(EditorKind.NEW_POST, EditorKind.EDIT_POST, EditorKind.REPLY)) {
            val w = startedAgain(World(this), this)
            w.drafts += Json.parseToJsonElement("""{"_id":"d1","title":"One","body":"the text so far","tags":"a","modified":"2026-10-01T11:00:00.000Z","meta":{}}""").jsonObject
            w.posts["$user/golden-post"] = entry(user, "golden-post", "Title", "the text so far")
            w.posts["alice/theirs"] = entry("alice", "theirs", "Theirs", "body")
            val gate = CompletableDeferred<Unit>()
            w.postGate = gate
            w.app.authBackend.gate = { r -> if (r.url.endsWith("/private-api/drafts")) gate.await() }
            val m = w.app.env.editorModel(
                when (kind) {
                    EditorKind.NEW_POST -> EditorArgs(kind, draftId = "d1")
                    EditorKind.EDIT_POST -> EditorArgs(kind, user, "golden-post")
                    else -> EditorArgs(kind, "alice", "theirs")
                },
            )
            if (kind == EditorKind.REPLY) w.app.env.localDrafts.save(user, LocalDrafts.reply("alice", "theirs"), LocalDraft(body = "the text so far", updated = 1))
            m.start()
            val uploads = w.app.env.uploadsModel(m)
            uploads.uploadTaken(listOf(image("photo.jpg")))
            testScheduler.runCurrent()
            assertTrue(m.current.loading, "$kind")
            assertTrue(m.current.uploading > 0, "$kind: the post waits for it")
            assertTrue(w.storage.values.keys.any { "photo" in it }, "$kind: on the device before anything is read")
            gate.complete(Unit)
            testScheduler.advanceUntilIdle()
            assertTrue("the text so far" in m.current.body, "$kind: ${m.current.body}")
            assertTrue("(https://images.example/photo.jpg)" in m.current.body, "$kind: ${m.current.body}")
            assertEquals(0, m.current.uploading, "$kind")
            assertTrue(w.storage.values.keys.none { "photo" in it }, "$kind: ${w.storage.values.keys}")
        }
    }

    /** Its place in the text was gone by the time it got through: the photo is still there, and offered. */
    @Test
    fun aPhotoWhoseAddressDidNotGetIntoTheTextIsStillOffered() = runTest {
        val host = FakeImageHost().apply { gate = CompletableDeferred() }
        val w = startedAgain(World(this), this, host)
        val m = w.newPost(this)
        w.fill(m, this, body = "text")
        val uploads = w.app.env.uploadsModel(m)
        uploads.uploadTaken(listOf(image("photo.jpg")))
        testScheduler.runCurrent()
        m.setBody("another text", TextSelection(0))
        host.gate!!.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertEquals("another text", m.current.body)
        assertTrue(w.storage.values.keys.any { "photo" in it })
        assertTrue(uploads.current.canRetry)
        uploads.retry()
        testScheduler.advanceUntilIdle()
        assertTrue("(https://images.example/photo.jpg)" in m.current.body)
        assertTrue(w.storage.values.keys.none { "photo" in it })
    }

    /** Published without the photo that waited: it is nowhere else, so the next new post offers it, as a recording. */
    @Test
    fun aPhotoLeftOutOfAPublishedPostIsOfferedByTheNextNewPost() = runTest {
        val host = FakeImageHost()
        val w = startedAgain(World(this), this, host)
        val m = w.newPost(this)
        w.fill(m, this, body = "text")
        val uploads = w.app.env.uploadsModel(m)
        host.answers.add { HttpResult(500, "") }
        uploads.uploadTaken(listOf(image("photo.jpg")))
        testScheduler.advanceUntilIdle()
        assertTrue(w.storage.values.keys.any { "photo" in it })
        m.saveDraft()
        testScheduler.advanceUntilIdle()
        m.submit()
        testScheduler.advanceUntilIdle()
        assertNotNull(m.current.done)
        m.close()
        testScheduler.advanceUntilIdle()
        val next = w.app.env.uploadsModel(w.newPost(this))
        testScheduler.advanceUntilIdle()
        assertTrue(next.current.canRetry)
        next.clearAlert()
        testScheduler.advanceUntilIdle()
        assertTrue(w.storage.values.keys.none { "photo" in it }, w.storage.values.keys.toString())
    }

    @Test
    fun aPhotoGoesWithThePostThatIsSavedAsADraft() = runTest {
        val host = FakeImageHost()
        val first = startedAgain(World(this), this, host)
        val m = first.newPost(this)
        first.fill(m, this, body = "text")
        val uploads = first.app.env.uploadsModel(m)
        host.answers.add { HttpResult(500, "") }
        uploads.uploadTaken(listOf(image("photo.jpg")))
        testScheduler.advanceUntilIdle()
        m.saveDraft()
        testScheduler.advanceUntilIdle()
        val id = assertNotNull(m.current.draftId)

        val second = startedAgain(first, this)
        val new = second.app.env.uploadsModel(second.newPost(this))
        val draft = second.app.env.uploadsModel(second.newPost(this, EditorArgs(EditorKind.NEW_POST, draftId = id)))
        testScheduler.advanceUntilIdle()
        assertFalse(new.current.canRetry)
        assertTrue(draft.current.canRetry)
    }

    /** The address is only in memory while the device refuses the text: the photo stays until the text is kept. */
    @Test
    fun aPhotoStaysOnTheDeviceWhileTheTextWithItsAddressIsNot() = runTest {
        val w = startedAgain(World(this), this)
        val m = w.newPost(this)
        w.fill(m, this, body = "text")
        var refused = true
        w.app.env.draftStorage = object : DraftStorage by w.storage {
            override fun write(account: String, slot: String, value: String?) {
                if (refused && slot == LocalDrafts.NEW_POST) throw IllegalStateException("disk full")
                w.storage.write(account, slot, value)
            }
        }
        val uploads = w.app.env.uploadsModel(m)
        uploads.uploadTaken(listOf(image("photo.jpg")))
        testScheduler.advanceUntilIdle()
        assertTrue("(https://images.example/photo.jpg)" in m.current.body)
        assertTrue(m.current.localSaveFailed)
        assertTrue(w.storage.values.keys.any { "photo" in it })
        // published with its address: nothing is left to offer
        refused = false
        m.submit()
        testScheduler.advanceUntilIdle()
        assertNotNull(m.current.done)
        assertTrue(w.storage.values.keys.none { "photo" in it }, w.storage.values.keys.toString())
    }

    /** Leaving asks while something uploads, and no saved draft ever holds the placeholder. */
    @Test
    fun leavingAsksWhileAPictureUploadsAndSavesNoPlaceholder() = runTest {
        val w = World(this)
        val host = FakeImageHost()
        host.gate = CompletableDeferred()
        w.app.env.imageTransport = host
        w.app.env.imageHost = "https://images.example"
        val m = w.newPost(this)
        val uploads = w.app.env.uploadsModel(m)
        val video = w.app.env.videoUploadModel(m)
        uploads.upload(listOf(image("a.jpg")), insert = true)
        testScheduler.runCurrent()
        m.saveDraft()
        testScheduler.runCurrent()
        assertTrue(w.api.none { it.first == "drafts-add" }, "nothing but the placeholder: nothing to save")
        assertFalse(m.current.isDraftSaving)
        m.setTitle("A title")
        m.setBody("Text\n" + m.current.body, TextSelection(4))
        assertNotNull(m.leavingQuestion(uploads, video))
        m.leave()
        testScheduler.runCurrent()
        val saved = w.api.single { it.first == "drafts-add" }.second.toString()
        assertTrue("Text" in saved && "Uploading" !in saved, saved)
        host.gate!!.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertNull(m.leavingQuestion(uploads, video))
    }

    @Test
    fun uploadsBelongToTheEditorsAccountAndTokenAccountsSendTheirToken() = runTest {
        val w = World(this)
        val host = FakeImageHost()
        w.app.env.imageTransport = host
        val m = w.newPost(this)
        val uploads = w.app.env.uploadsModel(m)
        w.app.env.session.switchTo(other)
        testScheduler.advanceUntilIdle()
        uploads.upload(listOf(image("a.jpg")), insert = true)
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(user), HiveSignerMessages.decode(host.requests.single().second.removePrefix("Bearer ")).authors, "signed for the editor's account, not the one signed in now")

        val hs = VaultAccount("hs-user", AuthType.HIVE_SIGNER, accessToken = "hs-access-token")
        assertEquals("hs-access-token", com.ecency.core.api.ecency.ImageSigning.token(hs, TestApp.NOW))
        assertTrue(runCatching { com.ecency.core.api.ecency.ImageSigning.token(VaultAccount("x", AuthType.HIVE_AUTH), TestApp.NOW) }.exceptionOrNull() is com.ecency.core.api.ecency.ImageSigningUnavailable)
        assertTrue(runCatching { com.ecency.core.api.ecency.ImageSigning.token(VaultAccount("x", AuthType.MEMO_KEY), TestApp.NOW) }.exceptionOrNull() is com.ecency.core.api.ecency.ImageSigningUnavailable)
    }

    // ---- replies: one draft slot, pending publish, conflicts ----

    private fun replyEntry(permlink: String, body: String) =
        entry(user, permlink, "", body, ""","parent_author":"alice"""").replace("\"depth\":0", "\"depth\":1").replace("\"parent_permlink\":\"ecency\"", "\"parent_permlink\":\"root\"")

    @Test
    fun anEditorReplyThatAlreadyLandedAsksBeforeChangingIt() = runTest {
        val w = World(this)
        w.posts["alice/root"] = entry("alice", "root", "Root", "root body")
        val m = w.newPost(this, EditorArgs(EditorKind.REPLY, "alice", "root"))
        m.setBody("first thought", TextSelection(0))
        w.broadcastAnswer = { req ->
            val link = req.params.jsonArray.single().jsonObject["operations"]!!.jsonArray[0].jsonArray[1].jsonObject["permlink"]!!.jsonPrimitive.content
            w.posts["$user/$link"] = replyEntry(link, "first thought")
            throw IllegalStateException("timeout")
        }
        m.submit()
        testScheduler.advanceUntilIdle()
        val link = field(w.ops().last(), 0, "permlink")
        w.broadcastAnswer = { FakeTransport.result(it, "{}") }
        // unchanged: it is posted, nothing is sent
        val sent = w.app.broadcasts().size
        m.setBody("second thought", TextSelection(0))
        m.submit()
        testScheduler.advanceUntilIdle()
        assertTrue(m.current.publishConflict)
        assertEquals(sent, w.app.broadcasts().size)
        m.resolvePublishConflict(update = false)
        testScheduler.advanceUntilIdle()
        assertTrue(field(w.ops().last(), 0, "permlink") != link, "a new reply, the first one stays as it is")
        assertTrue(m.current.done is EditorDone.Replied)
    }

    @Test
    fun theQuickReplyAsksTooAndKeepsThePendingPublishTheEditorWrote() = runTest {
        val w = World(this)
        w.posts["alice/root"] = entry("alice", "root", "Root", "root body")
        testScheduler.advanceUntilIdle()
        val parent = w.app.env.api.posts.getPost("alice", "root")!!
        val quick = w.app.env.replyModel(parent.key, parent)
        quick.setText("first thought")
        w.broadcastAnswer = { req ->
            val link = req.params.jsonArray.single().jsonObject["operations"]!!.jsonArray[0].jsonArray[1].jsonObject["permlink"]!!.jsonPrimitive.content
            w.posts["$user/$link"] = replyEntry(link, "first thought")
            throw IllegalStateException("timeout")
        }
        quick.send()
        testScheduler.advanceUntilIdle()
        assertNotNull(quick.current.error)
        val link = field(w.ops().last(), 0, "permlink")
        w.broadcastAnswer = { FakeTransport.result(it, "{}") }
        // typing in the sheet keeps the pending publish in the shared slot
        quick.setText("first thought, edited")
        testScheduler.advanceUntilIdle()
        val stored = LocalDraft.decode(w.storage.values[LocalDrafts.key(user, LocalDrafts.reply("alice", "root"))])!!
        assertEquals(link, stored.pending?.permlink, "one slot, one format: the pending publish survives the other writer")
        // the editor's reply mode continues from the same slot and asks as well
        val editor = w.newPost(this, EditorArgs(EditorKind.REPLY, "alice", "root"))
        assertEquals("first thought, edited", editor.current.body)
        val sent = w.app.broadcasts().size
        editor.submit()
        testScheduler.advanceUntilIdle()
        assertTrue(editor.current.publishConflict)
        assertEquals(sent, w.app.broadcasts().size)
        // and so does the sheet opened again (a new model: the editor wrote the slot); "update" edits that reply without options
        val again = w.app.env.replyModel(parent.key, parent)
        testScheduler.advanceUntilIdle()
        assertEquals("first thought, edited", again.current.text)
        again.send()
        testScheduler.advanceUntilIdle()
        assertTrue(again.current.conflict)
        again.resolveConflict(update = true)
        testScheduler.advanceUntilIdle()
        val ops = w.ops().last()
        assertEquals(listOf("comment"), opNames(ops))
        assertEquals(link, field(ops, 0, "permlink"))
        assertNotNull(again.current.sent)
    }

    @Test
    fun aQuickReplyThatLandedUnchangedCountsAsSentWithoutSendingAgain() = runTest {
        val w = World(this)
        w.posts["alice/root"] = entry("alice", "root", "Root", "root body")
        testScheduler.advanceUntilIdle()
        val parent = w.app.env.api.posts.getPost("alice", "root")!!
        val quick = w.app.env.replyModel(parent.key, parent)
        quick.setText("only thought")
        w.broadcastAnswer = { req ->
            val link = req.params.jsonArray.single().jsonObject["operations"]!!.jsonArray[0].jsonArray[1].jsonObject["permlink"]!!.jsonPrimitive.content
            w.posts["$user/$link"] = replyEntry(link, "only thought")
            throw IllegalStateException("timeout")
        }
        quick.send()
        testScheduler.advanceUntilIdle()
        val sent = w.app.broadcasts().size
        w.broadcastAnswer = { FakeTransport.result(it, "{}") }
        quick.send()
        testScheduler.advanceUntilIdle()
        assertEquals(sent, w.app.broadcasts().size)
        assertNotNull(quick.current.sent)
        assertTrue(w.storage.values.isEmpty())
    }

    @Test
    fun expandingTheQuickReplyContinuesItInTheEditorAndTheSheetStartsFreshAfterwards() = runTest {
        val w = World(this)
        w.posts["alice/root"] = entry("alice", "root", "Root", "root body")
        testScheduler.advanceUntilIdle()
        val parent = w.app.env.api.posts.getPost("alice", "root")!!
        val quick = w.app.env.replyModel(parent.key, parent)
        quick.setText("typed in the sheet")
        var args: EditorArgs? = null
        quick.expand { args = it } // no wait for the autosave: expand writes the text first
        testScheduler.runCurrent()
        assertEquals(EditorArgs(EditorKind.REPLY, "alice", "root", rootAuthor = "alice", rootPermlink = "root"), args)
        val editor = w.newPost(this, args!!)
        assertEquals("typed in the sheet", editor.current.body)
        editor.submit()
        testScheduler.advanceUntilIdle()
        assertTrue(editor.current.done is EditorDone.Replied)
        val next = w.app.env.replyModel(parent.key, parent)
        testScheduler.advanceUntilIdle()
        assertTrue(next !== quick, "the sheet's model for that parent is new")
        assertEquals("", next.current.text)
    }

    /** An edit that takes a picture out of the text takes it off the post's cover too; what the text never held stays. */
    @Test
    fun aPictureTakenOutOfThePostIsNoLongerItsCover() = runTest {
        suspend fun edited(meta: String, body: String, newBody: String): JsonObject {
            val w = World(this)
            w.posts["$user/golden-post"] = entry(user, "golden-post", "Title", body)
                .replace("""{"tags":["ecency","old"],"app":"peakd/1","format":"markdown"}""", """{"tags":["ecency","old"],"app":"peakd/1","format":"markdown",$meta}""")
            val m = w.newPost(this, EditorArgs(EditorKind.EDIT_POST, user, "golden-post"))
            assertEquals(body, m.current.body)
            m.setBody(newBody, TextSelection(0))
            m.submit()
            testScheduler.advanceUntilIdle()
            return Json.parseToJsonElement(field(w.ops().single(), 0, "json_metadata")).jsonObject
        }
        val a = "https://images.example/a.jpg"
        val b = "https://images.example/b.jpg"
        val cover = "https://images.example/cover.jpg"
        // the only picture goes: no cover, and nothing that belonged to it
        val none = edited(""""image":["$a"],"image_ratios":[1.5],"thumbnails":["$a"],"keep":"me"""", "Look\n\n![]($a)", "Look, no picture")
        assertEquals(setOf("tags", "app", "format", "keep", "links", "type"), none.keys, "$none")
        // one of two goes
        val one = edited(""""image":["$a","$b"],"thumbnails":["$a"]""", "![]($a) ![]($b)", "only ![]($b)")
        assertEquals("""["$b"]""", one["image"].toString())
        assertFalse("thumbnails" in one, "$one")
        // a cover that was never in the text stays, without the picture that was
        val own = edited(""""image":["$cover","$a"],"image_ratios":[2,1.5]""", "![]($a)", "no picture")
        assertEquals("""["$cover"]""", own["image"].toString())
        assertFalse("image_ratios" in own, "$own")
        // the older apps' nested copy goes with it (an edit writes that one over the post's own)
        val nested = edited(""""meta":{"image":["$a"],"mood":"good"}""", "![]($a)", "no picture")
        assertFalse(a in nested.toString(), "$nested")
        assertEquals("good", nested["mood"]!!.jsonPrimitive.content)
        // the post's only video goes, and with it the thumbnail made for it; a picture in the text stays
        val video = "https://play.3speak.tv/embed?v=tester/vid123"
        val noVideo = edited(""""image":["$cover","$a"],"thumbnails":["$cover"]""", "Watch\n$video\n![]($a)", "Read ![]($a)")
        assertEquals("""["$a"]""", noVideo["image"].toString())
        assertFalse(cover in noVideo.toString(), "$noVideo")
        val last = edited(""""image":["$cover"]""", "Watch\n$video", "Read")
        assertFalse("image" in last, "$last")
        assertEquals("""["$cover"]""", edited(""""image":["$cover"]""", "Watch\n$video", "Watch it\n$video")["image"].toString())
        // an edit of the words alone changes nothing about it
        val words = edited(""""image":["$cover"],"image_ratios":[2]""", "words", "other words")
        assertEquals("""["$cover"]""", words["image"].toString())
        assertEquals("[2]", words["image_ratios"].toString())
    }

    // ---- edit recovery, cleanup, validation ----

    @Test
    fun aRecoveryCopyFromAnOlderVersionOfThePostIsOfferedNotApplied() = runTest {
        val w = World(this)
        w.posts["$user/golden-post"] = entry(user, "golden-post", "Title", "version two, edited elsewhere").replace("\"updated\":\"2026-10-01T00:00:00\"", "\"updated\":\"2026-10-03T00:00:00\"")
        val drafts = LocalDrafts(w.storage, w.app.env.dispatchers) { w.app.env.prefs }
        drafts.save(user, LocalDrafts.edit(user, "golden-post"), LocalDraft(title = "Title", body = "version one plus my unsaved words", updated = 1, baseUpdated = "2026-10-01T00:00:00"))
        val m = w.newPost(this, EditorArgs(EditorKind.EDIT_POST, user, "golden-post"))
        assertEquals("version two, edited elsewhere", m.current.body, "the live post, not the stale copy")
        assertTrue(m.current.recoveryAvailable)
        m.restoreRecovery()
        assertEquals("version one plus my unsaved words", m.current.body)
        assertFalse(m.current.recoveryAvailable)

        // a copy made from this very version comes back by itself (the app died mid-edit)
        drafts.save(user, LocalDrafts.edit(user, "golden-post"), LocalDraft(title = "Title", body = "my unfinished edit", updated = 1, baseUpdated = "2026-10-03T00:00:00"))
        val same = w.newPost(this, EditorArgs(EditorKind.EDIT_POST, user, "golden-post"))
        assertEquals("my unfinished edit", same.current.body)
        assertFalse(same.current.recoveryAvailable)

        // declined: the copy is gone
        drafts.save(user, LocalDrafts.edit(user, "golden-post"), LocalDraft(title = "Title", body = "stale", updated = 1, baseUpdated = "old"))
        val declined = w.newPost(this, EditorArgs(EditorKind.EDIT_POST, user, "golden-post"))
        declined.discardRecovery()
        testScheduler.advanceUntilIdle()
        assertNull(drafts.load(user, LocalDrafts.edit(user, "golden-post")))
    }

    @Test
    fun anEditIsRefusedWhenThePostChangedOnChainSinceItWasOpened() = runTest {
        val w = World(this)
        w.posts["$user/golden-post"] = entry(user, "golden-post", "Title", "the body as opened, long enough to patch. ".repeat(5))
        val m = w.newPost(this, EditorArgs(EditorKind.EDIT_POST, user, "golden-post"))
        m.setBody(m.current.body + "my addition", TextSelection(0))
        w.posts["$user/golden-post"] = entry(user, "golden-post", "Title", "changed elsewhere").replace("\"updated\":\"2026-10-01T00:00:00\"", "\"updated\":\"2026-10-09T00:00:00\"")
        m.submit()
        testScheduler.advanceUntilIdle()
        assertTrue(w.app.broadcasts().isEmpty(), "no patch against a version that is gone")
        assertTrue(w.toasts().single().contains("changed elsewhere"))
        assertTrue(m.current.body.endsWith("my addition"), "the text stays")
    }

    @Test
    fun aSaveRefusedBecauseTheAccountLeftIsNotReportedButADeviceThatRefusesIs() = runTest {
        val w = World(this)
        val m = w.newPost(this)
        // the teardown marked the account as gone; the editor is still open and the user's last keystroke saves
        w.app.env.localDrafts.departed(listOf(user))
        m.setTitle("Typed as the account left")
        testScheduler.advanceUntilIdle()
        assertFalse(m.current.localSaveFailed, "the refusal is the teardown at work, not a failed save")
        assertTrue(w.storage.values.isEmpty(), "and nothing was written")
        // the account is back and the device refuses the write: that is reported
        w.app.env.localDrafts.returned(user)
        w.app.env.draftStorage = object : DraftStorage by w.storage {
            override fun write(account: String, slot: String, value: String?) = throw IllegalStateException("disk full")
        }
        m.setTitle("Typed on a full disk")
        testScheduler.advanceUntilIdle()
        assertTrue(m.current.localSaveFailed)
        w.app.env.draftStorage = w.storage
        m.setTitle("Typed after space was made")
        testScheduler.advanceUntilIdle()
        assertFalse(m.current.localSaveFailed)
    }

    @Test
    fun logoutAndWipeRemoveLocalDrafts() = runTest {
        val w = World(this)
        val drafts = LocalDrafts(w.storage, w.app.env.dispatchers) { w.app.env.prefs }
        drafts.save(user, LocalDrafts.NEW_POST, LocalDraft(title = "mine", updated = 1))
        drafts.save(user, LocalDrafts.reply("alice", "root"), LocalDraft(body = "reply", updated = 1))
        drafts.save(user, LocalDrafts.edit(user, "p"), LocalDraft(body = "recovery", updated = 1))
        drafts.save(other, LocalDrafts.NEW_POST, LocalDraft(title = "theirs", updated = 1))
        w.app.env.session.logout(user)
        testScheduler.advanceUntilIdle()
        assertEquals(setOf(LocalDrafts.key(other, LocalDrafts.NEW_POST)), w.storage.values.keys.toSet(), "the signed-out account leaves nothing; the other keeps its draft")
        w.app.env.resetAfterWipe()
        testScheduler.advanceUntilIdle()
        assertTrue(w.storage.values.isEmpty(), "a wipe clears every account's drafts")
    }

    @Test
    fun beneficiariesAreValidatedBeforeAnythingIsSent() = runTest {
        assertNull(EditorMeta.beneficiaryProblem(listOf(BeneficiaryRoute("bob", 10000)), user))
        assertNotNull(EditorMeta.beneficiaryProblem((1..9).map { BeneficiaryRoute("u$it", 100) }, user))
        assertNotNull(EditorMeta.beneficiaryProblem(listOf(BeneficiaryRoute("bob", 0)), user))
        assertNotNull(EditorMeta.beneficiaryProblem(listOf(BeneficiaryRoute("bob", 10001)), user))
        assertNotNull(EditorMeta.beneficiaryProblem(listOf(BeneficiaryRoute("bob", 6000), BeneficiaryRoute("carol", 4001)), user))
        assertNotNull(EditorMeta.beneficiaryProblem(listOf(BeneficiaryRoute("bob", 1), BeneficiaryRoute("bob", 2)), user))
        assertNotNull(EditorMeta.beneficiaryProblem(listOf(BeneficiaryRoute(user, 100)), user))
        // a draft whose metadata carries routes the chain would refuse: 9500 + the forced 3Speak 1100 is over 100%
        val w = World(this)
        w.drafts += Json.parseToJsonElement("""{"_id":"d5","title":"Video post","body":"https://3speak.tv/embed?v=a/b","tags":"x","modified":"2026-10-06T11:00:00.000Z","meta":{"beneficiaries":[{"account":"bob","weight":9500},{"account":"zero","weight":0},{"account":"$user","weight":100}]}}""").jsonObject
        val m = w.newPost(this, EditorArgs(EditorKind.NEW_POST, draftId = "d5"))
        assertEquals(listOf(BeneficiaryRoute("bob", 9500)), m.current.beneficiaries, "unusable routes of a draft are dropped on load")
        m.submit()
        testScheduler.advanceUntilIdle()
        assertTrue(w.app.broadcasts().isEmpty())
        assertTrue(w.toasts().single().contains("more than 100%"))
    }

    @Test
    fun aFailedAuthorityLookupSaysSoInsteadOfBlamingTheAccount() = runTest {
        val w = World(this)
        w.accountsDown = true
        val m = w.newPost(this)
        w.fill(m, this)
        m.setSchedule("2026-11-01T10:00:00+02:00")
        m.submit()
        testScheduler.advanceUntilIdle()
        assertTrue(w.api.none { it.first == "schedules-add" })
        assertEquals(listOf("Could not check your account's posting authority. Check your connection and try again."), w.toasts())
    }

    @Test
    fun onlyACleanUrlOnTheImageHostAndASafeFileNameReachTheBody() = runTest {
        val host = "https://images.ecency.com"
        assertTrue(UploadNames.isSafeUrl("https://images.ecency.com/DQm/abc.jpg", host))
        assertTrue(UploadNames.isSafeUrl("https://images.example/a.jpg", "https://images.example"))
        listOf(
            "http://images.ecency.com/a.jpg", "https://evil.example/a.jpg", "https://images.ecency.com@evil.example/a.jpg", "https://images.ecency.com/a.jpg) [x](https://evil.example",
            "https://images.ecency.com/a b.jpg", "https://images.ecency.com/a.jpg\n![](x)", "javascript:alert(1)", "https://images.ecency.com:8443/a.jpg", "",
        ).forEach { assertFalse(UploadNames.isSafeUrl(it, host), it) }
        assertEquals("IMG_2024__1_.jpg", UploadNames.safe("IMG_2024 (1).jpg"))
        assertEquals("a__x__evil_.png", UploadNames.safe("a](x) evil\n.png"))
        assertEquals("photo-2.jpg", UploadNames.numbered("photo.jpg", 2))

        val w = World(this)
        val fake = FakeImageHost()
        w.app.env.imageTransport = fake
        val m = w.newPost(this)
        m.setBody("text", TextSelection(4))
        val uploads = w.app.env.uploadsModel(m)
        // a host answering with something that would break out of the image markdown: nothing is inserted
        fake.answers.add { HttpResult(200, """{"url":"https://images.example/a.jpg) [click](https://evil.example"}""") }
        uploads.upload(listOf(image("pic (1).jpg")), insert = true)
        testScheduler.advanceUntilIdle()
        assertEquals("text", m.current.body.trim())
        assertNotNull(uploads.current.alert)
        uploads.clearAlert()
        // two picks with the same display name get their own placeholders and both resolve
        uploads.upload(listOf(image("same.jpg"), image("same.jpg")), insert = true)
        testScheduler.advanceUntilIdle()
        assertTrue(m.current.body.contains("(https://images.example/same.jpg)") && m.current.body.contains("(https://images.example/same-2.jpg)"), m.current.body)
        assertFalse(m.current.body.contains("Uploading..."))
    }

    // ---- RC offer, quest chip, short reply hint, rating, posting authority prompt ----

    @Test
    fun questRulesCountCodePointsWithoutLinks() {
        assertEquals(12, Quests.contentLength("hello https://x.io/a?b=1 world"))
        assertEquals(3, Quests.contentLength("a\uD83D\uDC1Db"))
        assertEquals(9, Quests.contentLength("http:// x"), "a scheme with nothing after it is not a link")
        assertFalse(Quests.earnsContentCredit("x".repeat(25)))
        assertTrue(Quests.earnsContentCredit("x".repeat(26)))
        assertFalse(Quests.earnsContentCredit("https://example.com/" + "x".repeat(40)))
        assertTrue(Quests.showsShortHint("me", false, "too short"))
        assertFalse(Quests.showsShortHint("me", true, "too short"))
        assertFalse(Quests.showsShortHint(null, false, "too short"))
        assertFalse(Quests.showsShortHint("me", false, "   "))
        val chip = QuestChip.parse("""{"daily":[{"id":"checkin","progress":1},{"id":"post","progress":0,"cap":1}],"streak":{"current":3,"best":9,"at_risk":true}}""")!!
        assertEquals("Daily post 0/1 \u00B7 \uD83D\uDD25 3 day streak \u00B7 Keep your streak alive", chip.text)
        assertTrue(chip.visible)
        assertFalse(QuestChip.parse("""{"daily":[{"id":"post","progress":1}],"streak":{"current":0,"at_risk":true}}""")!!.visible, "posted today and no streak: nothing to show")
        assertEquals("Daily post 0/1", QuestChip.parse("{}")!!.text)
        assertEquals("Daily post 1/1", QuestChip.parse("""{"daily":[{"id":"post","progress":3}],"streak":{"current":0}}""")!!.text, "more posts than the goal show the goal")
        assertNull(QuestChip.parse("[]"))
        assertTrue(RcErrors.matches("Please wait to transact, or power up HIVE."))
        assertTrue(RcErrors.matches("Account: spike has 12 RC, needs 3400 RC. Please wait"))
        assertFalse(RcErrors.matches("missing required posting authority"))
    }

    @Test
    fun runningOutOfResourceCreditsIsAnOfferNotAToast() = runTest {
        val w = World(this)
        w.broadcastAnswer = { FakeTransport.error(it, -32000, "Account: $user has 12 RC, needs 3400 RC. Please wait to transact, or power up HIVE.") }
        val m = w.newPost(this)
        w.fill(m, this)
        m.submit()
        testScheduler.advanceUntilIdle()
        // the app-wide offer (RcOfferModel), as every other broadcast that ran out
        assertTrue(w.app.env.rcOffer.current.open)
        assertTrue(w.toasts().isEmpty())
        assertEquals("Hello world", m.current.body)
        assertNull(w.app.env.rcOffer.choose(RcOfferChoice.CANCEL))
        assertFalse(w.app.env.rcOffer.current.open)
    }

    @Test
    fun aReplyOrAReplyEditOutOfResourceCreditsIsCountedAsAComment() = runTest {
        // #3727, PR #3730 review: the full editor's reply sites are comments, not "other"
        val w = World(this)
        val reporter = RecordingReporter()
        w.app.env.crashReporter = reporter
        w.broadcastAnswer = { FakeTransport.error(it, -32000, "Account: $user has 12 RC, needs 3400 RC. Please wait to transact, or power up HIVE.") }
        w.posts["alice/root"] = entry("alice", "root", "Root", "root body")
        val reply = w.newPost(this, EditorArgs(EditorKind.REPLY, "alice", "root"))
        reply.setBody("Nice post", TextSelection(0))
        reply.submit()
        testScheduler.advanceUntilIdle()
        w.posts["$user/re-alice-1"] = entry(user, "re-alice-1", "", "my reply", ""","parent_author":"alice"""").replace("\"depth\":0", "\"depth\":1").replace("\"parent_permlink\":\"ecency\"", "\"parent_permlink\":\"root\"")
        val edit = w.newPost(this, EditorArgs(EditorKind.EDIT_POST, user, "re-alice-1"))
        assertEquals(EditorKind.EDIT_REPLY, edit.current.kind)
        edit.setBody("my reply, edited", TextSelection(0))
        edit.submit()
        testScheduler.advanceUntilIdle()
        val rejected = reporter.reports.filter { it.fingerprint == listOf(RcShortfall.MESSAGE) && it.tags["rc.stage"] == "rejected" }
        assertEquals(listOf("comment", "comment"), rejected.map { it.tags["rc.op"] })
    }

    @Test
    fun theQuestChipShowsOnANewPostAndStaysClosedOnceDismissed() = runTest {
        val w = World(this)
        w.app.authBackend.rest = { r ->
            if (r.url.endsWith("/private-api/quests")) HttpResult(200, """{"daily":[{"id":"post","progress":0}],"streak":{"current":2,"at_risk":false}}""") else null
        }
        val m = w.newPost(this)
        assertEquals("Daily post 0/1 \u00B7 \uD83D\uDD25 2 day streak", m.current.questChip)
        m.dismissQuestChip()
        assertNull(m.current.questChip)
        assertNull(w.newPost(this).current.questChip, "closed for this run of the app")
        // replies and edits never ask for quests
        w.posts["alice/root"] = entry("alice", "root", "Root", "root body")
        val asOther = World(this)
        asOther.app.authBackend.rest = w.app.authBackend.rest
        asOther.posts["alice/root"] = entry("alice", "root", "Root", "root body")
        val reply = asOther.newPost(this, EditorArgs(EditorKind.REPLY, "alice", "root"))
        assertNull(reply.current.questChip)
        reply.setBody("too short", TextSelection(0))
        assertTrue(reply.current.showsShortReplyHint)
        reply.setBody("this reply is clearly long enough to count", TextSelection(0))
        assertFalse(reply.current.showsShortReplyHint)
    }

    @Test
    fun theStoreRatingIsAskedOnceAfterAPublishWhenTheAppWasUsedEnough() = runTest {
        val w = World(this)
        var asked = 0
        w.app.env.requestReview = { asked++; true }
        // the prompt is only asked for over an unlocked app
        w.app.env.appLock.start()
        val rating = w.app.env.rating
        assertFalse(rating.shouldRequest(), "one session so far")
        repeat(4) { rating.recordSession() }
        assertFalse(rating.shouldRequest(), "five sessions, but first used today")
        w.app.now += 3 * AppRating.DAY_MILLIS
        assertTrue(rating.shouldRequest())
        val m = w.newPost(this)
        w.fill(m, this)
        m.submit()
        testScheduler.advanceUntilIdle()
        assertEquals(1, asked)
        assertFalse(rating.shouldRequest(), "asked once, never again")
        val again = w.newPost(this)
        w.fill(again, this, title = "Second post")
        again.submit()
        testScheduler.advanceUntilIdle()
        assertEquals(1, asked)
    }

    @Test
    fun aTokenAccountWithoutThePostingGrantIsOfferedItOncePerSubmit() = runTest {
        val w = World(this)
        w.postingAuths = "[]"
        KeyVault(w.app.store).save(VaultAccount(user, AuthType.HIVE_SIGNER, accessToken = "token-$user"))
        val m = w.newPost(this)
        w.fill(m, this)
        m.submit()
        testScheduler.advanceUntilIdle()
        assertTrue(m.current.authorityPrompt, "RN: Enable Faster Posting")
        assertNull(w.app.env.signing.current.prompt, "nothing is signed before the answer")
        // skip: the submit goes on (with the account's token) and the prompt does not come back in this submit
        m.answerAuthorityPrompt(grant = false)
        testScheduler.advanceUntilIdle()
        assertFalse(m.current.authorityPrompt)
        assertEquals(EditorDone.Published(user, "my-first-post", null), m.current.done)

        // a skip is not remembered: the next submit asks again; "grant" goes to signing the account_update (active)
        val w2 = World(this)
        w2.postingAuths = "[]"
        KeyVault(w2.app.store).save(VaultAccount(user, AuthType.HIVE_SIGNER, accessToken = "token-$user"))
        val m2 = w2.newPost(this)
        w2.fill(m2, this)
        m2.submit()
        testScheduler.advanceUntilIdle()
        assertTrue(m2.current.authorityPrompt)
        m2.answerAuthorityPrompt(grant = true)
        testScheduler.advanceUntilIdle()
        val prompt = w2.app.env.signing.current.prompt
        assertNotNull(prompt, "the grant needs the active authority: HiveSigner's page or the upgrade sheet, never a silent broadcast")
        assertNull(m2.current.done, "the post waits for the grant")
        w2.app.env.signing.cancel()
        testScheduler.advanceUntilIdle()
        assertNull(m2.current.done, "RN: a grant that did not happen aborts this submit")
        assertTrue(PostingAuthorityPrompt.usesWalletOrToken(VaultAccount("a", AuthType.HIVE_AUTH)))
        assertTrue(PostingAuthorityPrompt.usesWalletOrToken(VaultAccount("a", AuthType.ACTIVE_KEY, activeKey = "k", accessToken = "t")))
        assertFalse(PostingAuthorityPrompt.usesWalletOrToken(VaultAccount("a", AuthType.POSTING_KEY, postingKey = "k", accessToken = "t")))
        assertFalse(PostingAuthorityPrompt.usesWalletOrToken(VaultAccount("a", AuthType.ACTIVE_KEY, activeKey = "k")))
    }

    // ---- navigation ----

    @Test
    fun editorScreensSaveOnlyIdsAndLeaveTheStackOnAnAccountChange() {
        val screens = listOf(
            AppScreen.Editor(), AppScreen.Editor.of("hive-125125"), AppScreen.Editor.of("alice/post"), AppScreen.Editor.of("reply:alice/post"),
            AppScreen.Editor.of("draft:d1"), AppScreen.Editor.of("template:t1"), AppScreen.Drafts(1),
            AppScreen.Editor(EditorArgs(EditorKind.REPLY, "a", "p", tags = listOf("x", "y"), rootAuthor = "r", rootPermlink = "rp")),
        )
        screens.forEach { assertEquals(it, NavState.decodeScreen(NavState.encodeScreen(it))) }
        assertEquals(EditorKind.EDIT_POST, (AppScreen.Editor.of("alice/post")).args.kind)
        assertEquals("hive-125125", AppScreen.Editor.of("hive-125125").args.community)
        assertEquals(AppScreen.Editor(), AppScreen.of(RouteName.EDITOR))
        assertEquals(AppScreen.Drafts(0), AppScreen.of(RouteName.DRAFTS))
        val nav = NavState().push(AppScreen.Post("a", "p")).push(AppScreen.Editor()).push(AppScreen.Drafts())
        assertEquals(listOf<AppScreen>(AppScreen.Post("a", "p")), nav.afterAccountChange().screens, "an editor belongs to its account")
        assertEquals(AppScreen.Login, NavState().pushGated(AppScreen.Editor(), loggedIn = false).top)
    }
}
