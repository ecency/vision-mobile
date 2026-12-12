package com.ecency.core.render.blocks

/**
 * The most `@user` / `#tag` chips one paragraph draws. Each chip is an inline attachment (iOS TextKit, Compose
 * placeholders) with its own avatar load, and a post that tags thousands of accounts in one paragraph (2,257 in the
 * report) held the main thread for seconds laying them out. Past this many, they draw as plain links instead.
 */
const val MAX_PARAGRAPH_CHIPS = 100

/** [inlines] as drawn: past [MAX_PARAGRAPH_CHIPS] chips, every mention and tag is a link with its `@user` / `#tag` text. */
fun chipsCapped(inlines: List<Inline>): List<Inline> {
    fun count(list: List<Inline>): Int = list.sumOf { inline ->
        when (inline) {
            is Inline.Mention, is Inline.Tag -> 1
            is Inline.Link -> count(inline.children)
            else -> 0
        }
    }
    if (count(inlines) <= MAX_PARAGRAPH_CHIPS) return inlines
    // inside a link a chip is that link's text; elsewhere a link of its own
    fun text(inline: Inline): Inline = when (inline) {
        is Inline.Mention -> Inline.Text("@${inline.author}")
        is Inline.Tag -> Inline.Text("#${inline.tag}")
        is Inline.Link -> Inline.Link(inline.target, inline.children.map(::text))
        else -> inline
    }
    return inlines.map { inline ->
        when (inline) {
            is Inline.Mention -> Inline.Link(LinkTarget.Author(inline.author), listOf(text(inline)))
            is Inline.Tag -> Inline.Link(LinkTarget.Tag(inline.tag, inline.filter), listOf(text(inline)))
            else -> text(inline)
        }
    }
}
