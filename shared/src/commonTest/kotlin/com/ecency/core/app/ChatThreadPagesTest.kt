package com.ecency.core.app

import com.ecency.core.api.chat.ChatApi
import com.ecency.core.api.chat.ChatPost
import com.ecency.core.api.rpc.HttpResult
import com.ecency.core.auth.AuthHttpRequest
import com.ecency.core.auth.HasSocket
import com.ecency.core.auth.HasSocketFactory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A page of messages and what happens while it is on its way: the server read the page at one moment, the conversation
 * shows it later. What was said, changed or removed in between is newer, whichever comes first.
 */
class ChatThreadPagesTest {
    private fun request(f: ChatFixture, method: String, path: String, body: String? = null) =
        f.chat.http(AuthHttpRequest(method, "https://ecency.com/api/mattermost/channels/$path", mapOf(ChatApi.TOKEN_HEADER to "demo-chat-token"), body))!!

    private fun opened(f: ChatFixture, id: String = "ch-ecency"): ChatThreadModel {
        f.env.chat.hint(id, ChatHint(null, "Ecency", emptyMap()), ChatFixture.USER)
        return f.env.chat.threadModel(id, "O").also { it.setActive(true); it.start(); f.run(1) }
    }

    private fun byLink(f: ChatFixture, id: String): ChatThreadModel = f.env.chat.threadModel(id, "").also { it.setActive(true); it.start(); f.run(1) }

    private fun rows(m: ChatThreadModel) = m.current.items.filterIsInstance<ChatMessageItem>()

    private fun texts(m: ChatThreadModel) = rows(m).map { it.post.message }

    private fun row(m: ChatThreadModel, text: String) = rows(m).first { it.post.message == text }

    /** The next page asked for: the newest one, or one before a message. It answers once the returned signal completes. */
    private fun hold(f: ChatFixture, id: String = "ch-ecency", before: Boolean = false) =
        f.holdNext { it.method == "GET" && "/$id/posts" in it.url && ("before=" in it.url) == before }

    /** All messages of [id] as the server has them, newest first. */
    private fun server(f: ChatFixture, id: String): List<ChatPost> {
        val size = f.chat.pageSize
        f.chat.pageSize = 1_000
        return ChatPost.parseList(Json.parseToJsonElement(request(f, "GET", "$id/posts").body)).filter { !it.isSystemJoin }.also { f.chat.pageSize = size }
    }

    private fun told(p: ChatPost) =
        "${p.message}${if (p.editAt > 0) " (edited)" else ""}${if (p.isPinned) " (pinned)" else ""} ${p.reactions.map { "${it.emojiName} ${it.userId}" }.sorted()}"

    /** What the conversation shows and the server has, from the oldest message shown on; null when they are the same. */
    private fun difference(f: ChatFixture, m: ChatThreadModel, id: String = "ch-ecency"): String? {
        val shown = rows(m).map { told(it.post) }
        val there = server(f, id).filter { p -> p.timestamp >= (rows(m).lastOrNull()?.timestamp ?: 0) }.map(::told)
        return if (shown == there) null else if (shown.toSet() == there.toSet()) "order $shown" else "only shown ${shown - there.toSet()}, only at the server ${there - shown.toSet()}"
    }

    // ---- everything that can happen while a page is on its way ----

    /** Which page is on its way; [has]: the thread has the messages already that change meanwhile, else this page brings them. */
    private enum class Page(val has: Boolean) { FIRST_AFTER_A_JOIN(false), REFRESH(true), RETURN(true), RETURN_THAT_BRINGS_THEM(false), PAGE_BEFORE(false) }

    private class Case(val f: ChatFixture, val m: ChatThreadModel, val channel: String) {
        val theirs get() = f.chat.idOf(channel, THEIRS)!!
        val mine get() = f.chat.idOf(channel, MINE)!!
    }

    /** What others do, told by the connection. */
    private val byOthers: List<Pair<String, Case.() -> Unit>> = listOf(
        "a message" to { f.chat.incoming(channel, "said meanwhile") },
        "an edit" to { f.chat.edit(channel, theirs, "better words") },
        "a removal" to { f.chat.remove(channel, theirs) },
        "a reaction" to { f.chat.react(channel, theirs, "smile", "spike-dave") },
        "a reaction taken back" to { f.chat.react(channel, theirs, "heart", "spike-carol", back = true) },
        "the reader's message" to { m.setText("mine meanwhile"); m.send() },
    )

    /** What the reader does to a message on screen. */
    private val byTheReader: List<Pair<String, Case.() -> Unit>> = listOf(
        "the reader's edit" to { m.startEdit(row(m, MINE)); m.setText("my better words"); m.send() },
        "the reader's removal" to { m.remove(row(m, MINE)) },
        "the reader's reaction" to { m.react(row(m, THEIRS), "smile") },
        "the reader's reaction taken back" to { m.react(row(m, THEIRS), "tada") },
        "the reader's pin" to { m.setPinned(theirs, true) },
        "the reader's pin taken away" to { m.setPinned(mine, false) },
    )

    /** Two messages with reactions, one of them pinned, said while no connection tells of them. */
    private fun say(f: ChatFixture, channel: String) {
        f.chat.incoming(channel, THEIRS)
        f.run(1_000)
        f.chat.echoOwn(channel, MINE, "")
        val theirs = f.chat.idOf(channel, THEIRS)!!
        f.chat.react(channel, theirs, "heart", "spike-carol")
        request(f, "POST", "$channel/posts/$theirs/reactions", """{"emoji":"tada"}""")
        request(f, "POST", "$channel/posts/${f.chat.idOf(channel, MINE)}/pin")
        f.run(1_000)
    }

    @Test
    fun whatHappensWhileAPageIsOnItsWayIsNeitherLostNorUndone() = runTest {
        val wrong = mutableListOf<String>()
        for (page in Page.entries) for ((what, happens) in if (page.has) byOthers + byTheReader else byOthers) {
            val f = ChatFixture(this)
            f.start()
            val channel = if (page == Page.FIRST_AFTER_A_JOIN) "ch-public" else "ch-ecency"
            f.chat.pageSize = 16
            if (page != Page.RETURN_THAT_BRINGS_THEM) say(f, channel)
            if (page == Page.PAGE_BEFORE) repeat(16) { f.chat.incoming(channel, "later $it"); f.run(1_000) }
            val m = if (page == Page.FIRST_AFTER_A_JOIN) byLink(f, channel) else opened(f)
            val case = Case(f, m, channel)
            val gone = mutableSetOf<String>()
            var shown = emptyList<ChatMessageItem>()
            // what is shown stays, as long as the server has it
            val watch = launch {
                m.state.collect { s ->
                    val now = s.items.filterIsInstance<ChatMessageItem>()
                    if (now.map { it.id }.distinct().size != now.size) wrong += "$page, $what: shown twice"
                    gone += shown.map { it.id } - now.map { it.id }.toSet()
                    shown = now
                }
            }
            try {
                if (page == Page.RETURN || page == Page.RETURN_THAT_BRINGS_THEM) { m.setActive(false); f.run(1) }
                if (page == Page.RETURN_THAT_BRINGS_THEM) say(f, channel)
                val answer = hold(f, channel, before = page == Page.PAGE_BEFORE)
                when (page) {
                    Page.FIRST_AFTER_A_JOIN -> m.join()
                    Page.REFRESH -> m.refresh()
                    Page.RETURN, Page.RETURN_THAT_BRINGS_THEM -> m.setActive(true)
                    Page.PAGE_BEFORE -> m.loadMore()
                }
                f.run(1)
                assertTrue(m.current.connected, "$page: told while the page is out")
                assertEquals(page.has, texts(m).containsAll(listOf(THEIRS, MINE)), "$page")
                case.happens()
                f.run(1_000)
                answer.complete(Unit)
                f.run(1)
                difference(f, m, channel)?.let { wrong += "$page, $what: $it" }
                f.run(60_000)
                difference(f, m, channel)?.let { wrong += "$page, $what, a minute later: $it" }
                val there = server(f, channel).map { it.id }.toSet()
                if (gone.any { it in there }) wrong += "$page, $what: gone for a moment"
            } finally {
                f.app.authBackend.gate = null
                watch.cancel()
                m.close()
                f.run(1)
            }
        }
        assertEquals(emptyList(), wrong.distinct(), "${wrong.distinct().size} wrong")
    }

    /** Two pages can be on their way at once, and each may be the only one to tell of a change. */
    @Test
    fun aReturnTellsOfAChangeAlsoWhileAPageBeforeLoads() = runTest {
        for (first in listOf("the page before", "the newest page")) for (missed in listOf(0, 20)) {
            val what = "$first first, $missed missed"
            val f = ChatFixture(this)
            f.start()
            f.chat.pageSize = 16
            repeat(40) { f.chat.incoming("ch-ecency", "said $it"); f.run(1_000) }
            val m = opened(f)
            try {
                assertEquals(16, rows(m).size)
                m.setActive(false)
                f.run(1)
                f.chat.edit("ch-ecency", f.chat.idOf("ch-ecency", "said 25")!!, "better words")
                f.chat.remove("ch-ecency", f.chat.idOf("ch-ecency", "said 26")!!)
                repeat(missed) { f.chat.incoming("ch-ecency", "missed $it"); f.run(1_000) }
                val newest = hold(f)
                m.setActive(true)
                f.run(1)
                val older = hold(f, before = true)
                m.loadMore()
                f.run(1)
                val answers = if (first == "the page before") listOf(older, newest) else listOf(newest, older)
                answers[0].complete(Unit)
                f.run(1)
                // so much is said next that the messages in question are on no newest page any more
                repeat(12) { f.chat.incoming("ch-ecency", "later $it"); f.run(1_000) }
                answers[1].complete(Unit)
                f.run(5_000)
                assertEquals(null, difference(f, m), what)
                while (m.current.hasMore) { m.loadMore(); f.run(1) }
                assertEquals(null, difference(f, m), "$what, all of it")
                assertTrue("said 0" in texts(m), what)
            } finally {
                m.close()
                f.run(1)
            }
        }
    }

    /**
     * Back after more than a page was said, and up to the oldest message at once: the thread starts over from the newest
     * page, so the page before that was asked for no longer fits. The one that does is asked for by itself, as the list
     * asks only when its end comes into view.
     */
    @Test
    fun aPageBeforeThatNoLongerFitsIsAskedForAgain() = runTest {
        val f = ChatFixture(this)
        f.chat.seedHistory("ch-ecency", read = 60)
        f.start()
        f.chat.pageSize = 16
        val m = opened(f)
        try {
            m.setActive(false)
            f.run(1)
            repeat(20) { f.chat.incoming("ch-ecency", "missed $it"); f.run(1_000) }
            val newest = hold(f)
            m.setActive(true)
            f.run(1)
            val older = hold(f, before = true)
            m.loadMore()
            f.run(1)
            newest.complete(Unit)
            f.run(1)
            assertEquals("missed 4", texts(m).last(), "the thread starts over")
            assertTrue(m.current.isLoading)
            val asked = f.paths().size
            older.complete(Unit)
            f.run(1)
            assertEquals(listOf("GET channels/ch-ecency/posts?before=${f.chat.idOf("ch-ecency", "missed 4")}"), f.paths().drop(asked).filter { it.startsWith("GET channels/ch-ecency/posts?") })
            assertTrue(m.current.items.size > 20, "the page before shows")
            assertFalse(m.current.isLoading)
            assertEquals(null, difference(f, m))
        } finally {
            m.close()
        }
    }

    /** Two messages of the very same moment, one on the page and one not: the server has both, so both stay. */
    @Test
    fun twoMessagesOfOneMomentAtTheEdgeOfAPageStay() = runTest {
        for (what in listOf("told with the time of the oldest message read", "told with the time of the oldest one on the page of a refresh", "held with the time of the oldest one on the page of a return", "the reader's own with the time of the newest one on a page a moment behind")) {
            val f = ChatFixture(this)
            f.start()
            f.chat.pageSize = 16
            val at = f.app.clock() + 60_000
            fun say(text: String, time: Long) = f.chat.incoming("ch-ecency", text, aheadMillis = time - f.app.clock())
            say("the oldest", at)
            // it stands behind the other one, so a page of 16 ends between the two
            if (what.startsWith("held")) say("the same moment", at)
            repeat(15) { say("later $it", at + 1_000 + it) }
            if (what.startsWith("held")) f.chat.pageSize = 17
            val m = opened(f)
            val other: String
            try {
                assertEquals(if (what.startsWith("held")) "the same moment" else "the oldest", texts(m).last(), what)
                f.chat.pageSize = 16
                when (what) {
                    "told with the time of the oldest message read" -> { other = "the same moment"; say(other, at) }
                    "told with the time of the oldest one on the page of a refresh" -> {
                        other = "the same moment"
                        val page = hold(f)
                        m.refresh()
                        f.run(1)
                        say(other, at)
                        f.run(1)
                        page.complete(Unit)
                    }
                    "held with the time of the oldest one on the page of a return" -> { other = "the same moment"; m.setActive(false); f.run(1); m.setActive(true) }
                    else -> {
                        other = "mine"
                        f.run(120_000)
                        say("theirs", f.app.clock())
                        val behind = request(f, "GET", "ch-ecency/posts").body
                        m.setText(other)
                        m.send()
                        f.run()
                        assertEquals(1, rows(m).filter { it.post.message in listOf("theirs", "mine") }.map { it.timestamp }.distinct().size, what)
                        f.before = { r -> if (r.method == "GET" && r.url.endsWith("/ch-ecency/posts")) HttpResult(200, behind) else null }
                        m.refresh()
                    }
                }
                f.run(1)
                assertEquals(1, texts(m).count { it == other }, what)
            } finally {
                f.before = null
                m.close()
                f.run(1)
            }
        }
    }

    /** The page of a return comes after the one of a pull to refresh that was asked for later: the later one stands. */
    @Test
    fun aPageAskedForEarlierUndoesNothingOfALaterOne() = runTest {
        val f = ChatFixture(this)
        f.start()
        say(f, "ch-ecency")
        val m = opened(f)
        try {
            m.setActive(false)
            f.run(1)
            val early = hold(f)
            m.setActive(true)
            f.run(1)
            f.chat.dropSockets()
            f.chat.edit("ch-ecency", f.chat.idOf("ch-ecency", THEIRS)!!, "better words")
            f.chat.remove("ch-ecency", f.chat.idOf("ch-ecency", MINE)!!)
            m.refresh()
            f.run(1)
            assertEquals("better words", texts(m).first())
            assertEquals(null, difference(f, m))
            early.complete(Unit)
            f.run(1)
            assertEquals(null, difference(f, m))
        } finally {
            m.close()
        }
    }

    /** The number of members in the header is the one of the page asked for last, whichever answers first. */
    @Test
    fun aPageAskedForEarlierDoesNotBringBackTheNumberOfMembers() = runTest {
        for (later in listOf("a pull to refresh", "the page before")) {
            val f = ChatFixture(this)
            f.start()
            f.chat.pageSize = 16
            repeat(20) { f.chat.incoming("ch-ecency", "said $it"); f.run(1_000) }
            val m = opened(f)
            try {
                m.setActive(false)
                f.run(1)
                val early = hold(f)
                m.setActive(true)
                f.run(1)
                val then = m.current.memberCount
                f.chat.memberJoins("ch-ecency", "spike-frank")
                if (later == "the page before") m.loadMore() else m.refresh()
                f.run(1)
                assertEquals(then + 1, m.current.memberCount, later)
                early.complete(Unit)
                f.run(1)
                assertEquals(then + 1, m.current.memberCount, "$later, the earlier page answers last")
            } finally {
                m.close()
                f.run(1)
            }
        }
    }

    /** A page before whose messages were all removed while it was on its way is not the beginning of the conversation. */
    @Test
    fun aPageBeforeWithNothingLeftOnItIsNotTheEnd() = runTest {
        val f = ChatFixture(this)
        f.start()
        f.chat.pageSize = 16
        repeat(20) { f.chat.incoming("ch-ecency", "said $it"); f.run(1_000) }
        val m = opened(f)
        try {
            assertEquals("said 4", texts(m).last())
            f.chat.pageSize = 2
            val older = hold(f, before = true)
            m.loadMore()
            f.run(1)
            for (t in listOf("said 3", "said 2")) f.chat.remove("ch-ecency", f.chat.idOf("ch-ecency", t)!!)
            f.run(1)
            older.complete(Unit)
            f.run(1)
            assertEquals("said 4", texts(m).last())
            assertTrue(m.current.hasMore)
            m.loadMore()
            f.run(1)
            assertEquals("said 0", texts(m).last())
            assertEquals(null, difference(f, m))
        } finally {
            m.close()
        }
    }

    // ---- an answer that comes late ----

    /** What the reader did is answered after the connection or a page told of it, and of what came after it. */
    @Test
    fun aLateAnswerToTheReaderUndoesNothing() = runTest {
        for (what in listOf("a message that was removed since", "a message a page brought and that was removed since", "an edit that was edited again since", "a reaction a page brought already")) {
            val f = ChatFixture(this)
            f.start()
            say(f, "ch-ecency")
            val m = opened(f)
            try {
                // back a second later, the connection does not tell of what was said meanwhile
                if (what.startsWith("a message a page")) f.chat.dropSockets()
                val answer = f.holdNext { it.method != "GET" && ("/ch-ecency/posts" in it.url) }
                when (what) {
                    "a message that was removed since", "a message a page brought and that was removed since" -> { m.setText("mine"); m.send() }
                    "an edit that was edited again since" -> { m.startEdit(row(m, MINE)); m.setText("first"); m.send() }
                    else -> m.react(row(m, THEIRS), "smile")
                }
                f.run(2_000)
                when (what) {
                    "a message that was removed since", "a message a page brought and that was removed since" -> {
                        assertEquals("mine", texts(m).first(), "told by the connection or a page")
                        f.chat.remove("ch-ecency", f.chat.idOf("ch-ecency", "mine")!!)
                    }
                    "an edit that was edited again since" -> f.chat.edit("ch-ecency", f.chat.idOf("ch-ecency", "first")!!, "second")
                    else -> Unit
                }
                f.run(1_000)
                m.refresh()
                f.run(1)
                assertEquals(null, difference(f, m), "$what: before the answer")
                answer.complete(Unit)
                f.run(1_000)
                assertEquals(null, difference(f, m), what)
                assertFalse(m.current.sending, what)
            } finally {
                m.close()
                f.run(1)
            }
        }
    }

    /** On and off again before the first tap is answered: the chat gets the two in order, and what was tapped last stays. */
    @Test
    fun theLastTapOnAReactionOrAPinStays() = runTest {
        for (what in listOf("a reaction", "a pin")) {
            val f = ChatFixture(this)
            f.start()
            say(f, "ch-ecency")
            val m = opened(f)
            fun tap(on: Boolean) = if (what == "a pin") m.setPinned(row(m, THEIRS).id, on) else m.react(row(m, THEIRS), "smile")
            fun stands() = row(m, THEIRS).post.let { p -> if (what == "a pin") p.isPinned else p.reactions.any { it.emojiName == "smile" } }
            try {
                val answer = f.holdNext { it.method == "POST" && (it.url.endsWith("/reactions") || it.url.endsWith("/pin")) }
                tap(true)
                m.refresh()
                f.run(1_000)
                assertTrue(stands(), "$what: a page has it before the answer comes")
                tap(false)
                m.react(row(m, THEIRS), "rocket")
                f.run(1_000)
                assertTrue(row(m, THEIRS).post.reactions.any { it.emojiName == "rocket" }, "$what: another reaction does not wait")
                answer.complete(Unit)
                f.run(1_000)
                assertFalse(stands(), what)
                assertEquals(null, difference(f, m), what)
                assertEquals(1, m.current.pinnedCount, "$what: the reader's own message stays pinned")
            } finally {
                m.close()
                f.run(1)
            }
        }
    }

    /** A pin and the count of the pinned messages can be on their way at once: the number is the chat's, whichever is answered first. */
    @Test
    fun theNumberOfPinnedMessagesIsRightWhicheverAnswerComesFirst() = runTest {
        for (pins in listOf(true, false)) for (pinFirst in listOf(true, false)) {
            val what = "${if (pins) "pinned" else "taken down"}, ${if (pinFirst) "the pin" else "the count"} is answered first"
            val f = ChatFixture(this)
            val id = twoPinned(f)
            if (pins) request(f, "DELETE", "ch-ecency/posts/$id/pin")
            // the count fails at first, so the next page asks for it again
            f.before = { r -> if (r.url.endsWith("/pinned")) HttpResult(503, "") else null }
            val m = opened(f)
            f.before = null
            try {
                val late = f.holdNext { it.url.endsWith(if (pinFirst) "/pinned" else "/pin") }
                if (pinFirst) m.refresh() else m.setPinned(id, pins)
                f.run(1)
                if (pinFirst) m.setPinned(id, pins) else m.refresh()
                f.run(1)
                late.complete(Unit)
                f.run(1)
                assertEquals(if (pins) 2 else 1, m.current.pinnedCount, what)
                assertEquals(null, difference(f, m), what)
            } finally {
                m.close()
                f.run(1)
            }
        }
    }

    /** What the reader pinned and someone else took down since does not count once the pinned messages are read again. */
    @Test
    fun theReadersPinCountsOnlyAsLongAsItStands() = runTest {
        val f = ChatFixture(this)
        val id = twoPinned(f)
        // the count fails at first, so the next page asks for it again
        f.before = { r -> if (r.url.endsWith("/pinned")) HttpResult(503, "") else null }
        val m = opened(f)
        f.before = null
        try {
            m.setPinned(id, true)
            f.run(1)
            request(f, "DELETE", "ch-ecency/posts/$id/pin")
            m.refresh()
            f.run(1)
            assertEquals(1, m.current.pinnedCount)
        } finally {
            m.close()
            f.run(1)
        }
    }

    /** A second tap before the answer takes down the same message, and leaves the other one pinned. */
    @Test
    fun aMessageTakenDownTwiceIsCountedOnce() = runTest {
        val f = ChatFixture(this)
        val id = twoPinned(f)
        val m = opened(f)
        try {
            assertEquals(2, m.current.pinnedCount)
            repeat(2) { m.setPinned(id, false) }
            f.run(1)
            assertEquals(1, m.current.pinnedCount)
        } finally {
            m.close()
            f.run(1)
        }
    }

    /** A pinned message that is removed does not count any more, also when the count was read before that. */
    @Test
    fun aRemovedMessageIsNotCountedAsPinned() = runTest {
        for (late in listOf(false, true)) {
            val f = ChatFixture(this)
            val id = twoPinned(f)
            val count = if (late) f.holdNext { it.url.endsWith("/pinned") } else null
            val m = opened(f)
            try {
                f.chat.remove("ch-ecency", id)
                f.run(1)
                count?.complete(Unit)
                f.run(1)
                assertEquals(1, m.current.pinnedCount, "late=$late")
            } finally {
                m.close()
                f.run(1)
            }
        }
    }

    /** Two pinned messages, the reader's own is the one returned. */
    private fun twoPinned(f: ChatFixture): String {
        f.start()
        say(f, "ch-ecency")
        for (text in listOf(THEIRS, MINE)) request(f, "POST", "ch-ecency/posts/${f.chat.idOf("ch-ecency", text)}/pin")
        return f.chat.idOf("ch-ecency", MINE)!!
    }

    // ---- what was removed while nobody was told ----

    @Test
    fun aMessageRemovedWhileTheReaderWasAwayIsGoneOnReturn() = runTest {
        for (how in listOf("away", "the connection was lost")) {
            val f = ChatFixture(this)
            f.start()
            for (t in listOf("old", "stays", "to go", "stays too")) { f.chat.incoming("ch-ecency", t); f.run(1_000) }
            f.chat.echoOwn("ch-ecency", "mine to go", "")
            f.run(1_000)
            f.chat.pageSize = 4
            val m = opened(f)
            try {
                assertEquals(listOf("mine to go", "stays too", "to go", "stays", "old"), texts(m).take(5))
                val held = texts(m)
                if (how == "away") m.setActive(false) else f.chat.dropSockets()
                f.run(1)
                for (t in listOf("mine to go", "to go")) f.chat.remove("ch-ecency", f.chat.idOf("ch-ecency", t)!!)
                f.run(500)
                assertEquals(held, texts(m), "$how: nothing is told")
                if (how == "away") m.setActive(true)
                f.run(5_000)
                assertTrue(m.current.connected)
                assertEquals(held - setOf("mine to go", "to go"), texts(m), "$how: those are gone and no other")
            } finally {
                m.close()
                f.run(1)
            }
        }
    }

    /** The connection opens and says nothing: what is said shows once the next one is up, without the reader doing anything. */
    @Test
    fun whatIsSaidWhileTheConnectionStaysSilentShows() = runTest {
        val f = ChatFixture(this)
        var silent = true
        f.app.relay.chat = HasSocketFactory {
            if (!silent) return@HasSocketFactory f.chat.socket()
            object : HasSocket {
                override suspend fun send(text: String) = Unit
                override val incoming = Channel<String>()
                override suspend fun close() { incoming.close() }
            }
        }
        f.start()
        val m = opened(f)
        try {
            assertFalse(m.current.connected)
            f.chat.incoming("ch-ecency", "said meanwhile")
            silent = false
            f.run(ChatSocket.HELLO_TIMEOUT_MILLIS + ChatSocket.RECONNECT_BASE_MILLIS)
            assertTrue(m.current.connected)
            assertEquals(null, difference(f, m))
        } finally {
            m.close()
        }
    }

    // ---- a message in its place ----

    /** A connection whose messages from the server stand still while [held]. */
    private class Slow(val f: ChatFixture, scope: TestScope) {
        private val waiting = mutableListOf<Pair<Channel<String>, String>>()
        var held = false
            set(value) {
                field = value
                if (!value) { waiting.forEach { (to, text) -> to.trySend(text) }; waiting.clear() }
            }

        init {
            f.app.relay.chat = HasSocketFactory {
                val server = f.chat.socket()
                val told = Channel<String>(Channel.UNLIMITED)
                scope.backgroundScope.launch { for (text in server.incoming) if (held) waiting += told to text else told.trySend(text); told.close() }
                object : HasSocket {
                    override suspend fun send(text: String) = server.send(text)
                    override val incoming = told
                    override suspend fun close() { told.close(); server.close() }
                }
            }
        }
    }

    @Test
    fun aMessageToldLateStandsInItsPlace() = runTest {
        val f = ChatFixture(this)
        val line = Slow(f, this)
        f.start()
        val m = opened(f)
        try {
            line.held = true
            f.chat.incoming("ch-ecency", "said first")
            f.run(1_000)
            m.setText("mine")
            m.send()
            f.run(1)
            assertEquals("mine", texts(m).first(), "answered before the earlier one is told")
            line.held = false
            f.run(1)
            assertEquals(listOf("mine", "said first"), texts(m).take(2))
            assertEquals(null, difference(f, m))
        } finally {
            m.close()
        }
    }

    /** The pages before bring it, with everything between: next to the oldest message shown it would stand over a gap. */
    @Test
    fun aMessageToldLateThatIsOlderThanWhatIsLoadedComesWithThePagesBefore() = runTest {
        val f = ChatFixture(this)
        val line = Slow(f, this)
        f.start()
        f.chat.pageSize = 16
        val m = opened(f)
        try {
            line.held = true
            f.chat.incoming("ch-ecency", "said first")
            f.run(1_000)
            repeat(20) { f.chat.incoming("ch-ecency", "later $it"); f.run(100) }
            m.refresh()
            f.run(1)
            assertEquals("later 4", texts(m).last())
            line.held = false
            f.run(1)
            assertEquals("later 4", texts(m).last())
            m.loadMore()
            f.run(1)
            assertEquals(null, difference(f, m))
            assertTrue("said first" in texts(m))
        } finally {
            m.close()
        }
    }

    // ---- the reader's own message ----

    /** The answer to a send says that the message is in: a page read a moment before that does not take it away. */
    @Test
    fun theReadersMessageStaysWhenThePageIsAMomentBehind() = runTest {
        for (how in listOf("refresh", "return")) {
            val f = ChatFixture(this)
            val line = Slow(f, this)
            f.start()
            val m = opened(f)
            try {
                val old = request(f, "GET", "ch-ecency/posts").body
                line.held = true
                m.setText("mine")
                m.send()
                f.run(1_000)
                assertEquals("mine", texts(m).first())
                f.before = { r -> if (r.method == "GET" && r.url.endsWith("/ch-ecency/posts")) HttpResult(200, old) else null }
                if (how == "refresh") m.refresh() else { m.setActive(false); f.run(1); m.setActive(true) }
                f.run(1_000)
                assertEquals("mine", texts(m).first(), how)
                assertEquals(1, texts(m).count { it == "mine" }, how)
                // read again, the page has it: once; and then it goes when the server no longer has it
                f.before = null
                m.refresh()
                f.run(1_000)
                assertEquals(1, texts(m).count { it == "mine" }, how)
                request(f, "DELETE", "ch-ecency/posts/${row(m, "mine").id}")
                m.refresh()
                f.run(1_000)
                assertFalse("mine" in texts(m), how)
            } finally {
                f.before = null
                m.close()
                f.run(1)
            }
        }
    }

    /** Kept only for as long as a page may be a moment behind: when it was removed it goes. */
    @Test
    fun theReadersMessageGoesWhenItWasRemoved() = runTest {
        for (what in listOf("a page brought it", "others wrote after it", "no page had it")) {
            val f = ChatFixture(this)
            val line = Slow(f, this)
            f.start()
            val m = opened(f)
            try {
                val slow = CompletableDeferred<Unit>()
                if (what == "a page brought it") {
                    // asked for before the message was sent, read by the server after it
                    f.app.authBackend.gate = { r -> if (r.method == "GET" && r.url.endsWith("/ch-ecency/posts")) slow.await() }
                    m.refresh()
                    f.run(1)
                }
                m.setText("mine")
                m.send()
                f.run(1_000)
                slow.complete(Unit)
                f.run(1)
                f.app.authBackend.gate = null
                assertEquals("mine", texts(m).first(), what)
                // removed on another device, and the connection does not tell of it
                line.held = true
                f.chat.remove("ch-ecency", row(m, "mine").id)
                if (what == "others wrote after it") f.chat.incoming("ch-ecency", "said after it")
                m.refresh()
                f.run(1)
                if (what == "no page had it") {
                    assertEquals("mine", texts(m).first(), "$what: the page may be a moment behind")
                    m.refresh()
                    f.run(1)
                }
                assertFalse("mine" in texts(m), what)
                assertEquals(null, difference(f, m), what)
            } finally {
                m.close()
                f.run(1)
            }
        }
    }

    /** The connection died without a word: the message the reader sent meanwhile does not hide that others were missed before it. */
    @Test
    fun moreThanAPageMissedBeforeTheReadersMessageLeavesNoHole() = runTest {
        val f = ChatFixture(this)
        val line = Slow(f, this)
        f.start()
        val m = opened(f)
        try {
            line.held = true
            repeat(DemoChat.PAGE + 5) { f.chat.incoming("ch-ecency", "missed $it"); f.run(10) }
            m.setText("mine")
            m.send()
            f.run(1)
            assertEquals("mine", texts(m).first())
            f.chat.dropSockets()
            f.run(1)
            line.held = false
            f.run(60_000)
            assertTrue(m.current.connected)
            while (m.current.hasMore) { m.loadMore(); f.run(1) }
            assertEquals(null, difference(f, m))
            assertEquals(DemoChat.PAGE + 5, texts(m).count { it.startsWith("missed") })
        } finally {
            m.close()
        }
    }

    private fun isCreate(r: AuthHttpRequest) = r.method == "POST" && r.url.endsWith("/posts")

    /** The network goes. What the reader sends gets in or not ([getsIn]); no answer comes back and nothing is told until it is back. */
    private fun networkGoes(f: ChatFixture, getsIn: Boolean) {
        f.app.relay.chat = HasSocketFactory { throw IllegalStateException("offline") }
        f.chat.dropSockets()
        f.before = { r -> if (getsIn && isCreate(r)) f.chat.http(r); throw IllegalStateException("offline") }
    }

    private fun networkIsBack(f: ChatFixture) {
        f.app.relay.chat = HasSocketFactory { f.chat.socket() }
        f.before = null
    }

    /**
     * The message went in and its answer was lost with the network: the reader is told that it could not be sent, and taps
     * again. It stands in the conversation once, however long they waited and however much was said meanwhile.
     */
    @Test
    fun aMessageWhoseAnswerWasLostIsPostedOnce() = runTest {
        for (what in listOf("tapped again at once", "tapped again after a while", "others wrote meanwhile", "others wrote more than a page", "sent before anything could be read")) {
            val f = ChatFixture(this)
            f.start()
            if (what == "sent before anything could be read") networkGoes(f, getsIn = false)
            val m = opened(f)
            try {
                networkGoes(f, getsIn = true)
                m.setText("see you there")
                m.send()
                f.run(1)
                assertEquals("see you there", m.current.text, what)
                assertFalse(m.current.sending, what)
                f.run(if (what == "tapped again at once") 2_000 else 5 * 60_000)
                if (what == "others wrote more than a page") repeat(2 * f.chat.pageSize) { f.chat.incoming("ch-ecency", "said later $it"); f.run(1) }
                var page: CompletableDeferred<Unit>? = null
                if (what == "others wrote meanwhile") {
                    // the connection is up again, what was missed is still on its way
                    networkIsBack(f)
                    page = hold(f)
                    f.run(ChatSocket.MAX_RECONNECT_DELAY_MILLIS)
                    f.chat.incoming("ch-ecency", "said later")
                    f.run(1)
                    assertEquals("said later", texts(m).first())
                } else {
                    f.before = null
                }
                m.send()
                f.run(1)
                page?.complete(Unit) ?: networkIsBack(f)
                f.run(60_000)
                assertTrue(m.current.connected, what)
                assertEquals(1, server(f, "ch-ecency").count { it.message == "see you there" }, what)
                assertEquals(null, difference(f, m), what)
                assertEquals("", m.current.text, what)
                assertEquals(1, m.current.sentVersion, what)
                assertFalse(m.current.sending, what)
            } finally {
                networkIsBack(f)
                m.close()
                f.run(1)
            }
        }
    }

    /** One that did not get in goes out with the second tap, after a look at what was said since the first: nothing older is read for it. */
    @Test
    fun aMessageThatDidNotGetInGoesOutAfterOneLook() = runTest {
        val f = ChatFixture(this)
        f.chat.seedHistory("ch-ecency", read = 40)
        f.start()
        val m = opened(f)
        try {
            networkGoes(f, getsIn = false)
            m.setText("see you there")
            m.send()
            f.run(1)
            f.before = null
            val asked = f.paths().size
            m.send()
            f.run(1)
            assertEquals(listOf("GET channels/ch-ecency/posts", "POST channels/ch-ecency/posts"), f.paths().drop(asked))
            assertEquals("see you there", texts(m).first())
            assertEquals(1, server(f, "ch-ecency").count { it.message == "see you there" })
        } finally {
            networkIsBack(f)
            m.close()
            f.run(1)
        }
    }

    /** The same without a second tap: once the conversation shows the message, it does not wait in the composer to be sent again. */
    @Test
    fun aMessageTheConversationShowsLeavesTheComposer() = runTest {
        for (what in listOf("a message", "a reply", "the next one typed already")) {
            val f = ChatFixture(this)
            f.start()
            val m = opened(f)
            try {
                networkGoes(f, getsIn = true)
                if (what == "a reply") m.replyTo(rows(m).first { it.quote == null && !it.own })
                m.setText("see you there")
                m.send()
                f.run(1)
                if (what == "the next one typed already") m.setText("at nine")
                networkIsBack(f)
                f.run(60_000)
                assertEquals(null, difference(f, m), what)
                assertEquals(1, texts(m).count { it == "see you there" }, what)
                assertEquals(if (what == "the next one typed already") "at nine" else "", m.current.text, what)
                assertEquals(null, m.current.replyTo, what)
                assertEquals(1, m.current.sentVersion, "$what: it is said to be sent, once")
                m.refresh()
                f.run(1)
                assertEquals(1, m.current.sentVersion, what)
            } finally {
                networkIsBack(f)
                m.close()
                f.run(1)
            }
        }
    }

    /** The conversation shows the message before its answer is lost: nothing says that it could not be sent. */
    @Test
    fun aSendThatFailsAfterItsMessageShowsIsNoFailure() = runTest {
        val f = ChatFixture(this)
        f.start()
        val m = opened(f)
        val lost = CompletableDeferred<Unit>()
        try {
            f.chat.dropSockets()
            f.app.authBackend.gate = { r -> if (isCreate(r)) { f.chat.http(r); lost.await(); throw IllegalStateException("offline") } }
            m.setText("see you there")
            m.send()
            f.run(1)
            assertTrue(m.current.sending)
            m.consumeScroll()
            f.run(5_000)
            assertEquals("see you there", texts(m).first())
            assertEquals("" to false, m.current.text to m.current.sending)
            assertEquals(rows(m).first().id, m.current.scrollTo, "the thread goes to it")
            m.consumeScroll()
            lost.complete(Unit)
            f.run(1)
            assertEquals(null, f.env.ui.current.toast)
            assertEquals(1, m.current.sentVersion)
            assertEquals(null, m.current.scrollTo)
        } finally {
            f.app.authBackend.gate = null
            m.close()
        }
    }

    /**
     * Only the message itself ends its send: the same words said before, by someone else or under another message are not
     * it, nor are other words of the reader's from another device.
     */
    @Test
    fun theSameWordsSaidElsewhereLeaveAMessageToBeSent() = runTest {
        for (what in listOf("said before", "said before the conversation could be read", "said by someone else", "said in a reply", "other words of the reader")) {
            val f = ChatFixture(this)
            f.start()
            if (what == "said before the conversation could be read") {
                f.chat.echoOwn("ch-ecency", "ok", "")
                f.run(60_000)
                networkGoes(f, getsIn = false)
            }
            val m = opened(f)
            try {
                if (what == "said before") {
                    m.setText("ok")
                    m.send()
                    f.run(1_000)
                    assertEquals("", m.current.text)
                }
                networkGoes(f, getsIn = false)
                m.setText("ok")
                m.send()
                f.run(1)
                when (what) {
                    "said by someone else" -> f.chat.incoming("ch-ecency", "ok")
                    "other words of the reader" -> f.chat.echoOwn("ch-ecency", "not yet", "")
                    "said in a reply" -> request(f, "POST", "ch-ecency/posts", """{"message":"ok","rootId":"${f.chat.idOf("ch-ecency", "ok") ?: server(f, "ch-ecency").first().id}"}""")
                }
                networkIsBack(f)
                f.run(60_000)
                assertTrue(m.current.connected, what)
                assertEquals(null, difference(f, m), what)
                assertEquals("ok", m.current.text, what)
                val there = server(f, "ch-ecency").count { it.message == "ok" }
                assertEquals(if (what == "other words of the reader") 0 else 1, there, what)
                m.send()
                f.run(1)
                assertEquals(there + 1, server(f, "ch-ecency").count { it.message == "ok" }, what)
                assertEquals(null, difference(f, m), what)
                assertEquals("", m.current.text, what)
            } finally {
                networkIsBack(f)
                m.close()
                f.run(1)
            }
        }
    }

    private fun toasts(f: ChatFixture): List<String> = buildList {
        while (true) {
            val t = f.env.ui.current.toast ?: break
            add(t.text)
            f.env.ui.dismiss(t.id)
        }
    }

    /** The pending ids of the creates the chat got. */
    private fun pendingIds(f: ChatFixture) = f.chatRequests().filter(::isCreate).map { f.body(it)["pendingPostId"].toString() }

    /**
     * A message failed, the reader said other things, and later the same words again, which went in. That one is not the
     * one that failed: nothing counts as sent once more, and what they are typing now stays.
     */
    @Test
    fun aMessageThatFailedIsNotEndedByALaterOneWithTheSameWords() = runTest {
        for (why in listOf("refused", "no answer")) {
            val f = ChatFixture(this)
            f.start()
            val m = opened(f)
            try {
                f.before = { r -> if (!isCreate(r)) null else if (why == "refused") HttpResult(429, """{"error":"Please try again later."}""") else throw IllegalStateException("offline") }
                m.setText("ok")
                m.send()
                f.run(1)
                assertEquals(1, toasts(f).size, why)
                f.before = null
                for (text in listOf("see you at nine", "ok")) {
                    m.setText(text)
                    m.send()
                    f.run(1_000)
                    assertEquals("", m.current.text, "$why: $text")
                }
                assertEquals(2, m.current.sentVersion, why)
                m.consumeScroll()
                f.chat.incoming("ch-ecency", "and tomorrow?")
                f.run(1_000)
                m.setText("ok")
                m.setActive(false)
                f.run(1_000)
                m.setActive(true)
                f.run(1_000)
                assertEquals(2, m.current.sentVersion, "$why: two were sent")
                assertEquals("ok" to null, m.current.text to m.current.scrollTo, why)
                assertEquals(null, difference(f, m), why)
            } finally {
                f.before = null
                m.close()
                f.run(1)
            }
        }
    }

    /** The same, and the words are on their way once more: when that fails, they are still there to be sent. */
    @Test
    fun theSameWordsOnTheirWayAgainStayWhenTheyFail() = runTest {
        val f = ChatFixture(this)
        f.start()
        val m = opened(f)
        val lost = CompletableDeferred<Unit>()
        try {
            networkGoes(f, getsIn = false)
            m.setText("ok")
            m.send()
            f.run(1)
            networkIsBack(f)
            for (text in listOf("see you at nine", "ok")) { m.setText(text); m.send(); f.run(1_000) }
            f.run(60_000)
            toasts(f)
            m.setActive(false)
            f.run(1_000)
            f.app.authBackend.gate = { r -> if (isCreate(r)) { lost.await(); throw IllegalStateException("offline") } }
            val page = f.chatRequests().size
            m.setActive(true)
            m.setText("ok")
            m.send()
            f.run(1_000)
            assertTrue(f.chatRequests().drop(page).any { it.method == "GET" && it.url.endsWith("/ch-ecency/posts") }, "the page of the return came meanwhile")
            assertTrue(m.current.sending)
            lost.complete(Unit)
            f.run(1_000)
            assertEquals("ok" to false, m.current.text to m.current.sending)
            assertEquals(1, toasts(f).size)
            assertEquals(2, m.current.sentVersion)
        } finally {
            f.app.authBackend.gate = null
            m.close()
        }
    }

    /**
     * A message is still on its way after half a minute; the reader sent another one meanwhile, and then the same words
     * again, which went in. That one ends only its own send, and when the first one fails, it is said.
     */
    @Test
    fun aMessageOnItsWayIsNotEndedByALaterOneWithTheSameWords() = runTest {
        for (how in listOf("the answer comes", "the answer is lost, a page has it")) {
            val f = ChatFixture(this)
            f.start()
            val m = opened(f)
            val first = CompletableDeferred<Unit>()
            try {
                var creates = 0
                f.app.authBackend.gate = { r -> if (isCreate(r) && creates++ == 0) { first.await(); throw IllegalStateException("offline") } }
                m.setText("ok")
                m.send()
                f.run(ChatThreadModel.SEND_BOUND_MILLIS + 1)
                m.setText("see you at nine")
                m.send()
                f.run(1_000)
                if (how != "the answer comes") { m.setActive(false); f.before = { r -> if (isCreate(r)) { f.chat.http(r); throw IllegalStateException("reset") } else null } }
                m.setText("ok")
                m.send()
                f.run(1_000)
                val said = if (how == "the answer comes") 0 else 1
                assertEquals(said, toasts(f).size, how)
                f.before = null
                m.setActive(false)
                f.run(1_000)
                m.setActive(true)
                f.run(1_000)
                assertEquals(2, m.current.sentVersion, "$how: two are in")
                first.complete(Unit)
                f.run(1_000)
                assertEquals(1, toasts(f).size, "$how: the first one failed")
                assertEquals(2, m.current.sentVersion, how)
                assertEquals(1, server(f, "ch-ecency").count { it.message == "ok" }, how)
                assertEquals(null, difference(f, m), how)
            } finally {
                f.app.authBackend.gate = null
                f.before = null
                m.close()
                f.run(1)
            }
        }
    }

    /** A message whose answer was lost turns up once another one was sent, while the reader types the same words again: those are for the next one. */
    @Test
    fun aMessageThatTurnsUpLaterLeavesWhatIsTypedSince() = runTest {
        val f = ChatFixture(this)
        f.start()
        val m = opened(f)
        try {
            networkGoes(f, getsIn = true)
            m.setText("ok")
            m.send()
            f.run(1)
            networkIsBack(f)
            m.setText("see you at nine")
            m.send()
            f.run(1)
            assertEquals("", m.current.text)
            m.setText("ok")
            assertEquals(0, texts(m).count { it == "ok" })
            f.run(60_000)
            assertEquals(1, texts(m).count { it == "ok" }, "it turned up")
            assertEquals("ok", m.current.text)
            m.send()
            f.run(60_000)
            assertEquals("" to 2, m.current.text to server(f, "ch-ecency").count { it.message == "ok" })
        } finally {
            networkIsBack(f)
            m.close()
        }
    }

    /** The chat said no: the message is not in, so the next tap asks for nothing first and is a message of its own. */
    @Test
    fun aRefusedMessageTappedAgainIsANewOne() = runTest {
        val f = ChatFixture(this)
        f.start()
        val m = opened(f)
        try {
            var refuse = true
            val ids = mutableListOf<String>()
            f.before = { r -> if (isCreate(r)) { ids += f.body(r)["pendingPostId"].toString(); if (refuse) HttpResult(429, """{"error":"Please try again later."}""") else null } else null }
            m.setText("see you there")
            m.send()
            f.run(1)
            assertEquals(listOf("Please try again later."), toasts(f))
            assertEquals("see you there", m.current.text)
            refuse = false
            val asked = f.paths().size
            m.send()
            f.run(1)
            assertEquals(listOf("POST channels/ch-ecency/posts"), f.paths().drop(asked).filter { "/posts" in it })
            assertEquals(2, ids.distinct().size)
            assertEquals("", m.current.text)
            assertEquals(1, server(f, "ch-ecency").count { it.message == "see you there" })
        } finally {
            f.before = null
            m.close()
        }
    }

    /** A no that says nothing about whether the message is in: to a second try when the answer to the first was lost, or without a word of the chat. */
    @Test
    fun aRefusalThatLeavesOpenWhetherTheMessageIsInDoesNotPostItTwice() = runTest {
        for (what in listOf("to the second try", "without a word of the chat", "a timeout", "a timeout on the way to the chat")) {
            val f = ChatFixture(this)
            f.start()
            val m = opened(f)
            try {
                networkGoes(f, getsIn = true)
                val no = when (what) {
                    "without a word of the chat" -> HttpResult(403, "<html>Blocked</html>")
                    "a timeout" -> HttpResult(408, """{"error":"timeout"}""")
                    else -> HttpResult(504, """{"error":"timeout"}""")
                }
                if (what != "to the second try") f.before = { r -> if (isCreate(r)) { f.chat.http(r); no } else throw IllegalStateException("offline") }
                m.setText("see you there")
                m.send()
                f.run(1)
                if (what == "to the second try") {
                    f.before = { r -> if (isCreate(r)) HttpResult(429, """{"error":"Please try again later."}""") else HttpResult(504, """{"error":"timed out"}""") }
                    m.send()
                    f.run(1)
                }
                assertEquals("see you there", m.current.text, what)
                f.run(5 * 60_000)
                f.before = null
                m.send()
                f.run(1)
                assertEquals("", m.current.text, what)
                assertEquals(1, server(f, "ch-ecency").count { it.message == "see you there" }, what)
                assertEquals(1, m.current.sentVersion, what)
            } finally {
                networkIsBack(f)
                m.close()
                f.run(1)
            }
        }
    }

    /**
     * The chat answers, but cannot give the pages in which a message that failed is looked for: it goes out all the
     * same, as the same create. Without any answer nothing would get through, so nothing is posted.
     */
    @Test
    fun aMessageGoesOutAlsoWhenThePagesCannotBeRead() = runTest {
        for (answer in listOf(HttpResult(504, """{"error":"timed out"}"""), HttpResult(500, "{}"), HttpResult(200, "{}"), null)) {
            val f = ChatFixture(this)
            f.start()
            val m = opened(f)
            try {
                val ids = mutableListOf<String>()
                f.before = { r ->
                    when {
                        isCreate(r) -> { ids += f.body(r)["pendingPostId"].toString(); if (ids.size == 1) HttpResult(503, "{}") else null }
                        r.method == "GET" && r.url.endsWith("/ch-ecency/posts") -> answer ?: throw IllegalStateException("offline")
                        else -> null
                    }
                }
                m.setText("see you there")
                repeat(2) { m.send(); f.run(1) }
                val there = server(f, "ch-ecency").count { it.message == "see you there" }
                if (answer == null) {
                    assertEquals(Triple(0, "see you there", 1), Triple(there, m.current.text, ids.size))
                    assertEquals(2, toasts(f).size)
                } else {
                    assertEquals(Triple(1, "", 1), Triple(there, m.current.text, ids.distinct().size), "$answer")
                    assertEquals(1, m.current.sentVersion, "$answer")
                }
            } finally {
                f.before = null
                m.close()
                f.run(1)
            }
        }
    }

    /** The look before a second try takes long, and a third tap is quicker: only one of the two sends the message. */
    @Test
    fun aSlowLookPostsNothingOnceALaterTapTookOver() = runTest {
        for (what in listOf("the later one is in", "the later one is on its way")) {
            val f = ChatFixture(this)
            f.start()
            val m = opened(f)
            val create = CompletableDeferred<Unit>()
            try {
                networkGoes(f, getsIn = false)
                m.setText("see you there")
                m.send()
                f.run(1)
                f.before = null
                // it answers late, with what the chat had when it was asked
                val slow = hold(f)
                m.send()
                f.run(ChatThreadModel.SEND_BOUND_MILLIS + 1)
                if (what == "the later one is on its way") f.app.authBackend.gate = { r -> if (isCreate(r)) create.await() }
                assertFalse(m.current.sending, "$what: the button is free again")
                m.send()
                f.run(1)
                assertEquals(what == "the later one is on its way", m.current.sending, what)
                // the chat has forgotten the pending id by then: a second create would be a second message
                f.run(60_000)
                slow.complete(Unit)
                f.run(1)
                create.complete(Unit)
                f.run(60_000)
                assertEquals(1, pendingIds(f).size, what)
                assertEquals(1, server(f, "ch-ecency").count { it.message == "see you there" }, what)
                assertEquals(Triple("", false, 1), Triple(m.current.text, m.current.sending, m.current.sentVersion), what)
            } finally {
                f.app.authBackend.gate = null
                networkIsBack(f)
                m.close()
                f.run(1)
            }
        }
    }

    /** While the reader was away they said the same words on another device: that is not the message they send here after it. */
    @Test
    fun theSameWordsFromAnotherDeviceMeanwhileAreNotTheMessage() = runTest {
        for (what in listOf("tapped again", "the page of the return comes while it is on its way")) {
            val f = ChatFixture(this)
            f.app.monotonicClock = { testScheduler.currentTime }
            f.start()
            val m = opened(f)
            val page = CompletableDeferred<Unit>()
            val lost = CompletableDeferred<Unit>()
            try {
                f.chat.incoming("ch-ecency", "shall we go?")
                f.run(1_000)
                m.setActive(false)
                f.run(1_000)
                f.chat.echoOwn("ch-ecency", "ok", "")
                f.run(3_600_000)
                f.chat.incoming("ch-ecency", "will you bring the tickets?")
                f.run(1_000)
                m.setText("ok")
                if (what == "tapped again") {
                    networkGoes(f, getsIn = false)
                    m.setActive(true)
                    f.run(1)
                    repeat(2) { m.send(); f.run(1); f.before = null }
                    networkIsBack(f)
                } else {
                    f.app.authBackend.gate = { r -> if (isCreate(r)) { lost.await(); throw IllegalStateException("offline") } else if (r.method == "GET" && "/ch-ecency/posts" in r.url) page.await() }
                    m.setActive(true)
                    f.run(1)
                    // that the last message changes says nothing about when it came
                    m.react(row(m, "shall we go?"), "tada")
                    f.run(1)
                    m.send()
                    f.run(1)
                    page.complete(Unit)
                    f.run(1)
                    assertEquals("ok" to true, m.current.text to m.current.sending, what)
                    lost.complete(Unit)
                    f.run(1)
                    assertEquals(1, toasts(f).size, "$what: that it failed is said")
                    assertEquals("ok", m.current.text, what)
                    f.app.authBackend.gate = null
                    m.send()
                }
                f.run(60_000)
                assertEquals("", m.current.text, what)
                assertEquals(2, server(f, "ch-ecency").count { it.message == "ok" }, what)
                assertEquals(null, difference(f, m), what)
            } finally {
                f.app.authBackend.gate = null
                networkIsBack(f)
                m.close()
                f.run(1)
            }
        }
    }

    /** How far the phone's clock is off says nothing about a message whose answer was lost, once the conversation was read. */
    @Test
    fun aMessageWhoseAnswerWasLostIsKnownWhateverTheClockOfThePhoneSays() = runTest {
        for (ahead in listOf(-10 * 60_000L, 10 * 60_000L)) {
            val f = ChatFixture(this)
            f.serverAhead = ahead
            f.app.monotonicClock = { testScheduler.currentTime }
            f.start()
            // later than all the fixture says, also by a clock that is behind
            f.run(3_600_000)
            f.chat.incoming("ch-ecency", "are you there?")
            val m = opened(f)
            try {
                m.setActive(false)
                f.run(3_600_000)
                networkGoes(f, getsIn = true)
                m.setActive(true)
                f.run(1)
                m.setText("ok")
                m.send()
                f.run(5 * 60_000)
                assertEquals("ok", m.current.text, "$ahead")
                f.before = null
                m.send()
                f.run(1)
                assertEquals("", m.current.text, "$ahead")
                assertEquals(1, server(f, "ch-ecency").count { it.message == "ok" }, "$ahead")
            } finally {
                networkIsBack(f)
                m.close()
                f.run(1)
            }
        }
    }

    /** The same words sent again once the first ones are in are a second message. */
    @Test
    fun theSameWordsSentTwiceAreTwoMessages() = runTest {
        val f = ChatFixture(this)
        f.start()
        val m = opened(f)
        try {
            repeat(2) {
                m.setText("ok")
                m.send()
                f.run(1_000)
                assertEquals("", m.current.text)
            }
            assertEquals(2, server(f, "ch-ecency").count { it.message == "ok" })
            assertEquals(null, difference(f, m))
        } finally {
            m.close()
        }
    }

    /** The server took the message and answered without it: the connection's word of it shows it. */
    @Test
    fun aMessageAnsweredWithoutItsTextShowsOnceTheConnectionTellsOfIt() = runTest {
        val f = ChatFixture(this)
        val line = Slow(f, this)
        f.start()
        val m = opened(f)
        try {
            line.held = true
            f.before = { r -> if (r.method == "POST" && r.url.endsWith("/ch-ecency/posts")) { f.chat.http(r); HttpResult(200, "{}") } else null }
            m.setText("mine")
            m.send()
            f.run(1)
            assertEquals("", m.current.text, "it went in")
            line.held = false
            f.run(1)
            assertEquals(1, texts(m).count { it == "mine" })
            assertEquals(1, m.current.sentVersion)
        } finally {
            f.before = null
            m.close()
        }
    }

    private companion object {
        const val THEIRS = "their words"
        const val MINE = "my words"
    }
}
