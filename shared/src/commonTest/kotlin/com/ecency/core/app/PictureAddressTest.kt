package com.ecency.core.app

import com.ecency.core.api.ecency.ActivityNotification
import com.ecency.core.api.model.Post
import com.ecency.core.api.model.PostMetadata
import com.ecency.core.render.ImageProxy
import com.ecency.core.render.blocks.Block
import com.ecency.core.render.blocks.SafeTarget
import com.ecency.core.render.url.WebUrl
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every picture of a text comes from an image server, never from the address its author wrote. An address can be
 * written in many ways, so what the apps hand to their image loaders is read here with the whole URL parser.
 */
class PictureAddressTest {
    private val servers = SettingsOptions.IMAGE_SERVERS.map { it.value }
    private val hosts = (servers + "https://images.ecency.com").map { it.removePrefix("https://") }.toSet()
    private val other = "https://author.example/t.png"

    /** Addresses on [server], beside it and somewhere else, in spellings of which a check can read another host than a parser. */
    private fun addresses(server: String): List<String> {
        val host = server.removePrefix("https://")
        val behind = listOf(
            "", ", ", ",", " ", ",\t", ",\n", ",\r\n", ",\u00a0", ",\u2028", ",\u3000", ",&#32;", ",&#9;", ",&#x20;", "&#44; ", ",%20", "%2C%20", ",%09",
            " 1x, ", " 320w, ", "?a=1, ", "#a, ", "?format=match&mode=fit, ", "\\", "\\\\", "//", "/../../../", ";", "|", "@", ":", ",&nbsp;",
        ).flatMap { listOf("$server/p/abc$it$other", "$server/u/alice/avatar$it$other", "$server/300x200/$other$it$other") }
        return behind + listOf(
            "$server@author.example/p/t.png", "$server:443@author.example/p/t.png", "$server%40author.example/p/t.png", "$server\\@author.example/p/t.png",
            "$server\\.author.example/p/t.png", "$server.author.example/p/t.png", "$server%2f@author.example/p/t.png", "$server#@author.example/p/t.png",
            "$server?@author.example/p/t.png", "$server&#64;author.example/p/t.png", "$server&#46;author.example/p/t.png", "$server\u3002author.example/p/t.png",
            "https://author.example\\@$host/p/t.png", "https://author.example#$server/p/abc", "https://author.example/$server/p/abc", "https://author.example/t.png?u=$server/p/abc",
            "https:/\\author.example/$host/p/t.png", "https:\\\\author.example\\t.png", "https:author.example/t.png", "//author.example/t.png", "\\\\author.example/t.png",
            "HTTPS://AUTHOR.EXAMPLE/T.PNG", "HTTPS://${host.uppercase()}/p/abc, $other", "http://$host/p/abc, $other", "https://$host./p/abc, $other", "https://$host:443/p/abc, $other",
            "http://author.example/t.png", " $other", "$other ", "ht\ttps://author.example/t.png", "http://127.0.0.1/t.png", "http://2130706433/t.png", "http://0x7f.1:8080/t.png",
            "http://[::1]/t.png", "https://author.example:8443/t.png", "https://author.example./t.png", "https://author\u3002example/t.png", "https://\uff41uthor.example/t.png",
            "https://%61uthor.example/t.png", "https://images.hive.blog/0x0/$other", "https://images.hive.blog/0x0/$other, $other", "https://steemitimages.com/p/abc, $other",
            "https://steemitimages.com@author.example/p/t.png", "https://images.hive.blog.author.example/p/t.png", "https://images.ecency.com/p/abc, $other", "https://img.ecency.com/p/abc, $other",
        )
    }

    private val constructs = mapOf<String, (String) -> Post>(
        "image" to { a -> post("<img src=\"$a\">") },
        "image, unquoted" to { a -> post("<img src=$a>") },
        "image, own classes" to { a -> post("<img class=\"no-replace markdown-img-link\" src=\"$a\" srcset=\"$a 320w, $a 640w\">") },
        "markdown" to { a -> post("![picture]($a)") },
        "markdown in <>" to { a -> post("![picture](<$a>)") },
        "link of a picture" to { a -> post("[![picture]($a)](https://example.com/a)\n\n<a href=\"https://example.com/b\"><img src=\"$a\"></a>") },
        "plain address" to { a -> post(a) },
        "pictures in a row" to { a -> post("![one]($a)\n\n![two]($a)\n\n<p><img src=\"$a\"></p><p><img src=\"$a\"></p>") },
        "video" to { a -> post("<video src=\"https://ipfs.skatehive.app/ipfs/QmAbc\" poster=\"$a\"></video>") },
        "video link" to { a -> post("<a class=\"markdown-video-link\" data-embed-src=\"https://play.3speak.tv/embed?v=alice/abcd\"><img class=\"video-thumbnail\" src=\"$a\"></a>") },
        "metadata" to { a -> post("https://play.3speak.tv/embed?v=alice/abcd", "image" to a) },
        "metadata of another player" to { a -> post("<iframe src=\"https://player.vimeo.com/video/1\"></iframe>", "image" to a) },
    )

    private fun post(body: String, vararg metadata: Pair<String, String>) = Post(
        author = "alice", permlink = "p", body = body,
        metadata = PostMetadata.parse(JsonObject(metadata.associate { (k, v) -> k to JsonArray(listOf(JsonPrimitive(v))) })),
    )

    private fun pictures(blocks: List<Block>): List<String> = blocks.flatMap { b ->
        when (b) {
            is Block.Image -> listOf(b.src)
            is Block.ImageGrid -> b.images.map { it.src }
            is Block.Video -> listOfNotNull(b.thumbnail)
            is Block.Quote -> pictures(b.blocks)
            is Block.ListBlock -> b.items.flatMap(::pictures)
            is Block.Table -> b.rows.flatMap { r -> r.cells.flatMap { pictures(it.blocks) } }
            is Block.Container -> pictures(b.blocks)
            is Block.Details -> pictures(b.blocks)
            else -> emptyList()
        }
    }

    /** What a view loads for [picture]: the sizes of a body image, and the whole file in the gallery. */
    private fun loaded(picture: String) = listOf(320, 1080, 4000).flatMap { px -> listOf(true, false).map { ImageProxy.bodyVariant(picture, px, it) } } + picture

    private fun strangers(pictures: List<String>) = pictures.filter { WebUrl.parse(it)?.hostname !in hosts }

    @Test
    fun thePicturesOfATextComeFromAnImageServer() {
        for (server in servers) {
            val renderer = RenderHelperPostBodyRenderer(server)
            for ((name, make) in constructs) {
                var seen = 0
                for (address in (addresses(server) + addresses(ImageProxy.DEFAULT_BASE)).distinct()) {
                    val post = make(address)
                    val body = (pictures(renderer.blocks(post)) + pictures(renderer.waveBlocks(post))).flatMap(::loaded)
                    val card = renderer.cardImage(post)
                    seen += body.size
                    assertEquals(emptyList(), strangers(body + renderer.cardImages(post, card) + listOfNotNull(card)), "$name on $server: $address")
                }
                assertTrue(seen > 100, "$name shows its pictures: $seen")
            }
        }
    }

    /** The editor's row of thumbnails to pick from: the pictures of the body, which may quote someone else's. */
    @Test
    fun theThumbnailsToPickFromComeFromTheImageServer() {
        for (server in servers) {
            val state = EditorState(EditorKind.NEW_POST, body = addresses(server).joinToString("\n\n") { "![picture]($it)" })
            assertTrue(state.images.size > 50, "${state.images.size}")
            val shown = state.images.mapNotNull { state.thumbPicture(it, server) }
            assertEquals(emptyList(), shown.filter { WebUrl.parse(it)?.hostname != server.removePrefix("https://") })
            assertEquals(ImageProxy(server).proxify(other, 288, 288), state.thumbPicture(other, server))
        }
    }

    /** Covers, avatars, chat pictures, card images, notification thumbnails: all of them ask one of these. */
    @Test
    fun anAddressMadeForTheImageServerIsOnIt() {
        val parts = servers + listOf(
            "https://images.ecency.com", "https://steemitimages.com", "https://", "http://", "https:", "//", "/", "/p/", "/u/", "/0x0/", "abc", ", ", ",", " ", "\n", "\t", "@", "\\", ":", ".", "..",
            "?", "#", "%2f", "%40", "author.example", ".png", "1x", "&#32;", "\u00a0", "\u3002", "é",
        )
        val rnd = Random(5)
        val made = List(20_000) { buildString { if (it % 3 > 0) append(parts.random(rnd)); repeat(1 + rnd.nextInt(8)) { append(parts.random(rnd)) } } }
        for (server in servers) {
            val proxy = ImageProxy(server)
            val host = server.removePrefix("https://")
            var seen = 0
            for (address in addresses(server) + made) {
                val takes = ImageProxy.takes(address)
                for ((w, h) in listOf(0 to 0, 1024 to 0, 0 to 200, 600 to 500)) {
                    val url = proxy.proxify(address, w, h)
                    assertEquals(takes, url.isNotEmpty(), address)
                    if (takes) assertEquals(host, WebUrl.parse(url)?.hostname, "$address -> $url")
                    val safe = SafeTarget.proxify(address, server, w, h) ?: continue
                    seen++
                    assertEquals(emptyList(), strangers(loaded(safe)), address)
                }
                val row = NotificationFormat.row(ActivityNotification("1", "mention", "bob", false, 0, imgUrl = address), 0.0, server)
                if (row.imageUrl.isNotEmpty()) assertEquals(host, WebUrl.parse(row.imageUrl)?.hostname, address)
            }
            assertTrue(seen > 5_000, "$seen")
        }
    }
}
