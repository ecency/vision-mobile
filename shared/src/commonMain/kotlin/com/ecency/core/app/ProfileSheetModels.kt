package com.ecency.core.app

import com.ecency.core.api.SimilarEntry
import com.ecency.core.api.model.Mana
import com.ecency.core.api.model.Post
import com.ecency.core.api.model.Relationship
import com.ecency.core.hive.CustomJson
import com.ecency.core.api.broadcast.OperationJson
import com.ecency.core.l10n.L
import com.ecency.core.l10n.L10n
import com.ecency.core.l10n.LocaleFormat
import com.ecency.core.l10n.TimeUnit
import com.ecency.core.render.blocks.SafeTarget
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.coroutines.cancellation.CancellationException

data class QuickProfileState(
    val username: String,
    val avatarUrl: String = "",
    val displayName: String? = null,
    val about: String? = null,
    /** RN "Joined {time} ago", "---" until loaded. */
    val joined: String = "---",
    val followers: Int? = null,
    val following: Int? = null,
    val posts: Int? = null,
    /** "87%" (RN toFixed(0)). */
    val resourceCredits: String? = null,
    val reputation: Int? = null,
    /** 0..100, the avatar ring. */
    val votingPower: Double? = null,
    val isLoading: Boolean = false,
    val isFollowing: Boolean = false,
    val isMuted: Boolean = false,
    val isFavorite: Boolean = false,
    val isOwn: Boolean = false,
    val actionRunning: Boolean = false,
    /** Signed in: the action row shows (RN). */
    val showActions: Boolean = false,
    /** Whether the reader follows or mutes the account was read, or could not be (then the app's mute list tells). */
    val relationRead: Boolean = false,
    /** Whether the account is a favourite was read, or could not be. */
    val favoriteRead: Boolean = false,
) {
    /** The follow button works: once following it is done, and following a muted account would end the mute. */
    val canFollow: Boolean get() = relationRead && !isFollowing && !isMuted && !actionRunning

    /** The favourite button works. */
    val canFavorite: Boolean get() = favoriteRead && !actionRunning
}

/**
 * RN quickProfileModal: account, follow counts, resource credits and voting power, and for a signed-in viewer
 * the relationship and favourite state, with follow and favourite actions, each once its state was read (RN's
 * wait for the whole sheet). The full profile screen is another
 * wave's; "VIEW FULL PROFILE" opens [AppScreen.Profile].
 */
class QuickProfileModel internal constructor(private val env: AppEnvironment, username: String) :
    StateModel<QuickProfileState>(QuickProfileState(username, PostCard.avatarUrl(username, env.proxyBase, "medium")), env.dispatchers) {
    private var job: Job? = null

    fun start() {
        if (job != null) return
        val user = current.username
        val me = env.session.current.username
        setState { it.copy(isLoading = true, isOwn = me == user, showActions = me != null) }
        job = scope.launch {
            // shown as they come: the buttons do not wait for the slowest read
            if (me != null && me != user) {
                launch {
                    val relation = quiet { env.relations.now(me, user) }
                    setState { it.copy(relationRead = true, isFollowing = relation?.follows ?: false, isMuted = relation?.ignores ?: (user in env.mutedAuthors)) }
                }
                launch {
                    val favorite = quiet { env.accountApi.isFavorite(me, user) }
                    setState { it.copy(favoriteRead = true, isFavorite = favorite ?: false) }
                }
            }
            coroutineScope {
                val account = async { quiet { env.api.accounts.getAccount(user) } }
                val profile = async { quiet { env.api.accounts.getProfile(user, me) } }
                val counts = async { quiet { env.api.hive.followCount(user) } }
                val rc = async { quiet { env.api.hive.rcAccount(user) } }
                val a = account.await()
                val p = profile.await()
                val c = counts.await()
                val r = rc.await()
                val now = env.nowMillis()
                setState {
                    it.copy(
                        isLoading = false,
                        displayName = a?.profile?.displayName,
                        about = (p?.profile?.about ?: a?.profile?.about)?.takeIf { s -> s.isNotBlank() },
                        joined = a?.created?.takeIf { c -> c.isNotEmpty() }?.let { c -> L.profile.joined(time = joinedAgo(PostCard.epochMillis(c), now)) } ?: "---",
                        posts = a?.postCount,
                        reputation = p?.reputation ?: a?.reputation,
                        votingPower = a?.let { acc -> Mana.votingPowerPercent(acc, now) },
                        followers = c?.followers,
                        following = c?.following,
                        resourceCredits = r?.let { v -> LocaleFormat.percent(com.ecency.core.api.model.Mana.rcPercent(v, now), 0, 0) },
                    )
                }
            }
        }
    }

    /**
     * RN actionPanel follow (the sheet only follows; the button is disabled once following). It goes through and is said
     * also when the sheet is closed meanwhile ([finish]).
     */
    fun follow() {
        val me = env.session.current.username ?: return
        val s = current
        if (s.isOwn || !s.canFollow) return
        setState { it.copy(actionRunning = true) }
        finish(env) {
            try {
                val json = JsonArray(
                    listOf(
                        JsonPrimitive("follow"),
                        buildJsonObject {
                            put("follower", me)
                            put("following", s.username)
                            put("what", buildJsonArray { add(JsonPrimitive("blog")) })
                        },
                    ),
                ).toString()
                env.relations.inTurn(me, s.username) {
                    env.signing.broadcast(me, JsonArray(listOf(OperationJson.encode(CustomJson(emptyList(), listOf(me), "follow", json)))))
                    env.relations.changed(me, s.username, Relationship(follows = true))
                }
                // the account changed while signing: this result belongs to the previous one (no state, no list, no toast)
                if (env.session.current.username != me) {
                    setState { it.copy(actionRunning = false) }
                    return@finish
                }
                setState { it.copy(actionRunning = false, isFollowing = true, isMuted = false, followers = it.followers?.plus(1)) }
                // following replaces an ignore on chain: the account is no longer in the ignore list (RN)
                env.setAuthorMuted(s.username, false)
                env.ui.toast(L.alert.successFollow)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val error = AppError.fromBroadcast(e, "quickProfile.follow")
                setState { it.copy(actionRunning = false) }
                if (error.kind != ErrorKind.CANCELLED && env.session.current.username == me && !env.offerRcIfShort(e)) env.ui.toast(L.native.profileSheet.fail(message = error.text), error)
            }
        }
    }

    /** RN favourite toggle (Ecency private API). */
    fun toggleFavorite() {
        val me = env.session.current.username ?: return
        val s = current
        if (s.isOwn || !s.canFavorite) return
        setState { it.copy(actionRunning = true) }
        finish(env) {
            try {
                if (!s.isFavorite) env.accountApi.addFavorite(me, s.username) else env.accountApi.deleteFavorite(me, s.username)
                // the account changed meanwhile: as with a follow, this result belongs to the previous one
                val same = env.session.current.username == me
                setState { it.copy(actionRunning = false, isFavorite = if (same) !s.isFavorite else it.isFavorite) }
                if (same) env.ui.toast(PostActionsModel.SUCCESS)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ErrorReports.handled(e, "profileSheet.favorite")
                setState { it.copy(actionRunning = false) }
                if (env.session.current.username == me) env.ui.toast(PostActionsModel.FAIL)
            }
        }
    }

    private suspend fun <T> quiet(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        ErrorReports.quiet(e, "profileSheet.read")
        null
    }

    companion object {
        /**
         * RN getTimeFromNowNative: the largest whole unit ("3 years", "5 days"; RN's English plural even for 1), in
         * the app language from en-US on (CLDR durations: "3 Jahre", "1 year").
         */
        fun joinedAgo(thenMillis: Long, nowMillis: Long): String {
            val s = ((nowMillis - thenMillis) / 1000).coerceAtLeast(0).toDouble()
            val units = listOf(
                TimeUnit.YEAR to 365.0 * 86400, TimeUnit.MONTH to 30.0 * 86400, TimeUnit.WEEK to 7.0 * 86400,
                TimeUnit.DAY to 86400.0, TimeUnit.HOUR to 3600.0, TimeUnit.MINUTE to 60.0, TimeUnit.SECOND to 1.0,
            )
            val english = L10n.language.value == L10n.SOURCE
            for ((unit, size) in units) {
                val v = kotlin.math.round(s / size).toLong()
                // RN writes "1 years"; the plural is RN's, kept for en-US
                if (v >= 1) return if (english) "$v ${unit.name.lowercase()}s" else LocaleFormat.duration(v, unit)
            }
            return LocaleFormat.duration(0, TimeUnit.SECOND)
        }
    }
}

data class SimilarState(val entries: List<SimilarEntry> = emptyList()) {
    /** RN renders nothing below two entries. */
    val visible: Boolean get() = entries.size >= 2
}

/** RN similarEntries ("Read next"): top-level posts only, two entries. */
class SimilarEntriesModel internal constructor(private val env: AppEnvironment) : StateModel<SimilarState>(SimilarState(), env.dispatchers) {
    private var loadedFor: String? = null

    fun start(post: Post) {
        if (!post.parentAuthor.isNullOrEmpty() || post.depth != 0) return
        if (loadedFor == post.key.toString()) return
        loadedFor = post.key.toString()
        scope.launch {
            val since = com.ecency.core.hive.ChainTime.fromEpochSeconds((env.nowMillis() - 4368L * 3600_000) / 1000)
            val body = kotlinx.coroutines.withContext(env.dispatchers.render) { strip(post.body) }
            val entries = try {
                env.rest.similarEntries(post.author, post.permlink, post.title, body, post.metadata.tags.filter { it.isNotEmpty() }, since)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ErrorReports.quiet(e, "profileSheet.similar")
                emptyList()
            }
            // RN similarEntryItem: `catchPostImage(img_url, 400, 200)`
            setState { SimilarState(entries.take(2).map { it.copy(imageUrl = SafeTarget.proxify(it.imageUrl, env.proxyBase, 400, 200)) }) }
        }
    }

    companion object {
        /**
         * SDK toMltExcerpt: no images, link text kept, no tags or bare URLs, spaces collapsed, 3000 chars. Only the start of
         * the body is read. The SDK bounds each piece of markup besides, as its regexes would read on from every opener;
         * [MarkupScan] reads once.
         */
        fun strip(body: String): String = MarkupScan.links(body.take(30_000), "![") { " " }
            .let { text -> MarkupScan.links(text) { it } }
            .let { MarkupScan.spans(it, "<", ">", " ") }
            .replace(Regex("https?://\\S+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(3000)
            .trimEnd()
    }
}
