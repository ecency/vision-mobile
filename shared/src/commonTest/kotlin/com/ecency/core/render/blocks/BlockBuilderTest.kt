package com.ecency.core.render.blocks

import com.ecency.core.render.RenderFixtures
import com.ecency.core.render.blocks.Inline.Mark
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BlockBuilderTest {
    // body images load through the image proxy (BlockBuilder.image)
    private fun px(url: String) = SafeTarget.proxify(url, "https://images.ecency.com")!!

    private fun build(name: String, waves: Boolean = false) = BlockBuilder.build(BlockInputs[name], BuildOptions(waves = waves))
    private fun t(text: String, vararg marks: Mark) = Inline.Text(text, marks.toSet())
    private fun p(vararg inlines: Inline, style: BlockStyle = BlockStyle.Default) = Block.Paragraph(inlines.toList(), style)
    private val center = BlockStyle(align = BlockStyle.Align.Center)

    /** Rendered HTML that xmldom refuses is repaired, and the classes the render stamped still make chips. */
    @Test
    fun aRepairedRenderKeepsTheRendersChips() {
        val html = "<p><a class=\"markdown-author-link\" data-author=\"spike-alice\" href=\"https://ecency.com/@spike-alice\">@spike-alice</a> hi <b>open</p><p>next</p>"
        val inlines = BlockBuilder.build(html).filterIsInstance<Block.Paragraph>().flatMap { it.inlines }
        assertTrue(Inline.Mention("spike-alice") in inlines, "$inlines")
    }

    @Test
    fun everyInputKeepsItsWords() {
        assertEquals(BlockInputs.html.keys, BlockInputs.words.keys)
        // the address of a file is the text of the link the app makes of it
        val files = setOf("video_tag", "media_source")
        val failures = BlockInputs.html.filterKeys { it !in files }.mapNotNull { (name, html) ->
            TextFidelity.wordDiff(BlockInputs.words.getValue(name), BlockBuilder.build(html))?.let { "$name: $it" }
        }
        assertEquals(emptyList(), failures)
        // The Kotlin-side oracle agrees with htmlparser2 on every input.
        val oracle = BlockInputs.html.mapNotNull { (name, html) ->
            if (TextFidelity.htmlWords(html).map { it.lowercase() } == BlockInputs.words.getValue(name).map { it.lowercase() }) null else name
        }
        assertEquals(emptyList(), oracle)
        RenderFixtures.samples.forEach { assertNull(TextFidelity.diff(it.html, BlockBuilder.build(it.html)), it.name) }
        assertNull(TextFidelity.diff(RenderFixtures.POST_HTML, BlockBuilder.build(RenderFixtures.POST_HTML)))
        assertNull(TextFidelity.wordDiff(SampleHtmlWords.POST, BlockBuilder.build(SampleHtml.POST)))
    }

    @Test
    fun fidelityOracleCatchesLostJoinedOrReorderedWords() {
        assertNotNull(TextFidelity.diff("<p>a b</p>", listOf(p(t("a")))))
        assertNotNull(TextFidelity.diff("<p>a</p><p>b</p>", listOf(p(t("b")), p(t("a")))))
        assertNotNull(TextFidelity.diff("<table><tr><td>x</td></tr></table>", emptyList()))
        // Joined words (a lost collapsed space) and split words both fail.
        assertNotNull(TextFidelity.diff("<p>a <b>b</b></p>", listOf(p(t("ab")))))
        assertNotNull(TextFidelity.diff("<p>ab</p>", listOf(p(t("a b")))))
        assertNotNull(TextFidelity.diff("<p>a</p><p>b</p>", listOf(p(t("ab")))))
        assertNull(TextFidelity.diff("<p>a <b>b</b></p>", listOf(p(t("a b")))))
        // Deep markup does not overflow the oracle's stack.
        assertEquals(listOf("x"), TextFidelity.htmlWords("<b>".repeat(20000) + "x"))
    }

    @Test
    fun paragraphsCollapseWhitespaceAndKeepBreaks() {
        assertEquals(
            listOf(
                p(t("First paragraph"), Inline.LineBreak, t("wraps here.")),
                p(t("Second with a hard"), Inline.LineBreak, t("break.")),
            ),
            build("paragraphs"),
        )
    }

    @Test
    fun marks() {
        assertEquals(
            listOf(
                p(
                    t("Some "), t("bold", Mark.Bold), t(", "), t("italic", Mark.Italic), t(", "), t("struck", Mark.Strike), t(", "),
                    t("code", Mark.Code), t(", under, "), t("2", Mark.Sub), t(", "), t("3", Mark.Sup), t(" and "), t("both", Mark.Bold, Mark.Italic), t("."),
                ),
            ),
            build("marks"),
        )
        // <u> is stripped by the sanitizer; hand-written u, ins, mark still map.
        assertEquals(listOf(p(t("ab", Mark.Underline), t("c", Mark.Highlight))), BlockBuilder.build("<p><u>a</u><ins>b</ins><mark>c</mark></p>"))
    }

    @Test
    fun headings() {
        assertEquals((1..6).map { Block.Heading(it, listOf(t("H$it"))) }, build("headings"))
    }

    @Test
    fun mentionAndTagChips() {
        assertEquals(listOf(p(t("Hi "), Inline.Mention("spike-user"), t(", thanks."))), build("mention"))
        assertEquals(listOf(p(t("Posted in "), Inline.Tag("spiketag"), t(" today."))), build("tag"))
        // Chip text differing only in case still becomes a chip (the RN app shows the attribute).
        assertEquals(
            listOf(p(Inline.Tag("hive"))),
            BlockBuilder.build("<p><a class=\"markdown-tag-link\" data-tag=\"hive\">#Hive</a></p>"),
        )
    }

    @Test
    fun namedAuthorAndTagLinksKeepTheirText() {
        assertEquals(
            listOf(p(t("Thanks to "), Inline.Link(LinkTarget.Author("spike-user"), listOf(t("my friend"))), t("."))),
            build("author_link_named"),
        )
        assertEquals(
            listOf(p(t("Join "), Inline.Link(LinkTarget.Tag("hive-123456", "created"), listOf(t("our community"))), t("."))),
            build("community_tag_link"),
        )
    }

    @Test
    fun communityLinks() {
        assertEquals(
            listOf(
                p(
                    t("Join "), Inline.Link(LinkTarget.Community("hive-123456", "created"), listOf(t("our community"))), t(" or "),
                    Inline.Link(LinkTarget.Community("hive-123456", "trending"), listOf(t("trending/hive-123456"))),
                ),
            ),
            build("community_link"),
        )
    }

    @Test
    fun postLinks() {
        assertEquals(
            listOf(
                p(t("See")),
                Block.PostPreview("spike-author", "spike-permlink", "https://ecency.com/hive-123456/@spike-author/spike-permlink"),
                p(t("for more.")),
            ),
            build("post_link_inline"),
        )
        assertEquals(
            listOf(p(t("Read "), Inline.Link(LinkTarget.Post("spike-author", "spike-permlink"), listOf(t("this post"))), t("."))),
            build("post_link_named"),
        )
    }

    @Test
    fun postLinkPermlinkRulesFollowLinkDataParser() {
        assertEquals(LinkTarget.Post("bob", "c-1"), BlockBuilder.postTarget("alice", "x#@bob/c-1"))
        assertEquals(LinkTarget.Post("alice", "p"), BlockBuilder.postTarget("alice", "p?ref=x"))
        assertNull(BlockBuilder.postTarget("alice", null))
        assertNull(BlockBuilder.postTarget(null, "p"))
        // Without a permlink the RN app does nothing; the link falls back to its href.
        assertEquals(
            listOf(p(Inline.Link(LinkTarget.External("https://x.example/y"), listOf(t("x"))))),
            BlockBuilder.build("<p><a class=\"markdown-post-link\" data-href=\"https://x.example/y\" data-author=\"alice\" data-is-inline=\"true\">x</a></p>"),
        )
    }

    @Test
    fun externalLinks() {
        assertEquals(
            listOf(
                p(
                    t("Visit "), Inline.Link(LinkTarget.External("https://example.com/page?x=1&y=2"), listOf(t("example"))), t(" and "),
                    Inline.Link(LinkTarget.External("https://example.org"), listOf(t("https://example.org"))), t("."),
                ),
            ),
            build("external_link"),
        )
        assertEquals(listOf(p(Inline.Link(LinkTarget.AppUri("hive://sign/op/WyJ2b3RlIix7fV0."), listOf(t("sign"))))), build("hive_uri"))
        assertEquals(
            listOf(p(Inline.Link(LinkTarget.External("https://ecency.com/@spike-user/posts"), listOf(t("@spike-user/posts"))))),
            build("profile_link"),
        )
        val witness = build("witnesses").single() as Block.Paragraph
        assertEquals(LinkTarget.External("https://hivesigner.com/sign/account-witness-vote?witness=spike-user&approve=1"), (witness.inlines[1] as Inline.Link).target)
        assertEquals(
            listOf(p(Inline.Link(LinkTarget.External("https://ecency.com/proposals/1"), listOf(t("p"))))),
            BlockBuilder.build("<p><a class=\"markdown-proposal-link\" data-proposal=\"1\" data-href=\"https://ecency.com/proposals/1\">p</a></p>"),
        )
        // Anchors with no target (named anchors) are plain text, marked as a jump target before their block (#2403).
        assertEquals(listOf(Block.Anchor(listOf("top")), p(t("x"))), BlockBuilder.build("<p><a id=\"top\"></a>x</p>"))
    }

    @Test
    fun youtubeLinksAndVideos() {
        val thumb = "https://images.ecency.com/p/S5Eokt4BcQdk7EHeT1aYjzebg2hC7hkthT45eGLbn31bJ5Q9ftb8TvgB67rg3Yh1juwgS7G?format=match&mode=fit"
        assertEquals(listOf(Block.Video("https://www.youtube.com/embed/dQw4w9WgXcQ?autoplay=1", thumb, "dQw4w9WgXcQ", 0)), build("youtube"))
        assertEquals(listOf(Block.Video("https://www.youtube.com/embed/dQw4w9WgXcQ?autoplay=1&start=42", thumb, "dQw4w9WgXcQ", 42)), build("youtube_start"))
        assertEquals(listOf(Block.Video("https://www.youtube.com/embed/dQw4w9WgXcQ?autoplay=1", thumb, "dQw4w9WgXcQ", 0)), build("youtube_short"))
        assertEquals(
            // render-helper 2.5.44 (#2090): t=1m30s is 90 seconds (it was parseInt: 1)
            listOf(p(t("Watch "), Inline.Link(LinkTarget.Youtube("dQw4w9WgXcQ", 90), listOf(t("the clip"))), t(" now."))),
            build("youtube_named"),
        )
        assertEquals(listOf(Block.Video("https://play.3speak.tv/watch?v=spike-user/abcdefgh&mode=iframe", null)), build("threespeak"))
        assertEquals(listOf(Block.Video("https://player.vimeo.com/video/123456789", null)), build("vimeo"))
        assertEquals(listOf(Block.Video("https://player.vimeo.com/video/123456789", null)), build("iframe"))
        assertEquals(
            listOf(Block.Video("https://www.youtube.com/embed/abcdefghijk", null, "abcdefghijk")),
            BlockBuilder.build("<iframe src=\"https://www.youtube.com/embed/abcdefghijk\"></iframe>"),
        )
        assertEquals(
            listOf(Block.Video("https://player.vimeo.com/video/1", null), p(t("label"))),
            BlockBuilder.build("<a class=\"markdown-video-link\" data-video-href=\"https://player.vimeo.com/video/1\">label</a>"),
        )
    }

    /**
     * The apps have no player for a video or audio file of the author's host: its text, or its address where it has none, is
     * a link to it. Neither the file nor its poster is asked for before a tap.
     */
    @Test
    fun aMediaFileOnTheAuthorsHostIsALinkToIt() {
        fun link(url: String, text: String = url) = p(Inline.Link(LinkTarget.External(url), listOf(t(text))))
        val film = "https://example.com/v.mp4"
        val song = "https://example.com/a.mp3"
        assertEquals(listOf(link(film)), build("video_tag"))
        assertEquals(listOf(link(film), link(song)), build("media_source"))
        assertEquals(listOf(link(film, "a film"), link(song, "a song")), build("media_files"))
        assertEquals(listOf(p(t("Hear")), link(song), p(t("again"))), BlockBuilder.build("<p>Hear <audio src=\"$song\"></audio> again</p>"))
        assertEquals(emptyList(), BlockBuilder.build("<video src=\"javascript:x\"></video><audio></audio>"))
        // a line break or a picture names no file
        assertEquals(listOf(link(film)), BlockBuilder.build("<video src=\"$film\"><br></video>"))
        val poster = BlockBuilder.build("<video src=\"$film\"><img src=\"https://images.ecency.com/p/abc\"></video>")
        assertEquals(link(film), poster.first())
        assertEquals(2, poster.size)
        // deep markup keeps the link too
        val deep = "<div>".repeat(BlockBuilder.MAX_DEPTH + 5)
        assertEquals(listOf(link(film), link(song, "a song")), BlockBuilder.build("$deep<video src=\"$film\"></video><audio src=\"$song\">a song</audio>"))
    }

    /** What a pasted player's address says of the part to play, the playlist or the hash reaches the player. */
    @Test
    fun aPlayerKeepsWhatItsAddressAsksFor() {
        val own = "https://www.youtube.com/embed/dQw4w9WgXcQ"
        assertEquals(listOf(Block.Video("$own?start=90", null, "dQw4w9WgXcQ", 90)), BlockBuilder.build("<iframe src=\"$own?start=90\"></iframe>"))
        // an end and a playlist are in the address only, so that is what plays
        assertEquals(listOf(Block.Video("$own?start=90&end=120", null)), build("player_from"))
        assertEquals(
            listOf(Block.Video("https://www.youtube.com/embed/videoseries?list=PLabc_-123", null), Block.Video("$own?list=PLabc_-123", null)),
            build("player_list"),
        )
        assertEquals(listOf(Block.Video("https://player.vimeo.com/video/123456789?h=0a1b2c3d4e", null)), build("vimeo_unlisted"))
    }

    @Test
    fun parseIntMatchesJs() {
        assertEquals(42, BlockBuilder.parseIntJs(" 42s"))
        assertEquals(1, BlockBuilder.parseIntJs("1m30s"))
        assertEquals(0, BlockBuilder.parseIntJs("abc"))
        assertEquals(0, BlockBuilder.parseIntJs(null))
        assertEquals(-3, BlockBuilder.parseIntJs("-3"))
    }

    @Test
    fun styleClasses() {
        // Top-level containers of text are flattened; the text blocks carry the style.
        assertEquals(listOf(p(t("Danger zone"), style = BlockStyle(phishy = true))), build("phishy"))
        assertEquals(listOf(p(t("Justified paragraph text."), style = BlockStyle(justify = true))), build("text_justify"))
        assertEquals(listOf(p(t("Centered by class."), style = center)), build("text_center"))
        val end = BlockStyle(align = BlockStyle.Align.End)
        assertEquals(listOf(p(t("Right by class."), style = end)), build("text_right"))
        assertEquals(listOf(p(t("Aligned centre"), style = center), p(t("Aligned right"), style = end)), build("data_align"))
        // left is absolute too (an Arabic body starts on the right, but text-left stays on the left)
        val left = BlockStyle(align = BlockStyle.Align.Left)
        assertEquals(listOf(p(t("Left"), style = left)), BlockBuilder.build("<div class=\"text-left\">Left</div>", BuildOptions()))
        assertEquals(listOf(p(t("Left"), style = left)), BlockBuilder.build("<p data-align=\"left\">Left</p>", BuildOptions()))
    }

    @Test
    fun centerWrapsImagesAndText() {
        // Flattened for lazy lists: the image keeps a one-block container for its alignment.
        assertEquals(
            listOf(Block.Container(listOf(Block.Image("https://images.ecency.com/p/abc.png", "centered")), center), p(t("Centered caption"), style = center)),
            build("center"),
        )
        // Nested containers stay whole below the top level.
        val q = BlockBuilder.build("<blockquote><center><img src=\"https://x.example/a.png\" /> cap</center></blockquote>").single() as Block.Quote
        assertEquals(listOf(Block.Container(listOf(Block.Image(px("https://x.example/a.png"), null), p(t("cap"), style = center)), center)), q.blocks)
    }

    @Test
    fun pullClassesAreNotHonoured() {
        assertEquals(listOf(Block.Image("https://images.ecency.com/p/left.png", "left"), p(t("Right text"))), build("pull"))
    }

    @Test
    fun alignedParagraphWithImageBecomesContainer() {
        assertEquals(
            listOf(Block.Container(listOf(Block.Image(px("https://x.example/a.png"), null)), center), p(t("cap"), style = center)),
            BlockBuilder.build("<p data-align=\"center\"><img src=\"https://x.example/a.png\" /> cap</p>"),
        )
    }

    @Test
    fun tables() {
        fun cell(h: Boolean, vararg inl: Inline) = Block.Table.Cell(h, listOf(p(*inl)))
        fun left(h: Boolean, vararg inl: Inline) = cell(h, *inl).copy(align = BlockStyle.Align.Left)
        fun right(h: Boolean, vararg inl: Inline) = cell(h, *inl).copy(align = BlockStyle.Align.End)
        assertEquals(
            listOf(
                Block.Table(
                    listOf(
                        Block.Table.Row(listOf(left(true, t("Coin")), right(true, t("Price")))),
                        Block.Table.Row(listOf(left(false, t("HIVE")), right(false, t("0.30")))),
                        Block.Table.Row(listOf(left(false, t("HBD")), right(false, t("1.00", Mark.Bold)))),
                    ),
                ),
            ),
            build("table"),
        )
        assertEquals(listOf(Block.Table(listOf(Block.Table.Row(listOf(cell(true, t("h")), cell(false, t("d"))))))), build("table_no_head"))
        assertEquals(5, (build("table_wide").single() as Block.Table).maxHeaderColumns)
    }

    /** A markdown table's `|:--|:-:|--:|`, or a cell's `align`; a column without one stays in the middle (RN). */
    @Test
    fun aTableCellKeepsTheSideOfItsColumn() {
        val sides = listOf(BlockStyle.Align.Left, BlockStyle.Align.Center, BlockStyle.Align.End, null)
        assertEquals(listOf(sides, sides), (build("table_aligned").single() as Block.Table).rows.map { r -> r.cells.map { it.align } })
    }

    private fun Block.shape() = (this as Block.Table).rows.map { r -> r.cells.map { BlockText.of(it.blocks).trim() + if (it.span > 1) "*${it.span}" else "" } }

    @Test
    fun aCellOverSeveralColumnsOrRowsLeavesTheOthersInTheirColumns() {
        assertEquals(listOf(listOf("a*2", "b"), listOf("c", "d", "e"), listOf("", "f", "g")), build("table_spans").single().shape())
        assertEquals(BlockStyle.Align.End, (build("table_spans").single() as Block.Table).rows[2].cells[2].align)
        fun shape(rows: String) = BlockBuilder.build("<table>$rows</table>").map { it.shape() }
        // the last cell of a row does not take the place below a cell of the row before
        assertEquals(listOf(listOf(listOf("a", "b"), listOf("c", ""))), shape("<tr><td>a</td><td rowspan=\"2\">b</td></tr><tr><td>c</td></tr>"))
        // a title over more columns than there are makes none
        assertEquals(listOf(listOf(listOf("title*2"), listOf("a", "b"))), shape("<tr><th colspan=\"100\">title</th></tr><tr><td>a</td><td>b</td></tr>"))
        // a row with nothing of its own is no row, but the one below still ends the cell over both
        assertEquals(listOf(listOf(listOf("a", "b"), listOf("c", "d"))), shape("<tr><td rowspan=\"2\">a</td><td>b</td></tr><tr></tr><tr><td>c</td><td>d</td></tr>"))
        // and none goes on past the head, the body or the foot it is in
        assertEquals(
            listOf(listOf(listOf("name", "points"), listOf("a", "1"), listOf("", "2"), listOf("sum", "3"))),
            shape(
                "<thead><tr><th rowspan=\"2\">name</th><th>points</th></tr></thead>" +
                    "<tbody><tr><td rowspan=\"9\">a</td><td>1</td></tr><tr><td>2</td></tr></tbody><tfoot><tr><td>sum</td><td>3</td></tr></tfoot>",
            ),
        )
        // a cell ends where one from above stands
        assertEquals(
            listOf(listOf(listOf("a", "b", "c"), listOf("d", "", "e"))),
            shape("<tr><td>a</td><td rowspan=\"2\">b</td><td>c</td></tr><tr><td colspan=\"3\">d</td><td>e</td></tr>"),
        )
    }

    @Test
    fun aCellOverTheLastColumnOfATableGoesOnInTheNext() {
        val most = BlockBuilder.MAX_COLUMNS
        fun cells(from: Int, to: Int) = (from..to).joinToString("") { "<td>c$it</td>" }
        val tables = BlockBuilder.build("<table><tr>${cells(1, most + 2)}</tr><tr>${cells(1, most - 1)}<td colspan=\"2\">wide</td><td>last</td></tr></table>").map { it.shape() }
        assertEquals(List(most - 1) { "c${it + 1}" } + "wide", tables[0][1])
        assertEquals(listOf(listOf("c${most + 1}", "c${most + 2}"), listOf("", "last")), tables[1])
    }

    /** What is below cells over many rows is empty cells, and each of them is drawn. */
    @Test
    fun cellsOverManyRowsAddALimitedNumberOfEmptyOnes() {
        val rows = "<tr>${"<td rowspan=\"100\">a</td>".repeat(49)}<td>b</td></tr>" + "<tr><td>c</td></tr>".repeat(99)
        val table = BlockBuilder.build("<table>$rows</table>").single() as Block.Table
        assertEquals(100, table.rows.size)
        assertTrue(table.rows[1].cells.size == 50, "the row below keeps its column")
        assertTrue(table.rows.sumOf { it.cells.size } < 50 + 99 + TableGrid.MAX_EMPTY + 50)
    }

    /** A footnote's number jumps to its note, the item of a list. */
    @Test
    fun aListItemWithAnIdIsAPlaceToJumpTo() {
        val blocks = build("footnote")
        val number = blocks.filterIsInstance<Block.Paragraph>().first().inlines.filterIsInstance<Inline.Link>().single()
        assertEquals(LinkTarget.Anchor("fn1"), number.target)
        val note = blocks.indexOfFirst { it is Block.ListBlock }
        assertEquals(note, BlockAnchors.resolve(blocks, "fn1"))
        val item = (blocks[note] as Block.ListBlock).items.single()
        assertEquals(Block.Anchor(listOf("fn1")), item.first())
        assertEquals(2, item.size)
    }

    @Test
    fun aTableWithTooManyColumnsGoesOnInOneBelow() {
        val most = BlockBuilder.MAX_COLUMNS
        fun tables(vararg cells: Int): List<List<List<String>>> {
            val rows = cells.withIndex().joinToString("") { (r, n) -> "<tr>" + (1..n).joinToString("") { "<td>r$r c$it</td>" } + "</tr>" }
            return BlockBuilder.build("<table>$rows</table>").map { t -> (t as Block.Table).rows.map { r -> r.cells.map { BlockText.of(it.blocks).trim() } } }
        }
        fun row(r: Int, cells: IntRange) = cells.map { "r$r c$it" }
        assertEquals(listOf(listOf(row(0, 1..most), row(1, 1..2))), tables(most, 2))
        assertEquals(
            listOf(
                listOf(row(0, 1..most), row(1, 1..most), row(2, 1..3)),
                // a row that ends before the part is not in it
                listOf(row(0, most + 1..2 * most), row(1, most + 1..most + 2)),
                listOf(row(0, 2 * most + 1..2 * most + 5)),
            ),
            tables(2 * most + 5, most + 2, 3),
        )
    }

    @Test
    fun malformedTablesKeepStrayContent() {
        // Content outside rows stays in document order (splitting the table); stray content in a row becomes a cell.
        val blocks = BlockBuilder.build("<table><p>stray</p><tr><td>a</td><div>loose</div></tr><td>orphan</td><tr><td>z</td></tr></table>")
        assertEquals(p(t("stray")), blocks[0])
        val table = blocks[1] as Block.Table
        assertEquals(listOf(Block.Table.Cell(false, listOf(p(t("a")))), Block.Table.Cell(false, listOf(p(t("loose"))))), table.rows.single().cells)
        assertEquals(p(t("orphan")), blocks[2])
        assertEquals(Block.Table(listOf(Block.Table.Row(listOf(Block.Table.Cell(false, listOf(p(t("z")))))))), blocks[3])
        assertEquals(emptyList(), BlockBuilder.build("<table></table>"))
    }

    @Test
    fun details() {
        // render-helper's sanitizer strips details/summary; the result is plain paragraphs.
        assertEquals(listOf(p(t("SpoilerHidden"))), build("details_sanitized"))
        assertEquals(
            listOf(Block.Details(listOf(t("Spoiler "), t("here", Mark.Bold)), listOf(p(t("Hidden "), t("text", Mark.Bold))))),
            BlockBuilder.build("<details><summary>Spoiler <b>here</b></summary>\n<p>Hidden <strong>text</strong></p></details>"),
        )
    }

    @Test
    fun rulesAndCode() {
        assertEquals(listOf(p(t("above")), Block.Rule, p(t("below"))), build("hr"))
        assertEquals(listOf(Block.Code("const x = 1 < 2 && \"a\";\n  indented()")), build("code_block"))
        assertEquals(listOf(Block.Code("four space\ncode")), build("code_indented"))
        assertEquals(listOf(Block.Code("a  b\n  c")), BlockBuilder.build("<pre><b>a  b</b>\n  c\n</pre>"))
    }

    @Test
    fun lists() {
        assertEquals(
            listOf(
                Block.ListBlock(
                    true, 1,
                    listOf(
                        listOf(p(t("First"))),
                        listOf(p(t("Second")), Block.ListBlock(false, 1, listOf(listOf(p(t("nested a"))), listOf(p(t("nested b")))))),
                        listOf(p(t("Third"))),
                    ),
                ),
            ),
            build("lists"),
        )
        assertEquals(listOf(Block.ListBlock(false, 1, listOf(listOf(p(t("one"))), listOf(p(t("two")), p(t("second para")))))), build("loose_list"))
        assertEquals(3, (build("ordered_start").single() as Block.ListBlock).start)
        assertEquals(5, (BlockBuilder.build("<ol start=\"5\"><li>five</li></ol>").single() as Block.ListBlock).start)
        // A nested list written without its li joins the item above.
        assertEquals(
            listOf(Block.ListBlock(false, 1, listOf(listOf(p(t("a")), Block.ListBlock(false, 1, listOf(listOf(p(t("b"))))))))),
            BlockBuilder.build("<ul><li>a</li><ul><li>b</li></ul></ul>"),
        )
        assertEquals(listOf(Block.ListBlock(false, 1, listOf(listOf(p(t("lone")))))), BlockBuilder.build("<li>lone</li>"))
    }

    @Test
    fun blockquotes() {
        assertEquals(
            listOf(Block.Quote(listOf(p(t("A quote"), Inline.LineBreak, t("over two lines")), Block.Quote(listOf(p(t("nested"))))))),
            build("blockquote"),
        )
    }

    @Test
    fun images() {
        assertEquals(listOf(Block.Image("https://images.ecency.com/p/abc.png", "alt text")), build("image"))
        assertEquals(
            listOf(Block.Image("https://images.ecency.com/p/MvwLKznkcWQJGJABp5CQ2bMLkt9toX2AC22ZwxyDQ?format=match&mode=fit", null)),
            build("image_bare"),
        )
        assertEquals(
            listOf(Block.Image("https://images.ecency.com/p/abc.png", "linked", LinkTarget.External("https://example.com/target"))),
            build("image_in_link"),
        )
        assertEquals(listOf(p(t("before")), Block.Image("https://images.ecency.com/p/mid.png", "mid"), p(t("after"))), build("image_in_text"))
        // An empty alt has no description. render-helper writes `![](url)` and `<img alt="">` as a bare `alt` (the
        // sanitizer) or as `alt="alt"` (the DOM serializer); the DOM parse reads a bare attribute as its own name.
        // Neither may become the image's screen reader label "alt".
        val src = "https://images.ecency.com/p/abc.png"
        assertEquals(
            listOf(Block.Image(src, null), Block.Image(src, null), Block.Image(src, "Alt")),
            BlockBuilder.build("<p dir=\"auto\"><img src=\"$src\" alt itemprop=\"image\" /></p><p dir=\"auto\"><img src=\"$src\" alt=\"alt\" /></p><p dir=\"auto\"><img src=\"$src\" alt=\"Alt\" /></p>"),
        )
        // An image inside an inline post link is a linked image, not a preview card.
        assertEquals(
            listOf(Block.Image(px("https://x.example/i.png"), null, LinkTarget.Post("alice", "b"))),
            BlockBuilder.build("<p><a class=\"markdown-post-link\" data-is-inline=\"true\" data-author=\"alice\" data-permlink=\"b\"><img src=\"https://x.example/i.png\" /></a></p>"),
        )
        // Text and an image in one link: the text links, the image opens the gallery (RN: only a lone image follows the link).
        val target = LinkTarget.External("https://x.example")
        assertEquals(
            listOf(p(Inline.Link(target, listOf(t("go")))), Block.Image(px("https://x.example/i.png"), null), p(Inline.Link(target, listOf(t("on"))))),
            BlockBuilder.build("<p><a class=\"markdown-external-link\" data-href=\"https://x.example\">go <img src=\"https://x.example/i.png\" /> on</a></p>"),
        )
        assertEquals(emptyList(), BlockBuilder.build("<p><img alt=\"no src\" /></p>"))
    }

    @Test
    fun spansAreFlattened() {
        assertEquals(listOf(p(t("span nested text"))), build("spans"))
    }

    @Test
    fun blockInsideInlineSplitsTheParagraph() {
        assertEquals(listOf(p(t("bold", Mark.Bold)), p(t("block in bold", Mark.Bold)), p(t("tail", Mark.Bold))), build("html_block_in_inline"))
        assertEquals(listOf(Block.Heading(2, listOf(t("Div in heading")), BlockStyle(phishy = true))), build("heading_with_div"))
    }

    @Test
    fun entitiesAndUnicode() {
        assertEquals(listOf(p(t("Fish & chips <tag>  nbsp ©"))), build("entities"))
        assertEquals(listOf(p(t("مرحبا بالعالم")), p(t("שלום עולם"))), build("rtl"))
    }

    @Test
    fun unknownTagsAndEmptyParagraphs() {
        assertEquals(listOf(p(t("Inside abbr custom"))), build("unknown_tags"))
        assertEquals(listOf(p(t("x "), t("y", Mark.Bold))), BlockBuilder.build("<section><custom-el>x <b>y</b></custom-el></section>"))
        assertEquals(listOf(p(t("text"))), build("empty_paragraphs"))
        assertEquals(emptyList(), BlockBuilder.build("<p> \n </p><p><br /></p><div></div><script>alert(1)</script>"))
    }

    @Test
    fun whitespaceAroundInlineBoundaries() {
        // As in a browser, the first space of a collapsed run survives and keeps its element's marks.
        assertEquals(listOf(p(t("a "), t("b ", Mark.Bold), t("c"))), BlockBuilder.build("<p>a <b> b </b> c</p>"))
        assertEquals(listOf(p(t("x"), Inline.LineBreak, t("y"))), BlockBuilder.build("<p>  x  <br />  y  <br /> </p>"))
        val link = LinkTarget.External("https://x.example")
        assertEquals(
            listOf(p(t("see "), Inline.Link(link, listOf(t("the "), t("link", Mark.Bold))), t("."))),
            BlockBuilder.build("<p>see <a class=\"markdown-external-link\" data-href=\"https://x.example\">the <b>link</b></a>.</p>"),
        )
    }

    @Test
    fun waveImageGridOnlyWhenAsked() {
        val img = { n: String -> Block.Image("https://images.ecency.com/p/$n.png", n) }
        assertEquals(listOf(img("a"), img("b"), img("c"), p(t("text")), img("d")), build("wave_images"))
        assertEquals(listOf(Block.ImageGrid(listOf(img("a"), img("b"), img("c"))), p(t("text")), img("d")), build("wave_images", waves = true))
        // Inside <center> too, as the RN app's regex runs over the whole body.
        val two = "<p><img src=\"https://x.example/1.png\" /></p>\n<p><img src=\"https://x.example/2.png\" /></p>"
        val grid = Block.ImageGrid(listOf(Block.Image(px("https://x.example/1.png"), null), Block.Image(px("https://x.example/2.png"), null)))
        assertEquals(listOf(Block.Container(listOf(grid), center)), BlockBuilder.build("<center>$two</center>", BuildOptions(waves = true)))
    }

    @Test
    fun neverThrows() {
        val nasty = listOf(
            "", "   ", "<", "<p>", "</p></div>", "<a", "<p><b>unclosed", "<<<>>>", "&#xFFFFFFFF;", "<table><tr><td>",
            "<ul><li><ol><li>", "<img src=>", "<a class=\"markdown-video-link\"></a>", "<div class=\"phishy\">" + "<div>".repeat(500) + "deep" + "</div>".repeat(501),
            "<b>".repeat(2000) + "deep text",
        )
        for (html in nasty) BlockBuilder.build(html)
        val deep = BlockBuilder.build("<div>".repeat(400) + "deep text" + "</div>".repeat(400))
        assertTrue(BlockText.of(deep).contains("deep text"))
    }

    @Test
    fun fixturePostRendersEveryKind() {
        val blocks = BlockBuilder.build(RenderFixtures.POST_HTML)
        assertEquals(Block.Heading(1, listOf(t("Heading"))), blocks[0])
        assertEquals(Block.Heading(2, listOf(t("Sub heading"))), blocks[1])
        assertEquals(Block.Rule, blocks[3])
        assertIs<Block.Quote>(blocks[4])
        assertTrue(blocks.none { it is Block.Container })
        assertEquals(3, blocks.count { it is Block.Image })
    }

    @Test
    fun sampleHtmlBuildsTheDemoPost() {
        val blocks = BlockBuilder.build(SampleHtml.POST)
        val kinds = mutableSetOf<String>()
        fun walk(b: Block) {
            kinds += b::class.simpleName!!
            when (b) {
                is Block.Container -> b.blocks.forEach(::walk)
                is Block.Quote -> b.blocks.forEach(::walk)
                is Block.ListBlock -> b.items.flatten().forEach(::walk)
                else -> {}
            }
        }
        blocks.forEach(::walk)
        for (k in listOf("Heading", "Paragraph", "Image", "ListBlock", "Quote", "Code", "Rule", "Table", "Video", "PostPreview")) {
            assertTrue(k in kinds, "missing $k in $kinds")
        }
    }

    @Test
    fun bodyImagesAlwaysLoadThroughTheProxy() {
        fun html(body: String) = BlockBuilder.build(body, BuildOptions())
        // through the whole pipeline: render-helper 2.5.45 (#1919) drops an author's class="no-replace" and proxies it
        val rendered = com.ecency.core.render.RenderHelper("https://images.ecency.com").renderPostBody("""<img class="no-replace" src="https://tracker.example/pixel.png">""", true)
        assertTrue("tracker.example/pixel.png" !in rendered && "no-replace" !in rendered, rendered)
        assertTrue(BlockBuilder.build(rendered, BuildOptions()).filterIsInstance<Block.Image>().all { it.src.startsWith("https://images.ecency.com/") }, rendered)
        // render-helper leaves class="no-replace" images unproxied, so an author could make every reader's device
        // fetch from their own server (the reader's IP); the app only loads images through the proxy
        val images = html("""<p><img class="no-replace" src="https://tracker.example/pixel.png" alt="x"></p>""")
            .filterIsInstance<Block.Image>()
        assertEquals(1, images.size)
        assertTrue(images.single().src.startsWith("https://images.ecency.com/"), images.single().src)
        // too long for the proxy: not loaded at all rather than fetched directly
        val long = "https://tracker.example/" + "a".repeat(2100) + ".png"
        assertTrue(html("""<p><img src="$long"></p>""").filterIsInstance<Block.Image>().none { !it.src.startsWith("https://images.ecency.com/") })
        // already proxied images are kept as they are
        assertEquals("https://images.ecency.com/p/abc.png", html("""<p><img src="https://images.ecency.com/p/abc.png"></p>""").filterIsInstance<Block.Image>().single().src)
    }
}
