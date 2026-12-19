package com.ecency.core.api.ecency

import com.ecency.core.api.EcencyHttpException
import com.ecency.core.api.rpc.HttpResult
import com.ecency.core.auth.AuthHttp
import com.ecency.core.auth.AuthHttpRequest
import com.ecency.core.auth.EcencyPrivateApi
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The recap client against the SDK's own recap module (`@ecency/sdk` `modules/recap`): every case in
 * [RECAP_VECTORS] is an answer the SDK was given, the request it sent and what it made of it
 * (tools/golden/generate-recap.mjs).
 */
class RecapApiTest {
    private class Recorder(val status: Int, val body: String?) : AuthHttp {
        val sent = mutableListOf<AuthHttpRequest>()
        override suspend fun send(request: AuthHttpRequest): HttpResult {
            sent += request
            return HttpResult(status, body ?: "")
        }
    }

    private fun api(http: Recorder) = RecapApi(
        http,
        EcencyPrivateApi(http, { "the-code" }, "https://ecency.com"),
        "https://ecency.com",
    ) { RECAP_DMCA_POSTS.toSet() }

    @Test
    fun everyCaseMatchesTheSdk() = runTest {
        for (v in RECAP_VECTORS) {
            val http = Recorder(v.status, v.body)
            val args = Json.parseToJsonElement(v.args).jsonArray
            val result: JsonElement = try {
                val ok = when (v.kind) {
                    "account" -> api(http).account(args[0].jsonPrimitive.int, args[1].jsonPrimitive.content).golden()
                    "community" -> api(http).community(args[0].jsonPrimitive.int, args[1].jsonPrimitive.content).golden()
                    // the SDK takes the code; the native client takes the account and its session gives the code
                    "owner" -> when (val r = api(http).owner(args[1].jsonPrimitive.int, args[2].jsonPrimitive.content)) {
                        is OwnerRecapResult.Ok -> r.recap.golden()
                        is OwnerRecapResult.Unavailable -> unavailable(r.reason, r.posts)
                    }
                    "visibility" -> buildJsonObject { put("hidden", api(http).setHidden(args[1].jsonPrimitive.int, args[2].jsonPrimitive.content.toBoolean(), "recap-writer")) }
                    else -> fail("unknown kind ${v.kind}")
                }
                buildJsonObject { put("ok", ok) }
            } catch (e: EcencyHttpException) {
                buildJsonObject { put("error", e.status) }
            }
            assertEquals(norm(Json.parseToJsonElement(v.result)), norm(result), v.name)

            val want = Json.parseToJsonElement(v.request) as JsonObject
            val req = http.sent.single()
            assertEquals((want["method"] as JsonPrimitive).content, req.method, "${v.name}: method")
            assertEquals((want["url"] as JsonPrimitive).content, req.url, "${v.name}: url")
            val body = req.body?.let { Json.parseToJsonElement(it) as JsonObject }
            if (want["body"] is JsonNull) {
                assertEquals(null, body, "${v.name}: a public read sends no body and no code")
            } else {
                assertEquals("the-code", (body!!["code"] as JsonPrimitive).content, "${v.name}: the session's code")
                assertEquals(norm(want["body"]!!), norm(JsonObject(body - "code")), "${v.name}: body")
            }
        }
    }

    @Test
    fun anAnswerNestedPastTheSafeDepthIsRefusedUnread() = runTest {
        val v = RECAP_VECTORS.first { it.name == "account_ok" }
        val deep = v.body!!.dropLast(1) + ""","extra":""" + "[".repeat(300) + "]".repeat(300) + "}"
        val error = runCatching { api(Recorder(200, deep)).account(2026, "recap-writer") }.exceptionOrNull()
        assertTrue(error is EcencyHttpException, "refused before parsing (SafeJson), not read: $error")
    }

    @Test
    fun aDmcaListThatCannotBeReadLeavesTopPostsAsTheyAre() = runTest {
        val v = RECAP_VECTORS.first { it.name == "account_ok" }
        val http = Recorder(v.status, v.body)
        val api = RecapApi(http, EcencyPrivateApi(http, { "c" }, "https://ecency.com"), "https://ecency.com") { throw IllegalStateException("offline") }
        val ok = api.account(2026, "recap-writer") as AccountRecapResult.Ok
        assertTrue(ok.recap.topPosts.any { it.permlink == "listed-post" })
    }

    // ---- the SDK's shapes ----

    private fun AccountRecapResult.golden(): JsonElement = when (this) {
        is AccountRecapResult.Ok -> buildJsonObject { put("status", "ok"); put("meta", meta.golden()); put("recap", recap.golden()) }
        is AccountRecapResult.Unavailable -> unavailable(reason, posts)
    }

    private fun CommunityRecapResult.golden(): JsonElement = when (this) {
        is CommunityRecapResult.Ok -> buildJsonObject { put("status", "ok"); put("meta", meta.golden()); put("recap", recap.golden()) }
        is CommunityRecapResult.Unavailable -> unavailable(reason, posts)
    }

    private fun unavailable(reason: RecapUnavailableReason, posts: Long?) = buildJsonObject {
        put("status", "unavailable"); put("reason", reason.key); posts?.let { put("posts", it) }
    }

    private fun OwnerRecap.golden() = buildJsonObject {
        put("meta", meta.golden()); put("recap", recap.golden()); put("hidden", hidden)
        put("rewards", buildJsonObject {
            put("authorHp", rewards.authorHp); put("authorHbd", rewards.authorHbd); put("authorHive", rewards.authorHive)
            put("curationHp", rewards.curationHp); put("pointsActivity", rewards.pointsActivity); put("pointsDelegation", rewards.pointsDelegation)
        })
    }

    private fun RecapMeta.golden() = buildJsonObject { put("year", year); put("computedAt", computedAt); put("final", final) }

    private fun AccountRecap.golden() = buildJsonObject {
        put("account", account); put("year", year); put("light", light); put("persona", persona.key)
        put("posts", posts); put("comments", comments); put("waves", waves); put("words", words)
        put("ecencyPosts", ecencyPosts); put("activeDays", activeDays); put("longestStreak", longestStreak)
        put("votesCast", votesCast); put("newFollowers", newFollowers); put("questsDone", questsDone)
        put("firstDay", firstDay); put("memberSince", memberSince); put("busiestMonth", busiestMonth); put("busiestWeekday", busiestWeekday)
        put("months", buildJsonArray { months.forEach { add(JsonPrimitive(it)) } })
        put("previousYearPosts", previousYearPosts)
        put("topPercent", buildJsonObject {
            topPercent.posts?.let { put("posts", it) }; topPercent.comments?.let { put("comments", it) }
            topPercent.waves?.let { put("waves", it) }; topPercent.words?.let { put("words", it) }
        })
        put("topPosts", JsonArray(topPosts.map { p ->
            buildJsonObject {
                put("permlink", p.permlink); put("title", p.title); put("image", p.image); put("community", p.community)
                put("created", p.created); put("votes", p.votes); put("comments", p.comments)
            }
        }))
        put("supporters", JsonArray(supporters.map { it.golden() }))
        put("supported", JsonArray(supported.map { it.golden() }))
        put("communities", JsonArray(communities.map { c ->
            buildJsonObject {
                put("community", c.community); put("posts", c.posts); put("comments", c.comments); put("authors", c.authors)
                put("authorRank", c.authorRank); put("commenterTopPercent", c.commenterTopPercent)
            }
        }))
    }

    private fun RecapPerson.golden() = buildJsonObject { put("account", account); put("votes", votes); put("replies", replies) }

    private fun CommunityRecap.golden() = buildJsonObject {
        put("community", community); put("year", year); put("posts", posts); put("comments", comments)
        put("activeAuthors", activeAuthors); put("firstTimeAuthors", firstTimeAuthors); put("commenters", commenters)
        put("busiestMonth", busiestMonth); put("months", buildJsonArray { months.forEach { add(JsonPrimitive(it)) } })
        put("topPosts", JsonArray(topPosts.map { p ->
            buildJsonObject {
                put("author", p.author); put("permlink", p.permlink); put("title", p.title); put("image", p.image)
                put("votes", p.votes); put("comments", p.comments)
            }
        }))
        put("topAuthors", JsonArray(topAuthors.map { buildJsonObject { put("account", it.account); put("posts", it.posts) } }))
        put("mostReplies", JsonArray(mostReplies.map { buildJsonObject { put("account", it.account); put("comments", it.comments) } }))
    }

    /** Numbers compared by value (the SDK writes 1000, Kotlin 1000.0). */
    private fun norm(e: JsonElement): JsonElement = when (e) {
        is JsonObject -> JsonObject(e.mapValues { norm(it.value) })
        is JsonArray -> JsonArray(e.map { norm(it) })
        is JsonPrimitive -> if (!e.isString && e !is JsonNull && e.doubleOrNull != null) JsonPrimitive(e.doubleOrNull) else e
    }
}
