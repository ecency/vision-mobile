package com.ecency.core.editor

import kotlin.test.Test
import kotlin.test.assertEquals

class BodyMergeTest {
    /** [before] with "|" for the caret, both sides changed it, and what comes out (its caret too). */
    private fun check(before: String, field: String, model: String, expected: String) {
        val caret = field.indexOf('|')
        val edit = BodyMerge.merge(before, field.replace("|", ""), TextSelection(caret), model)
        assertEquals(expected, edit.text.substring(0, edit.selection.start) + "|" + edit.text.substring(edit.selection.start))
    }

    @Test
    fun bothChangesStay() {
        val before = "one ![](Uploading... a.jpg) two"
        val model = "one ![](https://i.io/a.jpg) two"
        // typed behind, in front, and deleted in front of the picture
        check(before, "$before three|", model, "$model three|")
        check(before, "so| $before", model, "so| $model")
        check(before, "|${before.drop(4)}", model, "|${model.drop(4)}")
        // the caret only: behind the picture it moves along, in front it stays
        check(before, "$before|", model, "$model|")
        check(before, "o|${before.drop(1)}", model, "o|${model.drop(1)}")
        // typed where the model inserts: the words first
        check("text", "text.|", "text![](https://i.io/a.jpg)", "text.|![](https://i.io/a.jpg)")
        // typed at the end, inserted in the middle
        check("ab", "abc|", "a--b", "a--bc|")
        check("", "x|", "\n![](u)\n", "x|\n![](u)\n")
    }

    @Test
    fun aCaretAtTheInsertionEndsUpBehindIt() = check("text", "text|", "text![](u)", "text![](u)|")

    @Test
    fun theSamePlaceKeepsTheModelsTextAndWhatWasTyped() {
        // a selection over it replaced
        check("a [old] c", "new| c", "a [url] c", "urlnew| c")
        // the model rewrote everything
        check("abc", "abcd|", "", "d|")
    }

    @Test
    fun anEmojiIsNeverCut() {
        check("\uD83D\uDE00 x", "\uD83D\uDE01| x", "\uD83D\uDE00 xy", "\uD83D\uDE01| xy")
        check("a\uD83D\uDE00", "a\uD83D\uDE00\uD83D\uDE01|", "a\uD83D\uDE02", "a\uD83D\uDE02\uD83D\uDE01|")
    }
}
