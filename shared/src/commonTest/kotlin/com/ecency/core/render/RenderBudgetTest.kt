package com.ecency.core.render

import com.ecency.core.render.dom.DomParseException
import com.ecency.core.render.dom.XmlDomParser
import com.ecency.core.render.dom.tagBudget
import com.ecency.core.render.markdown.AbbrMatcher
import com.ecency.core.render.markdown.BlockParser
import com.ecency.core.render.markdown.CoreRules
import com.ecency.core.render.markdown.Env
import com.ecency.core.render.markdown.InlineParser
import com.ecency.core.render.markdown.InlineRules
import com.ecency.core.render.markdown.Renderer
import com.ecency.core.render.markdown.StateInline
import com.ecency.core.render.markdown.Token
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** What one render may read and write (README "Budgets of one render"), with budgets as small as the texts. */
class RenderBudgetTest {
    private val parser = InlineParser()

    /** The kinds of the parts [text] is read as. */
    private fun kinds(text: String, env: Env): List<String> = ArrayList<Token>().also { parser.parse(text, env, it) }.map { it.type }

    private fun left(env: Env): Int = generateSequence { if (env.spend()) 1 else null }.count()

    @Test
    fun aTextHasABudgetInStepWithItsLength() {
        assertEquals(listOf(2_000_000, 2_000_640), listOf(0, 10).map { left(Env(it)) })
        assertEquals(listOf(4_096L, 4_496L), listOf(0, 100).map(::tagBudget))
    }

    /** What is read in search of an end is paid for, also when there is none. */
    @Test
    fun whatIsReadIsPaidFor() {
        val tag = { state: StateInline -> InlineRules.htmltag(state, silent = false) }
        val reads = mapOf<String, Triple<String, String, (StateInline) -> Any>>(
            "label" to Triple("[", "&") { parser.paidLinkLabel(it, 0) },
            "destination" to Triple("<", "&") { InlineRules.parseLinkDestination(it, 0) },
            "title" to Triple("\"", "&") { InlineRules.parseLinkTitle(it, 0) },
            "note" to Triple("[^", "&") { InlineRules.footnoteRef(it, silent = false) },
            "open tag" to Triple("<a", " b", tag),
            "quoted value" to Triple("<a b=\"", "&", tag),
            "closing tag" to Triple("</a", "b", tag),
            "processing" to Triple("<?", "&", tag),
            "comment" to Triple("<!--", "&", tag),
            "declaration" to Triple("<!A ", "&", tag),
            "character data" to Triple("<![CDATA[", "&", tag),
        )
        val free = reads.filterValues { (start, rest, read) ->
            fun cost(times: Int): Int {
                val env = Env(0, 1_000).also { it.footnotesStarted = true; it.footnoteRefs = HashMap() }
                read(StateInline(start + rest.repeat(times), parser, env, ArrayList()))
                return 1_000 - left(env)
            }
            cost(30) - cost(10) < 20 * rest.length
        }
        assertEquals(emptySet(), free.keys)
    }

    @Test
    fun withNothingLeftATextStaysAsTyped() {
        fun read(steps: Long) = listOf("[a](/b)", "![a](/b)", "[a]", "<b>", "[^1]").filter { text ->
            val env = Env(0, steps).also { it.references["A"] = "/b" to ""; it.footnotesStarted = true; it.footnoteRefs = hashMapOf("1" to -1) }
            kinds(text, env) != listOf("text")
        }
        assertEquals(listOf(5, 0), listOf(1_000L, -1L).map { read(it).size }, "${read(-1)}")
    }

    /** Each use of a definition is paid for by the characters it adds to the page. */
    @Test
    fun aDefinitionIsPaidForAtEachUse() {
        fun uses(href: String, title: String): Int {
            val env = Env(0, 200).also { it.references["A"] = href to title }
            return generateSequence { env.reference("a") }.count()
        }
        assertEquals(listOf(2, 2, 2), listOf(uses("/123456789", ""), uses("", "0123456789"), uses("", "\"\"")))
    }

    @Test
    fun anAbbreviationIsPaidForAtEachUse() {
        fun marked(steps: Long): Int {
            val env = Env(0, steps).also { it.abbreviations = linkedMapOf("HF" to "Hard fork") }
            val line = Token.inline("", 0).also { it.children.add(Token("text", 0, "HF, HF, HF, HF")) }
            CoreRules.abbr2(listOf(line), env)
            return line.children.count { it.type == "abbr_open" }
        }
        assertEquals(listOf(0, 2, 4), listOf(50L, 200L, 1_000L).map(::marked))
    }

    @Test
    fun everyAbbreviationAWordIsComparedWithIsPaidFor() {
        val labels = (List(20) { "x$it" } + "c").associateWith { "title" }
        assertEquals(listOf(null, "c"), listOf(10L, 1_000L).map { AbbrMatcher(labels, Env(0, it)).exec("a b c", 0)?.label })
    }

    private val marks = mapOf(
        "*a*" to "em_open", "**a**" to "strong_open", "~~a~~" to "del_open", "++a++" to "ins_open", "==a==" to "mark_open", "^[a]" to "footnote_ref",
        "`a`" to "code", "[a](/b)" to "link_open", "![a](/b)" to "image", "[^1]" to "footnote_ref", "<b>" to "htmltag",
    )

    private fun noted(env: Env = Env(0)) = env.also { it.footnotesStarted = true; it.footnoteRefs = hashMapOf("1" to -1) }

    /** As in render-helper: the marks that stay open share a budget. */
    @Test
    fun openMarksShareABudget() {
        fun read(wasted: Double) = marks.filter { (text, kind) -> kind in kinds(text, noted().also { it.wastedSteps = wasted }) }.keys
        // a few steps are for the rules that look at a note's mark before its own
        assertEquals(listOf(marks.keys, emptySet()), listOf(1_999_990.0, 2_000_001.0).map(::read))
    }

    /** The counts of render-helper's own `boundedMarks`: a step, or 16 characters read on from a mark that is none. */
    @Test
    fun aMarkThatIsNoneCountsWhatItsRuleRead() {
        val counts = mapOf(
            "*a b" to 1.0, "`a b" to 0.1875, "[^a b" to 2.625, "<a b" to 0.25, "<a \"b" to 0.3125, "<!a b" to 0.3125, "</a b" to 0.0,
            "[a b" to 1.25, "[a](b" to 1.3125, "[a](<b" to 2.625, "![a](b" to 2.6875, "a b" to 0.0,
        )
        assertEquals(counts, counts.mapValues { (text, _) -> noted().also { kinds(text, it) }.wastedSteps })
    }

    /** A definition copied into the page costs its characters eight times, and a picture made of it 1,000 steps more. */
    @Test
    fun aDefinitionCopiedIntoThePageCounts() {
        fun wasted(text: String) = Env(0).also { it.references["A"] = "/1234567" to "89"; kinds(text, it) }.wastedSteps
        assertEquals(listOf(7 * 8.0, 6 * 8.0 + 1_000, 0.0), listOf("[a]", "![a]", "[a](/12345678)").map(::wasted))
        val line = Token.inline("", 0).also { it.children.add(Token("text", 0, "HF")) }
        fun abbreviated(wasted: Double) = Env(0).also { it.abbreviations = linkedMapOf("HF" to "Hard fork"); it.wastedSteps = wasted; CoreRules.abbr2(listOf(line), it) }
        assertEquals(listOf(72.0, 2_000_001.0), listOf(0.0, 2_000_001.0).map { abbreviated(it).wastedSteps })
    }

    @Test
    fun aRenderHasALimitedNumberOfInlineNotes() {
        assertEquals(listOf(listOf("footnote_ref"), listOf("text")), listOf(999, 1_000).map { notes -> kinds("^[a]", Env(0).also { it.inlineNotes = notes }) })
        assertEquals(1, Env(0).also { kinds("*^[a]*", it) }.inlineNotes, "a note inside a mark counts once")
    }

    @Test
    fun aRenderHasALimitedNumberOfUsesOfNotes() {
        assertEquals(listOf(listOf("footnote_ref"), listOf("text")), listOf(1_999, 2_000).map { uses -> kinds("[^1]", noted().also { it.noteUses = uses }) })
        assertEquals(1, noted().also { kinds("*[^1]*", it) }.noteUses, "a use inside a mark counts once")
    }

    /** 20 levels of links and notes hold no more marks, as in render-helper. */
    @Test
    fun noMarkStandsDeeperThanTheNestingLimit() {
        fun read(level: Int) = marks.filter { (text, kind) ->
            val tokens = ArrayList<Token>()
            parser.tokenize(StateInline(text, parser, noted(), tokens).also { it.linkLevel = level })
            tokens.any { it.type == kind }
        }.keys
        assertEquals(listOf(marks.keys, emptySet()), listOf(19, 20).map(::read))
    }

    @Test
    fun theQuotesOfARenderLookAheadOnlySoFar() {
        fun quotes(text: String, env: Env) = ArrayList<Token>().also { BlockParser().parse(text, parser, env, it) }.count { it.type == "blockquote_open" }
        assertEquals(listOf(1, 2), listOf(500_000, 500_001).map { lines -> quotes("> a\n> b", Env(0).also { it.linesAhead = lines }) })
        assertEquals(listOf(0, 3), listOf("> a\nb\nc\nd", "> # a\nb\nc\nd").map { text -> Env(0).also { quotes(text, it) }.linesAhead }, "lines that are not the quote's")
    }

    @Test
    fun aPageHasALimitedLength() {
        fun page(length: Int) = Renderer.render(listOf(Token("fence", 0, "a".repeat(length)), Token("hr")))
        assertTrue(page(1_900_000).endsWith("<hr>\n"))
        assertEquals("page too long", assertFailsWith<IllegalStateException> { page(2_000_000) }.message)
    }

    /** The `<` of a tag without an end is text, up to so many of them; one that starts no name is always. */
    @Test
    fun theHtmlParserTakesALimitedNumberOfTagsWithoutAnEnd() {
        fun read(tags: Double) = XmlDomParser.parse("<p>1 < 2 <a =3 <b =4</p>", tags).documentElement!!.textContent
        assertEquals("1 < 2 <a =3 <b =4", read(2.0))
        assertFailsWith<DomParseException> { read(1.9) }
    }

    @Test
    fun aCardsPictureSearchHasABudgetForTagsToo() {
        assertEquals(listOf(true, false), listOf(4L, 3L).map { CatchPostImage.OpenTags("<a b>", it).end(0) == 4 })
    }

    /** The search takes the budget of its text itself. */
    @Test
    fun aCardsPictureSearchTakesTheBudgetOfItsText() {
        val tags = CatchPostImage.OpenTags("<a")
        assertEquals(4_104, generateSequence { tags.end(0) }.take(5_000).takeWhile { it == -1 }.count())
    }
}
