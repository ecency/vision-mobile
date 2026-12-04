package com.ecency.core.app

import com.ecency.core.api.rpc.HttpResult
import com.ecency.core.api.waves.WavesApi
import com.ecency.core.auth.AuthHttp
import com.ecency.core.auth.AuthHttpRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * #3787: a 3Speak video linked as a bare player address has no thumbnail in the body or metadata; the apps ask
 * 3Speak's watch API (render-helper 2.6.0 `getThreeSpeakWatchApiUrl`, info form) and show its thumbnail through the
 * image proxy. One request per video at a time; a thumbnail is kept, a failed answer asked again later.
 */
class SpeakThumbnailModelTest {
    private val src = "https://play.3speak.tv/watch?v=cyberspace77/7jf0r68a&mode=iframe"

    private class Fake : AuthHttp {
        val asked = mutableListOf<String>()
        var answer: HttpResult = HttpResult(200, """{"thumbnail":"https://images.3speak.tv/images/1-ab.webp"}""")
        var gate: CompletableDeferred<Unit>? = null
        override suspend fun send(request: AuthHttpRequest): HttpResult {
            asked += request.url
            gate?.await()
            return answer
        }
    }

    @Test
    fun aVideoWithNoThumbnailGetsThreeSpeaksThroughTheProxy() = runTest {
        val app = TestApp(this) { HttpResult(500, "") }
        val fake = Fake()
        app.env.waves.api = WavesApi(fake)
        val model = app.env.speakThumbnailModel(src)
        model.start()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("https://play.3speak.tv/api/watch?v=cyberspace77%2F7jf0r68a&info=true"), fake.asked)
        val thumb = model.current.thumbnail.orEmpty()
        assertTrue(thumb.startsWith(TestApp.PROXY), thumb)
        model.close()
    }

    @Test
    fun oneRequestForAVideoShownTwiceAndTheAnswerIsKept() = runTest {
        val app = TestApp(this) { HttpResult(500, "") }
        val fake = Fake().apply { gate = CompletableDeferred() }
        app.env.waves.api = WavesApi(fake)
        val a = app.env.speakThumbnailModel(src).also { it.start() }
        val b = app.env.speakThumbnailModel(src).also { it.start() }
        testScheduler.runCurrent()
        fake.gate!!.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertEquals(1, fake.asked.size)
        assertEquals(a.current.thumbnail, b.current.thumbnail)
        // shown again later: kept, nothing asked
        val c = app.env.speakThumbnailModel(src).also { it.start() }
        testScheduler.advanceUntilIdle()
        assertEquals(1, fake.asked.size)
        assertEquals(a.current.thumbnail, c.current.thumbnail)
        listOf(a, b, c).forEach { it.close() }
    }

    /**
     * Review (#3787): the block that asked first leaving the screen mid-request does not cost the other block showing
     * the same video its thumbnail.
     */
    @Test
    fun aRequesterLeavingDoesNotCostTheOtherBlockItsThumbnail() = runTest {
        val app = TestApp(this) { HttpResult(500, "") }
        val fake = Fake().apply { gate = CompletableDeferred() }
        app.env.waves.api = WavesApi(fake)
        val first = app.env.speakThumbnailModel(src).also { it.start() }
        testScheduler.runCurrent()
        val second = app.env.speakThumbnailModel(src).also { it.start() }
        testScheduler.runCurrent()
        first.close()
        testScheduler.runCurrent()
        fake.gate!!.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertTrue(second.current.thumbnail.orEmpty().startsWith(TestApp.PROXY), "the other block still gets it")
        assertEquals(1, fake.asked.size)
        second.close()
    }

    @Test
    fun aFailedOrUnusableAnswerShowsNothingAndIsAskedAgainLater() = runTest {
        val app = TestApp(this) { HttpResult(500, "") }
        val fake = Fake().apply { answer = HttpResult(500, "down") }
        app.env.waves.api = WavesApi(fake)
        val first = app.env.speakThumbnailModel(src).also { it.start() }
        testScheduler.advanceUntilIdle()
        assertNull(first.current.thumbnail)
        fake.answer = HttpResult(200, """{"thumbnail":"ipfs://QmX"}""")
        val second = app.env.speakThumbnailModel(src).also { it.start() }
        testScheduler.advanceUntilIdle()
        assertNull(second.current.thumbnail)
        assertEquals(2, fake.asked.size, "asked again after a failure")
        listOf(first, second).forEach { it.close() }
    }

    /** Review (#3787): a view that keeps its model (iOS StateObject) asks again on its next showing after a failure. */
    @Test
    fun aModelStartedAgainAfterAFailureAsksAgain() = runTest {
        val app = TestApp(this) { HttpResult(500, "") }
        val fake = Fake().apply { answer = HttpResult(500, "down") }
        app.env.waves.api = WavesApi(fake)
        val model = app.env.speakThumbnailModel(src).also { it.start() }
        testScheduler.advanceUntilIdle()
        assertNull(model.current.thumbnail)
        fake.answer = HttpResult(200, """{"thumbnail":"https://cdn.example/t.jpg"}""")
        model.start()
        testScheduler.advanceUntilIdle()
        assertEquals(2, fake.asked.size, "asked again")
        assertTrue(model.current.thumbnail.orEmpty().startsWith(TestApp.PROXY), model.current.thumbnail.toString())
        // shown once more with its thumbnail: nothing asked
        model.start()
        testScheduler.advanceUntilIdle()
        assertEquals(2, fake.asked.size)
        model.close()
    }

    @Test
    fun aKeptThumbnailFollowsAChangedImageServer() = runTest {
        val app = TestApp(this) { HttpResult(500, "") }
        val fake = Fake()
        app.env.waves.api = WavesApi(fake)
        val first = app.env.speakThumbnailModel(src).also { it.start() }
        testScheduler.advanceUntilIdle()
        app.env.setImageServer("https://img.example")
        val second = app.env.speakThumbnailModel(src).also { it.start() }
        testScheduler.advanceUntilIdle()
        assertEquals(1, fake.asked.size, "kept, not asked again")
        val thumb = second.current.thumbnail.orEmpty()
        assertTrue(thumb.startsWith("https://img.example/"), thumb)
        listOf(first, second).forEach { it.close() }
    }

    @Test
    fun anHttpsAnswerTheProxyRefusesIsNotKept() = runTest {
        val app = TestApp(this) { HttpResult(500, "") }
        // https with a host, so 3Speak's answer reads, but longer than the image proxy takes
        val tooLong = "https://example.com/" + "a".repeat(3000) + ".jpg"
        val fake = Fake().apply { answer = HttpResult(200, """{"thumbnail":"$tooLong"}""") }
        app.env.waves.api = WavesApi(fake)
        val first = app.env.speakThumbnailModel(src).also { it.start() }
        testScheduler.advanceUntilIdle()
        assertNull(first.current.thumbnail)
        val second = app.env.speakThumbnailModel(src).also { it.start() }
        testScheduler.advanceUntilIdle()
        assertEquals(2, fake.asked.size, "a later showing asks again")
        listOf(first, second).forEach { it.close() }
    }

    @Test
    fun anythingButA3SpeakPlayerAddressAsksNothing() = runTest {
        val app = TestApp(this) { HttpResult(500, "") }
        val fake = Fake()
        app.env.waves.api = WavesApi(fake)
        for (url in listOf("https://www.youtube.com/embed/x", "https://play.3speak.tv/shorts?v=a/b", "")) {
            app.env.speakThumbnailModel(url).also { it.start() }
        }
        testScheduler.advanceUntilIdle()
        assertEquals(emptyList(), fake.asked)
    }
}
