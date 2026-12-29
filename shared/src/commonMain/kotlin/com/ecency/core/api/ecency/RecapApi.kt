package com.ecency.core.api.ecency

import com.ecency.core.api.EcencyException
import com.ecency.core.api.EcencyHttpException
import com.ecency.core.api.EcencyTimeoutException
import com.ecency.core.api.failure
import com.ecency.core.api.guarded
import com.ecency.core.api.json.SafeJson
import com.ecency.core.api.rpc.HttpResult
import com.ecency.core.auth.AuthHttp
import com.ecency.core.auth.AuthHttpRequest
import com.ecency.core.auth.EcencyPrivateApi
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put

/*
 * The year recap ("your year on Hive, with Ecency"), a port of `@ecency/sdk`'s `modules/recap` (types.ts, parse.ts,
 * api.ts), pinned to it by golden cases (RecapApiTest, tools/golden/generate-recap.mjs).
 *
 * The public answer carries no money: rewards and Points are read only from the owner's answer ([OwnerRecap]), which
 * needs the owner's session. Counts are whole numbers here (the API writes them so); a fraction is cut, not refused.
 */

enum class RecapPersona(val key: String) {
    BUILDER("builder"), LENS("lens"), CHRONICLER("chronicler"), CONVERSATIONALIST("conversationalist"),
    WAVE_RIDER("wave_rider"), PATRON("patron"), NEWCOMER("newcomer"), REGULAR("regular");

    companion object {
        fun ofKey(key: String?): RecapPersona? = entries.firstOrNull { it.key == key }
    }
}

/**
 * Why there is no recap to show. [HIDDEN]: the owner hid it; [NOT_ELIGIBLE]: nothing to recap (no activity, or an
 * excluded bot); [TOO_FEW_POSTS]: a community below the minimum; [NOT_FOUND]: an unknown account or year.
 */
enum class RecapUnavailableReason(val key: String) {
    HIDDEN("hidden"), NOT_ELIGIBLE("not_eligible"), TOO_FEW_POSTS("too_few_posts"), NOT_FOUND("not_found");

    companion object {
        fun ofKey(key: String?): RecapUnavailableReason? = entries.firstOrNull { it.key == key }
    }
}

/** A year's recap is [final] once the year has ended and its recap was rebuilt for the last time. */
data class RecapMeta(val year: Int, val computedAt: String, val final: Boolean)

data class RecapTopPost(
    val permlink: String,
    val title: String,
    val image: String?,
    val community: String?,
    val created: String,
    val votes: Long,
    val comments: Long,
)

/** Someone who voted for and replied to the account, or whom the account supported. */
data class RecapPerson(val account: String, val votes: Long, val replies: Long)

data class RecapCommunity(
    val community: String,
    val posts: Long,
    val comments: Long,
    val authors: Long,
    /** The account's rank among the community's authors, when it posted there. */
    val authorRank: Long?,
    /** Top N percent of the community's commenters, when it commented there. */
    val commenterTopPercent: Long?,
)

/** Top N percent on Hive per measure; null where the answer has none. */
data class RecapTopPercent(val posts: Long?, val comments: Long?, val waves: Long?, val words: Long?)

data class AccountRecap(
    val account: String,
    val year: Int,
    /** A short year: the recap is shown as its short version. */
    val light: Boolean,
    val persona: RecapPersona,
    val posts: Long,
    val comments: Long,
    val waves: Long,
    val words: Long,
    val ecencyPosts: Long,
    val activeDays: Long,
    val longestStreak: Long,
    val votesCast: Long,
    val newFollowers: Long,
    val questsDone: Long,
    val firstDay: String?,
    val memberSince: String?,
    /** 1 to 12, or null when nothing was written. */
    val busiestMonth: Int?,
    /** 0 (Monday) to 6 (Sunday), or null. */
    val busiestWeekday: Int?,
    /** Items written per month, January first (12 values). */
    val months: List<Long>,
    val previousYearPosts: Long?,
    val topPercent: RecapTopPercent,
    val topPosts: List<RecapTopPost>,
    val supporters: List<RecapPerson>,
    val supported: List<RecapPerson>,
    val communities: List<RecapCommunity>,
)

/** Money the owner made in the year; only the owner's answer has it. */
data class RecapRewards(
    val authorHp: Double,
    val authorHbd: Double,
    val authorHive: Double,
    val curationHp: Double,
    /** Ecency Points from activity: check-ins, posting, quests, referrals. */
    val pointsActivity: Double,
    /** Ecency Points paid for delegating to Ecency. */
    val pointsDelegation: Double,
)

data class OwnerRecap(
    val meta: RecapMeta,
    val recap: AccountRecap,
    val rewards: RecapRewards,
    /** The owner hid this year's recap from visitors. */
    val hidden: Boolean,
)

data class CommunityRecapPost(val author: String, val permlink: String, val title: String, val image: String?, val votes: Long, val comments: Long)

data class CommunityRecapAuthor(val account: String, val posts: Long)

data class CommunityRecapCommenter(val account: String, val comments: Long)

data class CommunityRecap(
    val community: String,
    val year: Int,
    val posts: Long,
    val comments: Long,
    val activeAuthors: Long,
    val firstTimeAuthors: Long,
    val commenters: Long,
    val busiestMonth: Int?,
    val months: List<Long>,
    val topPosts: List<CommunityRecapPost>,
    val topAuthors: List<CommunityRecapAuthor>,
    val mostReplies: List<CommunityRecapCommenter>,
)

sealed class AccountRecapResult {
    data class Ok(val meta: RecapMeta, val recap: AccountRecap) : AccountRecapResult()

    /** [posts]: how many the year had, where the API says. */
    data class Unavailable(val reason: RecapUnavailableReason, val posts: Long?) : AccountRecapResult()
}

/** The owner's own recap, or the API's reason that [year] has none (the same 404 the public route answers). */
sealed class OwnerRecapResult {
    data class Ok(val recap: OwnerRecap) : OwnerRecapResult()
    data class Unavailable(val reason: RecapUnavailableReason, val posts: Long?) : OwnerRecapResult()
}

sealed class CommunityRecapResult {
    data class Ok(val meta: RecapMeta, val recap: CommunityRecap) : CommunityRecapResult()

    /** [posts]: how many the year had (`too_few_posts`). */
    data class Unavailable(val reason: RecapUnavailableReason, val posts: Long?) : CommunityRecapResult()
}

/** The `@author/permlink` paths on Ecency's DMCA list. */
fun interface DmcaPosts {
    @Throws(Exception::class)
    suspend fun posts(): Set<String>
}

/**
 * Client for the year recap routes of the private API (SDK `api.ts`). The public reads take no identity. The owner's
 * read and the hide switch carry the session's access token as `code` ([EcencyPrivateApi]); the API derives the
 * account from it, and the answer is checked against the account asked for, so a session switch never shows another
 * account's year.
 */
class RecapApi(
    private val http: AuthHttp,
    private val privateApi: EcencyPrivateApi,
    private val host: String,
    /** Where answers are parsed ([com.ecency.core.api.rpc.HiveRpcClient.parseOn]). */
    private val parseOn: CoroutineContext = EmptyCoroutineContext,
    private val dmca: DmcaPosts,
) {
    /** A year recap of an account, as anyone may see it (no rewards, no Points). */
    @Throws(EcencyException::class, CancellationException::class)
    suspend fun account(year: Int, account: String): AccountRecapResult = guarded {
        val name = normalize(account)
        val answer = getPublic("$year/${encode(name)}")
        val unavailable = unavailable(answer)
        if (unavailable != null) {
            AccountRecapResult.Unavailable(unavailable.first, unavailable.second)
        } else {
            val (meta, raw) = ok(answer, year)
            val recap = RecapParse.account(raw, name, year)?.let { withoutListed(it, name) }
                ?: throw EcencyHttpException(answer.status, "Unexpected recap answer")
            AccountRecapResult.Ok(meta, recap)
        }
    }

    /** A year recap of a community (hive-NNNNNN). */
    @Throws(EcencyException::class, CancellationException::class)
    suspend fun community(year: Int, community: String): CommunityRecapResult = guarded {
        val name = normalize(community)
        val answer = getPublic("$year/community/${encode(name)}")
        val unavailable = unavailable(answer)
        if (unavailable != null) {
            CommunityRecapResult.Unavailable(unavailable.first, unavailable.second)
        } else {
            val (meta, raw) = ok(answer, year)
            val parsed = RecapParse.community(raw, name, year) ?: throw EcencyHttpException(answer.status, "Unexpected recap answer")
            val listed = listed()
            CommunityRecapResult.Ok(meta, parsed.copy(topPosts = parsed.topPosts.filter { "@${it.author}/${it.permlink}" !in listed }))
        }
    }

    /** [account]'s own recap of [year], with rewards, the Points split and whether it is hidden, read with [account]'s session. */
    @Throws(EcencyException::class, CancellationException::class)
    suspend fun owner(year: Int, account: String): OwnerRecapResult = guarded {
        val name = normalize(account)
        val answer = privateApi.post("recap/owner", name, buildJsonObject { put("year", year) })
        // the owner's hidden recap is a 200 with the switch: "hidden" here would leave them unable to show it again
        unavailable(answer)?.takeIf { it.first != RecapUnavailableReason.HIDDEN }?.let { (reason, posts) -> return@guarded OwnerRecapResult.Unavailable(reason, posts) }
        if (answer.status !in 200..299) throw answer.failure("Recap request failed (${answer.status})")
        val data = parse(answer.body).asObject()
        val meta = RecapParse.meta(data?.get("meta"), year)
        val recap = RecapParse.account(data?.get("recap"), name, year)?.let { withoutListed(it, name) }
        val rewards = RecapParse.rewards(data?.get("recap"))
        val hidden = data?.get("hidden").asBoolean()
        if (meta == null || recap == null || rewards == null || hidden == null) throw EcencyHttpException(200, "Unexpected recap answer")
        OwnerRecapResult.Ok(OwnerRecap(meta, recap, rewards, hidden))
    }

    /** Hides or shows [account]'s recap of [year] to visitors; the saved value as the API answers it. */
    @Throws(EcencyException::class, CancellationException::class)
    suspend fun setHidden(year: Int, hidden: Boolean, account: String): Boolean = guarded {
        val fields = buildJsonObject { put("year", year); put("hidden", hidden) }
        postOwner("recap/visibility", normalize(account), fields).asObject()?.get("hidden").asBoolean()
            ?: throw EcencyHttpException(200, "Unexpected recap answer")
    }

    private suspend fun getPublic(path: String): HttpResult {
        val url = "${host.trimEnd('/')}/private-api/recap/$path"
        return withTimeoutOrNull(EcencyPrivateApi.TIMEOUT_MILLIS) {
            try {
                http.send(AuthHttpRequest("GET", url, mapOf("Content-Type" to "application/json"), null))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw EcencyHttpException.ofSendFailure(e)
            }
        } ?: throw EcencyTimeoutException()
    }

    private suspend fun postOwner(path: String, account: String, fields: JsonObject): JsonElement? {
        val result = privateApi.post(path, account, fields)
        if (result.status !in 200..299) throw result.failure("Recap request failed (${result.status})")
        return parse(result.body)
    }

    /** A 404 that names a known reason is an answer, not a failure. */
    private suspend fun unavailable(answer: HttpResult): Pair<RecapUnavailableReason, Long?>? {
        if (answer.status != 404) return null
        val data = parse(answer.body).asObject() ?: return null
        val reason = RecapUnavailableReason.ofKey(data["reason"].asString()) ?: return null
        return reason to data["posts"].asNumber()?.toLong()
    }

    private suspend fun ok(answer: HttpResult, year: Int): Pair<RecapMeta, JsonElement?> {
        if (answer.status !in 200..299) throw answer.failure("Recap request failed (${answer.status})")
        val data = parse(answer.body).asObject()
        val meta = RecapParse.meta(data?.get("meta"), year) ?: throw EcencyHttpException(answer.status, "Unexpected recap answer")
        return meta to data?.get("recap")
    }

    /**
     * A post on the DMCA list is left out of a recap's top posts: unlike a feed, a recap (and its share card and
     * generated post) has no place for the notice that stands in for a listed post elsewhere. A list that cannot be
     * read leaves them as they are (the RN app went on without the lists as well).
     */
    private suspend fun listed(): Set<String> = try {
        dmca.posts()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // not reported: the list reader reports its own failures; the recap shows without the filter
        emptySet()
    }

    private suspend fun withoutListed(recap: AccountRecap, name: String): AccountRecap {
        val listed = listed()
        return recap.copy(topPosts = recap.topPosts.filter { "@$name/${it.permlink}" !in listed })
    }

    /** Never parsed past [SafeJson]'s depth: such an answer reads as none. */
    private suspend fun parse(body: String): JsonElement? = withContext(parseOn) { SafeJson.parseOrNull(body) }

    companion object {
        /** "@Name " -> "name", as the SDK sends it. */
        fun normalize(name: String): String = name.removePrefix("@").trim().lowercase()

        /** JavaScript's encodeURIComponent: everything but `A-Z a-z 0-9 - _ . ! ~ * ' ( )` as UTF-8 percent escapes. */
        internal fun encode(s: String): String = buildString {
            for (b in s.encodeToByteArray()) {
                val c = b.toInt() and 0xff
                val ch = c.toChar()
                if (ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch in "-_.!~*'()") append(ch)
                else append('%').append(HEX[c shr 4]).append(HEX[c and 0xf])
            }
        }

        private const val HEX = "0123456789ABCDEF"
    }
}

/** Strict readers (SDK `parse.ts`): a changed or broken answer reads as null, never as NaN or another account's year. */
internal object RecapParse {
    private val COUNTS = listOf(
        "posts", "comments", "waves", "words", "ecency_posts", "active_days", "longest_streak", "votes_cast",
        "new_followers", "quests_done",
    )

    fun meta(input: JsonElement?, year: Int): RecapMeta? {
        val o = input.asObject() ?: return null
        val final = o["final"].asBoolean() ?: return null
        if (o["year"].asNumber() != year.toDouble()) return null
        return RecapMeta(year, o["computed_at"].text() ?: "", final)
    }

    fun account(input: JsonElement?, account: String, year: Int): AccountRecap? {
        val o = input.asObject() ?: return null
        if (o["account"].asString() != account || o["year"].asNumber() != year.toDouble()) return null
        val persona = RecapPersona.ofKey(o["persona"].asString()) ?: return null
        val light = o["light"].asBoolean() ?: return null
        val counts = COUNTS.associateWith { o[it].count() ?: return null }
        val perMonth = months(o["months"]) ?: return null
        val top = o["top_percent"].asObject()
        return AccountRecap(
            account = account,
            year = year,
            light = light,
            persona = persona,
            posts = counts.getValue("posts"),
            comments = counts.getValue("comments"),
            waves = counts.getValue("waves"),
            words = counts.getValue("words"),
            ecencyPosts = counts.getValue("ecency_posts"),
            activeDays = counts.getValue("active_days"),
            longestStreak = counts.getValue("longest_streak"),
            votesCast = counts.getValue("votes_cast"),
            newFollowers = counts.getValue("new_followers"),
            questsDone = counts.getValue("quests_done"),
            firstDay = o["first_day"].text(),
            memberSince = o["member_since"].text(),
            busiestMonth = o["busiest_month"].count()?.takeIf { it in 1..12 }?.toInt(),
            busiestWeekday = o["busiest_weekday"].count()?.takeIf { it <= 6 }?.toInt(),
            months = perMonth,
            previousYearPosts = o["previous_year_posts"].count(),
            topPercent = RecapTopPercent(top?.get("posts").count(), top?.get("comments").count(), top?.get("waves").count(), top?.get("words").count()),
            topPosts = list(o["top_posts"]) { r ->
                RecapTopPost(
                    r["permlink"].text() ?: return@list null, r["title"].asString() ?: return@list null,
                    r["image"].text(), r["community"].text(), r["created"].text() ?: "",
                    r["votes"].count() ?: return@list null, r["comments"].count() ?: return@list null,
                )
            },
            supporters = list(o["supporters"], ::person),
            supported = list(o["supported"], ::person),
            communities = list(o["communities"]) { r ->
                RecapCommunity(
                    r["community"].text() ?: return@list null,
                    r["posts"].count() ?: return@list null, r["comments"].count() ?: return@list null,
                    r["authors"].count() ?: 0, r["author_rank"].count(), r["commenter_top_percent"].count(),
                )
            },
        )
    }

    /**
     * Rewards and the Points split from the owner's answer; null unless the rewards are all there. A snapshot older
     * than the Points split has neither field and reads as no Points; a field that is there must be an amount.
     */
    fun rewards(input: JsonElement?): RecapRewards? {
        val o = input.asObject() ?: return null
        val r = o["rewards"].asObject() ?: return null
        val amounts = listOf("author_hp", "author_hbd", "author_hive", "curation_hp").map { r[it].amount() ?: return null }
        fun points(key: String): Double? = if (key !in o) 0.0 else o[key].amount()
        val activity = points("points_activity") ?: return null
        val delegation = points("points_delegation") ?: return null
        return RecapRewards(amounts[0], amounts[1], amounts[2], amounts[3], activity, delegation)
    }

    fun community(input: JsonElement?, name: String, year: Int): CommunityRecap? {
        val o = input.asObject() ?: return null
        if (o["community"].asString() != name || o["year"].asNumber() != year.toDouble()) return null
        val counts = listOf("posts", "comments", "active_authors", "first_time_authors", "commenters")
            .associateWith { o[it].count() ?: return null }
        val perMonth = months(o["months"]) ?: return null
        return CommunityRecap(
            community = name,
            year = year,
            posts = counts.getValue("posts"),
            comments = counts.getValue("comments"),
            activeAuthors = counts.getValue("active_authors"),
            firstTimeAuthors = counts.getValue("first_time_authors"),
            commenters = counts.getValue("commenters"),
            busiestMonth = o["busiest_month"].count()?.takeIf { it in 1..12 }?.toInt(),
            months = perMonth,
            topPosts = list(o["top_posts"]) { r ->
                CommunityRecapPost(
                    r["author"].text() ?: return@list null, r["permlink"].text() ?: return@list null,
                    r["title"].asString() ?: return@list null, r["image"].text(),
                    r["votes"].count() ?: return@list null, r["comments"].count() ?: return@list null,
                )
            },
            topAuthors = list(o["top_authors"]) { r ->
                CommunityRecapAuthor(r["account"].text() ?: return@list null, r["posts"].count() ?: return@list null)
            },
            mostReplies = list(o["most_replies"]) { r ->
                CommunityRecapCommenter(r["account"].text() ?: return@list null, r["comments"].count() ?: return@list null)
            },
        )
    }

    private fun person(r: JsonObject): RecapPerson? =
        RecapPerson(r["account"].text() ?: return null, r["votes"].count() ?: return null, r["replies"].count() ?: return null)

    private fun months(input: JsonElement?): List<Long>? {
        val a = input as? JsonArray ?: return null
        if (a.size != 12) return null
        return a.map { it.count() ?: return null }
    }

    /** Rows that cannot be read are dropped, not the whole recap. */
    private fun <T> list(input: JsonElement?, read: (JsonObject) -> T?): List<T> =
        (input as? JsonArray).orEmpty().mapNotNull { row -> row.asObject()?.let(read) }
}

/** A JSON object, strictly (no JSON nested in a string). */
private fun JsonElement?.asObject(): JsonObject? = this as? JsonObject

/** A JSON number (never a string or a boolean). */
private fun JsonElement?.asNumber(): Double? {
    val p = this as? JsonPrimitive ?: return null
    if (p is JsonNull || p.isString || p.booleanOrNull != null) return null
    return p.doubleOrNull
}

/** SDK `isCount`: a finite number, not negative. */
private fun JsonElement?.count(): Long? = asNumber()?.takeIf { it.isFinite() && it >= 0 }?.toLong()

private fun JsonElement?.amount(): Double? = asNumber()?.takeIf { it.isFinite() && it >= 0 }

private fun JsonElement?.asBoolean(): Boolean? {
    val p = this as? JsonPrimitive ?: return null
    if (p is JsonNull || p.isString) return null
    return p.booleanOrNull
}

/** Any JSON string. */
private fun JsonElement?.asString(): String? = (this as? JsonPrimitive)?.takeIf { it.isString && it !is JsonNull }?.content

/** SDK `str`: a non-empty string, else null. */
private fun JsonElement?.text(): String? = asString()?.takeIf { it.isNotEmpty() }
