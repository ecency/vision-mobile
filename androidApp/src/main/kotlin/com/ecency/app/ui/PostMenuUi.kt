package com.ecency.app.ui

import androidx.compose.ui.semantics.LiveRegionMode

import androidx.compose.ui.semantics.liveRegion

import androidx.compose.ui.semantics.heading

import androidx.compose.ui.semantics.semantics


import androidx.compose.ui.semantics.Role

import com.ecency.core.app.AppIcon
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ecency.core.api.model.Post
import com.ecency.core.api.model.PostKey
import com.ecency.core.app.AppEnvironment
import com.ecency.core.app.AppScreen
import com.ecency.core.app.FeedFilter
import com.ecency.core.app.FeedTabs
import com.ecency.core.app.PostMenuContext
import com.ecency.core.app.PostMenuEffect
import com.ecency.core.app.PostMenuItem
import kotlinx.coroutines.launch
import com.ecency.core.app.ReadingUiCopy
import com.ecency.core.app.UiCopy

/** A post options request: the post, where the menu opened, and the discussion a reply belongs to. */
data class MenuRequest(val post: Post, val context: PostMenuContext, val root: PostKey)

/**
 * The overlays of the reading features (post menu and its confirmations, cross post, translation, quick profile,
 * feed customising): one holder per app, read by screens through [LocalFeedx].
 */
@Stable
class FeedxUi(
    val env: AppEnvironment,
    val host: AppHost,
    private val push: (AppScreen) -> Unit,
    private val reply: (root: PostKey, post: Post) -> Unit,
    private val login: () -> Unit,
    /** What is open; it outlives this holder, which belongs to one activity. */
    internal val sheets: FeedxSheets = FeedxSheets(),
) {
    var menu by sheets::menu
    var confirm by sheets::confirm
    var notes by sheets.notes
    var crossPost by sheets.crossPost
    var translate by sheets::translate
    var translateText by sheets::translateText
    var selectText by sheets::selectText
    var quickProfile by sheets::quickProfile
    var customise by sheets::customise

    /** The app's haptics (set by the root; Motion.kt): copy, bookmark and reblog confirm with a light tap. */
    var haptics: (com.ecency.core.app.HapticEvent) -> Unit = {}

    fun openMenu(post: Post, context: PostMenuContext = PostMenuContext(), root: PostKey = post.key) {
        menu = MenuRequest(post, context, root)
    }

    /**
     * The account changed (sign-out, switch, a link login as someone else): the menu, its confirmation, the notes
     * sheet and the cross post picker were opened for the previous account and go.
     */
    fun onAccountChange() {
        menu = null
        confirm = null
        notes = null
        crossPost = null
        selectText = null
    }

    /** An action on text selected in [post]'s body (#3699). */
    fun bodySelection(action: com.ecency.app.render.BodySelectionAction, text: String, post: Post, root: PostKey) {
        when (action) {
            com.ecency.app.render.BodySelectionAction.QUOTE -> {
                if (env.session.current.username == null) return login()
                // the composer is one per parent: the quote goes after its draft, and the sheet shows it
                env.replyModel(root, post).quote(text)
                reply(root, post)
            }
            com.ecency.app.render.BodySelectionAction.TRANSLATE -> translateText = text
            com.ecency.app.render.BodySelectionAction.SHARE -> host.share(com.ecency.core.app.BodySelection.shareText(text, post))
        }
    }

    fun openProfile(username: String) {
        quickProfile = username
    }

    fun open(screen: AppScreen) = push(screen)

    /** RN showLoginAlert: the login screen. */
    fun requestLogin() = login()

    /** A menu item run from outside the sheet (the footer's Edit and Delete): the menu's own select and effect. */
    suspend fun select(item: PostMenuItem, post: Post, root: PostKey) = handle(env.postActions.select(item, post), root)

    /** Acts on what a menu tap asked for (RN _handleOnDropdownSelect after the sheet closed). */
    fun handle(effect: PostMenuEffect, root: PostKey) {
        when (effect) {
            is PostMenuEffect.Copy -> {
                host.copy(effect.text)
                haptics(com.ecency.core.app.HapticEvent.SUCCESS)
                env.ui.toast(effect.toast)
            }
            is PostMenuEffect.Share -> host.share(effect.message)
            is PostMenuEffect.Open -> push(effect.screen)
            // RN's menu "reply" opens the editor (the action bar and comment reply buttons open the quick reply)
            is PostMenuEffect.Reply -> push(
                AppScreen.Editor(
                    com.ecency.core.app.EditorArgs(
                        com.ecency.core.app.EditorKind.REPLY, effect.post.author, effect.post.permlink,
                        rootAuthor = root.author, rootPermlink = root.permlink,
                    ),
                ),
            )
            is PostMenuEffect.CrossPost -> crossPost = effect.post
            is PostMenuEffect.Translate -> translate = effect.post
            is PostMenuEffect.SelectText -> selectText = MenuRequest(effect.post, PostMenuContext(), root)
            is PostMenuEffect.Confirm -> confirm = effect
            is PostMenuEffect.AskNotes -> notes = effect
            PostMenuEffect.Login -> login()
            PostMenuEffect.Started, PostMenuEffect.None -> Unit
        }
    }
}

val LocalFeedx = staticCompositionLocalOf<FeedxUi?> { null }

/** Menu items that flip a two-state choice on the post: a light haptic as they are picked. */
internal val MenuToggles = setOf(PostMenuItem.BOOKMARKS, PostMenuItem.REBLOG, PostMenuItem.UNDO_REBLOG)

/** Every overlay of [ui]; mounted once at the root. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FeedxOverlays(ui: FeedxUi) {
    val colors = LocalEcencyColors.current
    val scope = rememberCoroutineScope()
    val env = ui.env
    val actions by env.postActions.state.collectAsState()

    ui.menu?.let { request ->
        val items by produceState<List<PostMenuItem>?>(null, request) { value = env.postActions.menu(request.post, request.context) }
        // read here, before the sheet: Compose passes on a change only of what was read, and an answer from a worker
        // thread (tests) can come while the sheet is composed for the first time
        val list = items
        ModalBottomSheet(onDismissRequest = { ui.menu = null }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = colors.background) {
            // scrolls: the menu is taller than a short window at a larger text size
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(bottom = 12.dp).testTag("postMenu")) {
                if (list == null) {
                    LoadingBlock()
                } else {
                    list.forEach { item ->
                        Text(
                            item.title,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = if (item.destructive) colors.redText else colors.text,
                            modifier = Modifier.fillMaxWidth().clickable(role = Role.Button) {
                                ui.menu = null
                                if (item in MenuToggles) ui.haptics(com.ecency.core.app.HapticEvent.TOGGLE)
                                scope.launch { ui.select(item, request.post, request.root) }
                            }.padding(horizontal = 24.dp, vertical = 14.dp).testTag("menu:${item.id}"),
                        )
                    }
                }
            }
        }
    }

    ui.confirm?.let { c ->
        AlertDialog(
            onDismissRequest = { ui.confirm = null },
            title = { Text(c.title) },
            text = c.body?.let { { Text(it) } },
            confirmButton = {
                TextButton(onClick = {
                    ui.confirm = null
                    env.postActions.confirm(c.item, c.post, c.user)
                }, modifier = Modifier.testTag("confirm")) { Text(c.confirmLabel) }
            },
            dismissButton = { TextButton(onClick = { ui.confirm = null }) { Text(UiCopy.CANCEL) } },
        )
    }

    ui.notes?.let { n ->
        // the one notes sheet (CommunityScreens.kt): hivemind's rules on the reason live in ModNotes
        ModNotesSheet(
            onConfirm = { text ->
                ui.notes = null
                env.postActions.confirm(n.item, n.post, n.user, text)
            },
            onDismiss = { ui.notes = null },
            title = n.title, description = n.description, placeholder = n.placeholder, confirmLabel = n.confirmLabel,
            typed = ui.sheets.notesText,
        )
    }

    actions.alert?.let { a ->
        AlertDialog(
            onDismissRequest = { env.postActions.dismissAlert() },
            title = { Text(a.title) },
            text = { Text(a.message) },
            confirmButton = { TextButton(onClick = { env.postActions.dismissAlert() }) { Text(UiCopy.OK) } },
        )
    }

    ui.crossPost?.let { post -> CrossPostSheet(ui, post) }
    ui.translate?.let { post -> TranslationSheet(ui, post) }
    ui.translateText?.let { text -> TranslationSheet(ui, text, onDismiss = { ui.translateText = null }) { ui.env.selectionTranslationModel(text, ui.host.readerLanguage()) } }
    ui.selectText?.let { r -> SelectTextSheet(ui, r) }
    ui.quickProfile?.let { name -> QuickProfileSheet(ui, name) }
    if (ui.customise) CustomiseFiltersSheet(ui)
}

/** RN crossPostModal. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CrossPostSheet(ui: FeedxUi, post: Post) {
    val colors = LocalEcencyColors.current
    val model = remember(post) { ui.sheets.crossPost.model { ui.env.crossPostModel(post, ui.host.appVersion()) } }
    LaunchedEffect(model) { model.start() }
    val state by model.state.collectAsState()
    LaunchedEffect(state.published) {
        state.published?.let { community ->
            ui.crossPost = null
            ui.open(AppScreen.Feed(com.ecency.core.api.repository.FeedSource.Ranked(com.ecency.core.api.RankedSort.CREATED, community), community))
        }
    }
    var picking by remember { mutableStateOf(false) }
    ModalBottomSheet(onDismissRequest = { if (!state.isPublishing) ui.crossPost = null }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = colors.background) {
        // scrolls: the community picker, the message and the keyboard can push Publish below the screen
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).imePadding().navigationBarsPadding().padding(bottom = 16.dp).testTag("crossPostSheet")) {
            Text(ReadingUiCopy.CROSS_POST, fontWeight = FontWeight.Bold, fontSize = 18.sp, color = colors.text, modifier = Modifier.semantics { heading() })
            Text(
                state.selected?.title ?: ReadingUiCopy.SELECT_COMMUNITY,
                color = if (state.selected == null) colors.darkGray else colors.text,
                modifier = Modifier.padding(top = 12.dp).fillMaxWidth().border(1.dp, colors.border, RoundedCornerShape(8.dp))
                    .clickable(role = Role.Button) { picking = !picking }.padding(12.dp).testTag("pickCommunity"),
            )
            if (picking) {
                OutlinedTextField(state.query, model::search, placeholder = { Text(UiCopy.SEARCH) }, singleLine = true, modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
                // a lazy list bounded to 220 dp: a finite height is safe inside the sheet's scroll, and an account
                // with many subscriptions composes only the rows on screen
                LazyColumn(Modifier.heightIn(max = 220.dp).testTag("communityList")) {
                    if (state.isLoading) item { LoadingBlock() }
                    items(state.filtered, key = { it.name }) { c ->
                        Text(
                            c.title, color = colors.text,
                            modifier = Modifier.fillMaxWidth().clickable(role = Role.Button) { model.select(c); picking = false }.padding(vertical = 10.dp).testTag("community:${c.name}"),
                        )
                    }
                }
            }
            OutlinedTextField(
                state.message, model::setMessage, placeholder = { Text(ReadingUiCopy.SHARE_YOUR_THOUGHTS_HERE) },
                keyboardOptions = ProseKeyboard,
                modifier = Modifier.fillMaxWidth().padding(top = 12.dp).heightIn(min = 100.dp).testTag("crossPostMessage"),
            )
            Text(
                ReadingUiCopy.CROSS_POST_DESCRIPTION,
                fontSize = 12.sp, color = colors.darkGray, modifier = Modifier.padding(top = 8.dp),
            )
            Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = { ui.crossPost = null }, enabled = !state.isPublishing, modifier = Modifier.testTag("crossPostClose")) { Text(UiCopy.CLOSE_CAPS) }
                Button(
                    onClick = model::publish, enabled = state.canPublish,
                    colors = ButtonDefaults.buttonColors(contentColor = androidx.compose.ui.graphics.Color.White, containerColor = colors.blue),
                    modifier = Modifier.testTag("publish"),
                ) {
                    if (state.isPublishing) Spinner(size = 16.dp, color = Color.White)
                    else Text(ReadingUiCopy.PUBLISH, color = Color.White)
                }
            }
        }
    }
}

/** RN post-translation-modal: source and target over the post summary. */
@Composable
private fun TranslationSheet(ui: FeedxUi, post: Post) =
    TranslationSheet(ui, post, onDismiss = { ui.translate = null }) { ui.env.translationSheetModel(post, ui.host.readerLanguage()) }

/** The translation sheet over the model [create] makes for [key] (a post's summary, or a selection's text, #3699). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TranslationSheet(ui: FeedxUi, key: Any, onDismiss: () -> Unit, create: () -> com.ecency.core.app.TranslationSheetModel) {
    val colors = LocalEcencyColors.current
    val model = remember(key) { create() }
    DisposableEffect(model) { onDispose { model.close() } }
    LaunchedEffect(model) { model.start() }
    val state by model.state.collectAsState()
    var pick by remember { mutableStateOf<String?>(null) }
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = colors.background) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).navigationBarsPadding().padding(bottom = 16.dp).testTag("translationSheet")) {
            Text(UiCopy.TRANSLATE, fontWeight = FontWeight.Bold, fontSize = 18.sp, color = colors.text, modifier = Modifier.semantics { heading() })
            Row(Modifier.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                LanguageChip(if (state.source == "auto") UiCopy.AUTO else com.ecency.core.app.Languages.name(state.source)) { pick = "source" }
                Glyph(AppIcon.ARROW_FORWARD, colors.darkGray, 16.dp, Modifier.padding(horizontal = 8.dp))
                LanguageChip(com.ecency.core.app.Languages.name(state.target)) { pick = "target" }
            }
            if (pick != null) {
                LazyColumn(Modifier.heightIn(max = 260.dp)) {
                    if (pick == "source") item { Text(UiCopy.AUTO, color = colors.text, modifier = Modifier.fillMaxWidth().clickable(role = Role.Button) { model.setSource("auto"); pick = null }.padding(10.dp)) }
                    items(state.languages, key = { it.first }) { (code, name) ->
                        Text(name, color = colors.text, modifier = Modifier.fillMaxWidth().clickable(role = Role.Button) {
                            if (pick == "source") model.setSource(code) else model.setTarget(code)
                            pick = null
                        }.padding(10.dp))
                    }
                }
            }
            Text(state.original, maxLines = 3, overflow = TextOverflow.Ellipsis, fontSize = 13.sp, color = colors.darkGray)
            // the rest of the sheet's height, scrolling: a long selection's translation can be taller than the screen
            Box(Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(top = 12.dp).heightIn(min = 80.dp)) {
                when {
                    state.isLoading -> LoadingBlock()
                    state.error != null -> Text(state.error!!, color = colors.redText, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    else -> Text(state.translated ?: "", color = colors.text, modifier = Modifier.testTag("translated"))
                }
            }
        }
    }
}

/** The post menu's Select text (#3699): the whole body as one selectable text, with the body's selection menu. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SelectTextSheet(ui: FeedxUi, request: MenuRequest) {
    val colors = LocalEcencyColors.current
    val model = remember(request.post) { ui.env.selectTextModel(request.post) }
    DisposableEffect(model) { onDispose { model.close() } }
    LaunchedEffect(model) { model.start() }
    val state by model.state.collectAsState()
    val close = { ui.selectText = null }
    ModalBottomSheet(onDismissRequest = close, containerColor = colors.background, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().testTag("selectTextSheet")) {
            Text(
                com.ecency.core.l10n.L.native.reading.selectText, fontWeight = FontWeight.Bold, fontSize = 18.sp, color = colors.text,
                modifier = Modifier.padding(horizontal = 20.dp).semantics { heading() },
            )
            val text = state.text
            if (text == null) {
                LoadingBlock()
            } else {
                com.ecency.app.render.SelectableBodyText({ action, selected ->
                    // the next sheet takes over: this one goes first (a sheet over a sheet loses the second)
                    close()
                    ui.bodySelection(action, selected, request.post, request.root)
                }) {
                    Text(
                        text, color = colors.text, fontSize = 16.sp, lineHeight = 24.sp,
                        style = androidx.compose.ui.text.TextStyle(textDirection = androidx.compose.ui.text.style.TextDirection.Content),
                        modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 12.dp).testTag("selectTextBody"),
                    )
                }
            }
        }
    }
}

@Composable
private fun LanguageChip(label: String, onClick: () -> Unit) {
    val colors = LocalEcencyColors.current
    Text(
        label, color = colors.blueText, fontWeight = FontWeight.Bold,
        modifier = Modifier.clip(RoundedCornerShape(16.dp)).background(colors.lightBackground).clickable(onClick = onClick, role = Role.Button).padding(horizontal = 12.dp, vertical = 6.dp),
    )
}

/** RN quickProfileModal. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun QuickProfileSheet(ui: FeedxUi, username: String) {
    val colors = LocalEcencyColors.current
    val model = remember(username) { ui.env.quickProfileModel(username) }
    DisposableEffect(model) { onDispose { model.close() } }
    LaunchedEffect(model) { model.start() }
    val s by model.state.collectAsState()
    ModalBottomSheet(onDismissRequest = { ui.quickProfile = null }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = colors.background) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).navigationBarsPadding().padding(bottom = 16.dp).testTag("quickProfile"),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(contentAlignment = Alignment.Center) {
                androidx.compose.material3.CircularProgressIndicator(
                    progress = { ((s.votingPower ?: 0.0) / 100).toFloat() },
                    modifier = Modifier.size(112.dp), color = colors.blueText, strokeWidth = 6.dp, trackColor = colors.lightBackground,
                )
                Avatar(s.avatarUrl, 96.dp)
            }
            Row(Modifier.padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("@${s.username}", fontWeight = FontWeight.Bold, fontSize = 18.sp, color = colors.text, modifier = Modifier.semantics { heading() }.testTag("qpName"))
                ProBadge(ui.env, s.username, 16.dp)
            }
            s.about?.let { Text(it, maxLines = 2, overflow = TextOverflow.Ellipsis, fontSize = 13.sp, color = colors.darkGray, modifier = Modifier.padding(top = 4.dp)) }
            Text(s.joined, fontSize = 12.sp, color = colors.darkGray, modifier = Modifier.padding(top = 4.dp))
            Row(Modifier.fillMaxWidth().padding(top = 14.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                Stat(UiCopy.FOLLOWER, s.followers?.let { com.ecency.core.l10n.LocaleFormat.integer(it.toLong()) })
                Stat(UiCopy.FOLLOWING, s.following?.let { com.ecency.core.l10n.LocaleFormat.integer(it.toLong()) })
                Stat(UiCopy.POSTS, s.posts?.let { com.ecency.core.l10n.LocaleFormat.integer(it.toLong()) })
            }
            Row(Modifier.fillMaxWidth().padding(top = 10.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                Stat(UiCopy.RESOURCE_CREDITS, s.resourceCredits)
                Stat(UiCopy.REPUTATION, s.reputation?.let { com.ecency.core.l10n.LocaleFormat.integer(it.toLong()) })
            }
            if (s.showActions && !s.isOwn) {
                val haptics = rememberHaptics()
                Row(Modifier.padding(top = 14.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(
                        onClick = { haptics(com.ecency.core.app.HapticEvent.TOGGLE); model.follow() }, enabled = s.canFollow,
                        colors = ButtonDefaults.buttonColors(contentColor = androidx.compose.ui.graphics.Color.White, containerColor = colors.blue), modifier = Modifier.testTag("qpFollow"),
                    ) {
                        // the label swaps with a crossfade as the follow lands (Motion.kt)
                        AnimatedSwap(if (s.isMuted) UiCopy.MUTED else if (s.isFollowing) UiCopy.FOLLOWING else UiCopy.FOLLOW, label = "qpFollow") { Text(it, color = Color.White) }
                    }
                    TextButton(onClick = { haptics(com.ecency.core.app.HapticEvent.TOGGLE); model.toggleFavorite() }, enabled = s.canFavorite, modifier = Modifier.testTag("qpFavorite")) {
                        val ink by androidx.compose.animation.animateColorAsState(if (s.isFavorite) colors.redText else colors.blueText, LocalMotion.current.fade(), label = "qpFavorite")
                        AnimatedSwap(s.isFavorite, Modifier.popOnChange(s.isFavorite, enabled = s.isFavorite), label = "qpFavorite") { on ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(ReadingUiCopy.FAVOURITE, color = ink)
                                if (on) Glyph(AppIcon.HEART, ink, 16.dp, Modifier.padding(start = 4.dp), filled = true)
                            }
                        }
                    }
                    // RN quickProfile ActionPanel: the direct message with this account
                    val chatScope = androidx.compose.runtime.rememberCoroutineScope()
                    TextButton(onClick = {
                        openDirectMessage(ui.env, chatScope, username) { screen -> ui.quickProfile = null; ui.open(screen) }
                    }, enabled = !s.actionRunning, modifier = Modifier.testTag("qpMessage")) { Text(UiCopy.MESSAGE, color = colors.blueText) }
                }
            }
            TextButton(onClick = {
                ui.quickProfile = null
                ui.open(AppScreen.Profile(username))
            }, modifier = Modifier.padding(top = 8.dp).testTag("qpFull")) { Text(UiCopy.VIEW_FULL_PROFILE, fontWeight = FontWeight.Bold) }
        }
    }
}

@Composable
private fun Stat(label: String, value: String?) {
    val colors = LocalEcencyColors.current
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value ?: "--", fontWeight = FontWeight.Bold, color = colors.text)
        Text(label, fontSize = 12.sp, color = colors.darkGray)
    }
}

@Composable
private fun CustomiseFiltersSheet(ui: FeedxUi) = CustomiseTabsSheet(
    saved = FeedTabs.saved(ui.env.prefs), all = FeedFilter.entries, label = { it.label }, key = { it.key },
    onApply = { FeedTabs.save(ui.env.prefs, it) }, onDismiss = { ui.customise = false }, onChosen = { ui.sheets.filtersChosen = it },
)

/**
 * RN customiseFiltersModal: selected first (in tab order), then available; APPLY needs three. The home feed's filters and
 * another account's profile tabs (#3783). [onApply] answers null when saved (the sheet closes), else the alert text.
 * [onChosen] says whether something was chosen that is not applied yet.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun <T> CustomiseTabsSheet(saved: List<T>, all: List<T>, label: (T) -> String, key: (T) -> String, onApply: (List<T>) -> String?, onDismiss: () -> Unit, onChosen: (Boolean) -> Unit = {}) {
    val colors = LocalEcencyColors.current
    // the choice in progress, saved by key with the activity, so a rotation keeps what was not applied yet
    val selected = androidx.compose.runtime.saveable.rememberSaveable(
        saver = androidx.compose.runtime.saveable.listSaver<androidx.compose.runtime.snapshots.SnapshotStateList<T>, String>(
            save = { list -> list.map(key) },
            restore = { keys -> mutableStateListOf<T>().apply { addAll(keys.mapNotNull { k -> all.firstOrNull { key(it) == k } }) } },
        ),
    ) { mutableStateListOf<T>().apply { addAll(saved) } }
    val chosen = selected.toList() != saved
    androidx.compose.runtime.SideEffect { onChosen(chosen) }
    var alert by remember { mutableStateOf<String?>(null) }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = colors.background) {
        // scrolls: every filter, selected and available, is taller than a short window
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).navigationBarsPadding().padding(bottom = 16.dp).testTag("customiseSheet")) {
            Text(ReadingUiCopy.CUSTOMISE_FILTERS, fontWeight = FontWeight.Bold, fontSize = 18.sp, color = colors.text, modifier = Modifier.semantics { heading() })
            Text(ReadingUiCopy.SELECTED_FILTERS, fontWeight = FontWeight.Bold, color = colors.darkGray, modifier = Modifier.padding(top = 12.dp))
            if (selected.isEmpty()) Text(ReadingUiCopy.PLEASE_ADD_FROM_AVAILABLE, fontSize = 12.sp, color = colors.darkGray)
            selected.toList().forEachIndexed { index, f ->
                FilterRow(label(f), key(f), true, onToggle = { selected.remove(f) },
                    onUp = if (index > 0) ({ selected.removeAt(index); selected.add(index - 1, f) }) else null,
                    onDown = if (index < selected.size - 1) ({ selected.removeAt(index); selected.add(index + 1, f) }) else null)
            }
            Text(ReadingUiCopy.AVAILABLE_FILTERS, fontWeight = FontWeight.Bold, color = colors.darkGray, modifier = Modifier.padding(top = 12.dp))
            all.filter { it !in selected }.forEach { f -> FilterRow(label(f), key(f), false, onToggle = { selected.add(f) }, null, null) }
            Button(
                onClick = {
                    val error = onApply(selected.toList())
                    if (error == null) onDismiss() else alert = error
                },
                colors = ButtonDefaults.buttonColors(contentColor = androidx.compose.ui.graphics.Color.White, containerColor = colors.blue),
                modifier = Modifier.align(Alignment.End).padding(top = 12.dp).testTag("applyFilters"),
            ) { Text(ReadingUiCopy.APPLY_CAPS, color = Color.White) }
        }
    }
    alert?.let {
        AlertDialog(onDismissRequest = { alert = null }, text = { Text(it) }, confirmButton = { TextButton(onClick = { alert = null }) { Text(UiCopy.OK) } })
    }
}

@Composable
private fun FilterRow(label: String, key: String, checked: Boolean, onToggle: () -> Unit, onUp: (() -> Unit)?, onDown: (() -> Unit)?) {
    val colors = LocalEcencyColors.current
    Row(Modifier.fillMaxWidth().testTag("filter:$key"), verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, { onToggle() })
        Text(label, color = colors.text, modifier = Modifier.weight(1f))
        if (onUp != null) Glyph(AppIcon.ARROW_UP, colors.darkGray, 20.dp, Modifier.clickable(onClick = onUp, role = Role.Button).padding(8.dp), description = UiCopy.MOVE_UP)
        if (onDown != null) Glyph(AppIcon.ARROW_DOWN, colors.darkGray, 20.dp, Modifier.clickable(onClick = onDown, role = Role.Button).padding(8.dp), description = UiCopy.MOVE_DOWN)
    }
}

/** The options (dots) button RN puts on cards, comments and the post header. */
@Composable
fun OptionsButton(modifier: Modifier = Modifier, onClick: () -> Unit) {
    val colors = LocalEcencyColors.current
    Box(modifier.iconClickable(radius = 20.dp, onClick = onClick).inMergedRow(LocalMergedRow.current).padding(6.dp).testTag("options")) {
        Glyph(AppIcon.MORE, colors.icon, 24.dp, description = ReadingUiCopy.POST_OPTIONS)
    }
}

/**
 * RN commentView's footer icons on an own reply or wave: Edit, and Delete while nothing stops it ([PostFooter]). Each
 * runs the menu's item ([FeedxUi.select]): the editor, or the menu's confirmation and delete. Tags `<tag>:<item id>`.
 */
@Composable
fun OwnFooterButtons(post: Post, votes: Int, root: PostKey, tag: String) {
    val feedx = LocalFeedx.current ?: return
    val colors = LocalEcencyColors.current
    val merged = LocalMergedRow.current
    val scope = rememberCoroutineScope()
    // the session as Compose state: a row kept across an account switch drops the previous account's buttons
    val user = signedInUser(feedx)
    remember(post, votes, user) { feedx.env.postActions.footer(post, votes) }.forEach { item ->
        Box(Modifier.iconClickable(radius = 20.dp) { scope.launch { feedx.select(item, post, root) } }.inMergedRow(merged).padding(6.dp).testTag("$tag:${item.id}")) {
            Glyph(com.ecency.core.app.PostFooter.icon(item), colors.icon, 20.dp, description = com.ecency.core.app.PostFooter.label(item))
        }
    }
}

/** The signed-in account, observed: a key for what [OwnFooterButtons] and [ownFooterA11yActions] show. */
@Composable
fun signedInUser(feedx: FeedxUi?): String? {
    val ui = feedx ?: return null
    return ui.env.session.state.collectAsState().value.username
}

/** The footer icons as TalkBack actions, for a merged row that hides the icons themselves. */
fun ownFooterA11yActions(feedx: FeedxUi?, post: Post, votes: Int, root: PostKey, scope: kotlinx.coroutines.CoroutineScope): List<androidx.compose.ui.semantics.CustomAccessibilityAction> {
    val ui = feedx ?: return emptyList()
    return ui.env.postActions.footer(post, votes).map { item ->
        a11yAction(com.ecency.core.app.PostFooter.label(item)) { scope.launch { ui.select(item, post, root) } }
    }
}
