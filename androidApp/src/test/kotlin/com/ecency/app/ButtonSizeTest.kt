package com.ecency.app

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import androidx.core.graphics.ColorUtils
import com.ecency.app.ui.AlertDialog
import com.ecency.app.ui.Button
import com.ecency.app.ui.DialogChoices
import com.ecency.app.ui.EcencyColors
import com.ecency.app.ui.EcencyTheme
import com.ecency.app.ui.OutlinedButton
import com.ecency.app.ui.TextButton
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Button sizes (README "Accessibility", Android "Button sizes"): Material draws its buttons 40 dp tall, RN's buttons
 * were 50 to 56 and its confirmation dialogs filled pills. The app's buttons are at least 48 dp tall unless a screen
 * sets a height, and a dialog's actions are pills.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h740dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ButtonSizeTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private fun heightDp(tag: String) = with(compose.density) { compose.onNodeWithTag(tag).fetchSemanticsNode().size.height.toDp().value }

    @Test
    fun aButtonWithoutAHeightIsDrawn48DpTall() {
        compose.setContent {
            EcencyTheme(dark = false) {
                androidx.compose.foundation.layout.Column {
                    Button(onClick = {}, modifier = Modifier.testTag("filled")) { Text("Send") }
                    OutlinedButton(onClick = {}, modifier = Modifier.testTag("outlined")) { Text("Cancel") }
                    Button(onClick = {}, modifier = Modifier.height(32.dp).testTag("compact")) { Text("Follow") }
                }
            }
        }
        assertEquals(48f, heightDp("filled"), 0.5f)
        assertEquals(48f, heightDp("outlined"), 0.5f)
        assertEquals("a height the screen sets wins", 32f, heightDp("compact"), 0.5f)
    }

    /** Two actions too wide for one line go below each other: two pills with a space, not one shape. */
    @Test
    fun aDialogsActionsBelowEachOtherKeepASpace() {
        compose.setContent {
            EcencyTheme(dark = false) {
                AlertDialog(
                    onDismissRequest = {},
                    confirmButton = { TextButton(onClick = {}) { Text("Publish it without the picture") } },
                    dismissButton = { TextButton(onClick = {}) { Text("Keep editing the post") } },
                )
            }
        }
        compose.waitForIdle()
        val (confirm, dismiss) = listOf("Publish it without the picture", "Keep editing the post")
            .map { compose.onNodeWithText(it, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.center.y }
        val apart = with(compose.density) { kotlin.math.abs(confirm - dismiss).toDp().value }
        assertTrue("the centres are $apart dp apart", apart >= 48f + 8f - 0.5f)
    }

    @Test
    fun aDialogsActionsArePillsAtLeast48DpTallTheConfirmFilled() {
        compose.setContent {
            EcencyTheme(dark = false) {
                AlertDialog(
                    onDismissRequest = {},
                    title = { Text("Delete?") },
                    confirmButton = { TextButton(onClick = {}, modifier = Modifier.testTag("confirm")) { Text("OK") } },
                    dismissButton = { TextButton(onClick = {}, modifier = Modifier.testTag("dismiss")) { Text("Cancel") } },
                )
            }
        }
        compose.waitForIdle()
        assertTrue("confirm ${heightDp("confirm")} dp", heightDp("confirm") >= 48f - 0.5f)
        assertTrue("dismiss ${heightDp("dismiss")} dp", heightDp("dismiss") >= 48f - 0.5f)
        // the confirm is filled with the app's blue: its corner area inside the pill shows the colour
        val image = compose.onNodeWithTag("confirm").captureToImage().asAndroidBitmap()
        val inside = image.getPixel(image.width / 2, image.height / 6)
        assertEquals(Integer.toHexString(EcencyColors.Light.blue.toArgb()), Integer.toHexString(inside))
    }

    @Test
    fun aDestructiveConfirmIsFilledRedAndADialogsChoicesArePills() {
        compose.setContent {
            EcencyTheme(dark = false) {
                AlertDialog(
                    onDismissRequest = {},
                    title = { Text("Delete?") },
                    text = { DialogChoices { TextButton(onClick = {}, modifier = Modifier.testTag("choice")) { Text("Top up") } } },
                    confirmButton = { TextButton(destructive = true, onClick = {}, modifier = Modifier.testTag("delete")) { Text("Delete") } },
                )
            }
        }
        compose.waitForIdle()
        fun fill(tag: String) = compose.onNodeWithTag(tag).captureToImage().asAndroidBitmap().let { it.getPixel(it.width / 2, it.height / 6) }
        assertEquals(Integer.toHexString(EcencyColors.Light.red.toArgb()), Integer.toHexString(fill("delete")))
        assertEquals(Integer.toHexString(EcencyColors.Light.blue.toArgb()), Integer.toHexString(fill("choice")))
        assertTrue("a choice is at least 48 dp tall", heightDp("choice") >= 48f - 0.5f)
    }

    /** A button that is off still says what it is for. */
    @Test
    fun aButtonThatIsOffCanBeRead() = aButtonThatIsOffCanBeRead(EcencyColors.Light)

    @Test
    fun aButtonThatIsOffCanBeReadAtNight() = aButtonThatIsOffCanBeRead(EcencyColors.Dark)

    private fun aButtonThatIsOffCanBeRead(colors: EcencyColors) {
        compose.setContent {
            EcencyTheme(dark = colors.isDark) {
                androidx.compose.foundation.layout.Column {
                    Button(
                        onClick = {}, enabled = false, modifier = Modifier.testTag("accent"),
                        colors = androidx.compose.material3.ButtonDefaults.buttonColors(contentColor = Color.White, containerColor = colors.blue),
                    ) { Text("Continue", color = Color.White) }
                    Button(onClick = {}, enabled = false, modifier = Modifier.testTag("plain")) { Text("Continue") }
                }
                AlertDialog(
                    onDismissRequest = {},
                    confirmButton = { TextButton(onClick = {}, enabled = false, modifier = Modifier.testTag("confirm")) { Text("Continue") } },
                )
            }
        }
        compose.waitForIdle()
        for (tag in listOf("accent", "plain", "confirm")) {
            val image = compose.onNodeWithTag(tag).captureToImage().asAndroidBitmap()
            val fill = image.getPixel(image.width / 2, image.height / 6) or (0xFF shl 24)
            val best = (image.width / 4 until image.width * 3 / 4).maxOf { x ->
                (image.height / 3 until image.height * 2 / 3).maxOf { y -> ColorUtils.calculateContrast(image.getPixel(x, y) or (0xFF shl 24), fill) }
            }
            assertTrue("$tag: the text stands out $best to 1", best >= 3)
            assertTrue("$tag looks as if it were on", fill != colors.blue.toArgb())
        }
    }

    @Test
    fun aTextButtonOutsideADialogStaysAText() {
        compose.setContent {
            EcencyTheme(dark = false) { TextButton(onClick = {}, modifier = Modifier.testTag("link")) { Text("More") } }
        }
        val image = compose.onNodeWithTag("link").captureToImage().asAndroidBitmap()
        val corner = image.getPixel(2, image.height / 2)
        assertTrue("no fill behind a plain text button: ${Integer.toHexString(corner)}", corner != EcencyColors.Light.blue.toArgb())
    }
}
