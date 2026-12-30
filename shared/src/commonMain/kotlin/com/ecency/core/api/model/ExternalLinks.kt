package com.ecency.core.api.model

import com.ecency.core.render.js.Js

/**
 * SDK `external-links.ts`: whether a body links out of the Hive/Ecency ecosystem. Pictures do not count, however they
 * are written: every renderer shows them. Read by hand in passes from left to right (the SDK uses regexes), so the
 * work grows with the body's length and nothing else.
 */
internal object ExternalLinks {
    private val INTERNAL_HOSTS = listOf(
        "ecency.com", "ecency.app", "hive.blog", "hive.io", "hiveblocks.com", "peakd.com", "snapie.io",
        "hivesuite.app", "leofinance.io", "inleo.io", "3speak.tv", "d.buzz", "waivio.com",
    )
    private val IMAGE_HOSTS = listOf(
        "imgur.com", "images.hive.blog", "files.peakd.com", "i.ecency.com", "images.ecency.com",
        "steemitimages.com", "cdn.steemitimages.com", "media.giphy.com",
    )
    private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "gif", "webp", "svg", "bmp", "avif")
    private const val TRAILING_PUNCT = ".,;:!?'\""

    fun has(body: String): Boolean {
        // an address is "//host...", with a scheme or without
        if ("//" !in body) return false
        val text = withoutSelfLinks(withoutImages(body))
        return hasAddress(text) || hasTextLink(text) || hasTextAnchor(text)
    }

    /** An address anywhere in [text]. One that names a picture is shown as the picture; only its path says so. */
    private fun hasAddress(text: String): Boolean {
        var at = text.indexOf("//")
        while (at >= 0) {
            val end = text.skip(at + 2, ::isAddressChar)
            val address = text.substring(at + 2, end)
            val path = address.trimEnd { it in TRAILING_PUNCT }.substringBefore('?').substringBefore('#')
            if (path.substringAfterLast('.', "").lowercase() !in IMAGE_EXTENSIONS && isOutbound(address)) return true
            at = text.indexOf("//", end)
        }
        return false
    }

    /** `[text](address)`: the reader sees the text, so it is a link whatever the address ends in. Read from the label's end, as a label may hold brackets. */
    private fun hasTextLink(text: String): Boolean {
        var at = text.indexOf("](")
        while (at >= 0) {
            var last = at - 1
            while (last >= 0 && Js.isSpace(text[last])) last--
            if (last >= 0 && text[last] != '[') {
                var start = text.skip(at + 2, Js::isSpace)
                if (text.getOrNull(start) == '<') start++
                if (isOutbound(address(text, start, ::isAddressChar))) return true
            }
            at = text.indexOf("](", at + 2)
        }
        return false
    }

    /** The same for an `<a>` with text before anything but inline markup. */
    private fun hasTextAnchor(text: String): Boolean {
        var at = text.indexOf('<')
        while (at >= 0) {
            val end = if (isTag(text, at + 1, "a") && text.getOrNull(at + 2)?.let(Js::isSpace) == true) text.skip(at + 2, ::isTagChar) else -1
            if (end > 0 && text.getOrNull(end) == '>' && startsWithText(text, end + 1) && isOutbound(href(text.substring(at + 2, end)))) return true
            at = text.indexOf('<', at + 1)
        }
        return false
    }

    /** Text comes at [from], after whitespace and any tag but a link or a picture. */
    private fun startsWithText(text: String, from: Int): Boolean {
        var i = from
        while (true) {
            i = text.skip(i, Js::isSpace)
            if (text.getOrNull(i) != '<') return i < text.length
            val name = if (text.getOrNull(i + 1) == '/') i + 2 else i + 1
            if (isTag(text, name, "a") || isTag(text, name, "img")) return false
            i = text.skip(i + 1, ::isTagChar)
            if (text.getOrNull(i) != '>') return false
            i++
        }
    }

    /** The address in the `href` of a tag's [attributes], or "". */
    private fun href(attributes: String): String {
        var at = attributes.indexOf("href", ignoreCase = true)
        while (at >= 0) {
            var i = attributes.skip(at + 4, Js::isSpace)
            if (at > 0 && Js.isSpace(attributes[at - 1]) && attributes.getOrNull(i) == '=') {
                i = attributes.skip(i + 1, Js::isSpace)
                if (attributes.getOrNull(i).let { it == '"' || it == '\'' }) i++
                address(attributes, i) { !Js.isSpace(it) && it !in "\"'<>" }.ifEmpty { null }?.let { return it }
            }
            at = attributes.indexOf("href", at + 4, ignoreCase = true)
        }
        return ""
    }

    /** The address that starts at [from], without its `https://`, `http://` or `//`; "" when none does. */
    private fun address(text: String, from: Int, isPart: (Char) -> Boolean): String {
        val start = afterSlashes(text, from, ignoreCase = true)
        return if (start < 0) "" else text.substring(start, text.skip(start, isPart))
    }

    /** Where the host of an address starting at [from] begins, or -1. */
    private fun afterSlashes(text: String, from: Int, ignoreCase: Boolean): Int {
        val slashes = from + (SCHEMES.firstOrNull { text.startsWith(it, from, ignoreCase) }?.length ?: 0)
        return if (text.startsWith("//", slashes)) slashes + 2 else -1
    }

    private val SCHEMES = listOf("https:", "http:")

    /** [address] (what follows its `//`) leaves the ecosystem. The punctuation of the sentence around it is not part of it. */
    private fun isOutbound(address: String): Boolean {
        val host = address.trimEnd { it in TRAILING_PUNCT }.takeWhile { it != '/' && it != '?' && it != '#' }.lowercase().removePrefix("www.")
        fun matches(h: String) = host == h || host.endsWith(".$h")
        // without a dot it is no domain (a stray "//something")
        return '.' in host && INTERNAL_HOSTS.none(::matches) && IMAGE_HOSTS.none(::matches)
    }

    // ---- pictures ----

    /**
     * [body] without its embedded pictures: only what every renderer reads as one. With an escaped `!`, a blank line in the
     * label, a space in the address or a broken tag the reader gets a link instead.
     */
    private fun withoutImages(body: String): String {
        val out = StringBuilder(body.length)
        var i = 0
        while (i < body.length) {
            val end = when (body[i]) {
                '!' -> markdownImageEnd(body, i)
                '<' -> imageTagEnd(body, i)
                else -> -1
            }
            if (end > 0) {
                out.append(' ')
                i = end
                continue
            }
            // an escape keeps the character after it from opening anything
            if (body[i] == '\\' && i + 1 < body.length) out.append(body[i++])
            out.append(body[i++])
        }
        return out.toString()
    }

    /** The end of `![label](address "title")` at [at], or -1. */
    private fun markdownImageEnd(s: String, at: Int): Int {
        if (s.getOrNull(at + 1) != '[') return -1
        val label = labelEnd(s, at + 2)
        if (label < 0 || s.getOrNull(label + 1) != '(') return -1
        val start = s.skip(label + 2, Js::isSpace)
        val inAngles = s.getOrNull(start) == '<'
        val first = if (inAngles) start + 1 else start
        var end = targetEnd(s, first)
        if (end == first || inAngles && s.getOrNull(end) != '>') return -1
        if (inAngles) end++
        var i = s.skip(end, Js::isSpace)
        if (i > end) titleEnd(s, i)?.let { i = s.skip(it, Js::isSpace) }
        return if (s.getOrNull(i) == ')') i + 1 else -1
    }

    /** The `]` that closes a label starting at [from]: two levels of brackets may stand in it, a blank line may not. */
    private fun labelEnd(s: String, from: Int): Int {
        var i = from
        while (i < s.length) when (s[i]) {
            ']' -> return i
            '[' -> i = bracketsEnd(s, i, nested = 1).also { if (it < 0) return -1 }
            '\n' -> {
                i++
                if (s.getOrNull(s.skip(i) { it != '\n' && Js.isSpace(it) }) == '\n') return -1
            }
            else -> i++
        }
        return -1
    }

    /** After the `]` of the brackets at [at], which stand on one line and hold [nested] more levels; or -1. */
    private fun bracketsEnd(s: String, at: Int, nested: Int): Int {
        var i = at + 1
        while (i < s.length) when (s[i]) {
            ']' -> return i + 1
            '\n' -> return -1
            '[' -> i = (if (nested == 0) -1 else bracketsEnd(s, i, nested - 1)).also { if (it < 0) return -1 }
            else -> i++
        }
        return -1
    }

    /** An address without spaces; its brackets come in pairs. */
    private fun targetEnd(s: String, from: Int): Int {
        fun plain(c: Char) = !Js.isSpace(c) && c !in "()<>"
        var i = from
        while (true) {
            i = s.skip(i, ::plain)
            if (s.getOrNull(i) != '(') return i
            val close = s.skip(i + 1, ::plain)
            if (s.getOrNull(close) != ')') return i
            i = close + 1
        }
    }

    /** After the title at [at]: `"..."`, `'...'` or `(...)` on one line; null when none is there. */
    private fun titleEnd(s: String, at: Int): Int? {
        val open = s.getOrNull(at) ?: return null
        val close = when (open) { '"', '\'' -> open; '(' -> ')'; else -> return null }
        val end = s.skip(at + 1) { it != close && it != open && it != '\n' }
        return if (s.getOrNull(end) == close) end + 1 else null
    }

    /** The end of a well formed `<img ...>` at [at], or -1. */
    private fun imageTagEnd(s: String, at: Int): Int {
        if (!s.startsWith("<img", at, ignoreCase = true)) return -1
        var i = at + 4
        while (true) {
            val next = s.skip(i, Js::isSpace)
            val close = if (s.getOrNull(next) == '/') next + 1 else next
            if (s.getOrNull(close) == '>') return close + 1
            // an attribute: whitespace, its name, and maybe a value
            if (next == i || s.getOrNull(next)?.let(::isLetter) != true) return -1
            i = s.skip(next + 1) { isLetter(it) || it in '0'..'9' || it in "_:.-" }
            val equals = s.skip(i, Js::isSpace)
            if (s.getOrNull(equals) != '=') continue
            val value = s.skip(equals + 1, Js::isSpace)
            val quote = s.getOrNull(value)?.takeIf { it == '"' || it == '\'' }
            i = if (quote != null) s.skip(value + 1) { it != quote && it != '<' && it != '>' } else s.skip(value) { !Js.isSpace(it) && it !in "\"'=<>`" }
            if (if (quote != null) s.getOrNull(i) != quote else i == value) return -1
            if (quote != null) i++
        }
    }

    // ---- an address linked to itself ----

    /** [text] with `[address](address)` and `<a href="address">address</a>` as the bare address, which is how they are shown. */
    private fun withoutSelfLinks(text: String): String {
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val link = when (text[i]) {
                '[' -> selfLink(text, i)
                '<' -> selfAnchor(text, i)
                else -> null
            }
            if (link == null) {
                out.append(text[i++])
            } else {
                out.append(' ').append(text, link.first.first, link.first.last + 1).append(' ')
                i = link.second
            }
        }
        return out.toString()
    }

    /** The address at `[address](address)` and where the link ends. */
    private fun selfLink(s: String, at: Int): Pair<IntRange, Int>? {
        val address = selfAddress(s, at + 1) { !Js.isSpace(it) && it !in "()<>\"'[]" } ?: return null
        val again = address.last + 3
        if (!s.startsWith("](", address.last + 1) || !repeats(s, address, again)) return null
        val end = again + address.count()
        return if (s.getOrNull(end) == ')') address to end + 1 else null
    }

    private fun selfAnchor(s: String, at: Int): Pair<IntRange, Int>? {
        if (!s.startsWith("<a", at)) return null
        val href = s.skip(at + 2, Js::isSpace)
        if (href == at + 2 || !s.startsWith("href=", href)) return null
        val quote = s.getOrNull(href + 5)?.takeIf { it == '"' || it == '\'' } ?: return null
        val address = selfAddress(s, href + 6) { !Js.isSpace(it) && it !in "<>\"'" } ?: return null
        if (s.getOrNull(address.last + 1) != quote) return null
        val close = s.skip(address.last + 2, Js::isSpace)
        if (s.getOrNull(close) != '>' || !repeats(s, address, close + 1)) return null
        val end = close + 1 + address.count()
        return if (s.startsWith("</a>", end)) address to end + 4 else null
    }

    private fun selfAddress(s: String, from: Int, isPart: (Char) -> Boolean): IntRange? {
        val host = afterSlashes(s, from, ignoreCase = false)
        val end = if (host < 0) -1 else s.skip(host, isPart)
        return if (end > host) from until end else null
    }

    private fun repeats(s: String, address: IntRange, at: Int) = s.regionMatches(at, s, address.first, address.count())

    // ---- characters ----

    /** The first index from [from] on whose character [accept] does not take. */
    private inline fun String.skip(from: Int, accept: (Char) -> Boolean): Int {
        var i = from
        while (i < length && accept(this[i])) i++
        return i
    }

    private fun isTag(s: String, at: Int, name: String): Boolean =
        s.startsWith(name, at, ignoreCase = true) && s.getOrNull(at + name.length)?.let { isLetter(it) || it in '0'..'9' || it == '_' } != true

    private fun isTagChar(c: Char) = c != '<' && c != '>'

    private fun isLetter(c: Char) = c in 'a'..'z' || c in 'A'..'Z'

    private fun isAddressChar(c: Char) = !Js.isSpace(c) && c !in ")<>\"']"
}
