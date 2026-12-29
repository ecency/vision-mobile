package com.ecency.core.app

import com.ecency.core.api.rpc.HttpResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * What was typed in a conversation is there again when it is opened again: after going back, after another conversation
 * took its place beside the list, after the account was switched and back. Until it is sent, or its account leaves.
 */
class ChatTypedTest {
    private val opened = mutableListOf<ChatThreadModel>()

    private fun ChatFixture.open(id: String = "ch-ecency", type: String = "O"): ChatThreadModel {
        env.chat.hint(id, ChatHint(null, "Ecency", emptyMap()), env.session.current.username)
        return env.chat.threadModel(id, type).also {
            opened += it
            it.start()
            it.setActive(true)
            run(1)
        }
    }

    private fun ChatFixture.leave(m: ChatThreadModel) {
        m.setActive(false)
        m.close()
        run(1)
    }

    /** An open conversation's socket keeps the clock busy for ever: whatever a test found, all are closed at its end. */
    private fun chats(test: (ChatFixture) -> Unit) = runTest {
        val f = ChatFixture(this)
        f.start()
        try {
            test(f)
        } finally {
            f.app.authBackend.gate = null
            opened.forEach { f.leave(it) }
        }
    }

    private fun said(m: ChatThreadModel, text: String) = m.current.items.count { (it as? ChatMessageItem)?.post?.message == text }

    /** The sends out so far, by pending post id; each waits for its answer ([CompletableDeferred]: false, none comes). */
    private class Creates(f: ChatFixture) {
        val ids = mutableListOf<String>()
        val answers = mutableListOf<CompletableDeferred<Boolean>>()

        init {
            f.app.authBackend.gate = { r ->
                if (r.method == "POST" && r.url.endsWith("/ch-ecency/posts")) {
                    ids += f.body(r)["pendingPostId"]!!.jsonPrimitive.content
                    if (!CompletableDeferred<Boolean>().also { answers += it }.await()) throw IllegalStateException("offline")
                }
            }
        }
    }

    @Test
    fun whatWasTypedIsThereWhenTheConversationIsOpenedAgain() = chats { f ->
        val m = f.open()
        val question = m.current.items.filterIsInstance<ChatMessageItem>().first { it.post.message.startsWith("Has anyone") }
        m.replyTo(question)
        m.setText("half an ans")
        f.leave(m)

        val other = f.open("ch-dm-alice", "D")
        assertEquals("", other.current.text, "another conversation has its own")
        f.leave(other)

        val again = f.open()
        assertEquals("half an ans", again.current.text)
        assertEquals(question.id, again.current.replyTo?.postId)
        // the field takes the text only with a new version
        assertEquals(1, again.current.textVersion)
        again.setText("")
        again.cancelReply()
        f.leave(again)
        val third = f.open()
        assertEquals("" to null, third.current.text to third.current.replyTo, "given up")
        f.leave(third)
    }

    @Test
    fun anEditComesBackAsTheEditItWas() = chats { f ->
        val m = f.open()
        m.setText("first words")
        m.send()
        f.run(1)
        val mine = m.current.items.filterIsInstance<ChatMessageItem>().first { it.post.message == "first words" }
        m.startEdit(mine)
        m.setText("better words")
        f.leave(m)

        val again = f.open()
        assertEquals("better words" to mine.id, again.current.text to again.current.editingId)
        again.send()
        f.leave(again)
        assertEquals("better words", f.body(f.chatRequests().last { it.method == "PATCH" })["message"]!!.jsonPrimitive.content)
        val third = f.open()
        assertEquals("" to null, third.current.text to third.current.editingId, "saved after the conversation was left")
        assertEquals(1 to 0, said(third, "better words") to said(third, "first words"))
        f.leave(third)
    }

    /** Text is given back only while it is not sent: else it would be sent twice. */
    @Test
    fun aMessageSentWhileTheConversationWasLeftDoesNotComeBackAsText() = chats { f ->
        val out = Creates(f)
        val m = f.open()
        m.setText("on its way")
        m.send()
        f.run(1)
        f.leave(m)
        out.answers.single().complete(true)
        f.run(1)
        val again = f.open()
        assertEquals("" to 1, again.current.text to said(again, "on its way"))
        f.leave(again)
    }

    /** The next message is typed while one is on its way: it is there again, now or once the first one is in. */
    @Test
    fun wordsTypedAfterAMessageWentOutComeBackWithoutIt() = chats { f ->
        for (answered in listOf(false, true)) {
            val out = Creates(f)
            val m = f.open()
            m.replyTo(m.current.items.filterIsInstance<ChatMessageItem>().first { it.post.message.startsWith("Has anyone") })
            m.setText("sent $answered")
            m.send()
            f.run(1)
            m.setText("the next one")
            f.leave(m)
            if (answered) out.answers.single().complete(true)
            f.run(1)
            val again = f.open()
            assertEquals("the next one", again.current.text)
            if (answered) assertNull(again.current.replyTo, "it went out with the first one")
            f.leave(again)
            out.answers.single().complete(true)
            f.run(1)
        }
    }

    /** While it is on its way there is nothing to send; without an answer, or refused, its words are there again. */
    @Test
    fun aMessageThatFailedAfterTheConversationWasLeftIsThereToSendAgain() = chats { f ->
        for (refused in listOf(false, true)) {
            val out = Creates(f)
            val words = "failed $refused"
            val m = f.open()
            m.setText(words)
            m.send()
            f.run(1)
            f.leave(m)
            val again = f.open()
            assertEquals("", again.current.text, "on its way")
            if (refused) f.before = { r -> if (r.method == "POST" && r.url.endsWith("/ch-ecency/posts")) HttpResult(403, """{"error":"not here"}""") else null }
            out.answers.single().complete(refused)
            f.run(1)
            f.before = null
            again.setActive(false)
            again.setActive(true)
            f.run(1)
            assertEquals(words to 0, again.current.text to said(again, words))
            again.send()
            f.run(1)
            assertEquals(2, out.ids.size)
            assertEquals(out.ids.first(), out.ids.last(), "it may be in: the server keeps one of the same id")
            out.answers.last().complete(true)
            f.run(1)
            assertEquals("" to 1, again.current.text to said(again, words))
            f.leave(again)
        }
    }

    /** Its answer was lost, but it is in the chat: the page that has it takes the words away again. */
    @Test
    fun aMessageThatIsInAfterAllIsNotOfferedAgain() = chats { f ->
        val out = Creates(f)
        val m = f.open()
        m.setText("in after all")
        m.send()
        f.run(1)
        f.leave(m)
        out.answers.single().complete(false)
        f.run(1)
        f.app.authBackend.gate = null
        f.chat.echoOwn("ch-ecency", "in after all", out.ids.single())
        val again = f.open()
        assertEquals("" to 1, again.current.text to said(again, "in after all"))
        f.leave(again)
    }

    /** The same conversation can be open twice (from a profile over it): both hold the same words. */
    @Test
    fun theConversationUnderneathShowsWhatWasTypedAboveIt() = chats { f ->
        val under = f.open()
        under.setText("begun below")
        under.setActive(false)
        val over = f.open()
        assertEquals("begun below", over.current.text)
        over.send()
        f.run(1)
        f.leave(over)
        under.setActive(true)
        f.run(1)
        assertEquals("", under.current.text, "sent above")
        f.leave(under)
    }

    @Test
    fun itStaysWithItsAccountAndGoesWithIt() {
        for (leaves in listOf("switched", "signed out", "wiped")) runTest {
            val f = ChatFixture(this, users = listOf(ChatFixture.USER, "spike-yan"))
            f.start()
            val m = f.open()
            m.setText("for my eyes")
            when (leaves) {
                "switched" -> f.env.session.switchTo("spike-yan")
                "signed out" -> f.env.session.signOut()
                else -> f.env.resetAfterWipe()
            }
            f.run(1)
            // a screen that is still there writes nothing back
            m.setText("late")
            f.leave(m)
            assertNull(f.env.chat.typed("spike-yan", "ch-ecency"), leaves)
            assertEquals(if (leaves == "switched") "for my eyes" else null, f.env.chat.typed(ChatFixture.USER, "ch-ecency")?.text, leaves)
        }
    }
}
