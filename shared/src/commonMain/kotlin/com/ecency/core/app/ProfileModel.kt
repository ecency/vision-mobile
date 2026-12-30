package com.ecency.core.app

import kotlinx.coroutines.flow.first
import com.ecency.core.api.AccountPostsSort
import com.ecency.core.api.broadcast.OperationJson
import com.ecency.core.api.model.Account
import com.ecency.core.api.model.FollowCount
import com.ecency.core.api.model.JsValue
import com.ecency.core.api.model.Mana
import com.ecency.core.api.model.Profile
import com.ecency.core.api.model.RcAccount
import com.ecency.core.api.model.Relationship
import com.ecency.core.api.repository.FeedSource
import com.ecency.core.hive.CustomJson
import com.ecency.core.hive.KeyRole
import com.ecency.core.l10n.L
import com.ecency.core.render.ImageProxy
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlin.coroutines.cancellation.CancellationException

/** The RN profile tabs (constants/options/filters.ts PROFILE_SCREEN_FILTER_MAP), in their labels. */
enum class ProfileTab(val key: String, private val labelText: () -> String) {
    BLOG("blog", { L.home.blog }),
    POSTS("posts", { L.home.posts }),
    WAVES("waves", { L.profile.waves }),
    COMMENTS("comments", { L.search.comments }),
    REPLIES("replies", { L.profile.replies }),
    WALLET("wallet", { L.profile.wallet }),

    /** The account's year recaps (#3811, web /@user/recap); not an RN tab. */
    RECAP("recap", { L.native.recap.profileTab }),
    ;

    val label: String get() = labelText()

    /** The bridge sort this tab lists, or null for the tabs another wave builds (waves, wallet). */
    val sort: AccountPostsSort?
        get() = when (this) {
            BLOG -> AccountPostsSort.BLOG
            POSTS -> AccountPostsSort.POSTS
            COMMENTS -> AccountPostsSort.COMMENTS
            REPLIES -> AccountPostsSort.REPLIES
            WAVES, WALLET, RECAP -> null
        }

    /** The recap tab draws the account's year recaps, not a list. */
    val isRecap: Boolean get() = this == RECAP

    /** Comments and replies render as comment rows, not post cards (RN CommentsTabContent). */
    val isComments: Boolean get() = this == COMMENTS || this == REPLIES

    companion object {
        /** RN DEFAULT_OWN_PROFILE_FILTERS / DEFAULT_PROFILE_FILTERS, then the recap (#3811). */
        fun defaults(own: Boolean): List<ProfileTab> =
            if (own) listOf(BLOG, POSTS, WAVES, REPLIES, RECAP) else listOf(BLOG, POSTS, WAVES, COMMENTS, RECAP)

        /** The year a recap link names ("recap/2025"), or 0 for the latest. */
        fun recapYear(section: String): Int =
            if (section.substringBefore('/') == RECAP.key) section.substringAfter('/', "").toIntOrNull() ?: 0 else 0

        /**
         * RN _renderTabs with a deep link filter: a tab already there is selected; another known tab replaces
         * the last one and is selected (RN selects index 2 there, which is the waves tab: a bug not kept). Another
         * account's tabs are the reader's [chosen] ones ([ProfileTabs]); the own profile keeps its own.
         */
        fun forSection(own: Boolean, section: String, chosen: List<ProfileTab> = defaults(false)): Pair<List<ProfileTab>, Int> {
            val tabs = if (own) defaults(true) else chosen
            // a recap link names its year after the tab ("recap/2025", [recapYear])
            val key = if (section == "points") "wallet" else section.substringBefore('/')
            val tab = entries.firstOrNull { it.key == key } ?: return tabs to 0
            val index = tabs.indexOf(tab)
            if (index >= 0) return tabs to index
            // the recap stays last: the link's tab takes the place of the last RN tab before it
            if (tabs.size > 1 && tabs.last() == RECAP) return (tabs.dropLast(2) + tab + RECAP) to tabs.size - 2
            return (tabs.dropLast(1) + tab) to tabs.size - 1
        }
    }
}

/**
 * #3783, RN customTabsReducer `profileTabs` and customiseFiltersModal with pageType `profile`: the tabs of every other
 * account's profile, chosen on the device from RN's six (PROFILE_SCREEN_FILTER_MAP, wallet included), at least
 * [MIN_TABS], in the order chosen; RN DEFAULT_PROFILE_FILTERS until then. The own profile's tabs are fixed (its wallet
 * is the app's Wallet tab). Kept under RN's key with RN's values; RN's own saved choice is not imported.
 */
object ProfileTabs {
    const val PREFS_KEY = "customTabs.profileTabs"
    const val MIN_TABS = 3
    val TOO_FEW: String get() = L.alert.wrongFilterCount

    /** Set once the Recap tab was offered to a list saved before it existed (#3811), or on any later save. */
    const val RECAP_ADDED_KEY = "customTabs.profileTabs.recapAdded"

    fun saved(prefs: Prefs): List<ProfileTab> {
        val keys = prefs.getString(PREFS_KEY)?.split(',')?.map { it.trim() }.orEmpty()
        val tabs = keys.mapNotNull { k -> ProfileTab.entries.firstOrNull { it.key == k } }.distinct()
        // a value this build cannot read whole (an unknown key, too few) is not half applied
        if (tabs.size < MIN_TABS || tabs.size != keys.size) return ProfileTab.defaults(false)
        // a list chosen before the Recap tab existed gets it once, at the end; taken off again, it stays off
        // the list before the marker: killed between the two, the offer is made again rather than lost
        if (ProfileTab.RECAP !in tabs && prefs.getString(RECAP_ADDED_KEY) == null) {
            val offered = tabs + ProfileTab.RECAP
            prefs.putString(PREFS_KEY, offered.joinToString(",") { it.key })
            prefs.putString(RECAP_ADDED_KEY, "1")
            return offered
        }
        return tabs
    }

    /** RN APPLY: null when saved, else the alert text (nothing saved). */
    fun save(prefs: Prefs, tabs: List<ProfileTab>): String? {
        val distinct = tabs.distinct()
        if (distinct.size < MIN_TABS) return TOO_FEW
        // the marker before the list: killed between the two, the old list stays, and a list saved without the Recap
        // tab never gets it put back by [saved]
        prefs.putString(RECAP_ADDED_KEY, "1")
        prefs.putString(PREFS_KEY, distinct.joinToString(",") { it.key })
        return null
    }
}

/** The RN profile summary (components/profileSummary), ready to draw. */
data class ProfileHeader(
    val username: String,
    /** The profile name, else the username (RN `displayName || username`). */
    val displayName: String,
    val about: String?,
    val location: String?,
    val website: String?,
    /** [website] as a link to open, or null when it is not one. */
    val websiteUrl: String?,
    /** Proxied 640x320 cover, or the image server's `/u/<name>/cover` (the default cover when none is set). */
    val coverUrl: String,
    val avatarUrl: String,
    val joined: CalendarDate?,
    val reputation: Int,
    val followers: Int,
    val following: Int,
    /** "87.3" */
    val votingPower: String,
    val resourceCredits: String,
    val votingPowerHours: Int?,
    val resourceCreditsHours: Int?,
    /** The pinned post's permlink (profile metadata), if any. */
    val pinned: String?,
) {
    val followersText: String get() = ProfileFormat.count(followers)
    val followingText: String get() = ProfileFormat.count(following)
    val votingPowerText: String get() = ProfileFormat.barText(L.profile.votingPower, votingPower, votingPowerHours)
    val resourceCreditsText: String get() = ProfileFormat.barText(L.profile.resourceCredits, resourceCredits, resourceCreditsHours)
}

/** The "more" menu of someone else's profile (RN profileSummary dropdown), in RN order; Delegate RC (beyond RN) after Delegate. */
enum class ProfileMenuItem { FAVORITE, DELEGATE, DELEGATE_RC, MUTE, REPORT }

data class ProfileState(
    val username: String,
    val isOwn: Boolean,
    val loggedIn: Boolean,
    val header: ProfileHeader? = null,
    /** First load running (RN placeholder). */
    val isLoading: Boolean = false,
    val loaded: Boolean = false,
    val error: AppError? = null,
    val notFound: Boolean = false,
    val isFollowing: Boolean = false,
    /** RN shows a muted icon instead of the tabs. */
    val isMuted: Boolean = false,
    val isFavorite: Boolean = false,
    val isPro: Boolean = false,
    /** An action is running (RN isProfileLoading: buttons disabled, a spinner instead of the menu). */
    val busy: Boolean = false,
    val tabs: List<ProfileTab> = ProfileTab.defaults(isOwn),
    val selectedTab: Int = 0,
    /** A failed action, shown as RN's "Fail!" alert until [ProfileModel.dismissAlert]. */
    val alert: AppError? = null,
    /** The session was read, so [isOwn] and [loggedIn] are known (a cold start link opens before it is). */
    val observerKnown: Boolean = true,
) {
    /** Follow, Message, email digest and the menu: signed in, on someone else's profile. */
    val showsActions: Boolean get() = loggedIn && !isOwn

    /** The tab row's customise button (#3783): another account's profile whose tabs show (a muted one shows none), once
     * the session was read (before it, the own profile looks like another's). */
    val canCustomiseTabs: Boolean get() = observerKnown && !isOwn && !isMuted

    val menu: List<ProfileMenuItem> get() = if (showsActions) ProfileMenuItem.entries.toList() else emptyList()

    fun menuLabel(item: ProfileMenuItem): String = when (item) {
        ProfileMenuItem.FAVORITE -> if (isFavorite) L.user.removeFromFavourites else L.user.addToFavourites
        ProfileMenuItem.DELEGATE -> L.user.delegate
        ProfileMenuItem.DELEGATE_RC -> RcDelegateCopy.MENU_ITEM
        ProfileMenuItem.MUTE -> if (isMuted) L.user.unmute else L.user.mute
        ProfileMenuItem.REPORT -> L.user.report
    }

    val followLabel: String get() = if (isFollowing) L.user.unfollow else L.user.follow

    val tab: ProfileTab get() = tabs.getOrElse(selectedTab) { tabs.first() }
}

/**
 * One profile screen (RN profileContainer + profileView): the header, follow / mute / favourite / report
 * actions and the tab feeds. The observer is the signed-in account; a session change reloads in place.
 */
class ProfileModel internal constructor(
    private val env: AppEnvironment,
    val username: String,
    linkSection: String,
) : StateModel<ProfileState>(initialState(env, username, linkSection), env.dispatchers) {

    /** The link's section ("wallet", "comments"...): its tab shows for this visit until the reader chooses tabs here. */
    private var section: String = linkSection

    private val feeds = mutableMapOf<ProfileTab, FeedModel>()
    private var job: Job? = null
    private var actionJob: Job? = null
    private var account: Account? = null
    private var rc: RcAccount? = null

    /** When the header on screen began to be read ([Freshness.stamp]). */
    private var readAt = Long.MIN_VALUE

    init {
        // the observer: the signed-in account once the session was read, and every change after that
        scope.launch {
            env.session.state.map { if (it.isLoading) LOADING else it.username }.distinctUntilChanged().drop(1).collect { user ->
                if (user == LOADING) return@collect
                val own = user == username
                val (tabs, selected) = ProfileTab.forSection(own, section, ProfileTabs.saved(env.prefs))
                setState {
                    it.copy(
                        isOwn = own, loggedIn = user != null, observerKnown = true, isFollowing = false, isMuted = false, isFavorite = false, busy = false,
                        tabs = tabs, selectedTab = if (tabs == it.tabs) it.selectedTab else selected,
                    )
                }
                if (current.loaded || job?.isActive == true) load(refresh = false)
            }
        }
        scope.launch {
            env.events.collect { event ->
                // the edit put the new account in the cache: read it from there (the node may not have the block yet)
                if (event is AppEvent.ProfileUpdated && event.username == username) load(refresh = false)
                if (event == AppEvent.ProfileTabsChanged) followChosenTabs()
            }
        }
    }

    /** RN feedQueries: the profile's pinned post leads the post lists (Blog, Posts), never comments or replies. */
    private val PINNED_TABS = setOf(ProfileTab.BLOG, ProfileTab.POSTS)

    /** The feed of [tab] (blog, posts, comments, replies), created on first use and closed with this model. */
    fun feed(tab: ProfileTab): FeedModel? {
        val sort = tab.sort ?: return null
        return feeds.getOrPut(tab) {
            env.feedModel(FeedSource.Account(username, sort)).also { f -> if (tab in PINNED_TABS) f.pin(current.header?.pinned) }
        }
    }

    private var wavesModel: WavesFeedModel? = null

    /**
     * The Waves tab's list (RN wavesTabContent): this author's waves across every container, without the mute
     * filter and without promoted waves. Owned and closed by this model, like the tab feeds.
     */
    fun waves(): WavesFeedModel = wavesModel ?: env.authorWavesModel(username).also { wavesModel = it }

    private var walletModel: ProfileWalletModel? = null

    /** The Wallet tab's read only wallet (#3783), owned and closed by this model, read again with the profile. */
    fun wallet(): ProfileWalletModel = walletModel ?: env.profileWalletModel(username).also { walletModel = it }

    /**
     * The customise sheet's Apply (#3783): saves [tabs] for every other account's profile and shows them here at once,
     * the shown tab kept when it is still there. Null when applied, else RN's alert text (nothing changes). Ignored
     * on the own profile.
     */
    fun customiseTabs(tabs: List<ProfileTab>): String? {
        if (current.isOwn || !current.observerKnown) return null
        ProfileTabs.save(env.prefs, tabs)?.let { return it }
        // the reader chose here: the link's tab was for the visit
        section = ""
        followChosenTabs()
        env.emit(AppEvent.ProfileTabsChanged)
        return null
    }

    /** The saved choice on this profile (with the link's tab, until the reader chose here), the shown tab kept if there. */
    private fun followChosenTabs() = setState { s ->
        if (s.isOwn) return@setState s
        val (tabs, linked) = ProfileTab.forSection(false, section, ProfileTabs.saved(env.prefs))
        val shown = tabs.indexOf(s.tab)
        s.copy(tabs = tabs, selectedTab = if (shown >= 0) shown else if (section.isNotEmpty()) linked else 0)
    }

    fun selectTab(index: Int) {
        if (index in current.tabs.indices) setState { it.copy(selectedTab = index) }
    }

    /**
     * The profile is shown (the apps call it on show and on every return to the foreground): loads once, and after a
     * long trip away reads the account again behind the header on screen (README "Foreground refresh").
     */
    fun start() {
        if (job?.isActive == true) return
        if (!current.loaded) load(refresh = false)
        else if (current.header != null && env.freshness.isStale(readAt)) load(refresh = true, quiet = true)
    }

    /** Pull to refresh: the header and the open tab. */
    fun refresh() {
        load(refresh = true)
        feeds[current.tab]?.refresh()
        if (current.tab == ProfileTab.WAVES) wavesModel?.refresh()
        if (current.tab == ProfileTab.WALLET) walletModel?.refresh()
    }

    /** A pull to refresh awaits this (iOS `.refreshable`, #3704; Android's profile, #3783): its spinner stays until the profile and the shown tab were read again. */
    @Throws(com.ecency.core.api.EcencyException::class, kotlinx.coroutines.CancellationException::class)
    suspend fun refreshAndWait() {
        refresh()
        val header = job
        val feed = feeds[current.tab]
        val waves = wavesModel.takeIf { current.tab == ProfileTab.WAVES }
        val wallet = walletModel.takeIf { current.tab == ProfileTab.WALLET }
        // waits in the model's scope, so closing the model ends the wait instead of leaving it hanging
        scope.async {
            header?.join()
            feed?.state?.first { !it.isRefreshing && !it.isLoading }
            waves?.state?.first { !it.isRefreshing && !it.isLoading }
            wallet?.awaitLoad()
        }.await()
    }

    fun retry() = load(refresh = true)

    /** What the reader changed here so far: a read that began before the last change says what was there before it. */
    private var relationChanges = 0
    private var favoriteChanges = 0

    /** [quiet]: a failure keeps the header on screen and says nothing (README "Foreground refresh"). */
    private fun load(refresh: Boolean, quiet: Boolean = false) {
        job?.cancel()
        if (env.takedowns.hidesAccount(username)) {
            // the website's one page for everything under the name, in place of the profile and its tabs
            return setState { it.copy(header = null, isLoading = false, loaded = true, notFound = true, error = AppError(ErrorKind.NOT_FOUND, L.post.removedHint, false)) }
        }
        val stamp = env.freshness.stamp()
        val relationBefore = relationChanges
        val favoriteBefore = favoriteChanges
        setState { it.copy(isLoading = it.header == null, error = if (quiet) it.error else null) }
        job = scope.launch {
            try {
                env.session.awaitLoaded()
                val observer = env.session.current.username
                val acc = env.api.accounts.getAccount(username, refresh)
                if (acc == null) {
                    setState { it.copy(isLoading = false, loaded = true, notFound = true, error = AppError(ErrorKind.NOT_FOUND, L.native.profile.accountNotFound, false)) }
                    return@launch
                }
                val own = observer == username
                val loaded = coroutineScope {
                    val profile = async { quiet { env.api.accounts.getProfile(username, refresh = refresh) } }
                    val rcAccount = async { quiet { env.api.hive.rcAccount(username) } }
                    val counts = async { quiet { env.api.hive.followCount(username) } }
                    val relation = async { if (observer != null && !own) quiet { env.relations.now(observer, username) } else null }
                    val favorite = async { if (observer != null && !own) quiet { env.accountApi.isFavorite(observer, username) } else null }
                    val pro = async { quiet { env.proMembers.isPro(username) || username.lowercase() in env.accountApi.proMembers() } }
                    Loaded(profile.await(), rcAccount.await(), counts.await(), relation.await(), favorite.await(), pro.await())
                }
                account = acc
                rc = loaded.rc
                readAt = stamp
                val header = header(acc, loaded.profile, loaded.counts, loaded.rc)
                setState {
                    val followed = relationChanges != relationBefore
                    it.copy(
                        header = it.header?.takeIf { followed }?.let { h -> header.copy(followers = h.followers) } ?: header,
                        isLoading = false,
                        loaded = true,
                        notFound = false,
                        isOwn = own,
                        loggedIn = observer != null,
                        isFollowing = if (followed) it.isFollowing else loaded.relation?.follows ?: (if (own) false else it.isFollowing),
                        isMuted = if (followed) it.isMuted else loaded.relation?.ignores ?: (if (own) false else it.isMuted),
                        isFavorite = if (favoriteChanges != favoriteBefore) it.isFavorite else loaded.favorite ?: it.isFavorite,
                        isPro = loaded.pro == true,
                    )
                }
                // the pinned post (or none, after an unpin) on the tabs that show it
                for (tab in PINNED_TABS) feeds[tab]?.pin(header.pinned)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // a quiet refresh over a shown profile keeps it and is reported as a warning only
                val keep = quiet && current.header != null
                val error = if (keep) null.also { ErrorReports.quiet(e, "profile.refresh") } else AppError.from(e, "profile.load")
                setState { it.copy(isLoading = false, loaded = true, error = if (keep) it.error else error) }
            }
        }
    }

    private class Loaded(
        val profile: Profile?,
        val rc: RcAccount?,
        val counts: FollowCount?,
        val relation: Relationship?,
        val favorite: Boolean?,
        val pro: Boolean?,
    )

    private fun header(acc: Account, profile: Profile?, counts: FollowCount?, rc: RcAccount?): ProfileHeader {
        val now = env.nowMillis()
        val vp = Mana.oneDecimal(Mana.votingPowerPercent(acc, now))
        val rcPercent = Mana.oneDecimal(Mana.rcPercent(rc, now))
        val p = acc.profile
        val pinned = (ProfileMetadataReader.profile(acc)["pinned"] as? JsValue.Str)?.value?.takeIf { it.isNotEmpty() }
        return ProfileHeader(
            username = username,
            displayName = p.displayName ?: username,
            about = p.about,
            location = p.location,
            website = p.website,
            websiteUrl = ProfileFormat.websiteUrl(p.website),
            // the metadata's cover, else the image server's (the account's own cover, or its default one)
            coverUrl = p.coverImage?.takeIf { it.isNotBlank() }?.let { ImageProxy(env.proxyBase).proxify(it, 0, COVER_HEIGHT_PX) }
                ?.takeIf { it.isNotEmpty() } ?: "${env.proxyBase.trimEnd('/')}/u/$username/cover",
            avatarUrl = env.avatars.url(username, "large", env.proxyBase),
            joined = ProfileFormat.joined(acc.created),
            reputation = profile?.reputation ?: acc.reputation,
            // RN reads get_follow_count; the bridge profile's stats stand in when that call failed
            followers = counts?.followers ?: profile?.followers ?: 0,
            following = counts?.following ?: profile?.following ?: 0,
            votingPower = vp,
            resourceCredits = rcPercent,
            votingPowerHours = ProfileFormat.hoursToFull(vp),
            resourceCreditsHours = ProfileFormat.hoursToFull(rcPercent),
            pinned = pinned,
        )
    }

    // ---- actions (RN profileContainer): each goes on to its end and is said also when the profile is left ([finish]) ----

    /** Follow, or unfollow when following (RN _handleFollowUnfollowUser). */
    fun toggleFollow() {
        val s = current
        if (!canAct(s)) return
        if (s.isFollowing) act(RelationChange.UNFOLLOW, L.alert.successUnfollow) else act(RelationChange.FOLLOW, L.alert.successFollow)
    }

    /** Mute (ignore), or unmute (RN _handleMuteUnmuteUser). */
    fun toggleMute() {
        val s = current
        if (!canAct(s)) return
        // RN unmutes with the unfollow operation and its "Unfollow success!" toast, and keeps showing the
        // muted view until a reload; here the state and the toast say what happened
        if (s.isMuted) act(RelationChange.UNMUTE, L.alert.successUnmute) else act(RelationChange.MUTE, L.alert.successMute)
    }

    /** Add to or remove from favourites (Ecency API). */
    fun toggleFavorite() {
        val s = current
        val user = env.session.current.username
        if (!canAct(s) || user == null) return
        val add = !s.isFavorite
        setState { it.copy(busy = true) }
        actionJob = finish(env) {
            try {
                if (add) env.accountApi.addFavorite(user, username) else env.accountApi.deleteFavorite(user, username)
                if (env.session.current.username != user) return@finish setState { it.copy(busy = false) }
                favoriteChanges++
                setState { it.copy(busy = false, isFavorite = add) }
                env.ui.toast(L.alert.success)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val shown = alertOrToast(env, user, AppError.from(e, "profile.toggleFavorite"))
                setState { it.copy(busy = false, alert = shown) }
            }
        }
    }

    /**
     * Report the account, after the UI asked "Are you sure you want report?". "Reported objectionable content"
     * only when the report went through (RN toasts it either way, #3599); a failure shows the error and does not
     * mute. A report that went through mutes the account, as RN, for the account that reported it.
     */
    fun report() {
        val s = current
        val user = env.session.current.username
        if (!canAct(s) || user == null) return
        setState { it.copy(busy = true) }
        actionJob = finish(env) {
            try {
                env.accountApi.reportAccount(user, username)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val shown = alertOrToast(env, user, AppError.from(e, "profile.report"))
                setState { it.copy(busy = false, alert = shown) }
                return@finish
            }
            if (env.session.current.username == user) env.ui.toast(L.report.added)
            // RN auto-mutes the reported account
            if (current.isMuted) setState { it.copy(busy = false) }
            else perform(user, RelationChange.MUTE, L.alert.successMute)
        }
    }

    fun dismissAlert() = setState { it.copy(alert = null) }

    private fun canAct(s: ProfileState): Boolean =
        s.showsActions && !s.busy && env.session.current.username != null && actionJob?.isActive != true

    /** SDK buildFollowOp / buildUnfollowOp / buildIgnoreOp: `what` is the whole state, empty for none. */
    private fun followOp(follower: String, relation: Relationship): JsonArray {
        val what = if (relation.follows) "blog" else if (relation.ignores) "ignore" else null
        val payload = JsValue.Arr(
            listOf(
                JsValue.Str("follow"),
                JsValue.Obj(
                    mapOf(
                        "follower" to JsValue.Str(follower),
                        "following" to JsValue.Str(username),
                        "what" to JsValue.Arr(listOfNotNull(what?.let { JsValue.Str(it) })),
                    ),
                ),
            ),
        )
        val op = CustomJson(emptyList(), listOf(follower), "follow", JsValue.stringify(payload)!!)
        return JsonArray(listOf(OperationJson.encode(op)))
    }

    private fun act(change: RelationChange, success: String) {
        val user = env.session.current.username ?: return
        setState { it.copy(busy = true) }
        actionJob = finish(env) { perform(user, change, success) }
    }

    /** Signs and broadcasts [change] as [user], who asked for it, then shows what it left (busy is cleared either way). */
    private suspend fun perform(user: String, change: RelationChange, success: String) {
        try {
            val relation = env.relations.inTurn(user, username) {
                env.relations.after(change, user, username).also {
                    env.signing.broadcast(user, followOp(user, it), KeyRole.POSTING)
                    env.relations.changed(user, username, it)
                }
            }
            // the account changed while signing: this result belongs to the previous one (no state, no toast)
            if (env.session.current.username != user) return setState { it.copy(busy = false) }
            relationChanges++
            setState { it.copy(busy = false, isFollowing = relation.follows, isMuted = relation.ignores) }
            // the app-wide ignore list follows every mute, unmute and follow made here (RN currentAccount.mutes)
            env.setAuthorMuted(username, current.isMuted)
            env.ui.toast(success)
            refreshCounts()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val error = AppError.from(e, "profile.action")
            // RN profileContainer: out of RC is the app-wide offer (top up or boost), not a dead-end alert
            val offered = error.kind != ErrorKind.CANCELLED && env.session.current.username == user && env.offerRcIfShort(e)
            val shown = if (offered) null else alertOrToast(env, user, error)
            setState { it.copy(busy = false, alert = shown) }
        }
    }

    /** Follower counts after a follow change (the node may take a block to show it). */
    private suspend fun refreshCounts() {
        val counts = quiet { env.api.hive.followCount(username) } ?: return
        setState { s -> s.copy(header = s.header?.copy(followers = counts.followers, following = counts.following)) }
    }

    override fun close() {
        feeds.values.forEach { it.close() }
        feeds.clear()
        wavesModel?.close()
        wavesModel = null
        walletModel?.close()
        walletModel = null
        super.close()
    }

    companion object {
        /**
         * The cover is asked for by height (#3754): the header is 160 dp tall at full width and crops the sides, so
         * 480 px fills it at 3x. A width as well (`mode=fit`) shrank a wide cover to its height share and blurred it.
         */
        internal const val COVER_HEIGHT_PX = 480

        /** A session still being read (no observer known yet). */
        private const val LOADING = "\u0000loading"

        private fun initialState(env: AppEnvironment, username: String, section: String): ProfileState {
            val observer = env.session.current.username
            val own = observer == username
            val (tabs, selected) = ProfileTab.forSection(own, section, ProfileTabs.saved(env.prefs))
            return ProfileState(
                username = username, isOwn = own, loggedIn = observer != null, tabs = tabs, selectedTab = selected,
                observerKnown = !env.session.current.isLoading,
            )
        }

        private suspend fun <T> quiet(block: suspend () -> T): T? = try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ErrorReports.quiet(e, "profile.read")
            null
        }
    }
}

/** The raw profile object of an account's posting metadata (what a profile edit starts from). */
internal object ProfileMetadataReader {
    fun profile(account: Account): JsValue.Obj = com.ecency.core.api.model.ProfileMetadata.parseProfile(account.postingJsonMetadata)
}
