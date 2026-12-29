package com.ecency.core.render.blocks

/**
 * The most `@user` / `#tag` chips one paragraph draws. Each chip is an inline attachment (iOS TextKit, Compose
 * placeholders) with its own avatar load, and a post that tags thousands of accounts in one paragraph (2,257 in the
 * report) held the main thread for seconds laying them out. Past this many, they draw as plain links instead.
 */
const val MAX_PARAGRAPH_CHIPS = 100

/**
 * The most pieces of one paragraph that draw in a style of their own (bold, italic, code); the ones after them are
 * plain. Far more than any post uses, and few enough for the text layout, which runs on the main thread.
 */
const val MAX_PARAGRAPH_STYLES = 500

/** [inlines] as both apps draw them: within [MAX_PARAGRAPH_CHIPS] and [MAX_PARAGRAPH_STYLES]. */
fun drawnInlines(inlines: List<Inline>): List<Inline> = stylesCapped(chipsCapped(inlines))

private fun count(list: List<Inline>, which: (Inline) -> Boolean): Int =
    list.sumOf { if (it is Inline.Link) count(it.children, which) else if (which(it)) 1 else 0 }

/** Past [MAX_PARAGRAPH_STYLES] styled pieces the rest are plain text; a link stays a link. */
private fun stylesCapped(inlines: List<Inline>): List<Inline> {
    fun isStyled(inline: Inline) = inline is Inline.Text && inline.marks.isNotEmpty()
    if (count(inlines, ::isStyled) <= MAX_PARAGRAPH_STYLES) return inlines
    var left = MAX_PARAGRAPH_STYLES
    fun capped(inline: Inline): Inline = when {
        inline is Inline.Link -> Inline.Link(inline.target, inline.children.map(::capped))
        inline is Inline.Text && isStyled(inline) && --left < 0 -> Inline.Text(inline.text)
        else -> inline
    }
    return inlines.map(::capped)
}

/** [inlines] as drawn: past [MAX_PARAGRAPH_CHIPS] chips, every mention and tag is a link with its `@user` / `#tag` text. */
internal fun chipsCapped(inlines: List<Inline>): List<Inline> {
    if (count(inlines) { it is Inline.Mention || it is Inline.Tag } <= MAX_PARAGRAPH_CHIPS) return inlines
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
