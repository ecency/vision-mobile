package com.ecency.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp

/**
 * Several images one at a time, swiped sideways, with page dots (#3787): a feed card's images and a wave's image
 * set. The frame is the caller's ([modifier], a fixed ratio, so the list never jumps while swiping). Only the page on
 * screen is composed and loads its image (`beyondViewportPageCount` 0): the next one starts loading as the swipe
 * brings it in. Taps are the caller's (a card's opens the post); the pager takes horizontal drags only. Follows the
 * layout direction (right to left starts at the right). The dots are decoration: TalkBack reads the caller's label.
 */
@Composable
fun ImageCarousel(count: Int, modifier: Modifier, testTag: String, page: @Composable (Int) -> Unit) {
    val state = rememberPagerState { count }
    Box(modifier) {
        HorizontalPager(state = state, modifier = Modifier.fillMaxSize().testTag(testTag), beyondViewportPageCount = 0, key = { it }) { i -> page(i) }
        if (count > 1) {
            Row(
                Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp)
                    // a scrim over the photo, so the dots read on light and dark images alike
                    .background(Color.Black.copy(alpha = 0.35f), CircleShape).padding(horizontal = 6.dp, vertical = 4.dp)
                    .clearAndSetSemantics {}.testTag("$testTag:dots"),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                repeat(count) { i ->
                    Box(Modifier.size(6.dp).clip(CircleShape).background(if (i == state.currentPage) Color.White else Color.White.copy(alpha = 0.5f)))
                }
            }
        }
    }
}
