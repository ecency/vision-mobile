package com.ecency.core.render.blocks

/**
 * The most `@user` / `#tag` chips one paragraph draws. Each chip is an inline attachment (iOS TextKit, Compose
 * placeholders) with its own avatar load, and a post that tags thousands of accounts in one paragraph (2,257 in the
 * report) held the main thread for seconds laying them out. Past this many, they draw as plain links instead.
 *
 * It also bounds those links: Compose styles each `LinkAnnotation` by walking every annotation of the text, so 2,257
 * links cost millions of range comparisons on the main thread (Sentry ECENCY-MOBILE-42A, Android ANR in
 * `TextLinkScope.replaceStyle`). Past the cap, only the first [MAX_PARAGRAPH_CHIPS] mentions and tags become links.
 */
const val MAX_PARAGRAPH_CHIPS = 100

/**
 * [inlines] as drawn: past [MAX_PARAGRAPH_CHIPS] chips, the first [MAX_PARAGRAPH_CHIPS] mentions and tags are links
 * with their `@user` / `#tag` text and the rest are that text alone, so a paragraph never gains more links than the cap.
 */
fun chipsCapped(inlines: List<Inline>): List<Inline> {
    fun count(list: List<Inline>): Int = list.sumOf { inline ->
        when (inline) {
            is Inline.Mention, is Inline.Tag -> 1
            is Inline.Link -> count(inline.children)
            else -> 0
        }
    }
    if (count(inlines) <= MAX_PARAGRAPH_CHIPS) return inlines
    // inside a link a chip is that link's text; elsewhere a link of its own, while the cap allows
    fun text(inline: Inline): Inline = when (inline) {
        is Inline.Mention -> Inline.Text("@${inline.author}")
        is Inline.Tag -> Inline.Text("#${inline.tag}")
        is Inline.Link -> Inline.Link(inline.target, inline.children.map(::text))
        else -> inline
    }
    var links = 0
    fun linked(target: LinkTarget, inline: Inline): Inline =
        if (links < MAX_PARAGRAPH_CHIPS) { links++; Inline.Link(target, listOf(text(inline))) } else text(inline)
    return inlines.map { inline ->
        when (inline) {
            is Inline.Mention -> linked(LinkTarget.Author(inline.author), inline)
            is Inline.Tag -> linked(LinkTarget.Tag(inline.tag, inline.filter), inline)
            else -> text(inline)
        }
    }
}
