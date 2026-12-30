package com.ecency.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import coil3.compose.AsyncImage
import com.ecency.core.app.AppIcon
import com.ecency.core.app.AppScreen
import com.ecency.core.app.AvatarFlair
import com.ecency.core.app.CommunityRecapModel
import com.ecency.core.app.FlairShape
import com.ecency.core.app.RecapBannerState
import com.ecency.core.app.RecapFigure
import com.ecency.core.app.RecapPage
import com.ecency.core.app.RecapPostRow
import com.ecency.core.app.RecapRow
import com.ecency.core.app.RecapStory
import com.ecency.core.app.RecapText
import com.ecency.core.app.YearRecapModel
import com.ecency.core.app.YearRecapState
import kotlin.math.cos
import kotlin.math.sin

/**
 * The year recap (#3811), drawn from the shared pages (RecapCopy.kt): the profile's Recap tab, the story over the
 * whole window, the community's recap sheet, the feed banner and the seasonal flair around the own avatar.
 * The recap's own colours are web's (recap.scss) and the same in both themes, as on web; around them the app theme.
 */
private object RecapColors {
    val NAVY = Color(0xFF081C36)
    val BLUE = Color(0xFF2D5AA0)
    val MUTED = Color(0xFFC4D5EF)
    val EYEBROW = Color(0xFFD5E2F7)
    val ACCENT = Color(0xFFFFC46B)
    val BUTTON = Color(0xFF2D6DCC)
    val LINE = Color(0xFF1D3A66)
    val STRIP = Color(0xFF5D82BD)
    val CARD = Color(0xFFFFFFFF)
    val CARD_TEXT = Color(0xFF1A2233)
    val CARD_MUTED = Color(0xFF4A5568)
    val FAILED = Color(0xFFFF8A80)
}

/** What a recap page's taps do. */
class RecapUi(
    /** A post, a profile or a community. */
    val open: (AppScreen) -> Unit,
    val shareLink: (String) -> Unit,
    /** Downloads the card image and hands it to the share sheet. */
    val shareImage: (String) -> Unit,
    val publish: () -> Unit,
    val setVisible: (Boolean) -> Unit,
)

// ---- the profile tab ----

/**
 * The profile's Recap tab: the year chips, then the year's state (loading, error, no recap) or its pages stacked as
 * cards under their chapter titles, with "Play as a story" and "How we counted".
 */
@Composable
fun RecapTabContent(model: YearRecapModel, ui: RecapUi, onPlay: () -> Unit) {
    val state by model.state.collectAsState()
    val colors = LocalEcencyColors.current
    LaunchedEffect(model) { model.start() }
    var counting by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(16.dp).testTag("recap-tab-content"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        RecapYearChips(state.years, state.year, model::selectYear)
        val pages = state.pages
        val unavailable = state.unavailableText
        when {
            state.error != null && state.recap == null -> RecapErrorCard(model::retry)
            state.isLoading && state.recap == null -> RecapLoadingRow()
            unavailable != null -> RecapNoticeCard(unavailable.first, unavailable.second)
            pages.isNotEmpty() -> {
                RecapFilledButton(RecapText.PLAY_STORY, "recap-play", Modifier.fillMaxWidth(), onPlay)
                Text(
                    RecapText.HOW_WE_COUNTED, color = colors.blueText, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(role = Role.Button) { counting = true }
                        .padding(vertical = 10.dp, horizontal = 4.dp).testTag("recap-how"),
                )
                if (state.yearSoFar) Text(RecapText.YEAR_SO_FAR, color = colors.darkGray, fontSize = 13.sp, modifier = Modifier.testTag("recap-year-so-far"))
                pages.forEach { page ->
                    Text(
                        state.voice.chapter(page.chapter), color = colors.text, fontSize = 16.sp, fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(top = 8.dp).semantics { heading() },
                    )
                    RecapPageCard(page, state, ui)
                }
            }
        }
    }
    if (counting) RecapCountedSheet(community = false) { counting = false }
}

/** The years, newest first; the selected one filled. They wrap to a second row, as on iOS (a Row squeezed the last). */
@Composable
private fun RecapYearChips(years: List<Int>, selected: Int, onSelect: (Int) -> Unit) {
    val colors = LocalEcencyColors.current
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        years.forEach { year ->
            val on = year == selected
            Text(
                year.toString(),
                color = if (on) Color.White else colors.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.clip(RoundedCornerShape(50)).background(if (on) colors.blue else colors.lightBackground)
                    .clickable(role = Role.Tab) { onSelect(year) }.semantics { this.selected = on }
                    .padding(horizontal = 16.dp, vertical = 8.dp).testTag("recap-year-$year"),
            )
        }
    }
}

@Composable
private fun RecapLoadingRow() {
    val colors = LocalEcencyColors.current
    Row(Modifier.fillMaxWidth().padding(vertical = 24.dp).testTag("recap-loading"), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        Spinner(size = 20.dp)
        Text(RecapText.LOADING, color = colors.darkGray, fontSize = 14.sp, modifier = Modifier.padding(start = 10.dp))
    }
}

@Composable
private fun RecapErrorCard(onRetry: () -> Unit) {
    val colors = LocalEcencyColors.current
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(colors.lightBackground).padding(16.dp).testTag("recap-error"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(RecapText.ERROR_TITLE, color = colors.text, fontSize = 16.sp, fontWeight = FontWeight.Bold, modifier = Modifier.semantics { heading() })
        Text(RecapText.ERROR_TEXT, color = colors.darkGray, fontSize = 14.sp)
        PillButton(RecapText.RETRY, filled = true, onClick = onRetry, modifier = Modifier.testTag("recap-retry"))
    }
}

@Composable
private fun RecapNoticeCard(title: String, text: String) {
    val colors = LocalEcencyColors.current
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(colors.lightBackground).padding(16.dp).testTag("recap-unavailable"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(title, color = colors.text, fontSize = 16.sp, fontWeight = FontWeight.Bold, modifier = Modifier.semantics { heading() })
        Text(text, color = colors.darkGray, fontSize = 14.sp)
    }
}

/** "How we counted": what each figure means (web how-we-counted.tsx). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RecapCountedSheet(community: Boolean, onDismiss: () -> Unit) {
    val colors = LocalEcencyColors.current
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = colors.background) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(horizontal = 20.dp).padding(bottom = 24.dp).testTag("recap-counted"),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(RecapText.HOW_WE_COUNTED, color = colors.text, fontSize = 18.sp, fontWeight = FontWeight.Bold, modifier = Modifier.semantics { heading() })
            RecapText.counted(community).forEach { line ->
                Row {
                    Box(Modifier.padding(top = 7.dp, end = 10.dp).size(5.dp).clip(CircleShape).background(colors.darkGray))
                    Text(line, color = colors.text, fontSize = 14.sp, lineHeight = 20.sp)
                }
            }
        }
    }
}

// ---- one page ----

/** One recap page as a card: the same in the tab's list and in the story. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RecapPageCard(page: RecapPage, state: YearRecapState, ui: RecapUi, modifier: Modifier = Modifier) {
    Column(
        modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(RecapColors.BLUE).padding(20.dp).testTag("recap-page:${page.chapter.name}"),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        when (page) {
            is RecapPage.Intro -> {
                Eyebrow(page.eyebrow)
                Title(page.title)
                Text(page.text, color = RecapColors.MUTED, fontSize = 15.sp, lineHeight = 21.sp)
                if (page.chips.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    page.chips.forEach { chip ->
                        Text(chip, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.clip(RoundedCornerShape(50)).background(RecapColors.NAVY).padding(horizontal = 12.dp, vertical = 6.dp))
                    }
                }
            }
            is RecapPage.Writing -> {
                Eyebrow(page.eyebrow)
                Hero(page.hero, page.heroLine)
                page.bookLine?.let { Text(it, color = RecapColors.ACCENT, fontSize = 15.sp, fontWeight = FontWeight.SemiBold) }
                Figures(page.figures)
                page.topPost?.let { post ->
                    Eyebrow(page.topPostLabel)
                    PostCard(post, ui)
                }
                page.busiest?.let { Text(it, color = RecapColors.MUTED, fontSize = 14.sp) }
            }
            is RecapPage.People -> {
                Eyebrow(page.eyebrow)
                Text(page.line, color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold, lineHeight = 24.sp)
                if (page.people.isNotEmpty()) Panel {
                    page.people.forEachIndexed { i, row ->
                        if (i > 0) HorizontalDivider(color = RecapColors.LINE)
                        PersonRow(row) { ui.open(AppScreen.Profile(row.name)) }
                    }
                }
                if (page.places.isNotEmpty()) {
                    Eyebrow(page.placesLabel)
                    page.places.forEach { place -> PlaceCard(place) { ui.open(AppScreen.Community(place.name)) } }
                }
            }
            is RecapPage.Rewards -> {
                Eyebrow(page.eyebrow)
                Hero(page.hero, page.heroLine, accent = true)
                Figures(page.figures)
                Text(page.note, color = RecapColors.MUTED, fontSize = 13.sp, lineHeight = 18.sp)
            }
            is RecapPage.Persona -> {
                Eyebrow(page.eyebrow)
                Text(page.name, color = RecapColors.ACCENT, fontSize = 34.sp, fontWeight = FontWeight.Black, lineHeight = 38.sp, modifier = Modifier.semantics { heading() })
                Text(page.text, color = Color.White, fontSize = 16.sp, lineHeight = 22.sp)
                if (page.badges.isNotEmpty()) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    page.badges.forEach { badge ->
                        Column(Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).background(RecapColors.NAVY).padding(12.dp)) {
                            Text(badge.value, color = RecapColors.ACCENT, fontSize = 20.sp, fontWeight = FontWeight.Black, maxLines = 1)
                            Text(badge.label, color = RecapColors.MUTED, fontSize = 12.sp, lineHeight = 16.sp)
                        }
                    }
                }
            }
            is RecapPage.Year -> {
                Eyebrow(page.eyebrow)
                Title(page.title)
                Figures(page.figures)
                page.topPost?.let { post ->
                    Eyebrow(page.highlightLabel)
                    PostCard(post, ui)
                }
                page.next?.let { Text(it, color = RecapColors.MUTED, fontSize = 14.sp) }
            }
            is RecapPage.Share -> SharePage(page, state, ui)
        }
    }
}

@Composable
private fun Eyebrow(text: String) =
    Text(text.uppercase(), color = RecapColors.EYEBROW, fontSize = 12.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp, modifier = Modifier.semantics { heading() })

@Composable
private fun Title(text: String) = Text(text, color = Color.White, fontSize = 26.sp, fontWeight = FontWeight.Bold, lineHeight = 31.sp)

@Composable
private fun Hero(hero: String?, line: String?, accent: Boolean = false) {
    Column {
        hero?.let {
            Text(it, color = if (accent) RecapColors.ACCENT else Color.White, fontSize = 52.sp, fontWeight = FontWeight.Black, lineHeight = 56.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        line?.let { Text(it, color = RecapColors.MUTED, fontSize = 15.sp) }
    }
}

@Composable
private fun Panel(content: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(RecapColors.NAVY).padding(horizontal = 14.dp)) { content() }
}

/** Label left, value right, rows apart by a thin line. */
@Composable
private fun Figures(figures: List<RecapFigure>) {
    if (figures.isEmpty()) return
    Panel {
        figures.forEachIndexed { i, f ->
            if (i > 0) HorizontalDivider(color = RecapColors.LINE)
            Row(Modifier.fillMaxWidth().padding(vertical = 12.dp).semantics(mergeDescendants = true) {}, verticalAlignment = Alignment.CenterVertically) {
                Text(f.label, color = RecapColors.MUTED, fontSize = 14.sp, modifier = Modifier.weight(1f).padding(end = 8.dp))
                Text(f.value, color = if (f.accent) RecapColors.ACCENT else Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
private fun PostCard(post: RecapPostRow, ui: RecapUi) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(RecapColors.CARD)
            .clickable(role = Role.Button) { ui.open(AppScreen.Post(post.author, post.permlink)) }.padding(12.dp).testTag("recap-post:${post.permlink}"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        post.image?.let {
            AsyncImage(it, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.padding(end = 12.dp).size(56.dp).clip(RoundedCornerShape(8.dp)))
        }
        Column(Modifier.weight(1f)) {
            Text(post.title, color = RecapColors.CARD_TEXT, fontSize = 15.sp, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(post.detail, color = RecapColors.CARD_MUTED, fontSize = 13.sp, modifier = Modifier.padding(top = 2.dp))
            post.community?.let { Text(it, color = RecapColors.CARD_MUTED, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 2.dp)) }
        }
    }
}

@Composable
private fun PersonRow(row: RecapRow, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).padding(vertical = 12.dp).testTag("recap-person:${row.name}"), verticalAlignment = Alignment.CenterVertically) {
        Text("@${row.name}", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f).padding(end = 8.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(row.detail, color = RecapColors.MUTED, fontSize = 13.sp, textAlign = TextAlign.End)
    }
}

@Composable
private fun PlaceCard(row: RecapRow, onClick: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(RecapColors.CARD).clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 10.dp).testTag("recap-place:${row.name}"),
    ) {
        Text(row.name, color = RecapColors.CARD_TEXT, fontSize = 15.sp, fontWeight = FontWeight.Bold)
        Text(row.detail, color = RecapColors.CARD_MUTED, fontSize = 13.sp)
    }
}

/** A filled recap button: white text on the recap blue, at least 48 dp tall. */
@Composable
private fun RecapFilledButton(text: String, tag: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(
        modifier.heightIn(min = 48.dp).clip(RoundedCornerShape(24.dp)).background(RecapColors.BUTTON).clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 12.dp).testTag(tag),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
    }
}

@Composable
private fun SharePage(page: RecapPage.Share, state: YearRecapState, ui: RecapUi) {
    Eyebrow(page.eyebrow)
    page.cardUrl?.let { url ->
        AsyncImage(
            url, contentDescription = RecapText.cardAlt(state.account, state.year), contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxWidth().aspectRatio(1200f / 630f).clip(RoundedCornerShape(12.dp)).background(RecapColors.NAVY).testTag("recap-card"),
        )
    }
    page.cardHint?.let { Text(it, color = RecapColors.MUTED, fontSize = 13.sp) }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (page.canPublish) RecapFilledButton(RecapText.PUBLISH_POST, "recap-publish", Modifier.fillMaxWidth(), ui.publish)
        RecapFilledButton(RecapText.SHARE_LINK, "recap-share-link", Modifier.fillMaxWidth()) { ui.shareLink(page.link) }
        page.cardUrl?.let { url -> RecapFilledButton(RecapText.SHARE_CARD, "recap-share-card", Modifier.fillMaxWidth()) { ui.shareImage(url) } }
        page.storyUrl?.let { url -> RecapFilledButton(RecapText.SHARE_STORY, "recap-share-story", Modifier.fillMaxWidth()) { ui.shareImage(url) } }
    }
    if (page.canPublish) Text(RecapText.PUBLISH_HINT, color = RecapColors.MUTED, fontSize = 13.sp, lineHeight = 18.sp)
    if (page.showsVisibility) {
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(RecapColors.CARD).padding(horizontal = 14.dp, vertical = 6.dp)) {
            Row(
                Modifier.fillMaxWidth().toggleable(value = !state.hidden, enabled = !state.savingVisibility, role = Role.Switch, onValueChange = ui.setVisible)
                    .testTag("recap-visibility"),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(RecapText.SHOW_ON_PROFILE, color = RecapColors.CARD_TEXT, fontSize = 15.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f).padding(end = 8.dp))
                Switch(
                    checked = !state.hidden, onCheckedChange = null, enabled = !state.savingVisibility,
                    colors = SwitchDefaults.colors(checkedTrackColor = RecapColors.BUTTON), modifier = Modifier.padding(vertical = 8.dp),
                )
            }
            Text(RecapText.SHOW_ON_PROFILE_HINT, color = RecapColors.CARD_MUTED, fontSize = 13.sp, lineHeight = 18.sp, modifier = Modifier.padding(bottom = 8.dp))
            if (state.visibilityFailed) {
                Text(RecapText.HIDE_FAILED, color = Color(0xFFC62828), fontSize = 13.sp, modifier = Modifier.padding(bottom = 8.dp).testTag("recap-visibility-failed"))
            }
        }
    }
}

// ---- the story ----

/**
 * The story over the whole window (web recap-story.tsx): one page at a time under progress segments, close at the
 * top, back / position / forward at the bottom. A tap on the third at the end turns forward, on the one at the start
 * back, as the buttons under them (not on a link or a button); it never turns by itself. Back and a pull down close it.
 */
@Composable
fun RecapStoryWindow(model: YearRecapModel, ui: RecapUi, onClose: () -> Unit) {
    val state by model.state.collectAsState()
    val pages = state.pages
    var index by rememberSaveable { mutableIntStateOf(0) }
    val close by rememberUpdatedState(onClose)
    // the pages can go under it (the rewards chapter leaves with the session): none left, nothing to show
    LaunchedEffect(pages.isEmpty(), state.isLoading) { if (pages.isEmpty() && !state.isLoading) close() }
    if (pages.isEmpty()) return
    val count = pages.size
    val i = RecapStory.clamp(index, count)
    val next = { index = RecapStory.next(i, count) }
    val previous = { index = RecapStory.previous(i, count) }
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val pullPx = with(LocalDensity.current) { 96.dp.toPx() }
    val pullToClose = remember(pullPx) {
        object : NestedScrollConnection {
            var pulled = 0f
            var closed = false

            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput && available.y > 0f) {
                    pulled += available.y
                    if (pulled > pullPx && !closed) { closed = true; close() }
                } else if (consumed.y != 0f || available.y < 0f) {
                    pulled = 0f
                }
                return Offset.Zero
            }

            override suspend fun onPreFling(available: Velocity): Velocity { pulled = 0f; return Velocity.Zero }
        }
    }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        val label = RecapText.storyLabel(state.account, state.year)
        Box(Modifier.fillMaxSize().background(RecapColors.NAVY).semantics { paneTitle = label }.testTag("recap-story")) {
            Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    repeat(count) { n ->
                        Box(Modifier.weight(1f).height(3.dp).clip(RoundedCornerShape(2.dp)).background(if (n <= i) Color.White else Color.White.copy(alpha = 0.3f)))
                    }
                }
                Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(state.voice.chapter(pages[i].chapter), color = RecapColors.EYEBROW, fontSize = 13.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f).padding(start = 8.dp))
                    StoryIcon(AppIcon.CLOSE, RecapText.CLOSE_STORY, "recap-story-close", enabled = true, onClick = onClose)
                }
                Box(
                    Modifier.weight(1f).fillMaxWidth()
                        .pointerInput(count, i, rtl) {
                            detectTapGestures { at ->
                                val fromStart = if (rtl) size.width - at.x else at.x
                                when {
                                    fromStart > size.width * 2f / 3f -> next()
                                    fromStart < size.width / 3f -> previous()
                                }
                            }
                        }
                        .nestedScroll(pullToClose)
                        .testTag("recap-story-page"),
                ) {
                    // the scroll is the page's own: the next chapter opens at its heading, not where the last one was left
                    androidx.compose.runtime.key(i) {
                        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp)) {
                            RecapPageCard(pages[i], state, ui)
                        }
                    }
                }
                Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    StoryIcon(AppIcon.CHEVRON_LEFT, RecapText.STORY_PREV, "recap-story-prev", enabled = i > 0, onClick = previous)
                    Text(RecapText.position(i, count), color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center, modifier = Modifier.weight(1f).testTag("recap-story-position"))
                    StoryIcon(AppIcon.CHEVRON_RIGHT, RecapText.STORY_NEXT, "recap-story-next", enabled = i < count - 1, onClick = next)
                }
            }
        }
    }
}

@Composable
private fun StoryIcon(icon: AppIcon, label: String, tag: String, enabled: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.size(48.dp).clip(CircleShape).clickable(enabled = enabled, role = Role.Button, onClick = onClick).testTag(tag),
        contentAlignment = Alignment.Center,
    ) {
        Glyph(icon, if (enabled) Color.White else Color.White.copy(alpha = 0.3f), 26.dp, description = label)
    }
}

// ---- the community's recap ----

/** A community's year in a sheet (web community-recap.tsx): the year chips, then the year or why there is none. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CommunityRecapSheet(model: CommunityRecapModel, onOpen: (AppScreen) -> Unit, onDismiss: () -> Unit) {
    val colors = LocalEcencyColors.current
    val state by model.state.collectAsState()
    LaunchedEffect(model) { model.start() }
    var counting by remember { mutableStateOf(false) }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = colors.background) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(horizontal = 16.dp).padding(bottom = 24.dp).testTag("community-recap-sheet"),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            RecapYearChips(state.years, state.year, model::selectYear)
            val view = state.view
            val unavailable = state.unavailableText
            when {
                state.error != null && view == null -> RecapErrorCard(model::retry)
                state.isLoading && view == null -> RecapLoadingRow()
                unavailable != null -> RecapNoticeCard(unavailable.first, unavailable.second)
                view != null -> Column(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(RecapColors.BLUE).padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Title(view.title)
                    FigureGrid(view.figures)
                    view.busiest?.let { Text(it, color = RecapColors.MUTED, fontSize = 14.sp) }
                    val ui = RecapUi(open = onOpen, shareLink = {}, shareImage = {}, publish = {}, setVisible = {})
                    if (view.topPosts.isNotEmpty()) {
                        Eyebrow(view.topPostsLabel)
                        view.topPosts.forEach { PostCard(it, ui) }
                    }
                    if (view.topAuthors.isNotEmpty()) {
                        Eyebrow(view.topAuthorsLabel)
                        Panel { view.topAuthors.forEachIndexed { n, row -> if (n > 0) HorizontalDivider(color = RecapColors.LINE); PersonRow(row) { onOpen(AppScreen.Profile(row.name)) } } }
                    }
                    if (view.mostReplies.isNotEmpty()) {
                        Eyebrow(view.mostRepliesLabel)
                        Panel { view.mostReplies.forEachIndexed { n, row -> if (n > 0) HorizontalDivider(color = RecapColors.LINE); PersonRow(row) { onOpen(AppScreen.Profile(row.name)) } } }
                    }
                }
            }
            Text(
                RecapText.HOW_WE_COUNTED, color = colors.blueText, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(role = Role.Button) { counting = true }.padding(vertical = 10.dp, horizontal = 4.dp).testTag("community-recap-how"),
            )
        }
    }
    if (counting) RecapCountedSheet(community = true) { counting = false }
}

/** Figures as tiles, two to a row. */
@Composable
private fun FigureGrid(figures: List<RecapFigure>) {
    figures.chunked(2).forEach { pair ->
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            pair.forEach { f ->
                Column(Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).background(RecapColors.NAVY).padding(12.dp).semantics(mergeDescendants = true) {}) {
                    Text(f.value, color = if (f.accent) RecapColors.ACCENT else Color.White, fontSize = 22.sp, fontWeight = FontWeight.Black, maxLines = 1)
                    Text(f.label, color = RecapColors.MUTED, fontSize = 12.sp)
                }
            }
            if (pair.size == 1) Spacer(Modifier.weight(1f))
        }
    }
}

// ---- the feed banner ----

/** "Your year is ready" above the feed in the season (web recap-banner.tsx). */
@Composable
fun RecapBanner(state: RecapBannerState, onOpen: () -> Unit, onDismiss: () -> Unit) {
    val title = state.title ?: return
    // the Advent banner's frame (#3741, web #2281): its margins, corners, insets and close button, in the recap's
    // colours, with a strip of month bars where Advent hung its lights
    Box(
        Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 12.dp, bottom = 8.dp).clip(RoundedCornerShape(16.dp))
            .background(Brush.horizontalGradient(listOf(RecapColors.NAVY, RecapColors.BLUE))).testTag("recap-banner"),
    ) {
        Canvas(Modifier.matchParentSize()) { monthStrip() }
        Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 48.dp, top = 24.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, color = Color.White, fontSize = 18.sp, lineHeight = 22.sp, fontWeight = FontWeight.Bold, modifier = Modifier.semantics { heading() })
            Text(RecapText.BANNER_TEXT, color = RecapColors.MUTED, fontSize = 13.sp, lineHeight = 18.sp)
            RecapFilledButton(RecapText.BANNER_OPEN, "recap-banner-open", Modifier.padding(top = 8.dp), onOpen)
        }
        BannerClose(onDismiss)
    }
}

/** Web recap-banner.tsx SKYLINE: bar heights in percent, a year with a December high (the third from the end). */
private val SKYLINE = listOf(35, 50, 40, 65, 45, 55, 70, 40, 60, 50, 75, 45, 55, 65, 50, 80, 60, 45, 70, 55, 85, 100, 60, 50)

private fun androidx.compose.ui.graphics.drawscope.DrawScope.monthStrip() {
    val inset = 12.dp.toPx()
    // the strip ends before the 48 dp close button (web's smaller close sits over the last bar)
    val end = 56.dp.toPx()
    val top = 8.dp.toPx()
    val height = 16.dp.toPx()
    val bar = 6.dp.toPx()
    val step = (size.width - inset - end - bar) / (SKYLINE.size - 1)
    SKYLINE.forEachIndexed { i, h ->
        val barHeight = height * h / 100f
        drawRoundRect(
            if (i == SKYLINE.size - 3) RecapColors.ACCENT else RecapColors.STRIP,
            topLeft = Offset(inset + i * step, top + height - barHeight),
            size = androidx.compose.ui.geometry.Size(bar, barHeight),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(bar / 2f),
        )
    }
}

@Composable
private fun BoxScope.BannerClose(onDismiss: () -> Unit) {
    Box(
        Modifier.align(Alignment.TopEnd).padding(4.dp).size(40.dp).clip(CircleShape).clickable(role = Role.Button, onClick = onDismiss)
            .semantics { contentDescription = RecapText.BANNER_DISMISS }.testTag("recap-banner-dismiss"),
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.size(26.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.15f)), contentAlignment = Alignment.Center) {
            Glyph(AppIcon.CLOSE, Color.White, 16.dp)
        }
    }
}

// ---- the seasonal flair around the own avatar ----

/**
 * The flair ([AvatarFlair]) drawn around an avatar of [diameter] at this box's centre: marks centred on the avatar's
 * edge, so they reach past it (nothing clips them here). Decorative: no label.
 */
@Composable
fun AvatarFlairMarks(flair: AvatarFlair, diameter: Dp, modifier: Modifier = Modifier) {
    Canvas(modifier.size(diameter).testTag("avatar-flair")) { drawFlair(flair, diameter.toPx()) }
}

internal fun DrawScope.drawFlair(flair: AvatarFlair, d: Float) {
    val r = d / 2f
    val c = Offset(size.width / 2f, size.height / 2f)
    flair.stringColor?.let { drawCircle(Color(it), radius = r, center = c, style = Stroke(width = d / 24f)) }
    flair.marks.forEachIndexed { i, mark ->
        val a = Math.toRadians(mark.angle)
        val at = Offset(c.x + r * sin(a).toFloat(), c.y - r * cos(a).toFloat())
        val w = (mark.size * d).toFloat()
        val color = Color(mark.color)
        when (flair.shape) {
            FlairShape.BULBS -> {
                drawCircle(color, radius = w / 2f, center = at)
                // the cap on the side toward the avatar's centre, a shade darker
                val toCentre = Offset((c.x - at.x) / r, (c.y - at.y) / r)
                val cap = Color(color.red * 0.6f, color.green * 0.6f, color.blue * 0.6f, color.alpha)
                drawCircle(cap, radius = w * 0.15f, center = at + toCentre * (w / 2f))
            }
            FlairShape.CONFETTI -> if (i % 2 == 0) {
                drawCircle(color, radius = w / 2f, center = at)
            } else {
                drawPath(diamond(at, w), color)
            }
        }
    }
}

/** A square turned 45 degrees, [w] across its diagonal, centred on [at]. */
private fun diamond(at: Offset, w: Float) = Path().apply {
    val h = w / 2f
    moveTo(at.x, at.y - h)
    lineTo(at.x + h, at.y)
    lineTo(at.x, at.y + h)
    lineTo(at.x - h, at.y)
    close()
}
