package com.ecency.core.app

import com.ecency.core.api.model.Post
import com.ecency.core.api.waves.WaveEntry
import com.ecency.core.render.blocks.Block
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * #3787: a wave with several images in a row shows them as one image set (the apps draw it as a carousel); RN grouped
 * them for waves (`wave-image-grid`), and `BuildOptions.waves` was ported but never switched on. A post's body keeps
 * its images apart.
 */
class WaveImagesTest {
    private val body = "Look at these\n\n![a](https://i.example/a.jpg)\n\n![b](https://i.example/b.jpg)\n\n![c](https://i.example/c.jpg)"

    private fun entry(post: Post) = WaveEntry(post, host = "ecency.waves", cursor = null, rawCreated = post.created, netVotes = 0, tipCount = 0, hasActiveVotes = false, hasReputation = false)

    @Test
    fun aWavesImagesInARowAreOneSet() = runTest {
        val app = TestApp(this, bodyRenderer = RenderHelperPostBodyRenderer(TestApp.PROXY)) { com.ecency.core.api.rpc.HttpResult(500, "no fixture") }
        val post = Post(author = "alice", permlink = "w1", body = body, parentAuthor = "ecency.waves", created = "2026-12-04T10:00:00", updated = "2026-12-04T10:00:00")
        val item = WaveItems.build(app.env, entry(post), null, promoted = false, local = false, nsfwWarn = false)
        val grids = item.blocks.filterIsInstance<Block.ImageGrid>()
        assertEquals(1, grids.size, item.blocks.toString())
        assertEquals(3, grids.single().images.size)

        // the same body as a post keeps its images apart (the post screen draws them full width)
        val asPost = app.env.renderBody(post.copy(permlink = "p1", parentAuthor = null))
        assertTrue(asPost.none { it is Block.ImageGrid }, asPost.toString())
    }
}
