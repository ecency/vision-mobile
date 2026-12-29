package com.ecency.core.app

import com.ecency.core.api.model.Post
import com.ecency.core.api.model.PostMetadata
import com.ecency.core.render.RenderHelper
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The feed card's carousel (#3787): the card image first, then the rest of `json_metadata.image`, proxied like the
 * card image, distinct and capped. json_metadata is whatever the author's client wrote, so a list that is not a list,
 * entries that are not addresses and duplicates never break a card.
 */
class CardImagesTest {
    private val renderer = RenderHelperPostBodyRenderer(TestApp.PROXY)

    private fun post(metadata: String, body: String = "Some text") = Post(
        author = "alice", permlink = "p", body = body,
        metadata = PostMetadata.parse(Json.parseToJsonElement(metadata)),
    )

    private fun card(metadata: String, body: String = "Some text", nsfwWarn: Boolean = false) =
        Cards.of(post(metadata, body), renderer, null, null, TestApp.PROXY, nsfwWarn = nsfwWarn)

    @Test
    fun aPostWithSeveralImagesListsThemInOrderAfterTheCardImage() {
        val c = card("""{"image":["https://i.example/a.jpg","https://i.example/b.jpg","https://i.example/c.jpg"]}""")
        assertEquals(3, c.images.size, c.images.toString())
        assertEquals(c.image, c.images.first(), "the card image comes first")
        assertTrue(c.images.all { it.startsWith(TestApp.PROXY) }, "proxied like the card image")
        assertEquals(c.images.distinct(), c.images)
    }

    @Test
    fun anNsfwCardWithSeveralImagesKeepsItsOnePlaceholder() {
        val meta = """{"tags":["nsfw"],"image":["https://i.example/a.jpg","https://i.example/b.jpg","https://i.example/c.jpg"]}"""
        val warned = card(meta, nsfwWarn = true)
        assertTrue(warned.isNsfw)
        assertEquals(listOfNotNull(warned.image), warned.images, "no carousel behind the NSFW warning")
        assertEquals(3, card(meta, nsfwWarn = false).images.size, "a reader who turned the warning off sees them all")
    }

    @Test
    fun duplicatesAndAddressesThatAreNotImagesAreLeftOut() {
        val c = card("""{"image":["https://i.example/a.jpg"," https://i.example/a.jpg ","javascript:alert(1)","/rel.png","","https://i.example/b.jpg",42,null,{"u":"https://x.example/y.png"}]}""")
        assertEquals(2, c.images.size, c.images.toString())
    }

    @Test
    fun metadataOfTheWrongShapeGivesOneImageOrNone() {
        // an object, a number, a nested list: no carousel, and the card still builds
        for (meta in listOf("""{"image":{"0":"https://i.example/a.jpg"}}""", """{"image":42}""", """{"image":[["https://i.example/a.jpg"]]}""", """{"image":null}""", """{}""")) {
            val c = card(meta)
            assertTrue(c.images.size <= 1, "$meta -> ${c.images}")
        }
        // a body image alone: one image, no carousel
        val bodyOnly = card("""{}""", body = "![x](https://i.example/body.jpg)")
        assertEquals(listOfNotNull(bodyOnly.image), bodyOnly.images)
    }

    @Test
    fun aCardReadsAsMuchOfABodyAsThePostScreen() {
        val image = "![x](https://i.example/body.jpg)"
        val blank = "\n".repeat(RenderHelper.MAX_BODY)
        assertTrue(card("""{}""", body = blank.drop(100) + image).image != null)
        assertEquals(null, card("""{}""", body = blank + image).image, "what follows a very long text shows as typed")
    }

    /** Review (#3787): the card image is read entity-decoded; the same address written with `&amp;` is no second image. */
    @Test
    fun theCardImageWrittenWithEntitiesIsNotCountedTwice() {
        val c = card("""{"image":["https://i.example/a.jpg?x=1&amp;y=2","https://i.example/b.jpg"]}""")
        assertEquals(2, c.images.size, c.images.toString())
        assertEquals(c.image, c.images.first())
    }

    @Test
    fun theCarouselHoldsAtMostFiveImages() {
        val many = (1..9).joinToString(",") { "\"https://i.example/$it.jpg\"" }
        assertEquals(PostCard.MAX_IMAGES, card("""{"image":[$many]}""").images.size)
        assertEquals(5, PostCard.MAX_IMAGES)
    }

    /**
     * Review (#3787): with Show Images off a carousel is held back until all its images were revealed: one revealed on
     * another card (the same first image) does not let this card's others load without a tap here.
     */
    @Test
    fun aCarouselIsHeldBackUntilAllItsImagesAreRevealed() {
        val c = card("""{"image":["https://i.example/a.jpg","https://i.example/b.jpg"]}""")
        val reveals = ImageReveals()
        assertTrue(reveals.hides(c, showImages = false))
        reveals.reveal(c.image!!)
        assertTrue(reveals.hides(c, showImages = false), "the first image alone, revealed elsewhere")
        reveals.reveal(c)
        assertTrue(!reveals.hides(c, showImages = false), "its placeholder's tap reveals them all")
        assertTrue(!ImageReveals().hides(c, showImages = true))
    }

    @Test
    fun aCardWithoutAnImageHasNoCarousel() {
        assertEquals(emptyList(), card("""{"image":[]}""").images)
    }
}
