package com.ecency.core.app

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/** Markup taken out of a post's raw text for the reading time, Listen, "Read next" and a short's caption. */
class MarkupScanTest {
    /** Each scan against the pattern it stands for (RN's own ones). */
    @Test
    fun theScansFindWhatThePatternsFind() {
        val speak = Regex("""(?:https?://)?(?:play\.)?3speak""")
        val pairs = listOf<Triple<Regex, String, (String) -> String>>(
            Triple(Regex("""<!--[\s\S]*?-->"""), "") { MarkupScan.spans(it, "<!--", "-->", "") },
            Triple(Regex("""<[^>]*>"""), " ") { MarkupScan.spans(it, "<", ">", " ") },
            Triple(Regex("""<[^>]+>"""), " ") { MarkupScan.spans(it, "<", ">", " ", min = 1) },
            Triple(Regex("""!\[.*?\]\(.*?\)"""), "") { MarkupScan.withoutPictures(it) },
            Triple(Regex("""!\[[^\]]*\]\([^)]*\)"""), " ") { text -> MarkupScan.links(text, "![") { " " } },
            Triple(Regex("""\[([^\]]*)\]\([^)]*\)"""), "$1") { text -> MarkupScan.links(text) { it } },
            Triple(Regex("""\[([^\]]+)\]\([^)]+\)"""), "$1") { text -> MarkupScan.links(text, min = 1) { it } },
            Triple(Regex("""\[[^\]]*\]\((?:https?://)?(?:play\.)?3speak[^)]*\)"""), " ") { text -> MarkupScan.links(text, address = speak) { " " } },
        )
        val tokens = listOf("[", "[", "]", "](", "](", ")", ")", "!", "![", "![", "<", ">", "<!--", "-->", "--", "a", "b", " ", "\n", "3speak", "https://", "play.")
        val random = Random(17)
        repeat(60_000) {
            val text = buildString { repeat(random.nextInt(1, 14)) { append(tokens[random.nextInt(tokens.size)]) } }
            for ((pattern, with, scan) in pairs) assertEquals(text.replace(pattern, with), scan(text), "$pattern in ${text.replace("\n", "\\n")}")
        }
    }
}
