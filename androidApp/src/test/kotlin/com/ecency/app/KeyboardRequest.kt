package com.ecency.app

import android.text.InputType
import android.view.View
import android.view.inputmethod.EditorInfo
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertTrue

/** The `InputType` the focused field hands the keyboard, whichever of the app's windows it is in (a sheet has its own). */
fun ComposeTestRule.focusedInputType(): Int {
    waitForIdle()
    val info = EditorInfo()
    runOnIdle {
        val global = Class.forName("android.view.WindowManagerGlobal")
        val instance = global.getMethod("getInstance").invoke(null)
        val views = global.getDeclaredField("mViews").apply { isAccessible = true }.get(instance) as List<*>
        val field = views.mapNotNull { (it as View).findFocus() }.lastOrNull()
        assertTrue("a focused field", field?.onCreateInputConnection(info) != null)
    }
    return info.inputType
}

/** Whether the keyboard may turn a word typed in the field tagged [tag] into another one (a tap focuses the field). */
fun ComposeTestRule.mayCorrect(tag: String): Boolean {
    // the focus is checked: a field out of sight does not get the tap, and the answer would be another field's
    onNodeWithTag(tag).performClick().assertIsFocused()
    return focusedInputType() and InputType.TYPE_TEXT_FLAG_AUTO_CORRECT != 0
}
