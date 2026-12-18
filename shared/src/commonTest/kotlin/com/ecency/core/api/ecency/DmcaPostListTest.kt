package com.ecency.core.api.ecency

import com.ecency.core.api.EcencyHttpException
import com.ecency.core.auth.AuthHttp
import com.ecency.core.auth.AuthHttpRequest
import com.ecency.core.api.rpc.HttpResult
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class DmcaPostListTest {
    private var now = 0L
    private var answer = HttpResult(503, "{}")
    private val sent = mutableListOf<AuthHttpRequest>()
    private val list = DmcaPostList(AuthHttp { r -> sent += r; answer }, DmcaPostList.URL) { now }

    @Test
    fun aFailedReadIsNotRepeatedForAMinuteThenTriedAgainAndKept() = runTest {
        assertFailsWith<Exception> { list.posts() }
        // every recap read in the next minute fails at once, without waiting on the list again
        now += DmcaPostList.RETRY_AFTER_MILLIS - 1
        assertFailsWith<Exception> { list.posts() }
        assertEquals(1, sent.size, "one request in the minute after a failure")
        answer = HttpResult(200, """{"posts":["@a/b"]}""")
        now += 1
        assertEquals(setOf("@a/b"), list.posts())
        assertEquals(setOf("@a/b"), list.posts())
        assertEquals(2, sent.size, "read again after the minute, then kept")
    }

    @Test
    fun anAnswerNestedPastTheSafeDepthIsAFailedRead() = runTest {
        // SafeJson: never parsed, so it can never overflow a stack (iOS background threads have 512 KB)
        answer = HttpResult(200, """{"posts":[""" + "[".repeat(300) + "]".repeat(300) + "]}")
        assertFailsWith<EcencyHttpException> { list.posts() }
    }
}
