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

/**
 * The lines of [matcher]'s texts that end inside a word (a letter or digit on both sides of the break). At a large
 * font scale a label given less width than one of its words is broken mid-word, down to a letter a line (reader
 * report, 4.0.0: "PORCE / NTAJE", "Españo / l", a squeezed "Escuchar" one letter a line). Needs
 * `GraphicsMode.Mode.NATIVE`, where Robolectric measures text as the device does.
 */
fun ComposeTestRule.midWordBreaks(matcher: SemanticsMatcher): List<String> {
    val found = mutableListOf<String>()
    onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes().forEach { node ->
        val layout = node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action ?: return@forEach
        val results = mutableListOf<TextLayoutResult>()
        layout(results)
        results.forEach { r ->
            val text = r.layoutInput.text.text
            for (line in 0 until r.lineCount - 1) {
                val end = r.getLineEnd(line)
                if (end <= 0 || end >= text.length) continue
                if (text[end - 1].isLetterOrDigit() && text[end].isLetterOrDigit()) {
                    found += "\"$text\" breaks after \"${text.substring(r.getLineStart(line), end)}\""
                }
            }
        }
    }
    return found
}
