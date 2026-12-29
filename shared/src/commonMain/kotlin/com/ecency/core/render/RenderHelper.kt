package com.ecency.core.render

import com.ecency.core.render.methods.CleanReply
import com.ecency.core.render.methods.Helper
import com.ecency.core.render.methods.MarkdownToHtml
import com.ecency.core.render.methods.RenderContext
import com.ecency.core.render.methods.orFallback
import com.ecency.core.render.markdown.Markdown
import com.ecency.core.render.sanitize.HtmlSanitizer
import com.ecency.core.render.sanitize.SanitizeOptions

/**
 * Pure Kotlin port of `@ecency/render-helper` 2.6.5, golden-tested against the JS package.
 *
 * Threading: renders are CPU-bound, so they must run off the main thread (a background dispatcher
 * or queue). Their time and memory are in proportion to the text, and the app reads no more than
 * [MAX_BODY] characters of a body as markdown.
 *
 * The image proxy base is a constructor argument (the JS `setProxyBase` global) and there is no render
 * cache. All that outlives a render is the picture addresses [ImageProxy] has made, in one immutable map
 * that is swapped whole, so one instance can be used from any number of threads at once. Inputs are
 * untrusted post bodies; like the JS functions, these can throw only
 * where render-helper itself throws (a markdown body remarkable cannot render even in the fallback).
 */
class RenderHelper(proxyBase: String = ImageProxy.DEFAULT_BASE) {
    val proxy = ImageProxy(proxyBase)

    /**
     * `renderPostBody(body, forApp, _webp, parentDomain, seoContext, renderOptions)` for a raw body
     * (the JS string overload: `cleanReply` then `markdownToHTML`).
     */
    fun renderPostBody(
        body: String,
        forApp: Boolean = true,
        parentDomain: String = "ecency.com",
        seoContext: SeoContext? = null,
        options: RenderOptions = RenderOptions(),
    ): String = MarkdownToHtml.markdownToHTML(
        CleanReply.cleanReply(body),
        RenderContext(forApp, parentDomain, seoContext, options, proxy),
    )

    /**
     * App-facing [renderPostBody]: never throws on post content. Any failure (other than out of
     * memory or cancellation), or an empty result for a body that still has content after the
     * byline cleanup, falls back to the body as escaped plain text with line breaks, so a post is
     * never shown blank. What follows the first [MAX_BODY] characters shows as such plain text too.
     */
    fun renderPostBodySafe(
        body: String,
        forApp: Boolean = true,
        parentDomain: String = "ecency.com",
        seoContext: SeoContext? = null,
        options: RenderOptions = RenderOptions(),
    ): String {
        val end = readEnd(body)
        val read = body.substring(0, end)
        val out = orFallback(null, "render.postBody") { renderPostBody(read, forApp, parentDomain, seoContext, options) }
        val html = if (out != null && (out.isNotBlank() || CleanReply.cleanReply(read).isBlank())) out else plainText(read)
        return if (end == body.length) html else html + plainText(body.substring(end))
    }

    private fun plainText(body: String): String {
        val sb = StringBuilder(body.length + 16)
        for (c in body) {
            when (c) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '"' -> sb.append("&quot;")
                '\n' -> sb.append("<br>")
                '\r' -> {}
                else -> sb.append(c)
            }
        }
        return "<p>" + sb.toString().replace("<br><br>", "</p><p>") + "</p>"
    }

    /** The Entry overload: renders [Entry.body] (render-helper's per-entry cache is not ported). */
    fun renderPostBody(
        entry: Entry,
        forApp: Boolean = true,
        parentDomain: String = "ecency.com",
        seoContext: SeoContext? = null,
        options: RenderOptions = RenderOptions(),
    ): String = renderPostBody(entry.body, forApp, parentDomain, seoContext, options)

    /** `simpleMarkdownToHTML`: remarkable's default preset plus linkify, then the sanitizer. */
    fun simpleMarkdownToHTML(input: String): String {
        if (input.isEmpty()) return ""
        // A lone surrogate reads as U+FFFD, as markdownToHTML reads it: the parser's encodeURI throws on one (2.5.57, #2178).
        val text = Helper.withoutLoneSurrogates(input)
        return HtmlSanitizer.sanitize(Markdown.renderDefault(text, linkify = true), SanitizeOptions(proxyBase = proxy.base))
    }

    /** `postBodySummary(body, length, platform)`: plain-text summary; [length] 0 means no truncation. */
    fun postBodySummary(body: String, length: Int = 200, platform: Platform = Platform.WEB): String {
        val end = readEnd(body)
        val summary = PostBodySummary.summary(body.substring(0, end), length, platform)
        return if (length > 0 || end == body.length) summary else summary + "\n" + body.substring(end)
    }

    fun postBodySummary(entry: Entry, length: Int = 200, platform: Platform = Platform.WEB): String =
        postBodySummary(entry.body, length, platform)

    /** `catchPostImage(entry, width, height, 'match', { fast })`: the proxied card image, or null. */
    fun catchPostImage(entry: Entry, width: Int = 0, height: Int = 0, fast: Boolean = false): String? =
        CatchPostImage(this).forEntry(entry, width, height, fast)

    /** The string overload of `catchPostImage` (no metadata). */
    fun catchPostImage(body: String, width: Int = 0, height: Int = 0, fast: Boolean = false): String? =
        CatchPostImage(this).forBody(body, width, height, fast)

    /** `getEntryImageRawUrl`: the raw URL of the first image the body renders (metadata image first). */
    fun getEntryImageRawUrl(entry: Entry): String? = CatchPostImage(this).entryImageRawUrl(entry)

    fun getEntryImageRawUrl(body: String): String? = CatchPostImage(this).bodyImageRawUrl(body)

    /** `getEntryCardImageRawUrl`: thumbnails, then metadata image, then the body. */
    fun getEntryCardImageRawUrl(entry: Entry): String? = CatchPostImage(this).cardImageRawUrl(entry)

    enum class Platform { WEB, IOS, ANDROID }

    companion object {
        /**
         * How many characters of a body are read as markdown, twice what one chain operation holds; what follows shows as
         * typed.
         */
        const val MAX_BODY = 128 * 1024

        /**
         * Where the part of [body] that is read as markdown ends: behind the last line end of its second half, else behind
         * the last white space there, and never inside a character.
         */
        internal fun readEnd(body: String): Int {
            if (body.length <= MAX_BODY) return body.length
            fun behindLast(char: (Char) -> Boolean) = (MAX_BODY downTo MAX_BODY / 2 + 1).firstOrNull { char(body[it - 1]) }
            return behindLast { it == '\n' } ?: behindLast(Char::isWhitespace)
                ?: if (body[MAX_BODY - 1].isHighSurrogate()) MAX_BODY - 1 else MAX_BODY
        }
    }
}
