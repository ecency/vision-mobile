package com.ecency.core.api

import com.ecency.core.api.json.SafeJson
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** One value nested too deep in a server's reply reads as null; the rest of the reply, and so the list, stays. */
class DeepReplyTest {
    @Test
    fun onlyWhatLiesBelowTheLimitIsLeftOut() {
        // brackets and quotes inside a text are no nesting
        val text = """a \" [[[ {{{ \\"""
        fun reply(value: String) = """{"before":["$text"],"value":$value,"after":{"n":[1,{"m":"]"}]}}"""
        for ((sent, read) in listOf("[[[2]]]" to "[[[2]]]", "[[[[2,[3]],1]]]" to "[[[null,1]]]")) {
            assertEquals(Json.parseToJsonElement(reply(read)), SafeJson.parseReplyOrNull(reply(sent), maxDepth = 4), sent)
        }
    }

    @Test
    fun aReplyCutShortIsNoReply() {
        assertNull(SafeJson.parseReplyOrNull("""{"value":[[[[1""", maxDepth = 4))
    }
}
