package com.ecency.core.app

import com.ecency.core.render.js.Js

/**
 * Markup taken out of a post's raw text (reading time, Listen, "Read next", a short's caption), read by hand in one pass
 * from left to right.
 */
internal object MarkupScan {
    /** [open], anything, the next [close] (at least [min] characters between them) to [with]. */
    fun spans(text: String, open: String, close: String, with: String, min: Int = 0): String {
        val out = StringBuilder()
        var from = 0
        var start = text.indexOf(open)
        while (start >= 0) {
            val inside = start + open.length
            val end = text.indexOf(close, inside)
            if (end < 0) break
            var next = inside
            if (end - inside >= min) {
                out.append(text, from, start).append(with)
                from = end + close.length
                next = from
            }
            start = text.indexOf(open, next)
        }
        return out.append(text, from, text.length).toString()
    }

    /**
     * `\[([^\]]*)\]\([^)]*\)` to what [with] makes of the label. [open]: `![` for pictures; [min]: the fewest characters
     * of the label and of the address; [address]: how the address must start.
     */
    fun links(text: String, open: String = "[", min: Int = 0, address: Regex? = null, with: (label: String) -> String): String {
        val out = StringBuilder()
        var from = 0
        var start = text.indexOf(open)
        while (start >= 0) {
            val label = start + open.length
            val close = text.indexOf(']', label)
            if (close < 0) break
            // whatever opens before this closing bracket ends at it too, so when this is no link none of those is
            var next = close + 1
            if (text.startsWith("(", next) && close - label >= min && address?.matchesAt(text, next + 1) != false) {
                val end = text.indexOf(')', next + 1)
                if (end < 0) break
                if (end - next - 1 >= min) {
                    out.append(text, from, start).append(with(text.substring(label, close)))
                    from = end + 1
                    next = from
                }
            }
            start = text.indexOf(open, next)
        }
        return out.append(text, from, text.length).toString()
    }

    /** `!\[.*?\]\(.*?\)` left out: pictures written on one line, their label whatever stands before `](`. */
    fun withoutPictures(text: String): String {
        val out = StringBuilder()
        var line = 0
        while (line < text.length) {
            var lineEnd = line
            while (lineEnd < text.length && !Js.isLineTerminator(text[lineEnd])) lineEnd++
            val row = text.substring(line, lineEnd)
            var from = 0
            while (true) {
                val start = row.indexOf("![", from)
                val address = if (start < 0) -1 else row.indexOf("](", start + 2)
                val end = if (address < 0) -1 else row.indexOf(')', address + 2)
                if (end < 0) break
                out.append(row, from, start)
                from = end + 1
            }
            out.append(row, from, row.length)
            if (lineEnd < text.length) out.append(text[lineEnd])
            line = lineEnd + 1
        }
        return out.toString()
    }
}
