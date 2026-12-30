package com.ecency.app.render

import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription

import androidx.compose.ui.semantics.Role

import androidx.compose.ui.platform.LocalDensity
import com.ecency.app.ui.Glyph
import com.ecency.core.app.AppIcon
import android.graphics.drawable.Animatable
import androidx.compose.runtime.mutableStateSetOf
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import coil3.asDrawable
import com.ecency.core.render.blocks.Inline
import com.ecency.core.render.blocks.imageUrls
import com.ecency.core.render.blocks.isHiveAccountName
import com.ecency.core.render.blocks.TableLayout
import com.ecency.core.render.blocks.plainText
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.rememberUpdatedState
import com.ecency.core.l10n.L
import androidx.compose.foundation.text.contextmenu.builder.item
import androidx.compose.foundation.text.contextmenu.modifier.appendTextContextMenuComponents
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.SelectionState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import com.ecency.core.render.blocks.isRtlContent
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import android.os.Build
import kotlin.math.ceil
import com.ecency.core.render.ImageProxy
import com.ecency.core.render.blocks.Block
import com.ecency.core.render.blocks.BlockParts
import com.ecency.core.render.blocks.BlockStyle
import com.ecency.core.render.blocks.BodyRoom
import com.ecency.core.render.blocks.LinkTarget
import com.ecency.core.app.PostLinkCards
import com.ecency.core.app.UiCopy

/** What the host screen does on taps; mirrors the RN renderer's handler props. */
class PostActions(
    val onLink: (LinkTarget) -> Unit = {},
    /** Image tap: the tapped URL and every body image in document order, for the gallery. */
    val onImage: (url: String, all: List<String>) -> Unit = { _, _ -> },
    /** Paragraph long-press with its plain text, for the copy sheet. */
    val onParagraphLongPress: (plainText: String) -> Unit = {},
    /** A tap on plain paragraph text (not a link): a wave in a list opens its thread. Null leaves taps alone. */
    val onParagraphTap: (() -> Unit)? = null,
    /** Avatar for a mention chip; null draws the chip without one. Invalid account names get none. */
    val avatarUrl: (username: String) -> String? = { if (isHiveAccountName(it)) "https://images.ecency.com/u/$it/avatar/small" else null },
    /**
     * The "Show images" setting. When false each image is a same-size placeholder and its bytes are
     * never requested until the user taps it; a revealed image stays revealed for the session.
     */
    val showImages: Boolean = true,
    /**
     * Set where the body's text is selectable (#3699: the post screen's body and its comments): a long press selects
     * with the system handles, and the text menu's own items get the selected text. Null leaves the text as it was
     * (waves, previews), the long press handing the paragraph to [onParagraphLongPress].
     */
    val onSelection: ((BodySelectionAction, String) -> Unit)? = null,
) {
    /** These actions with selection on, [onSelection] getting each selection. */
    fun selecting(onSelection: (BodySelectionAction, String) -> Unit): PostActions =
        PostActions(onLink, onImage, onParagraphLongPress, onParagraphTap, avatarUrl, showImages, onSelection)
}

/** The text menu's own items on selected body text, after the system Copy (#3699, web's selection popover). */
enum class BodySelectionAction(val tag: String) {
    QUOTE("selectionQuote"), TRANSLATE("selectionTranslate"), SHARE("selectionShare");

    val label: String get() = when (this) {
        QUOTE -> L.native.reading.quote
        TRANSLATE -> L.chats.translate
        SHARE -> L.chats.share
    }
}

/** A paragraph's long press: the paragraph to [PostActions.onParagraphLongPress], or none in selectable text (#3699). */
internal fun paragraphLongPress(actions: PostActions, inlines: List<Inline>): (() -> Unit)? =
    if (actions.onSelection != null) null else ({ actions.onParagraphLongPress(inlines.plainText()) })

/** A code block: left to right in any body, scrolling sideways, selectable like the paragraphs where they are. */
@Composable
internal fun CodeBlockView(block: Block.Code, actions: PostActions, state: SelectionState = remember { SelectionState() }) {
    val theme = LocalPostTheme.current
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        SelectableBodyText(actions.onSelection, state) {
            BasicText(
                block.text,
                Modifier
                    .fillMaxWidth()
                    .padding(vertical = 6.dp)
                    .background(theme.muted.copy(alpha = 0.35f), RoundedCornerShape(4.dp))
                    .horizontalScroll(rememberScrollState())
                    .padding(8.dp),
                style = TextStyle(color = theme.text, fontFamily = FontFamily.Monospace, fontSize = 14.sp, textDirection = TextDirection.Ltr),
            )
        }
    }
}

/**
 * Selection over [content] when [onSelection] is set: per piece of text (the body is a lazy list, so a selection
 * stays within one paragraph, heading, list item or cell; the post menu's Select text covers longer ones). The
 * system menu keeps Copy (chips copy as their `@user` / `#tag` text) and gets Quote, Translate and Share.
 */
@Composable
internal fun SelectableBodyText(
    onSelection: ((BodySelectionAction, String) -> Unit)?,
    state: SelectionState = remember { SelectionState() },
    content: @Composable () -> Unit,
) {
    if (onSelection == null) return content()
    val perform by rememberUpdatedState(onSelection)
    SelectionContainer(
        state,
        Modifier.appendTextContextMenuComponents {
            separator()
            BodySelectionAction.entries.forEach { action ->
                item(action.tag, action.label) {
                    close()
                    state.act(action, perform)
                }
            }
        },
    ) { content() }
}

/** A menu item's tap: the selected text (a chip as its `@user` / `#tag` text) goes to [perform], the selection goes. */
internal fun SelectionState.act(action: BodySelectionAction, perform: (BodySelectionAction, String) -> Unit) {
    val text = selectedTexts.joinToString("") { it.text }
    clear()
    if (text.isNotBlank()) perform(action, text)
}

/**
 * These actions with in-post jumps (#2403) taken first: [onAnchor] gets every [LinkTarget.Anchor] and returns
 * whether it scrolled; one it did not take (another post's link) goes on to [PostActions.onLink].
 */
fun PostActions.withAnchors(onAnchor: (LinkTarget.Anchor) -> Boolean): PostActions = PostActions(
    onLink = { t -> if (t !is LinkTarget.Anchor || !onAnchor(t)) onLink(t) },
    onImage = onImage, onParagraphLongPress = onParagraphLongPress, onParagraphTap = onParagraphTap, avatarUrl = avatarUrl, showImages = showImages,
    onSelection = onSelection,
)

/** The lazy item key of top-level block [index] in [postBody] (a jump finds the body's rows by it). */
fun postBlockKey(index: Int): String = "block:$index"

/** The gallery pages through the images the reader can see: hidden, unrevealed ones are left out. */
internal fun PostActions.openGallery(url: String, images: Lazy<List<String>>) =
    onImage(url, com.ecency.core.app.ContentImages.viewable(images.value, showImages, RevealedImages::isRevealed))

/** Images revealed by a tap while "Show images" is off. Session scoped by URL, like RN's revealedImages. */
object RevealedImages {
    private val urls = mutableStateSetOf<String>()

    fun isRevealed(url: String): Boolean = url in urls

    fun reveal(url: String) {
        urls += url
    }

    fun clear() = urls.clear()
}

/**
 * Emits one lazy item per top-level block, so a post screen can put header, body and comments in a
 * single LazyColumn and only compose what is on screen.
 */
fun LazyListScope.postBody(blocks: List<Block>, contentWidth: Dp, actions: PostActions) {
    // Walked only when an image is tapped, not on every recomposition of the list.
    val images = lazy(LazyThreadSafetyMode.NONE) { blocks.imageUrls() }
    val direction = bodyDirection(blocks)
    items(blocks.size, key = ::postBlockKey, contentType = { blocks[it]::class }) { index ->
        CompositionLocalProvider(LocalLayoutDirection provides direction) {
            BlockView(blocks[index], contentWidth, actions, images)
        }
    }
}

/**
 * Non-lazy variant for a body in one row of a list: a comment or a wave. With [onMore] a very long one shows its start
 * ([BlockParts.portion]) and a "More" that calls it (its own page draws it as it is scrolled); without, all of it.
 */
@Composable
fun PostBody(blocks: List<Block>, contentWidth: Dp, actions: PostActions, modifier: Modifier = Modifier, onMore: (() -> Unit)? = null) {
    val images = remember(blocks) { lazy(LazyThreadSafetyMode.NONE) { blocks.imageUrls() } }
    val direction = remember(blocks) { bodyDirection(blocks) }
    val shown = remember(blocks, onMore == null) { if (onMore == null) blocks.size else BlockParts.portion(blocks, 0) }
    CompositionLocalProvider(LocalLayoutDirection provides direction) {
        Column(modifier.width(contentWidth)) { Portion(blocks, shown, contentWidth, actions, images, room = contentWidth, onMore ?: {}) }
    }
}

/** The first [shown] of [parts], and "More" when others follow. */
@Composable
private fun Portion(parts: List<Block>, shown: Int, maxWidth: Dp, actions: PostActions, images: Lazy<List<String>>, room: Dp, onMore: () -> Unit) {
    val theme = LocalPostTheme.current
    parts.take(shown).forEach { BlockView(it, maxWidth, actions, images, room) }
    if (shown < parts.size) {
        BasicText(
            UiCopy.LOAD_MORE,
            Modifier.clickable(role = Role.Button, onClick = onMore).padding(vertical = 12.dp).testTag("body-more"),
            style = TextStyle(color = theme.link, fontSize = theme.bodySize, fontWeight = FontWeight.Bold, textDirection = TextDirection.Content),
        )
    }
}

/**
 * A body's own direction, from its first strong letter ([isRtlContent]), not the app's: an English post stays left
 * to right in an Arabic UI (README "Localization", RTL).
 */
internal fun bodyDirection(blocks: List<Block>): LayoutDirection = if (blocks.isRtlContent()) LayoutDirection.Rtl else LayoutDirection.Ltr

/**
 * [maxWidth] is what the block gets, [room] what a quote or list goes by to be drawn as one ([BodyRoom]): the same, but in
 * a table, whose columns get as wide as what is in them needs.
 */
@Composable
internal fun BlockView(block: Block, maxWidth: Dp, actions: PostActions, images: Lazy<List<String>>, room: Dp = maxWidth) {
    val theme = LocalPostTheme.current
    when (block) {
        is Block.Paragraph -> ParagraphView(block.inlines, block.style, actions, theme.bodySize, theme.bodyWeight, theme.paragraphSpacing)
        is Block.Heading -> {
            val size = theme.headingSizes[block.level - 1]
            val margin = (size.value * theme.headingMarginsEm[block.level - 1]).dp
            ParagraphView(block.inlines, block.style, actions, size, FontWeight.Bold, margin)
        }
        is Block.Image -> ImageView(block, maxWidth, actions, images)
        is Block.ImageGrid -> ImageGridView(block, maxWidth, actions, images)
        // RN: 5 margin, 5 border in $darkIconColor, 5 padding; the user agent adds 1em top and bottom and 30 on the right.
        is Block.Quote -> if (fits(QUOTE, room)) Directed(block.rtl) { Column(
            Modifier
                .padding(start = 5.dp, end = 30.dp)
                .edges(block.cut, 16.dp)
                .drawBehind {
                    // the bar on the start side: the left of a left to right body, the right of a right to left one
                    val bar = 5.dp.toPx()
                    val x = if (layoutDirection == LayoutDirection.Rtl) size.width - bar else 0f
                    drawRect(theme.muted, topLeft = Offset(x, 0f), size = size.copy(width = bar))
                }
                .padding(start = 10.dp)
                .testTag("quote"),
        ) {
            block.blocks.forEach { BlockView(it, maxWidth - QUOTE, actions, images, room - QUOTE) }
        } } else {
            block.blocks.forEach { BlockView(it, maxWidth, actions, images, room) }
        }
        is Block.ListBlock -> ListView(block, maxWidth, actions, images, room, depth = 0, trimTop = false, trimBottom = false)
        // code reads left to right in any body
        is Block.Code -> CodeBlockView(block, actions)
        Block.Rule -> Box(
            Modifier
                .fillMaxWidth()
                .padding(vertical = 12.dp)
                .height(1.dp)
                .background(theme.muted),
        )
        is Block.Table -> TableView(block, maxWidth, actions, images)
        // With "Show images" off the thumbnail is not fetched; the play button stays, as in RN.
        is Block.Video -> VideoThumb(
            // a 3Speak video with no thumbnail in the body or metadata takes 3Speak's (#3787)
            (block.thumbnail ?: speakThumbnail(block.embedUrl, ask = actions.showImages && THREE_SPEAK.containsMatchIn(block.embedUrl)))
                .takeIf { actions.showImages },
            maxWidth,
            threeSpeak = THREE_SPEAK.containsMatchIn(block.embedUrl),
        ) {
            val youtubeId = block.youtubeId
            actions.onLink(if (youtubeId != null) LinkTarget.Youtube(youtubeId, block.startSeconds) else LinkTarget.Video(block.embedUrl, block.thumbnail.takeIf { actions.showImages }))
        }
        is Block.PostPreview -> PostPreviewCard(block, actions)
        is Block.Container -> Column(
            Modifier.fillMaxWidth(),
            horizontalAlignment = block.style.horizontal(),
        ) {
            block.blocks.forEach { BlockView(it.withStyle(block.style), maxWidth, actions, images, room) }
        }
        is Block.Details -> DetailsView(block, maxWidth, actions, images, room)
        is Block.SpeakAudio -> SpeakAudioPlayer(block, maxWidth)
        // a jump target (#2403): nothing to draw
        is Block.Anchor -> Unit
    }
}

/** [content] in the direction of a quote, list or table that has one of its own ([Block.Quote.rtl]). */
@Composable
private fun Directed(rtl: Boolean?, content: @Composable () -> Unit) {
    if (rtl == null) return content()
    CompositionLocalProvider(LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr) {
        Column(Modifier.fillMaxWidth()) { content() }
    }
}

private val QUOTE = BodyRoom.QUOTE.dp

private fun fits(frame: Dp, room: Dp) = BodyRoom.fits(frame.value.toDouble(), room.value.toDouble())

/** [margin] above and below, and none where the block goes on in another part of it ([Block.Cut]). */
private fun Modifier.edges(cut: Block.Cut, margin: Dp) =
    padding(top = if (cut.top) 0.dp else margin, bottom = if (cut.bottom) 0.dp else margin)

@Composable
private fun ParagraphView(
    inlines: List<Inline>,
    style: BlockStyle,
    actions: PostActions,
    fontSize: TextUnit,
    weight: FontWeight,
    spacing: Dp,
) {
    val theme = LocalPostTheme.current
    val built = rememberInlineText(inlines, actions)
    val color = if (style.phishy) theme.danger else theme.text
    val selectable = actions.onSelection != null
    // past the link cap the links are plain annotations (InlineText.links), opened by linkTaps
    val layout = remember(built) { arrayOfNulls<androidx.compose.ui.text.TextLayoutResult>(1) }
    SelectableBodyText(actions.onSelection) { BasicText(
        built.text,
        Modifier
            .fillMaxWidth()
            .padding(vertical = spacing)
            .then(
                if (!selectable || actions.onParagraphTap != null) Modifier.pointerInput(inlines, actions) {
                    detectTapGestures(
                        onLongPress = paragraphLongPress(actions, inlines)?.let { press -> { _ -> press() } },
                        onTap = actions.onParagraphTap?.let { tap -> { _ -> tap() } },
                    )
                } else Modifier,
            )
            // inside the paragraph tap, so a link tap consumes the up before it is read as a paragraph tap
            .linkTaps(built, { layout[0] }, actions.onLink),
        onTextLayout = { layout[0] = it },
        style = TextStyle(
            color = color,
            fontSize = fontSize,
            fontWeight = weight,
            lineHeight = fontSize * theme.lineHeight,
            textAlign = paragraphAlign(style, hasChips = built.inlineContent.isNotEmpty()),
            textDirection = TextDirection.Content,
        ),
        inlineContent = built.inlineContent,
    ) }
}

/**
 * The proxy size web loads for a body image [src] drawn [widthPx] device pixels wide ([ImageProxy.bodyVariant]): the
 * one the proxy may answer in AVIF (format=match) on Android 12+ once the device was found decoding it
 * ([com.ecency.app.AvifProbe]), and the pinned WebP before that or once the first one fails to load (call [onError]).
 */
internal class BodyImage(val url: String, val onError: () -> Unit)

@Composable
internal fun rememberBodyImage(src: String, widthPx: Int): BodyImage {
    // AVIF only where the probe found this device decoding it, in this process or a past launch on this system build
    // (AvifProbe, issue #3772); WebP while that is not known, so a URL the proxy may answer in AVIF never reaches a
    // device whose decoder may crash on it. The fallback below still catches an AVIF that fails to load.
    val context = androidx.compose.ui.platform.LocalContext.current
    var avif by remember(src) { mutableStateOf(Build.VERSION.SDK_INT >= 31 && com.ecency.app.AvifProbe.saved(context.applicationContext) == true) }
    val url = remember(src, widthPx, avif) { ImageProxy.bodyVariant(src, widthPx, avif) }
    return BodyImage(url) { avif = false }
}

@Composable
private fun ImageView(block: Block.Image, maxWidth: Dp, actions: PostActions, images: Lazy<List<String>>) {
    val theme = LocalPostTheme.current
    val context = LocalContext.current
    // Until the bitmap is known: full width at 16:9, as the RN app. After load: natural size, never
    // upscaled. Like RN's AutoHeightImage (and iOS), source pixels count as dp, not as device pixels.
    var natural by remember(block.src) { mutableStateOf<Pair<Float, Float>?>(null) }
    var animated by remember(block.src) { mutableStateOf(false) }
    val size = natural
    val width = if (size == null) maxWidth else minOf(maxWidth, size.first.dp)
    val ratio = if (size == null || size.second == 0f) 16f / 9f else size.first / size.second
    if (!actions.showImages && !RevealedImages.isRevealed(block.src)) {
        // Return before AsyncImage exists, so nothing is requested until the user asks.
        HiddenImage(width, width / ratio) { RevealedImages.reveal(block.src) }
        return
    }
    Box(
        Modifier
            .padding(vertical = 4.dp)
            .width(width)
            .aspectRatio(ratio)
            .clip(RoundedCornerShape(theme.imageRadius))
            .background(if (size == null) theme.placeholder else Color.Transparent)
            .clickable(role = Role.Button) {
                val link = block.link
                if (link != null) actions.onLink(link) else actions.openGallery(block.src, images)
            }
            .testTag("image"),
    ) {
        // the column width, not the loaded size, so the URL never changes once the image is in
        val image = rememberBodyImage(block.src, with(LocalDensity.current) { maxWidth.roundToPx() })
        AsyncImage(
            model = image.url,
            contentDescription = block.alt,
            contentScale = ContentScale.Crop,
            onError = { image.onError() },
            onSuccess = { state ->
                // Unspecified for drawables without a size (vectors, colors); reading it would throw.
                val s = state.painter.intrinsicSize
                if (s.isSpecified && s.width > 0 && s.height > 0) natural = s.width to s.height
                animated = state.result.image.asDrawable(context.resources) is Animatable
            },
            modifier = Modifier.matchParentSize(),
        )
        if (animated) GifBadge(Modifier.align(Alignment.BottomStart))
    }
}

/** RN AutoHeightImage's badge on animated images. */
@Composable
private fun GifBadge(modifier: Modifier) {
    BasicText(
        "GIF",
        modifier
            .padding(6.dp)
            .background(Color.Black.copy(alpha = 0.5f), RoundedCornerShape(3.dp))
            .padding(horizontal = 3.dp, vertical = 1.dp)
            .testTag("gif"),
        style = TextStyle(color = Color.White, fontSize = 9.sp, fontWeight = FontWeight.Bold, textDirection = TextDirection.Content),
    )
}

/** RN HiddenImagePlaceholder: same box as the image, dashed outline, icon and "Tap to load image". */
@Composable
internal fun HiddenImage(width: Dp, height: Dp, compact: Boolean = height < 72.dp, onReveal: () -> Unit) {
    val theme = LocalPostTheme.current
    Column(
        Modifier
            .padding(vertical = 4.dp)
            .size(width, height)
            .clip(RoundedCornerShape(theme.imageRadius))
            .background(theme.placeholder)
            .drawBehind {
                val stroke = 1.dp.toPx()
                drawRoundRect(
                    theme.hiddenBorder,
                    topLeft = Offset(stroke / 2, stroke / 2),
                    size = Size(size.width - stroke, size.height - stroke),
                    cornerRadius = CornerRadius(theme.imageRadius.toPx()),
                    style = Stroke(stroke, pathEffect = PathEffect.dashPathEffect(floatArrayOf(3 * stroke, 3 * stroke))),
                )
            }
            .clickable(onClick = onReveal, role = Role.Button)
            .testTag("image-hidden"),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        ImageGlyph(if (compact) 20.dp else 28.dp, theme.chipBorder)
        if (!compact) {
            BasicText(
                UiCopy.TAP_TO_LOAD_IMAGE,
                Modifier.padding(top = 6.dp, start = 8.dp, end = 8.dp),
                style = TextStyle(color = theme.chipBorder, fontSize = 12.sp, textAlign = TextAlign.Center, textDirection = TextDirection.Content),
            )
        }
    }
}

/** Outline picture glyph (frame, sun, hill), drawn so the renderer needs no icon font. */
@Composable
private fun ImageGlyph(size: Dp, color: Color) {
    Box(
        Modifier.size(size).drawBehind {
            val s = this.size.width
            val stroke = s * 0.08f
            drawRoundRect(color, Offset(s * 0.1f, s * 0.15f), Size(s * 0.8f, s * 0.7f), CornerRadius(s * 0.1f), style = Stroke(stroke))
            drawCircle(color, s * 0.08f, Offset(s * 0.36f, s * 0.38f))
            val hill = androidx.compose.ui.graphics.Path().apply {
                moveTo(s * 0.18f, s * 0.76f)
                lineTo(s * 0.42f, s * 0.52f)
                lineTo(s * 0.58f, s * 0.66f)
                lineTo(s * 0.68f, s * 0.56f)
                lineTo(s * 0.82f, s * 0.76f)
            }
            drawPath(hill, color, style = Stroke(stroke))
        },
    )
}

/**
 * A wave's image set (RN `wave-image-grid`, #3787): one image at a time in a 16:9 frame, swiped sideways with page
 * dots ([com.ecency.app.ui.ImageCarousel]), so a wave with several images stays compact. A tap opens the gallery at
 * that image. "Show Images" off: one placeholder that reveals the whole set.
 */
@Composable
private fun ImageGridView(block: Block.ImageGrid, maxWidth: Dp, actions: PostActions, images: Lazy<List<String>>) {
    val height = maxWidth * 9 / 16
    // read from the observed set, not remembered: a set revealed elsewhere shows here too, a changed set asks again
    if (!actions.showImages && !block.images.all { RevealedImages.isRevealed(it.src) }) {
        HiddenImage(maxWidth, height) { block.images.forEach { RevealedImages.reveal(it.src) } }
        return
    }
    val widthPx = with(LocalDensity.current) { maxWidth.roundToPx() }
    com.ecency.app.ui.ImageCarousel(
        count = block.images.size,
        modifier = Modifier.padding(top = 4.dp).width(maxWidth).height(height).clip(RoundedCornerShape(12.dp))
            .background(LocalPostTheme.current.placeholder),
        testTag = "imageSet",
    ) { i ->
        val img = block.images[i]
        val image = rememberBodyImage(img.src, widthPx)
        AsyncImage(
            model = image.url,
            contentDescription = img.alt,
            onError = { image.onError() },
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize().clickable(role = Role.Button) { actions.openGallery(img.src, images) },
        )
    }
}

/**
 * RN lists: 1em top and bottom margin (none at the edge of a parent item), a 30 wide marker box,
 * items 12 apart and no paragraph margins inside items. Bullets go disc, circle, square by depth.
 * An item whose marker box does not fit ([BodyRoom]) has its marker in front of its text.
 */
@Composable
private fun ListView(
    block: Block.ListBlock,
    maxWidth: Dp,
    actions: PostActions,
    images: Lazy<List<String>>,
    room: Dp,
    depth: Int,
    trimTop: Boolean,
    trimBottom: Boolean,
) {
    val theme = LocalPostTheme.current
    val margin = (theme.bodySize.value).dp
    val bullet = BULLETS[minOf(depth, BULLETS.lastIndex)]
    val cut = block.cut
    val markerStyle = TextStyle(
        color = theme.text,
        fontSize = theme.bodySize,
        lineHeight = theme.bodySize * theme.lineHeight,
        textAlign = TextAlign.End,
        textDirection = TextDirection.Content,
    )
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    // a number of many digits takes more than the box; numbers of as many digits take the same
    val boxes = remember(measurer, density, markerStyle) { HashMap<Int, Dp>() }
    fun box(number: String) = boxes.getOrPut(number.length) {
        maxOf(MARKER_BOX, with(density) { measurer.measure(number, markerStyle).size.width.toDp() } + 6.dp)
    }
    Directed(block.rtl) { Column(Modifier.padding(top = if (trimTop || cut.top) 0.dp else margin, bottom = if (trimBottom || cut.bottom) 0.dp else margin).testTag("list")) {
        block.items.forEachIndexed { i, item ->
            // an item in two parts of the list reads as one: a single marker, no room between its parts
            val rest = i == 0 && cut.itemTop
            val goesOn = i == block.items.lastIndex && cut.itemBottom
            val marker = if (block.ordered) "${block.start + i}." else bullet
            val box = if (block.ordered) box(marker) else MARKER_BOX
            val boxed = fits(box, room)
            val takes = if (boxed) box else 0.dp
            Row(Modifier.padding(bottom = if (goesOn) 0.dp else theme.listItemSpacing)) {
                if (boxed) {
                    // the marker's width stays
                    val hidden = if (rest) Modifier.height(0.dp).clearAndSetSemantics { } else Modifier
                    BasicText(marker, hidden.widthIn(min = MARKER_BOX).padding(end = 6.dp), style = markerStyle)
                }
                Column {
                    val blocks = if (boxed || rest) item else BodyRoom.marked(item, marker)
                    blocks.forEachIndexed { j, child ->
                        // Paragraphs inside list items have no vertical margin, as in the RN app.
                        NoParagraphSpacing {
                            if (child is Block.ListBlock) {
                                ListView(child, maxWidth - takes, actions, images, room - takes, depth + 1, trimTop = j == 0 && !rest, trimBottom = j == blocks.lastIndex && !goesOn)
                            } else {
                                BlockView(child, maxWidth - takes, actions, images, room - takes)
                            }
                        }
                    }
                }
            }
        }
    } }
}

private val MARKER_BOX = BodyRoom.LIST.dp
// the square asks to be drawn as text: alone it may come as a coloured picture
private val BULLETS = listOf("\u2022", "\u25E6", "\u25AA\uFE0E")

@Composable
private fun NoParagraphSpacing(content: @Composable () -> Unit) {
    val theme = LocalPostTheme.current
    CompositionLocalProvider(LocalPostTheme provides theme.copy(paragraphSpacing = 0.dp), content = content)
}

@Composable
private fun TableView(block: Block.Table, maxWidth: Dp, actions: PostActions, images: Lazy<List<String>>) {
    val theme = LocalPostTheme.current
    val measurer = rememberTextMeasurer()
    val density = androidx.compose.ui.platform.LocalDensity.current
    val parts = block.whole?.let { whole -> whole.kept as? TableParts ?: TableParts().also { whole.kept = it } }
    // Each column fits its longest word (TableLayout), measured as it is drawn: header cells bold 14 (RN th), headings at
    // their size, code monospaced, chips as the padded pill `rememberInlineText` makes.
    // Slack 2 (the default): the word is measured in whole pixels and the cell's width and padding round on their own,
    // which at some densities left the text 1 px short of its word.
    val layout = remember(block, maxWidth, theme, density) {
        val make = {
            TableLayout.layout(block, maxWidth.value.toDouble()) { w ->
                with(density) { measureWord(measurer, density, w, theme).toDp().value.toDouble() }
            }
        }
        parts?.layout(listOf(maxWidth, theme, density), make) ?: make()
    }
    val tableWidth = layout.total.dp
    val sideways = when {
        !layout.scroll -> Modifier
        // no stretch at the end: only the part under the finger would
        parts != null -> Modifier.horizontalScroll(parts.scroll, overscrollEffect = null).testTag("table-scroll")
        else -> Modifier.horizontalScroll(rememberScrollState()).testTag("table-scroll")
    }
    Directed(block.rtl) { Box(Modifier.edges(block.cut, 6.dp).then(sideways)) {
        Column(Modifier.width(tableWidth)) {
            block.rows.forEach { row ->
                val widths = layout.cellWidths(row)
                TableRow(widths.map { it.dp }, fills = row.cells.map { if (it.header) theme.muted else theme.tableRow }, line = theme.tableBorder) {
                    row.cells.forEachIndexed { c, cell ->
                        // a cell with no side of its own is centred, header or not, as in the RN app
                        val style = BlockStyle(align = cell.align ?: BlockStyle.Align.Center)
                        Column(Modifier.padding(10.dp), horizontalAlignment = style.horizontal()) {
                            // RN th: bold 14 on $darkIconColor.
                            val provided = if (cell.header) {
                                theme.copy(bodySize = 14.sp, bodyWeight = FontWeight.Bold, paragraphSpacing = 0.dp)
                            } else {
                                theme.copy(paragraphSpacing = 0.dp)
                            }
                            CompositionLocalProvider(LocalPostTheme provides provided) {
                                val inside = layout.contentWidth(widths[c]).dp
                                cell.blocks.forEach { BlockView(it.withStyle(style), inside, actions, images, layout.room.dp) }
                            }
                        }
                    }
                }
            }
        }
    } }
}

/** What the parts of a long table have in common ([Block.Table.Whole]): how far it is scrolled, and its columns, measured once. */
private class TableParts {
    val scroll = ScrollState(0)
    private var last: Pair<List<Any>, TableLayout.Result>? = null

    fun layout(at: List<Any>, make: () -> TableLayout.Result): TableLayout.Result =
        last?.takeIf { it.first == at }?.second ?: make().also { last = at to it }
}

/**
 * A table's row: [cells] side by side, [widths] wide, in boxes as tall as the tallest of them. Each cell is measured once,
 * at the height it takes; the boxes ([fills], 0.5 [line]) are drawn here. A row of `IntrinsicSize.Min` with cells of
 * `fillMaxHeight` would count a picture at the full width of its cell.
 */
@Composable
private fun TableRow(widths: List<Dp>, fills: List<Color>, line: Color, cells: @Composable () -> Unit) {
    // whole pixels, as a Row gives them: the last cells take what is left of [room], none less than nothing
    fun Density.pixels(room: Int): List<Int> {
        var left = room
        return widths.map { width -> width.roundToPx().coerceIn(0, left).also { left -= it } }
    }
    Layout(
        cells,
        Modifier.drawWithContent {
            var x = 0
            val boxes = pixels(size.width.toInt()).map { width ->
                val start = if (layoutDirection == LayoutDirection.Rtl) size.width.toInt() - x - width else x
                x += width
                Rect(Offset(start.toFloat(), 0f), Size(width.toFloat(), size.height))
            }
            boxes.forEachIndexed { c, box -> drawRect(fills[c], box.topLeft, box.size) }
            drawContent()
            val stroke = ceil(0.5.dp.toPx())
            boxes.forEach { box -> box.deflate(stroke / 2).let { drawRect(line, it.topLeft, it.size, style = Stroke(stroke)) } }
        },
    ) { measurables, constraints ->
        val placeables = pixels(constraints.maxWidth).mapIndexed { c, width -> measurables[c].measure(Constraints.fixedWidth(width)) }
        layout(placeables.sumOf { it.width }, placeables.maxOfOrNull { it.height } ?: 0) {
            var x = 0
            placeables.forEach {
                it.placeRelative(x, 0)
                x += it.width
            }
        }
    }
}

/** Width in pixels of a table word drawn in its cell ([TableLayout.Word]); a chip is its whole pill. */
private fun measureWord(
    measurer: androidx.compose.ui.text.TextMeasurer,
    density: androidx.compose.ui.unit.Density,
    w: TableLayout.Word,
    theme: PostTheme,
): Float {
    if (w.kind == TableLayout.Kind.Mention || w.kind == TableLayout.Kind.Tag) {
        val label = measurer.measure(w.text, ChipText, softWrap = false).size.width.toFloat()
        return label + with(density) { (chipWidthDp(0f, w.kind == TableLayout.Kind.Mention) + 1).dp.toPx() }
    }
    val size = when {
        w.heading > 0 -> theme.headingSizes[w.heading - 1]
        w.header -> 14.sp
        else -> theme.bodySize
    }
    val style = TextStyle(
        fontSize = size,
        fontWeight = if (w.bold) FontWeight.Bold else theme.bodyWeight,
        textDirection = TextDirection.Content,
    )
    fun width(text: String, s: TextStyle) = if (text.isEmpty()) 0f else measurer.measure(text, s, softWrap = false).size.width.toFloat()
    if (w.kind != TableLayout.Kind.Code) return width(w.text, style)
    // a word partly in code: each part in the font it is drawn in
    return width(w.prose, style) + width(w.mono, style.copy(fontFamily = FontFamily.Monospace))
}

/**
 * The thumbnail 3Speak gives a video whose body and metadata have none (#3787, [com.ecency.core.app.SpeakThumbnailModel]);
 * null until it comes, and when [ask] is false (not a 3Speak video, or "Show Images" off: nothing is fetched).
 */
@Composable
private fun speakThumbnail(embedUrl: String, ask: Boolean): String? {
    if (!ask) return null
    val env = com.ecency.app.ui.LocalFeedx.current?.env ?: return null
    val model = remember(embedUrl) { env.speakThumbnailModel(embedUrl) }
    androidx.compose.runtime.DisposableEffect(model) { onDispose { model.close() } }
    androidx.compose.runtime.LaunchedEffect(model) { model.start() }
    return model.state.collectAsState().value.thumbnail
}

@Composable
internal fun VideoThumb(thumbnail: String?, maxWidth: Dp, threeSpeak: Boolean, onClick: () -> Unit) {
    val theme = LocalPostTheme.current
    Box(
        Modifier
            .padding(vertical = 6.dp)
            .width(maxWidth)
            .aspectRatio(if (threeSpeak) 4f / 3f else 16f / 9f)
            .background(if (threeSpeak) Color.Transparent else theme.muted)
            .clickable(onClick = onClick, role = Role.Button)
            .semantics { contentDescription = com.ecency.core.app.UiCopy.VIDEO }
            .testTag("video"),
        contentAlignment = Alignment.Center,
    ) {
        if (thumbnail != null) {
            AsyncImage(
                model = thumbnail,
                contentDescription = null,
                contentScale = if (threeSpeak) ContentScale.Fit else ContentScale.Crop,
                modifier = Modifier.matchParentSize().testTag("videoThumbnail"),
            )
        }
        Box(Modifier.size(60.dp).clip(CircleShape).background(theme.text), contentAlignment = Alignment.Center) {
            // Play triangle drawn directly, so the body renderer needs no icon font.
            Box(
                Modifier.size(24.dp).drawBehind {
                    val path = androidx.compose.ui.graphics.Path().apply {
                        moveTo(size.width * 0.2f, 0f)
                        lineTo(size.width, size.height / 2)
                        lineTo(size.width * 0.2f, size.height)
                        close()
                    }
                    drawPath(path, if (theme == PostTheme.Dark) Color.Black else Color.White)
                },
            )
        }
    }
}

/** The session's post link cards ([PostLinkCards], #3705); null (previews, tests without it) draws the plain card. */
val LocalPostLinkCards = staticCompositionLocalOf<PostLinkCards?> { null }

/**
 * A link to another post: the linked post's title, the start of its text and its thumbnail, read once the card shows
 * (the linking post's `links_meta` text until then); author and permlink when there is neither. The card is at least
 * the thumbnail's height, so a read card grows by its extra lines at most; the thumbnail follows "Show images".
 */
@Composable
private fun PostPreviewCard(block: Block.PostPreview, actions: PostActions) {
    val theme = LocalPostTheme.current
    val cards = LocalPostLinkCards.current
    val card = if (cards == null) block.card else key(cards, block) {
        LaunchedEffect(Unit) { cards.shown(block.author, block.permlink) }
        remember { cards.cardUpdates(block) }.collectAsState(cards.cardOf(block)).value
    }
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp)
            .border(1.dp, theme.chipBorder, RoundedCornerShape(8.dp))
            .clickable(role = Role.Button) { actions.onLink(LinkTarget.Post(block.author, block.permlink)) }
            .heightIn(min = LINK_CARD_MIN_HEIGHT)
            .padding(12.dp)
            .testTag("post-link-card"),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val image = card?.image?.takeIf { actions.showImages }
        if (image != null) {
            AsyncImage(
                model = image,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.size(LINK_CARD_THUMB).clip(RoundedCornerShape(6.dp)).background(theme.placeholder).testTag("post-link-thumb"),
            )
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            if (card != null) {
                BasicText(card.title, style = TextStyle(color = theme.text, fontSize = 15.sp, fontWeight = FontWeight.Bold, textDirection = TextDirection.Content), maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (card.summary.isNotEmpty()) {
                    BasicText(card.summary, style = TextStyle(color = theme.text.copy(alpha = 0.7f), fontSize = 13.sp, textDirection = TextDirection.Content), maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                BasicText("@${block.author}", style = TextStyle(color = theme.link, fontSize = 12.sp, fontWeight = FontWeight.Bold, textDirection = TextDirection.Content), maxLines = 1)
            } else {
                BasicText("@${block.author}", style = TextStyle(color = theme.link, fontSize = 13.sp, fontWeight = FontWeight.Bold, textDirection = TextDirection.Content))
                BasicText(block.permlink, style = TextStyle(color = theme.text, fontSize = 14.sp, textDirection = TextDirection.Content), maxLines = 2)
            }
        }
    }
}

private val LINK_CARD_THUMB = 64.dp
// the thumbnail and the padding: the least a card is, read or not
private val LINK_CARD_MIN_HEIGHT = LINK_CARD_THUMB + 24.dp

@Composable
private fun DetailsView(block: Block.Details, maxWidth: Dp, actions: PostActions, images: Lazy<List<String>>, room: Dp) {
    val theme = LocalPostTheme.current
    var open by rememberSaveable { mutableStateOf(false) }
    val summary = rememberInlineText(block.summary, actions)
    Column(Modifier.padding(vertical = 6.dp)) {
        Row(Modifier.clickable(role = Role.Button) { open = !open }.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            val size = with(LocalDensity.current) { theme.bodySize.toDp() }
            Glyph(if (open) AppIcon.EXPAND else AppIcon.CHEVRON_RIGHT, theme.text, size, Modifier.padding(end = 4.dp))
            val layout = remember(summary) { arrayOfNulls<androidx.compose.ui.text.TextLayoutResult>(1) }
            BasicText(
                summary.text,
                Modifier.linkTaps(summary, { layout[0] }, actions.onLink),
                style = TextStyle(color = theme.text, fontSize = theme.bodySize, fontWeight = FontWeight.Bold, textDirection = TextDirection.Content),
                onTextLayout = { layout[0] = it },
                inlineContent = summary.inlineContent,
            )
        }
        if (open) {
            val parts = remember(block) { BlockParts.of(block.blocks) }
            var shown by rememberSaveable(parts) { mutableIntStateOf(BlockParts.portion(parts, 0)) }
            Portion(parts, shown, maxWidth, actions, images, room) { shown = BlockParts.portion(parts, shown) }
        }
    }
}

private val THREE_SPEAK = Regex("3speak\\.tv", RegexOption.IGNORE_CASE)

/**
 * Compose draws inline content at its unjustified offset, so a justified line with a chip overlaps
 * the chip and the next word. Such paragraphs fall back to start alignment, which is what RN Android
 * does for every `text-justify` paragraph anyway (only RN iOS justifies).
 */
internal fun paragraphAlign(style: BlockStyle, hasChips: Boolean): TextAlign =
    if (style.justify && hasChips) TextAlign.Start else style.textAlign()

// HTML's left and right are absolute (BlockStyle.Align); no alignment is the body's start
private fun BlockStyle.textAlign() = when {
    justify -> TextAlign.Justify
    align == BlockStyle.Align.Center -> TextAlign.Center
    align == BlockStyle.Align.End -> TextAlign.Right
    align == BlockStyle.Align.Left -> TextAlign.Left
    else -> TextAlign.Start
}

private fun BlockStyle.horizontal(): Alignment.Horizontal = when (align) {
    BlockStyle.Align.Center -> Alignment.CenterHorizontally
    BlockStyle.Align.End -> AbsoluteAlignment.Right
    BlockStyle.Align.Left -> AbsoluteAlignment.Left
    BlockStyle.Align.Start -> Alignment.Start
}

/** Containers pass their alignment down to text children that do not set their own. */
private fun Block.withStyle(style: BlockStyle): Block = when (this) {
    is Block.Paragraph -> if (this.style == BlockStyle.Default) copy(style = style) else this
    is Block.Heading -> if (this.style == BlockStyle.Default) copy(style = style) else this
    else -> this
}
