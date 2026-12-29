package com.ecency.core.app

import com.ecency.core.api.broadcast.OperationJson
import com.ecency.core.hive.KeyRole
import com.ecency.core.hive.Vote
import com.ecency.core.secure.AuthType
import com.ecency.core.secure.VaultAccount
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** When the yes of a question asked for a link or a page works. */
class QuestionsTest {
    private val wait = Questions.WAIT_MILLIS

    private fun TestScope.pass(millis: Long) {
        testScheduler.advanceTimeBy(millis)
        testScheduler.runCurrent()
    }

    @Test
    fun aYesWorksOnceTheQuestionWasInViewForAMoment() = runTest {
        val questions = appWithAccounts(this).env.questions
        val id = questions.nextId()
        pass(wait)
        assertFalse(questions.current.takesYes(id), "asked, but not in view yet")
        questions.shown(id)
        pass(wait - 1)
        assertFalse(questions.current.takesYes(id))
        pass(1)
        assertTrue(questions.current.takesYes(id))
        questions.shown(id)
        assertTrue(questions.current.takesYes(id), "it was in view all the time")
        assertFalse(questions.current.takesYes(questions.nextId()), "the next question has its own moment")
    }

    @Test
    fun aQuestionThatStillSlidesInIsOpenButItsMomentHasNotBegun() = runTest {
        val questions = appWithAccounts(this).env.questions
        val below = questions.nextId()
        questions.shown(below)
        pass(wait)
        val id = questions.nextId()
        questions.comesUp(id)
        assertFalse(questions.current.takesYes(below), "something came up above it")
        questions.gone(below)
        assertTrue(questions.isOpen)
        pass(2 * wait)
        assertFalse(questions.current.takesYes(id), "it does not stand still yet")
        questions.shown(id)
        questions.comesUp(id)
        pass(wait)
        assertTrue(questions.current.takesYes(id), "whichever the screen says first")
        questions.gone(id)
        assertFalse(questions.isOpen)
    }

    @Test
    fun aYesThatComesTooEarlyCountsForNothingAndTheMomentStartsAgain() = runTest {
        val questions = appWithAccounts(this).env.questions
        val id = questions.nextId()
        questions.shown(id)
        pass(wait - 100)
        assertFalse(questions.takesYes(id))
        pass(wait - 1)
        assertFalse(questions.takesYes(id), "counted from the last tap that came too early")
        pass(wait)
        assertTrue(questions.takesYes(id))
    }

    @Test
    fun aQuestionThatComesBackIntoViewHasItsMomentAgain() = runTest {
        val app = appWithAccounts(this)
        val questions = app.env.questions
        app.env.appLock.start()
        val id = questions.nextId()
        questions.shown(id)
        pass(wait)
        assertTrue(questions.current.takesYes(id))

        fun waitsAgain(why: String) {
            assertFalse(questions.current.takesYes(id), why)
            pass(wait - 1)
            assertFalse(questions.current.takesYes(id), why)
            pass(1)
            assertTrue(questions.current.takesYes(id), why)
        }

        val above = questions.nextId()
        questions.shown(above)
        pass(wait)
        questions.gone(above)
        waitsAgain("another question was above it")

        app.env.appLock.startEnable()
        pass(wait)
        assertNotNull(app.env.appLock.current.prompt)
        app.env.appLock.cancel()
        testScheduler.runCurrent()
        waitsAgain("the PIN pad was above it")

        app.env.appLock.onBackground()
        app.env.appLock.onForeground()
        waitsAgain("the app was away")

        questions.gone(id)
        assertFalse(questions.current.takesYes(id))
        pass(wait)
        assertFalse(questions.current.takesYes(id), "off the screen it takes no yes at all")
        questions.shown(id)
        waitsAgain("it was off the screen")
    }

    /** The app's own key prompt comes first: a question behind it has its moment once that is answered. */
    @Test
    fun aQuestionBehindASigningPromptHasItsMomentOnceThatIsGone() = runTest {
        val app = appWithAccounts(this)
        com.ecency.core.secure.KeyVault(app.store).run {
            save(VaultAccount("spike-alice", AuthType.POSTING_KEY, postingKey = AppTestKeys.wif("spike-alice", KeyRole.POSTING)))
            setCurrentUsername("spike-alice")
        }
        app.env.session.start()
        testScheduler.advanceUntilIdle()
        val questions = app.env.questions
        val id = questions.nextId()
        questions.shown(id)
        pass(wait)

        backgroundScope.launch(app.main) {
            runCatching { app.env.signing.broadcast("spike-alice", JsonArray(listOf(OperationJson.encode(Vote("spike-alice", "a", "p", 1)))), KeyRole.ACTIVE) }
        }
        pass(wait)
        assertNotNull(app.env.signing.current.prompt)
        questions.gone(id)
        assertTrue(questions.isOpen, "the app's own prompt is something to answer too")
        questions.shown(id)
        pass(wait)
        app.env.signing.cancel()
        testScheduler.runCurrent()
        assertEquals(null, app.env.signing.current.prompt)
        assertFalse(questions.current.takesYes(id))
        pass(wait)
        assertTrue(questions.current.takesYes(id))
        questions.gone(id)
        assertFalse(questions.isOpen)
    }
}
