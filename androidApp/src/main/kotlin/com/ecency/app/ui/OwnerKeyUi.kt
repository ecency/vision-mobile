package com.ecency.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.password
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.ecency.app.AndroidCopy
import com.ecency.app.KeyClipboard
import com.ecency.core.app.AppEnvironment
import com.ecency.core.app.AuthUiCopy
import com.ecency.core.app.BackupKeysCopy
import com.ecency.core.app.OwnerKeyCopy
import com.ecency.core.app.OwnerKeyQuestion
import com.ecency.core.app.OwnerKeyState
import com.ecency.core.app.OwnerKeysModel
import com.ecency.core.app.RootPrompt
import com.ecency.core.hive.KeyRole

/**
 * The question about a stored key that is also its account's owner key ([OwnerKeysModel]), drawn when it is its turn
 * among the root prompts. Closing the sheet any way is "Later". Its windows are FLAG_SECURE, as the keys screen's.
 */
@Composable
fun OwnerKeySheetHost(env: AppEnvironment, host: AppHost) {
    val state by env.ownerKeys.state.collectAsState()
    val root by env.rootPrompts.state.collectAsState()
    val question = state.question?.takeIf { root.prompt == RootPrompt.OWNER_KEY } ?: return
    // each key opens a sheet of its own, so the next question is seen to be another one
    key(question.id) { OwnerKeySheet(env.ownerKeys, state, question, host) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun OwnerKeySheet(model: OwnerKeysModel, state: OwnerKeyState, question: OwnerKeyQuestion, host: AppHost) {
    val colors = LocalEcencyColors.current
    val later = { model.later(question.id) }
    ModalBottomSheet(
        onDismissRequest = later,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = colors.background,
        properties = ModalBottomSheetProperties(securePolicy = SecureFlagPolicy.SecureOn),
    ) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).navigationBarsPadding().padding(bottom = 16.dp).testTag("ownerKeySheet"),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(OwnerKeyCopy.TITLE, color = colors.text, fontWeight = FontWeight.Bold, fontSize = 20.sp, modifier = Modifier.semantics { heading() }.testTag("ownerKeyTitle"))
            Text(OwnerKeyCopy.body(question), color = colors.text, fontSize = 15.sp, lineHeight = 22.sp, modifier = Modifier.testTag("ownerKeyBody"))
            Text(
                OwnerKeyCopy.note(question), fontSize = 15.sp, lineHeight = 22.sp, modifier = Modifier.testTag("ownerKeyNote"),
                color = if (question.isUrgent) colors.redText else colors.text, fontWeight = if (question.isUrgent) FontWeight.Bold else FontWeight.Normal,
            )
            val shown = state.shown
            if (shown != null) ShownKey(shown.text, onCopy = model::askCopy, onHide = model::hide)
            else WideButton(OwnerKeyCopy.SHOW, containerColor = colors.blue, "ownerKeyShow", enabled = !state.isOpening && !state.isRemoving, onClick = model::show)
            state.error?.let { Text(it, color = colors.redText, fontSize = 13.sp, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("ownerKeyError")) }
            if (state.isRemoving) Spinner(Modifier.align(Alignment.CenterHorizontally))
            else if (state.canRemove) WideButton(OwnerKeyCopy.SAVED, containerColor = colors.red, "ownerKeySaved", onClick = model::askRemove)
            TextButton(onClick = later, modifier = Modifier.fillMaxWidth().testTag("ownerKeyLater")) { Text(OwnerKeyCopy.LATER, color = colors.darkGray) }
        }
    }
    val secure = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)
    if (state.copyAsks) {
        AlertDialog(
            onDismissRequest = model::cancelCopy,
            properties = secure,
            title = { Text(BackupKeysCopy.WARNING) },
            text = { KeyCopyWarning(OwnerKeyCopy.COPY_WARNING, "ownerKeyCopyWarning") },
            confirmButton = {
                TextButton(onClick = { model.confirmCopy()?.let { host.copySensitive(it.text) } }, modifier = Modifier.testTag("ownerKeyCopyConfirm")) { Text(OwnerKeyCopy.COPY) }
            },
            dismissButton = { TextButton(onClick = model::cancelCopy) { Text(BackupKeysCopy.CANCEL) } },
        )
    }
    if (state.removeAsks) {
        AlertDialog(
            onDismissRequest = model::cancelRemove,
            properties = secure,
            title = { Text(OwnerKeyCopy.REMOVE_TITLE) },
            text = { Text(OwnerKeyCopy.removeBody(question), modifier = Modifier.verticalScroll(rememberScrollState()).testTag("ownerKeyRemoveBody")) },
            confirmButton = {
                TextButton(destructive = true, onClick = { model.confirmRemove(question.id) }, modifier = Modifier.testTag("ownerKeyRemoveConfirm")) { Text(OwnerKeyCopy.REMOVE) }
            },
            dismissButton = { TextButton(onClick = model::cancelRemove, modifier = Modifier.testTag("ownerKeyRemoveCancel")) { Text(BackupKeysCopy.CANCEL) } },
        )
    }
}

/**
 * All of the key, in as many lines as it takes: it may have to be written down. Drawn, but given to no accessibility
 * service, and copied only where the clipboard can be cleared again (KeysScreen.kt).
 */
@Composable
private fun ShownKey(key: String, onCopy: () -> Unit, onHide: () -> Unit) {
    val colors = LocalEcencyColors.current
    val canCopy = KeyClipboard.canCopyPrivateKey()
    Text(
        key, color = colors.text, fontSize = 17.sp, lineHeight = 26.sp, fontFamily = FontFamily.Monospace, style = ltrFieldStyle(),
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(colors.lightBackground).padding(12.dp).clearAndSetSemantics {
            testTag = "ownerKeyValue"
            contentDescription = AuthUiCopy.privateKeyShown(BackupKeysCopy.title(KeyRole.OWNER))
            password()
        },
    )
    if (!canCopy) Text(AndroidCopy.KEY_COPY_UNAVAILABLE, color = colors.darkGray, fontSize = 13.sp, modifier = Modifier.testTag("ownerKeyCopyUnavailable"))
    FlowRow {
        if (canCopy) TextButton(onClick = onCopy, modifier = Modifier.testTag("ownerKeyCopy")) { Text(OwnerKeyCopy.COPY, color = colors.blueText) }
        TextButton(onClick = onHide, modifier = Modifier.testTag("ownerKeyHide")) { Text(OwnerKeyCopy.HIDE, color = colors.blueText) }
    }
}

@Composable
private fun WideButton(text: String, containerColor: Color, tag: String, enabled: Boolean = true, onClick: () -> Unit) {
    Button(
        onClick = onClick, enabled = enabled, modifier = Modifier.fillMaxWidth().testTag(tag),
        colors = ButtonDefaults.buttonColors(contentColor = Color.White, containerColor = containerColor),
    ) { Text(text, fontWeight = FontWeight.Bold) }
}
