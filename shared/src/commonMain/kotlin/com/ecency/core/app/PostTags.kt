package com.ecency.core.app

import com.ecency.core.api.model.Post

/** One pill of the post screen's tags row (RN postElements Tags, basicUIElements tagContainer). */
data class PostTag(
    /** The tag as written: the tag results' query, or the community account. */
    val name: String,
    /** What the pill shows: a community's title, else the tag itself. */
    val label: String,
    val isCommunity: Boolean,
    /** The first pill (RN isPin), drawn in the primary blue. */
    val pinned: Boolean,
) {
    /** RN tagContainer: a community opens its screen, any other tag its results. */
    val screen: AppScreen get() = if (isCommunity) AppScreen.Community(name) else AppScreen.TagResult(name)

    /** What a screen reader says for the pill: its label and whether it is a community or a tag. */
    val accessibilityLabel: String get() = if (isCommunity) ReadingUiCopy.tagCommunity(label) else ReadingUiCopy.tagTopic(label)
}

/** RN postDisplayView's footer tags, shown above the "Posted by" line once the body is in. */
object PostTags {
    /** RN communityValidation isCommunity (unanchored start), which tagContainer tests before looking a title up. */
    private val COMMUNITY = Regex("hive-[1-3]\\d{4,6}$")

    /** The most pills a post gets: more than an editor writes. */
    const val MAX_NAMES = 20

    fun isCommunity(name: String): Boolean = COMMUNITY.containsMatchIn(name)

    /** What `bridge.get_ranked_posts` takes as a tag; anything else it refuses as "invalid tag" (Sentry ECENCY-MOBILE-3YF). */
    private val OPENABLE = Regex("^[a-z0-9_-]+$")

    /**
     * `json_metadata.tags` (read leniently by [com.ecency.core.api.model.PostMetadata]: an array or a string, junk and
     * blank entries dropped, each once), with the category first when it is not already among them. Unlike RN, each
     * is trimmed and lowered (the node keeps tags in lower case), and a tag the node would refuse (`3speak,`, `café`,
     * written by other apps) has no pill: it would open a feed that can only fail. The first [MAX_NAMES] only: the
     * row draws every pill at once and looks up each community's title.
     */
    fun names(post: Post): List<String> {
        val tags = post.metadata.tags.asSequence().mapNotNull(::openable).distinct().take(MAX_NAMES).toList()
        val category = openable(post.category)
        return if (category != null && category !in tags) (listOf(category) + tags).take(MAX_NAMES) else tags
    }

    /** The SDK's normalizeTag: trimmed, one leading "#" dropped, lowered. */
    private fun openable(raw: String): String? = raw.trim().removePrefix("#").lowercase().takeIf { OPENABLE.matches(it) }

    /** The community tags whose title is fetched (RN getCommunity per pill): all but the post's own, when it has its title. */
    fun lookups(post: Post): List<String> = names(post).filter { isCommunity(it) && ownTitle(post, it) == null }

    /**
     * The row's pills. [titles] holds what [lookups] found: a title, or null for no such community. A community
     * tag shows the post's `community_title` when it is the post's community, else its fetched title, else its name
     * (still opening the community, RN's fallback when the lookup fails). As RN, a lookup that found no community, or
     * one titled as its name, makes a plain tag.
     */
    fun of(post: Post, titles: Map<String, String?> = emptyMap()): List<PostTag> = names(post).mapIndexed { i, name ->
        val own = ownTitle(post, name)
        val (label, community) = when {
            !isCommunity(name) -> name to false
            own != null -> own to true
            name in titles -> titles[name]?.takeIf { it.isNotBlank() }.let { t -> if (t == null) name to false else t to (t != name) }
            else -> name to true
        }
        PostTag(name, label, community, pinned = i == 0)
    }

    private fun ownTitle(post: Post, name: String): String? =
        post.communityTitle?.takeIf { name == post.community && it.isNotBlank() }
}
