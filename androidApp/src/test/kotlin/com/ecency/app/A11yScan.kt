package com.ecency.app

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.toSize
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertTrue

/*
 * TalkBack and font scale scans over every window's semantics tree (README "Accessibility", Android), shared by
 * A11yFlowsTest and the screen flow tests that render real rows.
 */

/** Every node; in the merged tree a node hidden from TalkBack is left out, its children are still walked. */
fun ComposeTestRule.a11yNodes(unmerged: Boolean): List<SemanticsNode> {
    val out = mutableListOf<SemanticsNode>()
    fun walk(n: SemanticsNode) {
        if (unmerged || !n.config.contains(SemanticsProperties.HideFromAccessibility)) out += n
        n.children.forEach(::walk)
    }
    onAllNodes(isRoot(), useUnmergedTree = unmerged).fetchSemanticsNodes().forEach(::walk)
    return out
}

fun SemanticsNode.a11yLabel(): String =
    (config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() + config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text })
        .joinToString(" ").trim()

private fun SemanticsNode.where(): String = config.getOrNull(SemanticsProperties.TestTag) ?: a11yLabel().ifEmpty {
    "node $id (${config.getOrNull(SemanticsProperties.Role)}) in ${generateSequence(parent) { it.parent }.firstNotNullOfOrNull { it.config.getOrNull(SemanticsProperties.TestTag) }}"
}

/**
 * A link span inside a text (`LinkAnnotation`): Compose gives it its own node with only a click; TalkBack reads it
 * from the text's links, so it carries no label of its own.
 */
private fun SemanticsNode.isTextLink(): Boolean = config.contains(SemanticsProperties.LinkTestMarker)

/** Actions TalkBack reaches without a label or a role. */
fun ComposeTestRule.unlabelledActions(): List<String> = a11yNodes(unmerged = false)
    .filter { it.config.contains(SemanticsActions.OnClick) && !it.config.contains(SemanticsProperties.EditableText) && !it.isTextLink() }
    .mapNotNull { n ->
        when {
            n.a11yLabel().isEmpty() -> "no label: ${n.where()}"
            n.config.getOrNull(SemanticsProperties.Role) == null -> "no role: ${n.where()}"
            else -> null
        }
    }

/** Texts whose layout is cut (overflow that is not a deliberate ellipsis). */
fun ComposeTestRule.clippedTexts(): List<String> = a11yNodes(unmerged = true).mapNotNull { n ->
    val action = n.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action ?: return@mapNotNull null
    val results = mutableListOf<TextLayoutResult>()
    if (action(results) != true) return@mapNotNull null
    val r = results.firstOrNull() ?: return@mapNotNull null
    val ellipsized = r.lineCount > 0 && r.isLineEllipsized(r.lineCount - 1)
    // hasVisualOverflow also counts a wrap-content text narrower than its paragraph, so measure the cut itself:
    // a line wider than the text's box, or lines taller than it, or lines dropped by maxLines without an ellipsis
    val widest = (0 until r.lineCount).maxOfOrNull { r.getLineRight(it) - r.getLineLeft(it) } ?: 0f
    val cutWide = widest > r.size.width + 1f
    val cutTall = r.multiParagraph.height > r.size.height + 1f || r.multiParagraph.didExceedMaxLines
    if ((cutWide || cutTall) && !ellipsized) "\"${r.layoutInput.text.text.take(40)}\" (${n.where()})" else null
}

fun ComposeTestRule.assertAccessible(what: String) {
    waitForIdle()
    val unlabelled = unlabelledActions()
    assertTrue("$what: TalkBack reaches actions without a label or role:\n" + unlabelled.joinToString("\n"), unlabelled.isEmpty())
}

fun ComposeTestRule.assertNothingClipped(what: String) {
    waitForIdle()
    val clipped = clippedTexts()
    assertTrue("$what at font scale 2: cut text:\n" + clipped.joinToString("\n"), clipped.isEmpty())
    // a text squeezed narrower than one of its words is not cut but broken inside it, down to a letter a line
    // (reader report, 4.0.0: the voters' sorts, settings choices, the listen bar)
    val broken = midWordBreaks(androidx.compose.ui.test.SemanticsMatcher.keyIsDefined(SemanticsProperties.Text))
    assertTrue("$what at font scale 2: words broken mid-word:\n" + broken.joinToString("\n"), broken.isEmpty())
}

/**
 * Tap targets Compose cannot give a full 48 dp (README "Accessibility", Android "Touch targets"): Compose widens a
 * pointer target smaller than 48 dp around its centre, but where two widened areas would overlap neither gets its
 * full area and taps near the edge go to the nearer one. Each pair of tap targets in one window and one scrolling
 * container (a list scrolls past fixed bars, so where its rows stop next to a bar depends on the scroll), neither
 * inside the other, whose 48 dp areas overlap while their drawn boxes do not.
 */
/**
 * Neighbours allowed to share touch area, by test tag: an avatar and its name open the same profile, and a card's name
 * above its community or category is a byline of text links (WCAG 2.5.8 exempts targets inside text; RN the same).
 */
val SharedTouchPairs: Set<Set<String>> = setOf(setOf("avatar", "author"), setOf("author", "topic"), setOf("commentAvatar", "commentAuthor"))

fun ComposeTestRule.crowdedTargets(): List<String> {
    val min = with(density) { 48.dp.toPx() }
    val out = mutableListOf<String>()
    onAllNodes(isRoot(), useUnmergedTree = true).fetchSemanticsNodes().forEach { root ->
        val targets = mutableListOf<SemanticsNode>()
        fun walk(n: SemanticsNode) {
            if (n.config.contains(SemanticsActions.OnClick) && !n.isTextLink() && !n.config.contains(SemanticsProperties.Disabled) &&
                n.layoutInfo.isPlaced && n.size.width > 0 && n.size.height > 0
            ) targets += n
            n.children.forEach(::walk)
        }
        walk(root)
        fun SemanticsNode.box() = Rect(positionInRoot, size.toSize())
        fun Rect.widened() = Rect(center.x - maxOf(width, min) / 2, center.y - maxOf(height, min) / 2, center.x + maxOf(width, min) / 2, center.y + maxOf(height, min) / 2)
        // not named `overlaps`: Rect has a member of that name, which would win and drop the 1 px tolerance
        fun Rect.sharesMoreThanAPixel(o: Rect) = minOf(right, o.right) - maxOf(left, o.left) > 1f && minOf(bottom, o.bottom) - maxOf(top, o.top) > 1f
        fun SemanticsNode.scroller() = generateSequence(parent) { it.parent }.firstOrNull {
            it.config.contains(SemanticsProperties.VerticalScrollAxisRange) || it.config.contains(SemanticsProperties.HorizontalScrollAxisRange)
        }?.id
        fun SemanticsNode.isInside(o: SemanticsNode) = generateSequence(parent) { it.parent }.any { it.id == o.id }
        for (i in targets.indices) for (j in i + 1 until targets.size) {
            val a = targets[i]
            val b = targets[j]
            if (a.isInside(b) || b.isInside(a) || a.scroller() != b.scroller()) continue
            if (setOf(a.config.getOrNull(SemanticsProperties.TestTag), b.config.getOrNull(SemanticsProperties.TestTag)) in SharedTouchPairs) continue
            val ra = a.box()
            val rb = b.box()
            if (ra.sharesMoreThanAPixel(rb)) continue // layered, not neighbours
            if (ra.width >= min && ra.height >= min && rb.width >= min && rb.height >= min) continue
            if (ra.widened().sharesMoreThanAPixel(rb.widened())) {
                fun SemanticsNode.dp() = with(density) { "${size.width.toDp().value.toInt()}x${size.height.toDp().value.toInt()} dp" }
                out += "${a.where()} (${a.dp()}) and ${b.where()} (${b.dp()})"
            }
        }
    }
    return out.distinct()
}

fun ComposeTestRule.assertNoCrowdedTargets(what: String) {
    waitForIdle()
    val crowded = crowdedTargets()
    assertTrue("$what: tap targets too close for a 48 dp touch area each:\n" + crowded.joinToString("\n"), crowded.isEmpty())
}
