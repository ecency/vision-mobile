package com.ecency.core.render.blocks

import com.ecency.core.app.LinkRouter
import com.ecency.core.app.Route
import com.ecency.core.render.RenderHelper
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** #2403: in-post anchors through the whole pipeline (render-helper port, then blocks). Synthetic bodies only. */
class BlockAnchorsTest {
    private val body = """
        <a id="top"></a>
        <center><sup><a href="#english" target="_self">English</a> ° <a href="#deutsch" target="_self">Deutsch</a></sup></center>

        <a data-id="english"></a>
        ## First section
        Some text with [a jump](#deutsch) and [a slug jump](#third-part-2).

        <div class="text-justify">
        Intro of the second part.
        <a id="deutsch"></a>

        ## Zweiter Teil
        Mehr Text <span id="inline_spot">hier</span>.
        </div>

        > quoted <a id="in-quote"></a> text

        ## Third part 2
        [this post](https://ecency.com/hive-100000/@spike-alice/anchor-post#deutsch)
        [another post](https://ecency.com/@spike-bob/other-post#sec)
        [a comment](https://ecency.com/hive-100000/@spike-alice/anchor-post#@spike-bob/re-anchor-post)
        <a name="old-style">named</a> <a id="9bad"></a> [top](#) [encoded](#Zweiter%20Teil)
    """.trimIndent()

    private val blocks = BlockBuilder.build(RenderHelper().renderPostBody(body, forApp = true))
    private val here = LinkTarget.Post("spike-alice", "anchor-post")

    private fun links(): List<LinkTarget> {
        val out = ArrayList<LinkTarget>()
        fun inl(list: List<Inline>) {
            for (i in list) if (i is Inline.Link) out += i.target
        }
        fun walk(b: Block) {
            when (b) {
                is Block.Paragraph -> inl(b.inlines)
                is Block.Heading -> inl(b.inlines)
                is Block.Container -> b.blocks.forEach(::walk)
                is Block.Quote -> b.blocks.forEach(::walk)
                else -> {}
            }
        }
        blocks.forEach(::walk)
        return out
    }

    private fun headingAfter(index: Int): String? =
        blocks.drop(index).firstOrNull { it is Block.Heading }?.let { BlockText.ofInlines((it as Block.Heading).inlines) }

    @Test
    fun idsAndDataIdsMarkTheBlockTheyStart() {
        val index = BlockAnchors.index(blocks)
        assertEquals(setOf("top", "english", "deutsch", "inline_spot", "in-quote"), index.keys)
        assertEquals(0, index["top"])
        // an anchor sits right before the block that holds it, and draws nothing
        assertIs<Block.Anchor>(blocks[index.getValue("english")])
        assertEquals("First section", headingAfter(index.getValue("english")))
        assertEquals("Zweiter Teil", headingAfter(index.getValue("deutsch")))
        // inside a quote: the quote is the target
        assertIs<Block.Quote>(blocks[index.getValue("in-quote")])
        // render-helper's sanitizer drops `name` and ids that are not names, so neither is a target
        assertNull(index["old-style"])
        assertNull(index["9bad"])
        // nothing of an anchor is text
        assertTrue("old-style" !in BlockText.of(blocks))
    }

    @Test
    fun fragmentLinksAreJumpsAndOtherPostsStayPosts() {
        val targets = links()
        assertTrue(LinkTarget.Anchor("english") in targets)
        assertTrue(LinkTarget.Anchor("deutsch") in targets)
        assertTrue(LinkTarget.Anchor("") in targets, "# alone")
        assertTrue(LinkTarget.Anchor("Zweiter Teil") in targets, "percent-decoded")
        assertTrue(LinkTarget.Anchor("deutsch", here) in targets)
        assertTrue(LinkTarget.Anchor("sec", LinkTarget.Post("spike-bob", "other-post")) in targets)
        // `#@author/permlink` is the comment form, never an anchor: the link opens the comment
        assertTrue(LinkTarget.Post("spike-bob", "re-anchor-post") in targets)
        assertTrue(here !in targets)
    }

    /** The address alone is a card: of the comment it names, or of the post when it names none. */
    @Test
    fun aBareLinkToACommentIsTheCommentsCard() {
        fun card(url: String) = BlockBuilder.build(RenderHelper().renderPostBody(url, forApp = true)).filterIsInstance<Block.PostPreview>().single().let { it.author to it.permlink }
        for (site in listOf("ecency.com", "hive.blog", "peakd.com")) {
            assertEquals("spike-bob" to "re-anchor-post", card("https://$site/hive-100000/@spike-alice/anchor-post#@spike-bob/re-anchor-post"), site)
        }
        assertEquals("spike-alice" to "anchor-post", card("https://ecency.com/hive-100000/@spike-alice/anchor-post#@x"))
        assertEquals("spike-alice" to "anchor-post", card("https://ecency.com/hive-100000/@spike-alice/anchor-post#comments"))
        // an author and a permlink and nothing after them; a slash at the end is none
        assertEquals("spike-bob" to "re-anchor-post", card("https://ecency.com/hive-100000/@spike-alice/anchor-post#@spike-bob/re-anchor-post/"))
        assertEquals("spike-alice" to "anchor-post", card("https://ecency.com/hive-100000/@spike-alice/anchor-post#@spike-bob/re-anchor-post/section"))
    }

    @Test
    fun jumpsResolveIdsSlugsAndTheTopOnThisPostOnly() {
        val deutsch = BlockAnchors.index(blocks).getValue("deutsch")
        assertEquals(deutsch, BlockAnchors.jump(blocks, LinkTarget.Anchor("deutsch"), here))
        assertEquals(deutsch, BlockAnchors.jump(blocks, LinkTarget.Anchor("deutsch", here), here))
        assertEquals(deutsch, BlockAnchors.jump(blocks, LinkTarget.Anchor("deutsch", LinkTarget.Post("Spike-Alice", "anchor-post")), here))
        assertNull(BlockAnchors.jump(blocks, LinkTarget.Anchor("sec", LinkTarget.Post("spike-bob", "other-post")), here), "another post opens")
        // a heading without an id by its slug, as links written for GitHub style sites expect
        val slug = BlockAnchors.resolve(blocks, "third-part-2")!!
        assertEquals("Third part 2", BlockText.ofInlines((blocks[slug] as Block.Heading).inlines))
        assertEquals(BlockAnchors.resolve(blocks, "zweiter-teil"), BlockAnchors.resolve(blocks, "Zweiter Teil"))
        // `#` and `#top` are the top; an unknown id is nowhere
        assertEquals(0, BlockAnchors.resolve(blocks, ""))
        assertEquals(0, BlockAnchors.resolve(listOf(Block.Rule, Block.Rule), "TOP"))
        assertNull(BlockAnchors.resolve(blocks, "nowhere"))
        assertEquals("hello-world", BlockAnchors.slug(" Hello, World! "))
    }

    @Test
    fun anAnchorRoutesToNoScreenUnlessItNamesAnotherPost() {
        assertEquals(Route.InPage("deutsch"), LinkRouter.route(LinkTarget.Anchor("deutsch")))
        assertEquals(Route.Post("spike-bob", "other-post"), LinkRouter.route(LinkTarget.Anchor("sec", LinkTarget.Post("spike-bob", "other-post"))))
        assertNull(com.ecency.core.app.NavEntry.from(Route.InPage("x")))
    }

    @Test
    fun anchorsSurviveContainersAndTheEndOfTheBody() {
        val built = BlockBuilder.build("<div class=\"text-center\"><p>a</p><img src=\"https://images.ecency.com/p/x.png\"><a id=\"end\"></a></div>")
        val index = BlockAnchors.index(built)
        assertTrue("end" in index)
        assertTrue(index.getValue("end") in built.indices)
        // a heading with an id of its own
        val heading = BlockBuilder.build("<p>before</p><h2 id=\"sec-1\">Section</h2>")
        assertIs<Block.Anchor>(heading[BlockAnchors.index(heading).getValue("sec-1")])
        assertIs<Block.Heading>(heading[BlockAnchors.index(heading).getValue("sec-1") + 1])
    }

    private fun firstLink(blocks: List<Block>): LinkTarget? {
        for (b in blocks) if (b is Block.Paragraph) b.inlines.firstNotNullOfOrNull { (it as? Inline.Link)?.target }?.let { return it }
        return null
    }

    /** Review of #3714: a fragment the sanitizer did not namespace is kept as written, so it finds a `data-id` of that name. */
    @Test
    fun aDataIdThatLooksNamespacedIsFoundByItsOwnName() {
        val built = BlockBuilder.build(RenderHelper().renderPostBody("<a data-id=\"user-content-section\"></a>\n\n## Elsewhere\n\nback to [the section](#user-content-section)", forApp = true))
        val target = assertIs<LinkTarget.Anchor>(firstLink(built))
        val at = BlockAnchors.jump(built, target, here)
        assertEquals(BlockAnchors.index(built)["user-content-section"], at)
        assertIs<Block.Anchor>(built[at!!])
    }

    /** Review of #3714: the anchor length limit applies to the author's id, not to its namespaced form (13 longer). */
    @Test
    fun aLongAuthorIdIsStillAJumpTarget() {
        val id = "a".repeat(BlockBuilder.MAX_ANCHOR_ID - 12)
        val built = BlockBuilder.build(RenderHelper().renderPostBody("<h2 id=\"$id\">Far</h2>\n\nback to [far](#$id)", forApp = true))
        assertEquals(LinkTarget.Anchor(id), firstLink(built))
        assertEquals(BlockAnchors.index(built)[id], BlockAnchors.jump(built, LinkTarget.Anchor(id), here))
    }

    /** Review of #3714: an id the sanitizer drops (not on a, span, div, p or a heading) still namespaced its link; the link jumps. */
    @Test
    fun aLinkToAnIdTheSanitizerDroppedStillJumps() {
        val center = BlockBuilder.build(RenderHelper().renderPostBody("<center id=\"top\">Title</center>\n\ntext\n\n[back](#top)", forApp = true))
        assertEquals(LinkTarget.Anchor("top"), firstLink(center))
        val bold = BlockBuilder.build(RenderHelper().renderPostBody("<b id=\"intro\">x</b>\n\n## Intro\n\n[go](#intro)", forApp = true))
        val target = assertIs<LinkTarget.Anchor>(firstLink(bold))
        val at = BlockAnchors.jump(bold, target, here)
        assertIs<Block.Heading>(bold[assertNotNull(at, "the heading of that name")])
    }

    /**
     * Review of #3714: with a heading `id="sec"` and a `data-id="user-content-sec"`, the sanitizer makes `#sec` and
     * `#user-content-sec` the same link; it goes to the author's heading, the common case.
     */
    @Test
    fun aLinkToANamespacedNameGoesToTheHeadingWhenADataIdSharesIt() {
        for (link in listOf("#sec", "#user-content-sec")) {
            val built = BlockBuilder.build(RenderHelper().renderPostBody("<h2 id=\"sec\">Heading</h2>\n\ntext\n\n<a data-id=\"user-content-sec\"></a>\n\n[go]($link)", forApp = true))
            val target = assertIs<LinkTarget.Anchor>(firstLink(built))
            val at = assertNotNull(BlockAnchors.jump(built, target, here), link)
            val index = BlockAnchors.index(built)
            assertEquals(index["sec"], at, "$link: $index")
            assertTrue(at < index.getValue("user-content-sec"), "$link: the heading's place, before the data-id")
        }
    }

    /** Review of #3714: an author id the blocks hold no anchor for (inside code) leaves the link to the `data-id` of that name. */
    @Test
    fun anUnreachableAuthorIdFallsBackToTheDataId() {
        for (link in listOf("#sec", "#user-content-sec")) {
            val built = BlockBuilder.build(RenderHelper().renderPostBody("<pre><code><span id=\"sec\">c</span></code></pre>\n\ntext\n\n<a data-id=\"user-content-sec\"></a>\n\n[go]($link)", forApp = true))
            val target = assertIs<LinkTarget.Anchor>(firstLink(built))
            assertEquals(BlockAnchors.index(built)["user-content-sec"], assertNotNull(BlockAnchors.jump(built, target, here), link), link)
        }
    }

    /** Review of #3714: a heading link is not taken by a later `data-id` of the namespaced name. */
    @Test
    fun aHeadingLinkStaysWithTheHeadingOverALaterNamespacedDataId() {
        val built = BlockBuilder.build(RenderHelper().renderPostBody("## Intro\n\ntext\n\n<a data-id=\"user-content-intro\"></a>\n\n[go](#intro)", forApp = true))
        val target = assertIs<LinkTarget.Anchor>(firstLink(built))
        assertIs<Block.Heading>(built[assertNotNull(BlockAnchors.jump(built, target, here))])
    }
}
