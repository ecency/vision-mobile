package com.ecency.core.api.json

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/**
 * JSON parsing that never throws. The parser is recursive, so nesting is counted first and anything deeper than
 * [MAX_DEPTH] is never parsed: [parseOrNull] refuses the text, [parseReplyOrNull] leaves only that value out.
 */
internal object SafeJson {
    /** Far beyond any legitimate Hive payload, far below the parser's stack limit. */
    const val MAX_DEPTH = 256

    fun parseOrNull(text: String, maxDepth: Int = MAX_DEPTH): JsonElement? = if (depthExceeds(text, maxDepth)) null else read(text)

    /**
     * A server's whole reply, which holds the posts or messages of many authors: a value that starts deeper than
     * [maxDepth] reads as null and the rest stays.
     */
    fun parseReplyOrNull(text: String, maxDepth: Int = MAX_DEPTH): JsonElement? =
        read(if (depthExceeds(text, maxDepth)) withoutDeepValues(text, maxDepth) else text)

    private fun read(text: String): JsonElement? = try {
        Json.parseToJsonElement(text)
    } catch (e: Exception) {
        // not reported: untrusted chain JSON, often malformed
        null
    }

    /** True when brackets outside strings nest deeper than [max]. Linear, no allocation. */
    fun depthExceeds(text: String, max: Int): Boolean {
        scan(text) { _, _, after -> if (after > max) return true }
        return false
    }

    /** [text] with `null` for each object or array that starts deeper than [maxDepth]. */
    private fun withoutDeepValues(text: String, maxDepth: Int): String {
        val out = StringBuilder(text.length)
        scan(text) { c, before, after ->
            when {
                before > maxDepth -> {}
                after > maxDepth -> out.append("null")
                else -> out.append(c)
            }
        }
        return out.toString()
    }

    /** Each character with the bracket depth [before] and [after] it; brackets inside strings do not count. */
    private inline fun scan(text: String, visit: (c: Char, before: Int, after: Int) -> Unit) {
        var depth = 0
        var inString = false
        var escaped = false
        for (c in text) {
            val before = depth
            if (inString) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
            } else {
                when (c) {
                    '"' -> inString = true
                    '[', '{' -> depth++
                    ']', '}' -> depth--
                }
            }
            visit(c, before, depth)
        }
    }
}
