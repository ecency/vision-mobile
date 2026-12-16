package com.ecency.app.render

import androidx.compose.ui.semantics.Role

import androidx.compose.ui.text.style.TextDirection
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.BaselineShift
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.withAnnotation
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import com.ecency.core.render.blocks.Inline
import com.ecency.core.render.blocks.LinkTarget
import com.ecency.core.render.blocks.plainText

/**
 * [links] holds the link targets of a paragraph past [MAX_PARAGRAPH_LINKS]: its links are then plain [LINK_TAG]
 * annotations naming their index here, opened by [linkTaps] on the text that draws it.
 */
@Immutable
internal class InlineText(
    val text: AnnotatedString,
    val inlineContent: Map<String, InlineTextContent>,
    val links: List<LinkTarget> = emptyList(),
) {
    /**
     * The link drawn under [at], for a paragraph past the link cap. The nearest caret is not enough: beside a centred
     * line it is the line's first character, and on the right half of a character the next one, so the point must
     * fall inside the box of the character after or before it. The innermost link wins, as a `LinkAnnotation` would.
     */
    fun linkAt(layout: TextLayoutResult, at: Offset): LinkTarget? = linkIndexAt(layout, at)?.let(links::getOrNull)

    internal fun linkIndexAt(layout: TextLayoutResult, at: Offset): Int? {
        val caret = layout.getOffsetForPosition(at)
        val hit = listOf(caret, caret - 1).firstOrNull { it in text.indices && layout.getBoundingBox(it).contains(at) } ?: return null
        return text.getStringAnnotations(LINK_TAG, hit, hit + 1).lastOrNull()?.item?.toIntOrNull()
    }
}

/**
 * Opens the [InlineText.links] link under a tap, reading the text's last [layout]. Any other tap, a long press and a
 * press the text selection took are left unconsumed to the gestures around it (the paragraph tap, clearing a selection).
 */
internal fun Modifier.linkTaps(built: InlineText, layout: () -> TextLayoutResult?, onLink: (LinkTarget) -> Unit): Modifier =
    if (built.links.isEmpty()) this else pointerInput(built, onLink) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val pressed = layout()?.let { built.linkIndexAt(it, down.position) } ?: return@awaitEachGesture
            // a press held past the long-press time is no tap: it selects, or copies the paragraph
            val up = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) { waitForUpOrCancellation() } ?: return@awaitEachGesture
            // released on the link it pressed, as a LinkAnnotation: a press that slid onto the next link opens neither
            if (layout()?.let { built.linkIndexAt(it, up.position) } != pressed) return@awaitEachGesture
            up.consume()
            built.links.getOrNull(pressed)?.let(onLink)
        }
    }

/**
 * The most links one paragraph draws as `LinkAnnotation`s. Compose restyles the whole text and measures each link's
 * shape once per link, on the main thread, so a paragraph of thousands (the mentions past the chip cap) froze the
 * app. Past this many they are styled text with a [LINK_TAG] annotation instead, opened by one tap handler.
 */
internal const val MAX_PARAGRAPH_LINKS = 100
internal const val LINK_TAG = "link"

internal val ChipText = TextStyle(fontSize = 12.sp, textDirection = TextDirection.Content)
private const val CHIP_HEIGHT_DP = 18
private const val AVATAR_DP = 14

// RN tagWrapper/tagText: label margins 6 on both sides, 4 on the left after an avatar.
private const val AVATAR_INSET_DP = 2
private const val LABEL_START_AFTER_AVATAR_DP = 4
private const val LABEL_PADDING_DP = 6

internal fun chipWidthDp(labelDp: Float, avatar: Boolean): Float =
    labelDp + LABEL_PADDING_DP + if (avatar) AVATAR_INSET_DP + AVATAR_DP + LABEL_START_AFTER_AVATAR_DP else LABEL_PADDING_DP

/**
 * Builds one AnnotatedString per paragraph: marks become span styles, links become clickable
 * annotations, and `@user` / `#tag` become inline chips sized from the measured label.
 */
@Composable
internal fun rememberInlineText(inlines: List<Inline>, actions: PostActions): InlineText {
    val theme = LocalPostTheme.current
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    return remember(inlines, theme, actions) {
        val chips = LinkedHashMap<String, InlineTextContent>()
        val linkStyle = TextLinkStyles(SpanStyle(color = theme.link))

        // A long-press on a chip copies the paragraph, as anywhere else in it, instead of navigating. In selectable text
        // (#3699) the long press no longer copies the paragraph, so on a chip it does nothing (without a handler of its
        // own the press would end as a tap and open the profile).
        val longPress: () -> Unit = if (actions.onSelection != null) ({}) else ({ actions.onParagraphLongPress(inlines.plainText()) })

        fun chip(id: String, label: String, avatar: String?, target: LinkTarget) {
            val labelSize = measurer.measure(label, ChipText).size
            // +1dp so rounding never ellipsizes the label inside the placeholder.
            val widthDp = chipWidthDp(with(density) { labelSize.width.toDp() }.value, avatar != null) + 1
            // RN's chip is 18 high; with a large font scale the label needs more, so grow with it.
            val heightDp = maxOf(CHIP_HEIGHT_DP.toFloat(), with(density) { labelSize.height.toDp() }.value + 4)
            // Placeholder sizes are in sp; the density converts back, so the chip box stays in dp. Not dp / fontScale:
            // Android 14 scales large sizes less than small ones, which made the chip narrower than its label and cut
            // long names (user report: @annephilbrick drawn as @annephilbr).
            val (widthSp, heightSp) = with(density) { widthDp.dp.toSp() to heightDp.dp.toSp() }
            chips[id] = InlineTextContent(Placeholder(widthSp, heightSp, PlaceholderVerticalAlign.TextCenter)) {
                Chip(label, avatar, onLongClick = longPress) { actions.onLink(target) }
            }
        }

        // past the cap, mentions and tags draw as links: thousands of chips hung the layout (ChipCap.kt)
        val drawn = com.ecency.core.render.blocks.chipsCapped(inlines)
        fun countLinks(list: List<Inline>): Int = list.sumOf { if (it is Inline.Link) 1 + countLinks(it.children) else 0 }
        val links = if (countLinks(drawn) > MAX_PARAGRAPH_LINKS) mutableListOf<LinkTarget>() else null
        val text = buildAnnotatedString {
            fun emit(list: List<Inline>) {
                for (inline in list) when (inline) {
                    // plain text gets no style range: an empty one per run is still walked by the text layout
                    is Inline.Text -> if (inline.marks.isEmpty()) append(inline.text) else withStyle(inline.marks.toSpanStyle(theme)) { append(inline.text) }
                    is Inline.Link -> if (links != null) {
                        withStyle(linkStyle.style ?: SpanStyle()) {
                            withAnnotation(LINK_TAG, links.size.toString()) { links += inline.target; emit(inline.children) }
                        }
                    } else withLink(LinkAnnotation.Clickable(inline.target.toString(), linkStyle) { actions.onLink(inline.target) }) {
                        emit(inline.children)
                    }
                    is Inline.Mention -> {
                        val id = "m${chips.size}"
                        chip(id, "@${inline.author}", actions.avatarUrl(inline.author), LinkTarget.Author(inline.author))
                        append(' ')
                        appendInlineContent(id, "@${inline.author}")
                        append(' ')
                    }
                    is Inline.Tag -> {
                        val id = "t${chips.size}"
                        chip(id, "#${inline.tag}", null, LinkTarget.Tag(inline.tag, inline.filter))
                        append(' ')
                        appendInlineContent(id, "#${inline.tag}")
                        append(' ')
                    }
                    Inline.LineBreak -> append('\n')
                }
            }
            emit(drawn)
        }
        InlineText(text, chips, links.orEmpty())
    }
}

private fun Set<Inline.Mark>.toSpanStyle(theme: PostTheme): SpanStyle {
    if (isEmpty()) return SpanStyle()
    val decorations = buildList {
        if (Inline.Mark.Strike in this@toSpanStyle) add(TextDecoration.LineThrough)
        if (Inline.Mark.Underline in this@toSpanStyle) add(TextDecoration.Underline)
    }
    return SpanStyle(
        fontWeight = if (Inline.Mark.Bold in this) FontWeight.Bold else null,
        fontStyle = if (Inline.Mark.Italic in this) FontStyle.Italic else null,
        fontFamily = if (Inline.Mark.Code in this) FontFamily.Monospace else null,
        background = when {
            Inline.Mark.Code in this -> theme.muted.copy(alpha = 0.5f)
            Inline.Mark.Highlight in this -> theme.link.copy(alpha = 0.2f)
            else -> androidx.compose.ui.graphics.Color.Unspecified
        },
        baselineShift = when {
            Inline.Mark.Sup in this -> BaselineShift.Superscript
            Inline.Mark.Sub in this -> BaselineShift.Subscript
            else -> null
        },
        fontSize = if (Inline.Mark.Sup in this || Inline.Mark.Sub in this) 12.sp else androidx.compose.ui.unit.TextUnit.Unspecified,
        textDecoration = if (decorations.isEmpty()) null else TextDecoration.combine(decorations),
    )
}

@Composable
private fun Chip(label: String, avatar: String?, onLongClick: () -> Unit, onClick: () -> Unit) {
    val theme = LocalPostTheme.current
    val shape = RoundedCornerShape(20.dp)
    Row(
        Modifier
            .fillMaxSize()
            .clip(shape)
            .border(Dp.Hairline, theme.chipBorder, shape)
            .combinedClickable(onLongClick = onLongClick, onClick = onClick, role = Role.Button)
            .testTag("chip:$label"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (avatar != null) {
            // The placeholder disc shows at once, so the chip never looks empty while the avatar loads.
            AsyncImage(
                model = avatar,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .padding(start = AVATAR_INSET_DP.dp)
                    .size(AVATAR_DP.dp)
                    .clip(CircleShape)
                    .background(theme.placeholder)
                    .testTag("chip-avatar:$avatar"),
            )
        }
        BasicText(
            label,
            Modifier.padding(start = if (avatar != null) LABEL_START_AFTER_AVATAR_DP.dp else LABEL_PADDING_DP.dp, end = LABEL_PADDING_DP.dp),
            style = ChipText.copy(color = theme.link),
            maxLines = 1,
        )
    }
}
