package com.ecency.app

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.text.TextLayoutResult

/** Texts inside the node tagged [tag]. */
fun textsIn(tag: String): SemanticsMatcher =
    (hasAnyAncestor(hasTestTag(tag)) or hasTestTag(tag)) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Text)

/** Scripts that wrap between letters by design (no spaces between words): a break there is no fault. */
private val LETTER_WRAPPING_SCRIPTS = setOf(
    Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA,
    Character.UnicodeScript.HANGUL, Character.UnicodeScript.THAI, Character.UnicodeScript.LAO,
    Character.UnicodeScript.KHMER, Character.UnicodeScript.MYANMAR, Character.UnicodeScript.TIBETAN,
)

private fun Char.wrapsBetweenLetters() = Character.UnicodeScript.of(code) in LETTER_WRAPPING_SCRIPTS

/**
 * The lines of [matcher]'s texts that end inside a word (a letter or digit on both sides of the break). At a large
 * font scale a label given less width than one of its words is broken mid-word, down to a letter a line (reader
 * report, 4.0.0: "PORCE / NTAJE", "Españo / l", a squeezed "Escuchar" one letter a line). Not a fault: scripts that
 * wrap between letters (Chinese, Japanese, Thai...), and a word wider than three quarters of the window (a long
 * address in a post), which no layout could keep whole. Needs `GraphicsMode.Mode.NATIVE`, where Robolectric measures
 * text as the device does.
 */
fun ComposeTestRule.midWordBreaks(matcher: SemanticsMatcher): List<String> {
    val found = mutableListOf<String>()
    val window = onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes().firstOrNull()?.let { node ->
        generateSequence(node) { it.parent }.last().size.width
    } ?: return found
    onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes().forEach { node ->
        val layout = node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action ?: return@forEach
        val results = mutableListOf<TextLayoutResult>()
        if (layout(results) != true) return@forEach
        results.forEach { r ->
            val text = r.layoutInput.text.text
            for (line in 0 until r.lineCount - 1) {
                val end = r.getLineEnd(line)
                if (end <= 0 || end >= text.length) continue
                val before = text[end - 1]
                val after = text[end]
                if (!before.isLetterOrDigit() || !after.isLetterOrDigit()) continue
                if (before.wrapsBetweenLetters() || after.wrapsBetweenLetters()) continue
                // the whole word, from the whitespace before it to the whitespace after it (a newline too): its
                // letters' boxes on whatever lines
                val start = (end - 1 downTo 0).firstOrNull { text[it].isWhitespace() }?.plus(1) ?: 0
                val stop = (end until text.length).firstOrNull { text[it].isWhitespace() } ?: text.length
                val width = (start until stop).sumOf { r.getBoundingBox(it).width.toDouble() }
                if (width > window * 0.75f) continue
                found += "\"$text\" breaks after \"${text.substring(r.getLineStart(line), end)}\""
            }
        }
    }
    return found
}
