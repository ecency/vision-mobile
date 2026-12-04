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

        // the same post opened on its own screen keeps its images apart: the two renders are cached apart
        val asPost = app.env.renderBody(post)
        assertTrue(asPost.none { it is Block.ImageGrid }, asPost.toString())
        assertEquals(1, app.env.renderBody(post, wave = true).filterIsInstance<Block.ImageGrid>().size)
    }

    /** Review (#3787): a paragraph's anchor in a wave's image set still has its destination, before the set. */
    @Test
    fun anImageSetKeepsItsParagraphsAnchors() {
        val html = """<p id="photo"><img src="https://i.example/a.jpg"></p><p><img src="https://i.example/b.jpg"></p>"""
        val blocks = com.ecency.core.render.blocks.BlockBuilder.build(html, com.ecency.core.render.blocks.BuildOptions(waves = true, proxyBase = TestApp.PROXY))
        assertEquals(listOf(Block.Anchor::class, Block.ImageGrid::class), blocks.map { it::class }, blocks.toString())
        assertTrue("photo" in (blocks.first() as Block.Anchor).ids, blocks.toString())
    }

    /** Review (#3787): a run whose images the proxy partly refuses keeps the rest as images, never a set of one. */
    @Test
    fun aRunWithFewerThanTwoUsableImagesIsNoSet() {
        val tooLong = "https://i.example/" + "x".repeat(2100) + ".jpg"
        val html = """<p><img src="https://i.example/a.jpg"></p><p><img src="$tooLong"></p>"""
        val blocks = com.ecency.core.render.blocks.BlockBuilder.build(html, com.ecency.core.render.blocks.BuildOptions(waves = true, proxyBase = TestApp.PROXY))
        assertTrue(blocks.none { it is Block.ImageGrid }, blocks.toString())
        assertEquals(1, blocks.filterIsInstance<Block.Image>().size, blocks.toString())
    }
}
