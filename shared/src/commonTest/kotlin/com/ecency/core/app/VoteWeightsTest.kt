package com.ecency.core.app

import com.ecency.core.api.model.Post
import com.ecency.core.api.model.PostKey
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The vote sheet's remembered weights (#3779, RN upvotePopover): one for posts, one for comments, one for waves, each
 * kept by a vote of its own kind only.
 */
class VoteWeightsTest {
    private fun card(post: Post) = Cards.of(post, InterimPostBodyRenderer(TestApp.PROXY), null, null, TestApp.PROXY)

    @Test
    fun aRootPostIsAPostAndAReplyIsAComment() {
        assertFalse(card(Post("alice", "a-post", parentAuthor = "", parentPermlink = "hive-1")).isComment)
        assertTrue(card(Post("bob", "re-a-post", depth = 1, parentAuthor = "alice", parentPermlink = "a-post")).isComment)
    }

    @Test
    fun postsCommentsAndWavesRememberTheirOwnWeight() = runTest {
        val app = TestApp(this) { error("no network") }
        val weights = app.env.voteWeights
        val post = card(Post("alice", "a-post", parentAuthor = ""))
        val comment = card(Post("bob", "re-a-post", depth = 1, parentAuthor = "alice", parentPermlink = "a-post"))
        val wave = card(Post("carol", "a-wave", depth = 1, parentAuthor = "ecency.waves", parentPermlink = "waves-2026"))
        app.env.waves.markWaves(listOf(wave.key))
        assertEquals(VoteKind.POST, weights.kindOf(post))
        assertEquals(VoteKind.COMMENT, weights.kindOf(comment))
        assertEquals(VoteKind.WAVE, weights.kindOf(wave), "a wave is a reply too, and keeps the wave weight")

        // RN starts every kind at 100 %
        listOf(post, comment, wave).forEach { assertEquals(100.0, weights.percentFor(it)) }

        weights.remember(post, 30.0)
        weights.remember(comment, 10.0)
        assertEquals(30.0, weights.percentFor(card(Post("dave", "another-post", parentAuthor = ""))), "the next post opens at the post's weight")
        assertEquals(10.0, weights.percentFor(card(Post("erin", "re-x", depth = 2, parentAuthor = "bob", parentPermlink = "re-a-post"))), "the next comment opens at the comment's")
        assertEquals(100.0, weights.percentFor(wave), "a wave keeps its own")

        weights.remember(wave, 55.0)
        assertEquals(55.0, app.env.waves.voteWeightPercent, "the wave weight is the one Waves always kept")
        assertEquals(30.0, weights.percentFor(post))
        assertEquals(10.0, weights.percentFor(comment))

        // out of range weights are not kept
        weights.remember(post, 0.0)
        weights.remember(post, 250.0)
        assertEquals(30.0, weights.percentFor(post))
    }

    /** Review: RN decides a wave by its parent (commentsView `isWavesHost`), not by where the reader saw it first. */
    @Test
    fun aWaveNeverShownInAWavesListIsStillAWave() = runTest {
        val app = TestApp(this) { error("no network") }
        val weights = app.env.voteWeights
        // a wave met first in a profile's Comments tab: no Waves list has marked it
        val wave = card(Post("carol", "a-wave", depth = 1, parentAuthor = com.ecency.core.api.waves.Waves.CONTAINER_HOSTS.first(), parentPermlink = "waves-2026"))
        assertFalse(app.env.waves.isWave(wave.key))
        assertTrue(wave.isWave)
        assertEquals(VoteKind.WAVE, weights.kindOf(wave))
        assertEquals(VoteKind.WAVE, weights.kindOf(wave.key, isComment = true, isWave = true))
        weights.remember(wave, 20.0)
        assertEquals(20.0, app.env.waves.voteWeightPercent)
        assertEquals(100.0, weights.percent(VoteKind.COMMENT), "the comment weight is untouched")
    }

    @Test
    fun theEarlierSingleWeightSeedsPostsAndCommentsOnce() = runTest {
        val app = TestApp(this) { error("no network") }
        val weights = app.env.voteWeights
        val post = card(Post("alice", "a-post", parentAuthor = ""))
        val comment = card(Post("bob", "re-a-post", depth = 1, parentAuthor = "alice", parentPermlink = "a-post"))
        weights.adoptEarlier(40.0)
        assertEquals(40.0, weights.percentFor(post))
        assertEquals(40.0, weights.percentFor(comment))
        weights.remember(comment, 15.0)
        weights.adoptEarlier(70.0)
        assertEquals(40.0, weights.percentFor(post), "a remembered weight is never overwritten")
        assertEquals(15.0, weights.percentFor(comment))
        weights.adoptEarlier(null)
        assertEquals(40.0, weights.percentFor(post))
    }

    @Test
    fun theWeightsSurviveARelaunchOnTheSamePrefs() = runTest {
        val app = TestApp(this) { error("no network") }
        app.env.voteWeights.remember(card(Post("bob", "re-a-post", depth = 1, parentAuthor = "alice")), 12.0)
        val again = VoteWeights({ app.env.prefs }, app.env.waves)
        assertEquals(12.0, again.percent(VoteKind.COMMENT))
        assertEquals(100.0, again.percent(VoteKind.POST))
    }
}
