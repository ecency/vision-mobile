package com.ecency.core.render.markdown

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Chat's inline marks against remarkable and simpleMarkdownToHTML (ChatInlineFixtures). */
class ChatInlineTest {
    @Test
    fun everyCaseMatchesTheOracle() {
        for (case in ChatInlineFixtures.cases) {
            val expected = case.runs.map { InlineRun(it.text, it.bold, it.italic, it.strike, it.code) }
            assertEquals(expected, ChatInline.runs(case.input), "runs of <${case.input}>")
        }
    }

    /** Blank lines part the paragraphs of a message. */
    @Test
    fun blankLinesPartParagraphs() {
        for (blank in listOf("\n\n", "\n \t\n", "\n\n \n\n")) {
            assertEquals(listOf(InlineRun("**a$blank"), InlineRun("b", bold = true), InlineRun("${blank}c")), ChatInline.runs("**a$blank**b**${blank}c"))
        }
        // a line with text is no blank line, nor are the spaces after the last line break
        assertEquals(listOf(InlineRun("a\nb", italic = true), InlineRun("\n  ")), ChatInline.runs("*a\nb*\n  "))
    }

    /** The marks of a render share a budget (render-helper 2.6.3), those in all paragraphs of a message too. */
    @Test
    fun theParagraphsOfAMessageAreOneRender() {
        val readers = listOf<(String, Env) -> List<InlineRun>>(
            ChatInline::runs, { text, env -> ChatBlocks.parse(text, env).flatMap { (it as MdBlock.Paragraph).runs } },
        )
        for (read in readers) {
            val bold = listOf(0, 2_000_000).map { used -> read("*a b\n\n**c**", Env(0).also { it.wastedSteps = used.toDouble() }).count { it.bold } }
            assertEquals(listOf(1, 0), bold)
        }
    }

    @Test
    fun theFixturesCoverTheEdgeCases() {
        val inputs = ChatInlineFixtures.cases.map { it.input }.toSet()
        for (must in listOf("snake_case_name", "!ban <user> [30d]", "`*a*`", "\\*not italic\\*", "**a\n\nb**", "a*b*c")) {
            assertTrue(must in inputs, must)
        }
        assertTrue(ChatInlineFixtures.cases.size > 300)
    }
}
