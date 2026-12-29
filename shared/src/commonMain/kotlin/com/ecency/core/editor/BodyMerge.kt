package com.ecency.core.editor

/**
 * Two changes of one text, made at the same moment: the field's (a key, a paste, a moved caret) and the model's (a
 * finished upload's address in place of its placeholder, an inserted video). Both stay.
 */
internal object BodyMerge {
    /** What differs: [start] to [end] of the text before became [text]. */
    private class Change(val start: Int, val end: Int, val text: String) {
        val growth: Int get() = text.length - (end - start)
    }

    private fun change(before: String, after: String): Change {
        val most = minOf(before.length, after.length)
        var head = 0
        while (head < most && before[head] == after[head]) head++
        // never between the two halves of an emoji
        if (head > 0 && before[head - 1].isHighSurrogate()) head--
        var tail = 0
        while (tail < most - head && before[before.length - 1 - tail] == after[after.length - 1 - tail]) tail++
        if (tail > 0 && before[before.length - tail].isLowSurrogate()) tail--
        return Change(head, before.length - tail, after.substring(head, after.length - tail))
    }

    /**
     * [field] and [model] both come from [before]: one text with both changes, and [caret] (a place in [field]) in it.
     * Where both changed the same place the model's text stays and what was typed follows it.
     */
    fun merge(before: String, field: String, caret: TextSelection, model: String): TextEdit {
        val own = change(before, model)
        fun moved(at: Int) = if (at >= own.end) at + own.growth else if (at <= own.start) at else own.start + own.text.length
        if (field == before) return TextEdit(model, TextSelection(moved(caret.start), moved(caret.end))).clamped
        val typed = change(before, field)
        val start: Int
        val text: String
        when {
            typed.end <= own.start -> {
                start = typed.start
                text = model.replaceRange(typed.start, typed.end, typed.text)
            }
            typed.start >= own.end -> {
                start = typed.start + own.growth
                text = model.replaceRange(start, typed.end + own.growth, typed.text)
            }
            else -> {
                val from = minOf(typed.start, own.start)
                start = from + own.text.length
                text = before.substring(0, from) + own.text + typed.text + before.substring(maxOf(typed.end, own.end))
            }
        }
        fun placed(at: Int) = when {
            at < typed.start -> moved(at)
            at <= typed.start + typed.text.length -> start + at - typed.start
            else -> moved(at - typed.growth) + typed.growth
        }
        return TextEdit(text, TextSelection(placed(caret.start), placed(caret.end))).clamped
    }
}
