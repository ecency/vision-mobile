package com.ecency.core.render

import com.ecency.core.render.js.Js
import com.ecency.core.render.methods.CleanReply
import com.ecency.core.render.methods.EntityProtection
import com.ecency.core.render.methods.Helper
import com.ecency.core.render.methods.Scanners
import com.ecency.core.render.methods.orFallback
import com.ecency.core.render.markdown.Markdown

/** render-helper `post-body-summary.ts` (without its memo cache). */
internal object PostBodySummary {
    /** Around the number an entity is replaced with while the markdown is read. */
    private const val DELIMITER = "\u200B"

    private fun joint(arr: List<String>, limit: Int): String {
        var result = ""
        for (part in arr) {
            if (result.isNotEmpty()) result += " "
            if (result.length > limit) break
            if ((result + part).length < limit + 10) result += part else break
        }
        return Js.trim(result)
    }

    fun summary(entryBody: String, length: Int, platform: RenderHelper.Platform): String {
        if (entryBody.isEmpty()) return ""
        var body = CleanReply.cleanReply(entryBody)
        val web = platform == RenderHelper.Platform.WEB
        val placeholders = LinkedHashMap<String, Int>()
        if (!web) {
            val sb = StringBuilder(body.length)
            var last = 0
            for (entity in Scanners.entityMatches(body)) {
                val at = body.indexOf(entity, last)
                sb.append(body, last, at).append(DELIMITER).append(placeholders.getOrPut(entity) { placeholders.size }).append(DELIMITER)
                last = at + entity.length
            }
            body = sb.append(body, last, body.length).toString()
        }
        // 2.5.58 (#2182): a lone surrogate reads as U+FFFD, as the body render reads it, instead of throwing
        var text = orFallback("", "render.summary") { Markdown.renderSummary(Helper.withoutLoneSurrogates(body)) }
        if (placeholders.isNotEmpty()) text = EntityProtection.restore(text, placeholders.keys.toList(), DELIMITER)
        text = Helper.stripHtmlTags(text)
        text = newlinesToSpaces(text)
        text = removeUrls(text)
        text = collapseSpaces(Js.trim(text))
        if (length > 0) text = joint(text.split(' '), length)
        if (text.isNotEmpty()) text = Helper.decodeEntities(text)
        return text
    }

    /** `.replace(/\r?\n|\r/g, ' ')` */
    private fun newlinesToSpaces(s: String): String {
        if (s.indexOf('\n') < 0 && s.indexOf('\r') < 0) return s
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\r' && i + 1 < s.length && s[i + 1] == '\n') {
                sb.append(' ')
                i += 2
                continue
            }
            sb.append(if (c == '\n' || c == '\r') ' ' else c)
            i++
        }
        return sb.toString()
    }

    /** `.replace(/(?:https?|ftp):\/\/[\n\S]+/g, '')` */
    private fun removeUrls(s: String): String {
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val q = when {
                s.startsWith("https://", i) -> i + 8
                s.startsWith("http://", i) -> i + 7
                s.startsWith("ftp://", i) -> i + 6
                else -> -1
            }
            if (q >= 0) {
                var e = q
                while (e < s.length && (s[e] == '\n' || !Js.isSpace(s[e]))) e++
                if (e > q) {
                    i = e
                    continue
                }
            }
            sb.append(s[i])
            i++
        }
        return sb.toString()
    }

    /** `.replace(/ {2,}/g, ' ')` */
    private fun collapseSpaces(s: String): String {
        if (!s.contains("  ")) return s
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            if (s[i] == ' ') {
                var j = i
                while (j < s.length && s[j] == ' ') j++
                sb.append(' ')
                i = j
            } else {
                sb.append(s[i++])
            }
        }
        return sb.toString()
    }
}
