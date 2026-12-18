package com.ecency.core.app

import com.ecency.core.api.ecency.AccountRecap
import com.ecency.core.api.ecency.CommunityRecap
import com.ecency.core.api.ecency.RecapPersona
import com.ecency.core.api.ecency.RecapRewards
import com.ecency.core.api.ecency.RecapUnavailableReason
import com.ecency.core.l10n.L
import com.ecency.core.l10n.LocaleFormat
import kotlin.math.roundToLong

/**
 * The year recap's text and figures, ready to draw, as web's `features/recap` writes them (recap-screens.tsx,
 * voice.tsx, format.ts, publish-recap.ts): both apps draw the same [RecapPage]s. Copy is read when a page is built.
 */

/** One labelled figure; never built for a zero (web RecapFigure: no zero-value tiles). */
data class RecapFigure(val label: String, val value: String, val accent: Boolean)

/** A post a recap points to. */
data class RecapPostRow(val author: String, val permlink: String, val title: String, val image: String?, val detail: String, val community: String?) {
    /** The post's identity for a list row (iOS `ForEach`), never its position or the data class's hash. */
    val key: String get() = "$author/$permlink"
}

/** A person or a community row with its line of figures. */
data class RecapRow(val name: String, val detail: String)

/** A ranking badge on the persona page ("Top 4%" / "posters on Hive"). */
data class RecapBadge(val value: String, val label: String)

/** The pages of an account's recap, one per [RecapChapter]. */
sealed class RecapPage {
    abstract val chapter: RecapChapter

    data class Intro(val eyebrow: String, val title: String, val text: String, val chips: List<String>) : RecapPage() {
        override val chapter get() = RecapChapter.INTRO
    }

    data class Writing(
        val eyebrow: String,
        /** The words, as the hero figure; null when none were written. */
        val hero: String?,
        /** Null with no [hero]: the line belongs to the figure. */
        val heroLine: String?,
        /** "About a 972-page book.", from two pages on. */
        val bookLine: String?,
        val figures: List<RecapFigure>,
        val topPostLabel: String,
        val topPost: RecapPostRow?,
        val busiest: String?,
    ) : RecapPage() {
        override val chapter get() = RecapChapter.WRITING
    }

    data class People(
        val eyebrow: String,
        val line: String,
        val people: List<RecapRow>,
        val placesLabel: String,
        val places: List<RecapRow>,
    ) : RecapPage() {
        override val chapter get() = RecapChapter.PEOPLE
    }

    /** Owner only: never built without the owner's own rewards. */
    data class Rewards(val eyebrow: String, val hero: String?, val heroLine: String?, val figures: List<RecapFigure>, val note: String) : RecapPage() {
        override val chapter get() = RecapChapter.REWARDS
    }

    data class Persona(val eyebrow: String, val name: String, val text: String, val badges: List<RecapBadge>) : RecapPage() {
        override val chapter get() = RecapChapter.PERSONA
    }

    /** The short version for a quiet year. */
    data class Year(
        val eyebrow: String,
        val title: String,
        val figures: List<RecapFigure>,
        val highlightLabel: String,
        val topPost: RecapPostRow?,
        /** Owner only: "Your 2027 recap starts with your next post." */
        val next: String?,
    ) : RecapPage() {
        override val chapter get() = RecapChapter.YEAR
    }

    data class Share(
        val eyebrow: String,
        /** The card images are drawn from the public recap; a hidden one has none to show. */
        val cardUrl: String?,
        val storyUrl: String?,
        val cardHint: String?,
        val link: String,
        val canPublish: Boolean,
        /** Owner only: the "Show on my profile" switch. */
        val showsVisibility: Boolean,
    ) : RecapPage() {
        override val chapter get() = RecapChapter.SHARE
    }
}

/** Text in the recap's voice: the owner reads "your year", a visitor the account's year in the third person (web voice.tsx). */
class RecapVoice(val owner: Boolean) {
    private val r get() = L.native.recap

    fun eyebrow(year: Int) = r.eyebrow(year.toString())
    fun introTitle(year: Int, name: String) = if (owner) r.introTitle(year.toString()) else r.introTitleVisitor(name, year.toString())
    val introText: String get() = if (owner) r.introText else r.introTextVisitor
    val writingTitle: String get() = if (owner) r.writingTitle else r.writingTitleVisitor
    val topPost: String get() = if (owner) r.topPost else r.topPostVisitor
    /** Without a weekday, the month alone (the sentence with an empty weekday read "landed on s."). */
    fun busiest(month: String, weekday: String?) = when {
        weekday == null -> r.communityBusiest(month)
        owner -> r.busiest(month, weekday)
        else -> r.busiestVisitor(month, weekday)
    }
    val peopleTitle: String get() = if (owner) r.peopleTitle else r.peopleTitleVisitor
    val whereYouLived: String get() = if (owner) r.whereYouLived else r.whereYouLivedVisitor
    fun personaEyebrow(year: Int) = if (owner) r.personaEyebrow(year.toString()) else r.personaEyebrowVisitor(year.toString())
    val lightTitle: String get() = if (owner) r.lightTitle else r.lightTitleVisitor
    val lightHighlight: String get() = if (owner) r.lightHighlight else r.lightHighlightVisitor
    fun shareTitle(year: Int) = if (owner) r.shareTitle(year.toString()) else r.shareTitleVisitor

    fun chapter(chapter: RecapChapter): String = when (chapter) {
        RecapChapter.INTRO -> if (owner) r.chapterIntro else r.chapterIntroVisitor
        RecapChapter.YEAR -> if (owner) r.chapterYear else r.chapterYearVisitor
        RecapChapter.WRITING -> if (owner) r.chapterWriting else r.chapterWritingVisitor
        RecapChapter.PEOPLE -> if (owner) r.chapterPeople else r.chapterPeopleVisitor
        RecapChapter.REWARDS -> r.chapterRewards
        RecapChapter.PERSONA -> if (owner) r.chapterPersona else r.chapterPersonaVisitor
        RecapChapter.SHARE -> r.chapterShare
    }

    fun personaName(p: RecapPersona): String = RecapText.personaName(p)

    fun personaText(p: RecapPersona): String = when (p) {
        RecapPersona.BUILDER -> if (owner) r.personaBuilderText else r.personaBuilderTextVisitor
        RecapPersona.LENS -> if (owner) r.personaLensText else r.personaLensTextVisitor
        RecapPersona.CHRONICLER -> if (owner) r.personaChroniclerText else r.personaChroniclerTextVisitor
        RecapPersona.CONVERSATIONALIST -> if (owner) r.personaConversationalistText else r.personaConversationalistTextVisitor
        RecapPersona.WAVE_RIDER -> if (owner) r.personaWaveRiderText else r.personaWaveRiderTextVisitor
        RecapPersona.PATRON -> if (owner) r.personaPatronText else r.personaPatronTextVisitor
        RecapPersona.NEWCOMER -> if (owner) r.personaNewcomerText else r.personaNewcomerTextVisitor
        RecapPersona.REGULAR -> if (owner) r.personaRegularText else r.personaRegularTextVisitor
    }
}

/** Recap text that does not depend on who reads it. */
object RecapText {
    private val r get() = L.native.recap

    val PLAY_STORY: String get() = r.playStory
    val HOW_WE_COUNTED: String get() = r.howWeCounted
    val YEAR_SO_FAR: String get() = r.yearSoFar
    val STORY_NEXT: String get() = r.storyNext
    val STORY_PREV: String get() = r.storyPrev
    val CLOSE_STORY: String get() = r.closeStory
    val PUBLISH_POST: String get() = r.publishPost
    val PUBLISH_HINT: String get() = r.publishHint
    val SHARE_LINK: String get() = r.shareLink
    val SHARE_CARD: String get() = r.shareCard
    val SHARE_STORY: String get() = r.shareStory
    val SHARE_FAILED: String get() = r.shareFailed
    val SHOW_ON_PROFILE: String get() = r.showOnProfile
    val SHOW_ON_PROFILE_HINT: String get() = r.showOnProfileHint
    val HIDE_FAILED: String get() = r.hideFailed
    val LOADING: String get() = r.loading
    val ERROR_TITLE: String get() = r.errorTitle
    val ERROR_TEXT: String get() = r.errorText
    val RETRY: String get() = r.retry
    val YEARS: String get() = r.years
    val TAB: String get() = r.profileTab
    val BANNER_TEXT: String get() = r.bannerText
    val BANNER_OPEN: String get() = r.bannerOpen
    val BANNER_DISMISS: String get() = r.bannerDismiss
    val FIND_COMMUNITIES: String get() = r.findCommunities
    val EXPLORE_POSTS: String get() = r.explorePosts

    fun bannerTitle(year: Int) = r.bannerTitle(year.toString())
    fun storyLabel(name: String, year: Int) = r.storyLabel(name, year.toString())
    fun cardAlt(name: String, year: Int) = r.cardAlt(name, year.toString())
    fun position(index: Int, count: Int) = "${LocaleFormat.integer(index + 1L)} / ${LocaleFormat.integer(count.toLong())}"

    /** What each figure means (web how-we-counted.tsx). */
    fun counted(community: Boolean): List<String> = if (community) {
        listOf(r.countedItems, r.countedCommunity, r.countedTiming)
    } else {
        listOf(r.countedActiveDay, r.countedItems, r.countedWords, r.countedPeople, r.countedBots, r.countedRewards, r.countedPersona, r.countedTiming)
    }

    fun personaName(p: RecapPersona): String = when (p) {
        RecapPersona.BUILDER -> r.personaBuilder
        RecapPersona.LENS -> r.personaLens
        RecapPersona.CHRONICLER -> r.personaChronicler
        RecapPersona.CONVERSATIONALIST -> r.personaConversationalist
        RecapPersona.WAVE_RIDER -> r.personaWaveRider
        RecapPersona.PATRON -> r.personaPatron
        RecapPersona.NEWCOMER -> r.personaNewcomer
        RecapPersona.REGULAR -> r.personaRegular
    }

    /** Why there is no recap (web recap-unavailable.tsx); a community reads anything but "too few posts" as none. */
    fun unavailable(reason: RecapUnavailableReason, name: String, year: Int, posts: Long?, community: Boolean): Pair<String, String> {
        val y = year.toString()
        if (community && reason != RecapUnavailableReason.TOO_FEW_POSTS) return r.communityNoneTitle(y) to r.communityNoneText
        return when (reason) {
            RecapUnavailableReason.HIDDEN -> r.hiddenTitle(name, y) to r.hiddenText
            RecapUnavailableReason.NOT_ELIGIBLE -> r.notEligibleTitle(y) to r.notEligibleText((year + 1).toString())
            RecapUnavailableReason.TOO_FEW_POSTS -> r.tooFewPostsTitle(y) to r.tooFewPostsText(LocaleFormat.integer(posts ?: 0))
            RecapUnavailableReason.NOT_FOUND -> r.notFoundTitle to r.notFoundText
        }
    }

    fun month(month: Int): String = LocaleFormat.monthName(month)

    /** 0 (Monday) to 6 (Sunday), the recap's weekday. */
    fun weekday(weekday: Int): String = LocaleFormat.weekdayName((weekday + 1) % 7)

    fun count(value: Long): String = LocaleFormat.integer(value)

    /** A count for an ICU plural (its `#`), which takes an Int: a count past that range stays positive (a plural's "other"). */
    fun plural(value: Long): Int = value.coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
}

/** Builds the pages (web recap-screens.tsx). */
object RecapPages {
    /** A printed book page holds about 250 words. */
    const val WORDS_PER_PAGE = 250

    fun bookPages(words: Long): Long = (words.toDouble() / WORDS_PER_PAGE).roundToLong()

    fun build(chapter: RecapChapter, recap: AccountRecap, rewards: RecapRewards?, owner: Boolean, hidden: Boolean): RecapPage? {
        val v = RecapVoice(owner)
        val r = L.native.recap
        val n = RecapText::count
        val p = RecapText::plural
        return when (chapter) {
            RecapChapter.INTRO -> RecapPage.Intro(
                v.eyebrow(recap.year), v.introTitle(recap.year, recap.account), v.introText,
                listOfNotNull(
                    recap.memberSince?.take(4)?.toIntOrNull()?.let { r.memberSince(it.toString()) },
                    recap.activeDays.takeIf { it > 0 }?.let { r.activeDays(RecapText.plural(it)) },
                ),
            )
            RecapChapter.WRITING -> {
                val pages = bookPages(recap.words)
                RecapPage.Writing(
                    eyebrow = v.writingTitle,
                    hero = recap.words.takeIf { it > 0 }?.let(n),
                    heroLine = r.wordsLine.takeIf { recap.words > 0 },
                    bookLine = if (recap.words > 0 && pages >= 2) r.bookLine(n(pages)) else null,
                    figures = figures(
                        r.posts to recap.posts, r.comments to recap.comments, r.waves to recap.waves,
                    ) + listOfNotNull(
                        recap.longestStreak.takeIf { it > 1 }?.let { RecapFigure(r.longestStreak, r.days(RecapText.plural(it)), accent = true) },
                    ),
                    topPostLabel = v.topPost,
                    topPost = recap.topPosts.firstOrNull()?.let {
                        RecapPostRow(recap.account, it.permlink, it.title, it.image, r.votesComments(p(it.votes), p(it.comments)), it.community)
                    },
                    busiest = recap.busiestMonth?.let { v.busiest(RecapText.month(it), recap.busiestWeekday?.let(RecapText::weekday)) },
                )
            }
            RecapChapter.PEOPLE -> RecapPage.People(
                eyebrow = v.peopleTitle,
                line = if (recap.newFollowers > 0) r.peopleLine(p(recap.newFollowers)) else r.peopleLineNoFollowers,
                people = recap.supporters.map { RecapRow(it.account, r.votesReplies(p(it.votes), p(it.replies))) },
                placesLabel = v.whereYouLived,
                places = recap.communities.map { c ->
                    val detail = when {
                        c.authorRank != null && c.authorRank > 0 -> r.authorRank(n(c.authorRank), n(c.authors))
                        c.commenterTopPercent != null && c.commenterTopPercent > 0 -> r.topCommenter(n(c.commenterTopPercent))
                        else -> r.postsComments(p(c.posts), p(c.comments))
                    }
                    RecapRow(c.community, detail)
                },
            )
            RecapChapter.REWARDS -> {
                // owner only: a visitor's recap has no place that could show money
                val money = rewards?.takeIf { owner } ?: return null
                // amounts as shown, rounded: none reads 0 (web writes "0 HIVE" and "0 HP")
                val hp = money.authorHp.roundToLong()
                val hbd = money.authorHbd.roundToLong()
                val hive = money.authorHive.roundToLong()
                RecapPage.Rewards(
                    eyebrow = r.rewardsTitle,
                    hero = if (hp > 0) "${n(hp)} HP" else null,
                    // the line belongs to the figure: without it, none (web shows both or neither)
                    heroLine = if (hp <= 0) null else when {
                        hbd > 0 && hive > 0 -> r.authorRewardsPlus(n(hbd), n(hive))
                        hbd > 0 -> r.authorRewardsPlusHbd(n(hbd))
                        hive > 0 -> r.authorRewardsPlusHive(n(hive))
                        else -> r.authorRewards
                    },
                    figures = listOfNotNull(
                        money.curationHp.roundToLong().takeIf { it > 0 }?.let { RecapFigure(r.curationRewards, "${n(it)} HP", accent = false) },
                        recap.votesCast.takeIf { it > 0 }?.let { RecapFigure(r.votesCast, n(it), accent = false) },
                        money.pointsActivity.roundToLong().takeIf { it > 0 }?.let { RecapFigure(r.pointsActivity, n(it), accent = true) },
                        money.pointsDelegation.roundToLong().takeIf { it > 0 }?.let { RecapFigure(r.pointsDelegation, n(it), accent = false) },
                        recap.questsDone.takeIf { it > 0 }?.let { RecapFigure(r.questsDone, n(it), accent = false) },
                    ),
                    note = r.rewardsPrivateNote,
                )
            }
            RecapChapter.PERSONA -> {
                val badges = mutableListOf<RecapBadge>()
                val top = recap.topPercent
                listOf(top.posts to r.topPercentPosts, top.comments to r.topPercentComments, top.waves to r.topPercentWaves, top.words to r.topPercentWords)
                    .forEach { (percent, label) -> if (percent != null && percent > 0 && percent <= 25) badges += RecapBadge(r.topPercent(n(percent)), label) }
                val previous = recap.previousYearPosts
                if (previous != null && previous > 0 && recap.posts > previous) {
                    val growth = (recap.posts.toDouble() / previous * 10).roundToLong() / 10.0
                    if (growth >= 1.2) badges += RecapBadge("${LocaleFormat.decimal(growth, 1, 0)}x", r.growth((recap.year - 1).toString()))
                }
                RecapPage.Persona(v.personaEyebrow(recap.year), v.personaName(recap.persona), v.personaText(recap.persona), badges.take(3))
            }
            RecapChapter.YEAR -> RecapPage.Year(
                eyebrow = v.eyebrow(recap.year),
                title = v.lightTitle,
                figures = figures(
                    r.posts to recap.posts, r.comments to recap.comments, r.waves to recap.waves,
                    r.votesCast to recap.votesCast, r.newFollowers to recap.newFollowers,
                ),
                highlightLabel = v.lightHighlight,
                topPost = recap.topPosts.firstOrNull()?.let {
                    RecapPostRow(recap.account, it.permlink, it.title, it.image, r.votesComments(p(it.votes), p(it.comments)), it.community)
                },
                next = if (owner) r.lightNext((recap.year + 1).toString()) else null,
            )
            RecapChapter.SHARE -> RecapPage.Share(
                eyebrow = v.shareTitle(recap.year),
                cardUrl = if (hidden) null else RecapLinks.card(recap.account, recap.year, story = false),
                storyUrl = if (hidden) null else RecapLinks.card(recap.account, recap.year, story = true),
                cardHint = if (hidden) null else r.cardHint,
                link = RecapLinks.recap(recap.account, recap.year),
                // the post's picture is the public card, which a hidden recap has not (web shows Publish anyway)
                canPublish = owner && !hidden,
                showsVisibility = owner,
            )
        }
    }

    private fun figures(vararg pairs: Pair<String, Long>): List<RecapFigure> =
        pairs.filter { it.second > 0 }.map { RecapFigure(it.first, RecapText.count(it.second), accent = false) }
}

/** Where a recap lives and where its share cards are drawn (web urls.ts). */
object RecapLinks {
    const val BASE = "https://ecency.com"

    fun recap(account: String, year: Int): String = "$BASE/@$account/recap/$year"

    /** Card images are drawn from the public recap only, so they never show rewards. The extension makes Hive apps take it as a thumbnail. */
    fun card(account: String, year: Int, story: Boolean): String = "$BASE/recap-card/$account/$year/${if (story) "story" else "feed"}.png"
}

/** A post the owner can publish about their year: staged for the editor, never broadcast from here. */
data class RecapDraft(val title: String, val body: String, val tags: List<String>)

/** Web publish-recap.ts: public figures only (no rewards, no Points), absolute links, the feed card on top. */
object RecapPublish {
    /** Brackets would end the markdown link text early. */
    private fun escapeLinkText(text: String) = text.replace(Regex("""[\[\]\\]""")) { "\\" + it.value }

    fun draft(recap: AccountRecap): RecapDraft {
        val r = L.native.recap
        val n = RecapText::count
        val p = RecapText::plural
        val year = recap.year
        val lines = buildList {
            fun add(value: Long, text: () -> String) { if (value > 0) add("- ${text()}") }
            // counts in the singular for one, and no book under two pages, as the story's book line (web writes "1
            // posts" and "a 0-page book")
            val pages = RecapPages.bookPages(recap.words)
            add(recap.words) { if (pages >= 2) r.postWords(p(recap.words), n(pages)) else r.postWordsOnly(p(recap.words)) }
            add(recap.posts) { r.postPosts(p(recap.posts)) }
            add(recap.comments) { r.postComments(p(recap.comments)) }
            add(recap.waves) { r.postWaves(p(recap.waves)) }
            add(recap.activeDays) { r.postActiveDays(p(recap.activeDays)) }
            add(if (recap.longestStreak > 1) recap.longestStreak else 0) { r.postStreak(n(recap.longestStreak)) }
            add(recap.newFollowers) { r.postFollowers(p(recap.newFollowers)) }
        }
        val top = recap.topPosts.firstOrNull()
        val body = buildList {
            // the share card on top: the post's picture and its thumbnail on every Hive frontend
            add("![${RecapText.cardAlt(recap.account, year)}](${RecapLinks.card(recap.account, year, story = false)})")
            add("")
            add(r.postIntro(year.toString()))
            add("")
            add(lines.joinToString("\n"))
            add("")
            add("**${r.postPersona}: ${RecapText.personaName(recap.persona)}**")
            add(RecapVoice(owner = true).personaText(recap.persona))
            recap.busiestMonth?.let { add(""); add(r.postBusiest(RecapText.month(it))) }
            top?.let { add(""); add("${r.postTop}: [${escapeLinkText(it.title)}](${RecapLinks.BASE}/@${recap.account}/${it.permlink})") }
            if (recap.supporters.isNotEmpty()) { add(""); add("${r.postThanks} ${recap.supporters.joinToString(", ") { "@${it.account}" }}") }
            add("")
            add("${r.postSeeYours} ${RecapLinks.recap(recap.account, year)}")
        }.joinToString("\n")
        return RecapDraft(r.postTitle(year.toString()), body, listOf("recap", "recap$year", "hive", "ecency"))
    }
}

/** A community's year, ready to draw (web community-recap.tsx). */
data class CommunityRecapView(
    val title: String,
    val figures: List<RecapFigure>,
    val busiest: String?,
    val topPostsLabel: String,
    val topPosts: List<RecapPostRow>,
    val topAuthorsLabel: String,
    val topAuthors: List<RecapRow>,
    val mostRepliesLabel: String,
    val mostReplies: List<RecapRow>,
) {
    companion object {
        fun of(recap: CommunityRecap): CommunityRecapView {
            val r = L.native.recap
            val n = RecapText::count
        val p = RecapText::plural
            return CommunityRecapView(
                title = r.communityTitle(recap.year.toString()),
                figures = listOf(
                    r.communityPosts to recap.posts, r.communityComments to recap.comments, r.communityAuthors to recap.activeAuthors,
                    r.communityFirstTime to recap.firstTimeAuthors, r.communityCommenters to recap.commenters,
                ).filter { it.second > 0 }.map { RecapFigure(it.first, n(it.second), accent = false) },
                busiest = recap.busiestMonth?.let { r.communityBusiest(RecapText.month(it)) },
                topPostsLabel = r.communityTopPosts,
                topPosts = recap.topPosts.map {
                    RecapPostRow(it.author, it.permlink, it.title, it.image, "@${it.author} · ${r.votesComments(p(it.votes), p(it.comments))}", recap.community)
                },
                topAuthorsLabel = r.communityTopAuthors,
                topAuthors = recap.topAuthors.map { RecapRow(it.account, r.authorPosts(RecapText.plural(it.posts))) },
                mostRepliesLabel = r.communityMostReplies,
                mostReplies = recap.mostReplies.map { RecapRow(it.account, r.authorComments(RecapText.plural(it.comments))) },
            )
        }
    }
}
