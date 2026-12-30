package com.ecency.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonElevation
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp

/*
 * The app's buttons (README "Accessibility", Android "Button sizes"). Material draws a button 40 dp tall; RN's
 * MainButton was 50 to 56 and its ActionModal buttons filled pills 56 tall, so these wrappers keep the Material names
 * and parameters and draw at least 48 dp. Screens in this package call them by the plain name (a same package
 * declaration wins over the star imports, as in Windows.kt); build-logic `ButtonSizeLintTest` fails on an explicit
 * import of the Material version. A height a screen sets on purpose (a compact pill) still wins: the minimum comes
 * after the screen's modifier.
 */

/** The drawn height of a button: Material's touch target, so the visible button is the whole target. */
val ButtonMinHeight = 48.dp

/** Which button slot of an [AlertDialog] a composable is in; set by the dialog, read by [TextButton]. */
enum class DialogSlot { Confirm, Dismiss }

val LocalDialogSlot = staticCompositionLocalOf<DialogSlot?> { null }

private val DialogPill = RoundedCornerShape(percent = 50)

@Composable
fun Button(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shape: Shape = ButtonDefaults.shape,
    colors: ButtonColors = ButtonDefaults.buttonColors(containerColor = LocalEcencyColors.current.blue, contentColor = Color.White),
    elevation: ButtonElevation? = ButtonDefaults.buttonElevation(),
    border: BorderStroke? = null,
    contentPadding: PaddingValues = ButtonDefaults.ContentPadding,
    interactionSource: MutableInteractionSource? = null,
    content: @Composable RowScope.() -> Unit,
) = androidx.compose.material3.Button(onClick, modifier.heightIn(min = ButtonMinHeight), enabled, shape, colors.readableWhenOff(), elevation, border, contentPadding, interactionSource, content)

/** A filled button that is off: white on the icons' grey. Material's own pale grey hardly shows a white label. */
@Composable
private fun ButtonColors.readableWhenOff(): ButtonColors =
    if (disabledContainerColor != ButtonDefaults.buttonColors(contentColor = Color.White).disabledContainerColor) this
    else copy(disabledContainerColor = LocalEcencyColors.current.icon, disabledContentColor = Color.White)

@Composable
fun OutlinedButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shape: Shape = ButtonDefaults.outlinedShape,
    colors: ButtonColors = ButtonDefaults.outlinedButtonColors(),
    elevation: ButtonElevation? = null,
    border: BorderStroke? = ButtonDefaults.outlinedButtonBorder(enabled),
    contentPadding: PaddingValues = ButtonDefaults.ContentPadding,
    interactionSource: MutableInteractionSource? = null,
    content: @Composable RowScope.() -> Unit,
) = androidx.compose.material3.OutlinedButton(onClick, modifier.heightIn(min = ButtonMinHeight), enabled, shape, colors, elevation, border, contentPadding, interactionSource, content)

/**
 * A text button, except in a dialog's button row, where it is a pill at least 48 dp tall (RN ActionModal): the confirm
 * action filled blue with white text (a [destructive] one filled red), the dismiss action on the light background. A
 * confirm's text sets no colour of its own (`ButtonSizeLintTest`): the pill decides it.
 */
@Composable
fun TextButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    destructive: Boolean = false,
    content: @Composable RowScope.() -> Unit,
) {
    val slot = LocalDialogSlot.current ?: return androidx.compose.material3.TextButton(onClick, modifier, enabled, content = content)
    val colors = LocalEcencyColors.current
    val confirm = slot == DialogSlot.Confirm
    androidx.compose.material3.Button(
        onClick = onClick,
        // the space keeps two pills apart when a dialog puts them below each other
        modifier = modifier.padding(vertical = 4.dp).heightIn(min = ButtonMinHeight).widthIn(min = 96.dp),
        enabled = enabled,
        shape = DialogPill,
        colors = ButtonDefaults.buttonColors(
            containerColor = if (!confirm) colors.lightBackground else if (destructive) colors.red else colors.blue,
            contentColor = if (confirm) Color.White else colors.text,
        ).let { if (confirm) it.readableWhenOff() else it },
        elevation = null,
        contentPadding = PaddingValues(horizontal = 20.dp),
        content = content,
    )
}

/**
 * Choices a dialog lists in its text (an RC shortfall's top up and boost, a draft's update or save as new): each a
 * filled pill, one per line, as the confirm action. The dialog's cancel goes in its dismiss slot.
 */
@Composable
fun DialogChoices(content: @Composable ColumnScope.() -> Unit) = CompositionLocalProvider(LocalDialogSlot provides DialogSlot.Confirm) {
    Column(Modifier.padding(top = 8.dp), content = content)
}
