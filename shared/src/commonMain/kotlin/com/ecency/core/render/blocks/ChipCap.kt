package com.ecency.core.render.blocks

/**
 * The most `@user` / `#tag` chips one paragraph draws. Each chip is an inline attachment (iOS TextKit, Compose
 * placeholders) with its own avatar load, and a post that tags thousands of accounts in one paragraph (2,257 in the
 * report) held the main thread for seconds laying them out. Past this many, they draw as plain links instead.
 */
const val MAX_PARAGRAPH_CHIPS = 100

/**
 * The most links one paragraph draws. Compose restyles every annotation of the text once per styled link
 * (`TextLinkScope.replaceStyle` -> `AnnotatedString.mapAnnotations`), so thousands of links in one paragraph is
 * quadratic work on the main thread: Sentry ECENCY-MOBILE-42G, an Android ANR on the 2,257-mention paragraph once its
 * chips had become links. Past this many, the rest of the paragraph's links, mentions and tags draw as their text.
 */
const val MAX_PARAGRAPH_LINKS = 100

/**
 * [inlines] as drawn: past [MAX_PARAGRAPH_CHIPS] chips, every mention and tag is a link with its `@user` / `#tag` text;
 * past [MAX_PARAGRAPH_LINKS] links, the rest are their text. The plain text never changes.
 */
fun chipsCapped(inlines: List<Inline>): List<Inline> {
    fun chips(list: List<Inline>): Int = list.sumOf { inline ->
        when (inline) {
            is Inline.Mention, is Inline.Tag -> 1
            is Inline.Link -> chips(inline.children)
            else -> 0
        }
    }
    val chipCount = chips(inlines)
    val chipsAsLinks = chipCount > MAX_PARAGRAPH_CHIPS
    // links as drawn: the paragraph's own, plus a link per chip outside a link once chips draw as links
    val linkCount = inlines.count { it is Inline.Link } + if (chipsAsLinks) inlines.count { it is Inline.Mention || it is Inline.Tag } else 0
    if (!chipsAsLinks && linkCount <= MAX_PARAGRAPH_LINKS) return inlines

    // inside a link a chip is that link's text (once chips draw as links)
    fun inLink(inline: Inline): Inline = when (inline) {
        is Inline.Mention -> if (chipsAsLinks) Inline.Text("@${inline.author}") else inline
        is Inline.Tag -> if (chipsAsLinks) Inline.Text("#${inline.tag}") else inline
        is Inline.Link -> Inline.Link(inline.target, inline.children.map(::inLink))
        else -> inline
    }
    // past the link cap: a link becomes its children, flattened; a chip stays a chip only below the chip cap
    fun unlinked(inline: Inline): List<Inline> = when (inline) {
        is Inline.Link -> inline.children.flatMap(::unlinked)
        else -> listOf(inLink(inline))
    }
    var links = 0
    val out = ArrayList<Inline>(inlines.size)
    for (inline in inlines) when (inline) {
        is Inline.Mention, is Inline.Tag ->
            if (!chipsAsLinks) out += inline
            else if (links < MAX_PARAGRAPH_LINKS) {
                links++
                val target = when (inline) {
                    is Inline.Mention -> LinkTarget.Author(inline.author)
                    else -> (inline as Inline.Tag).let { LinkTarget.Tag(it.tag, it.filter) }
                }
                out += Inline.Link(target, listOf(inLink(inline)))
            } else out += inLink(inline)
        is Inline.Link ->
            if (links < MAX_PARAGRAPH_LINKS) {
                links++
                out += inLink(inline)
            } else out += unlinked(inline)
        else -> out += inline
    }
    return out
}
