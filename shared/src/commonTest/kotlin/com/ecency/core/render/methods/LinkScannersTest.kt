package com.ecency.core.render.methods

import com.ecency.core.render.LinearScaling
import com.ecency.core.render.RenderHelper
import com.ecency.core.render.markdown.Autolinker
import com.ecency.core.render.markdown.AutolinkerData
import com.ecency.core.render.markdown.UrlScanner
import com.ecency.core.render.transform.RenderCases
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The address scanners against the regexes they stand for, and their scaling. */
class LinkScannersTest {
    // render-helper's sources, kept as the oracle for short inputs.
    private val vimeoRegex = JsRegex.compile("""(https?:\/\/)?(www\.)?(?:vimeo)\.com.*(?:videos|video|channels|)\/([\d]+)""", ignoreCase = true)
    private val twitterRegex = JsRegex.compile("""(?:https?:\/\/(?:(?:twitter\.com\/(.*?)\/status\/(.*))))""", ignoreCase = true)

    private val youtubeRegex = JsRegex.compile(
        """(?:youtube\.com\/(?:[^\/]+\/.+\/|(?:v|e(?:mbed)?)\/|shorts\/|.*[?&]v=)|youtu\.be\/)([^"&?\/\s]{11})""",
        ignoreCase = true,
    )
    private val gonePlayerRegex = JsRegex.compile(
        """^(?:https?:)?\/\/(?:emb\.d\.tube\/#!|www\.vimm\.tv|(?:[a-z\d-]+\.)+dapplr\.in\/file\/dapplr-videos)\/.""",
        ignoreCase = true,
    )

    private fun show(s: String) = s.map { it.code }.joinToString(",")

    private fun gen(rnd: Random, tokens: List<String>): String =
        buildString { repeat(rnd.nextInt(0, 9)) { append(tokens[rnd.nextInt(tokens.size)]) } }

    private val breaks = listOf("\n", "\r", " ", " ", "\u0085", " ")

    @Test
    fun vimeoMatchesTheRegex() {
        val fixed = listOf(
            "", "vimeo.com/1", "https://vimeo.com/123", "https://www.vimeo.com/videos/45", "VIMEO.COM/7x", "vimeo.com",
            "vimeo.com/", "vimeo.com/a/1/2", "vimeo.com/1\nvimeo.com/2", "vimeo.com\n/1", "vimeo.com\u0085/1",
            "vimeo.com/1/channels/22", "vimeo.comx/9y/8", "xvimeo.com/channels/", "vimeo.com vimeo.com/5",
            "vimeo.co/1", "vimeo.com//12", "https://vimeo.com/1?h=2/3a",
        )
        fixed.forEach { assertEquals(vimeoRegex.find(it)?.g(3), Scanners.vimeoId(it), show(it)) }
        val tokens = listOf("vimeo.com", "VIMEO.COM", "Vimeo.Com", "vimeo", ".com", "https://", "www.", "/", "1", "23", "videos", "video", "channels", "a", "?") + breaks
        val rnd = Random(4242)
        repeat(60_000) {
            val s = gen(rnd, tokens)
            assertEquals(vimeoRegex.find(s)?.g(3), Scanners.vimeoId(s), show(s))
        }
    }

    @Test
    fun twitterMatchesTheRegex() {
        val oracle = { s: String -> twitterRegex.find(s)?.let { it.value to (it.g(1) ?: "undefined") } }
        val fixed = listOf(
            "", "https://twitter.com/a/status/1", "http://twitter.com/a/status/1", "HTTPS://TWITTER.COM/A/STATUS/1",
            "https://twitter.com//status/", "https://twitter.com/status/1", "https://twitter.com/a/b/status/1/status/2",
            "x https://twitter.com/a\n/status/1", "https://twitter.com/a\nhttps://twitter.com/b/status/2",
            "https://twitter.com/a/ſtatus/1", "httpss://twitter.com/a/status/1", "https:/twitter.com/a/status/1",
            "httphttps://twitter.com/a/status/1", "https://twitter.com/a/status/1\nmore", "https://twitter.com/a/status/1\u0085x",
        )
        fixed.forEach { assertEquals(oracle(it), Scanners.twitterFind(it), show(it)) }
        val tokens = listOf("https://", "http://", "HTTP://", "http", "s", "://", "twitter.com/", "Twitter.Com/", "twitter.com", "/status/", "/STATUS/", "/status", "status/", "/", "a", "ſ") + breaks
        val rnd = Random(777)
        repeat(60_000) {
            val s = gen(rnd, tokens)
            assertEquals(oracle(s), Scanners.twitterFind(s), show(s))
        }
    }

    /** Many addresses on one line, and on several: what a scan remembers of a line never changes the first match. */
    @Test
    fun youtubeMatchesTheRegex() {
        val id = "dQw4w9WgXcQ"
        val fixed = listOf(
            "", "https://youtu.be/$id", "https://www.youtube.com/watch?v=$id&t=1", "https://youtube.com/shorts/$id",
            "https://youtube.com/embed/$id", "youtube.com/youtube.com/v/$id", "youtube.com/a youtube.com/b/c/$id",
            "youtube.com/x\nyoutube.com/?v=$id", "youtube.com/a\nb/c/$id", "youtube.com/?v=short youtu.be/$id",
        )
        val oracle = { s: String -> youtubeRegex.find(s)?.let { Triple(it.range.first, it.range.last + 1, it.g(1)) } }
        val scanned = { s: String -> Scanners.youtubeFind(s)?.let { Triple(it.start, it.end, it.id) } }
        fixed.forEach { assertEquals(oracle(it), scanned(it), show(it)) }
        val tokens = listOf("youtube.com/", "youtube.com/", "YouTube.Com/", "youtu.be/", "youtu", "v/", "e/", "embed/", "shorts/", "?v=", "&V=", "/", "/", "?", "a", id, id.reversed()) + breaks
        val rnd = Random(2024)
        repeat(60_000) {
            val s = gen(rnd, tokens)
            assertEquals(oracle(s), scanned(s), show(s))
        }
    }

    @Test
    fun aGonePlayerMatchesTheRegex() {
        val oracle = { s: String -> gonePlayerRegex.containsMatchIn(s) }
        val path = "/file/dapplr-videos/"
        val fixed = listOf(
            "", "//", "https://cdn.dapplr.in${path}a.mp4", "//a.b-c.dapplr.in${path}a", "HTTP://A.DAPPLR.IN/FILE/DAPPLR-VIDEOS/V", "https://dapplr.in${path}a",
            "https://cdn.dapplr.in$path", "https://cdn.dapplr.in$path\na", "https://.dapplr.in${path}a", "https://a..dapplr.in${path}a", "https://a.dapplr.in.${path}a",
            "https://a.xdapplr.in${path}a", "https://a.dapplr.in/x${path}a", "https://a.dapplr.in:443${path}a", "ftp://a.dapplr.in${path}a", "x https://a.dapplr.in${path}a",
            "https://emb.d.tube/#!/a/b", "//EMB.D.TUBE/#!/a", "http://emb.d.tube/#!/", "https://emb.d.tube/#!/\u2028", "https://emb.d.tube/a/b", "https://emb.d.tube", "https://a.emb.d.tube/#!/a",
            "https://www.vimm.tv/a", "//WWW.Vimm.TV/a/embed", "https://www.vimm.tv/", "https://www.vimm.tv/\u0085", "https://www.vimm.tv?a", "https://vimm.tv/a", "https:///www.vimm.tv/a",
        )
        fixed.forEach { assertEquals(oracle(it), Scanners.isGonePlayer(it), show(it)) }
        val labels = listOf("a.", "a.", "b-1.", "A", ".", "-", "dapplr.in.", "www.vimm.tv", "\u017F.", "\u212A.", "\n")
        val hosts = listOf(".dapplr.in", "dapplr.in", "DAPPLR.in", "dapplr_in", "emb.d.tube", "Emb.D.Tube", "www.vimm.tv", "WWW.VIMM.TV", "vimm.tv")
        val rnd = Random(31)
        var gone = 0
        repeat(60_000) {
            val s = listOf("https://", "https://", "//", "HTTP://", "https:/", "", " //").random(rnd) + (if (rnd.nextBoolean()) "" else gen(rnd, labels)) + hosts.random(rnd) +
                listOf(path, path, path.uppercase(), ":1$path", "/file/", "/#!/", "/#!/", "/#", "/").random(rnd) + listOf("", "a", "/", "\n", "\r", "\u2029", "\u0085").random(rnd)
            assertEquals(oracle(s), Scanners.isGonePlayer(s), show(s))
            if (oracle(s)) gone++
        }
        assertTrue(gone > 3_000, "$gone of the made up addresses name such a player")
    }

    @Test
    fun aWordCharacterAfterTheColonIsFoundAsThePatternFindsIt() {
        val pattern = Regex(AutolinkerData.WORD_CHAR_AFTER_PROTOCOL_PATTERN)
        val rnd = Random(99)
        repeat(20_000) {
            val s = gen(rnd, listOf("\u0000", "\t", "\n", "-", ".", "/", ":", "A"))
            assertEquals(pattern.containsMatchIn(s), Autolinker.hasWordCharAfterProtocol(s), show(s))
        }
    }

    /** What a scan remembers of the labels it has read never changes what it finds. */
    @Test
    fun anAddressIsFoundAsFromEachStartAlone() {
        fun UrlScanner.RegexMatch.parts() = listOf(start, end, schemeEnd, protocolRelative)
        val tokens = listOf(".", ".", ".", "a", "b-", "_", "\u00E9", "a".repeat(60), "com", "co", "io", "1", "12", "1234", "//", "www.", "x:", ":", "/", " ")
        val rnd = Random(1234)
        repeat(3_000) {
            val s = buildString { repeat(rnd.nextInt(0, 14)) { append(tokens[rnd.nextInt(tokens.size)]) } }
            val alone = s.indices.firstNotNullOfOrNull { p -> UrlScanner.find(s, p)?.takeIf { it.start == p } }
            assertEquals(alone?.parts(), UrlScanner.find(s, 0)?.parts(), show(s))
        }
    }

    private val helper = RenderHelper(RenderCases.PROXY_BASE)
    private fun link(u: String) = "<a href=\"$u\">$u</a>"

    @Test
    fun longVimeoHrefStaysLinear() {
        // every "vimeo.com" was a regex start whose `.*` backtracked over the rest of the href
        LinearScaling.assertLinear("vimeo href", 500, { n -> link("https://vimeo.com" + "vimeo.com".repeat(n)) }) { helper.renderPostBody(it, true) }
    }

    @Test
    fun longTwitterHrefStaysLinear() {
        LinearScaling.assertLinear("twitter href", 500, { n -> link("https://twitter.com/" + "https://twitter.com/".repeat(n)) }) {
            helper.renderPostBody(it, true)
        }
    }

    /** A post address can carry a comment behind `#` (2.6.7): the link and its text make a card when both name the same one. */
    @Test
    fun aLinkMakesACardWhenItsTextNamesTheSamePostOrComment() {
        val post = "https://peakd.com/x/@alice/my-post"
        val comment = "$post#@bob/re-1"
        fun inline(href: String, text: String) = "data-is-inline=\"true\"" in helper.renderPostBody("<a href=\"$href\">$text</a>", true)
        // expected values are render-helper 2.6.7's
        assertTrue(inline(post, "@alice/my-post"))
        assertFalse(inline(post, "@alice/my-post#@bob/re-1"))
        assertFalse(inline(comment, "@alice/my-post"))
        assertFalse(inline(comment, post))
        for (text in listOf(comment, "@alice/my-post#@bob/re-1", "@bob/re-1", "@alice/my-post\n#@bob/re-1")) assertTrue(inline(comment, text), text)
        assertFalse(inline(comment, "@alice/my-post#@bob/re-1\nmore"))
    }

    /**
     * render-helper's bare URL token regexes carry the `i` flag, so `&(?!lt;|gt;)` stops at `&GT;` and `&Lt;` too
     * (review of #3714). Expected values are render-helper 2.5.52's `getEntryImageRawUrl` on the same bodies.
     */
    @Test
    fun bareImageTokensEndAtLtAndGtInAnyCase() {
        val helper = RenderHelper(RenderCases.PROXY_BASE)
        val cases = mapOf(
            "see https://example.com/a.jpg?x=1&GT;caption" to "https://example.com/a.jpg?x=1",
            "see https://example.com/a.jpg?x=1&Lt;b" to "https://example.com/a.jpg?x=1",
            "see https://example.com/a.jpg?x=1&gT;b" to "https://example.com/a.jpg?x=1",
            "see https://example.com/a.jpg?x=1&amp;y=2&LT;b" to "https://example.com/a.jpg?x=1&y=2",
        )
        for ((body, expected) in cases) assertEquals(expected, helper.getEntryImageRawUrl(body), body)
        // the render's linkify reads the same tokens: the image ends there, the rest is text (render-helper 2.5.52)
        assertTrue(helper.renderPostBody("see https://example.com/a.jpg?x=1&GT;caption", forApp = false).endsWith("</picture>&gt;caption</p>"))
        assertTrue(helper.renderPostBody("see https://example.com/a.jpg?x=1&Lt;b more", forApp = false).endsWith("</picture>\u226ab more</p>"))
        // a literal "&GT;" in an HTML text node is the author's own characters, so it is part of the address (2.6.7)
        assertTrue(helper.renderPostBody("<p>https://example.com/a.jpg?x=1&amp;GT;caption</p>", forApp = false).endsWith("</picture></span></p>"))
    }
}
