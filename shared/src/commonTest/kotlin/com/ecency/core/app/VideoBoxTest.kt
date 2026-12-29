package com.ecency.core.app

import com.ecency.core.render.blocks.LinkTarget
import kotlin.test.Test
import kotlin.test.assertEquals

/** The player's box is as tall as the old app made it: 3:4 for 3Speak, a tall thumbnail's own shape, else 16:9. */
class VideoBoxTest {
    private val wide = 9.0 / 16
    private val vimeo = "https://player.vimeo.com/video/1"
    private val speak = "https://play.3speak.tv/watch?v=alice/abc&mode=iframe"

    @Test
    fun theBoxFollowsThePlayerAndTheThumbnail() {
        assertEquals(4.0 / 3, VideoBox.ratio(speak, 0, 0))
        assertEquals(4.0 / 3, VideoBox.ratio(speak, 1600, 900), "3Speak's page has its own layout, whatever the thumbnail")
        assertEquals(wide, VideoBox.ratio(vimeo, 0, 0), "no thumbnail")
        assertEquals(wide, VideoBox.ratio(vimeo, 1600, 900))
        assertEquals(wide, VideoBox.ratio(vimeo, 100, 105), "a square picture says nothing")
        assertEquals(1.5, VideoBox.ratio(vimeo, 200, 300))
        assertEquals(16.0 / 9, VideoBox.ratio(vimeo, 100, 900), "never taller than an upright video")
    }

    @Test
    fun a3SpeakPlayerIsAskedForItsTallPage() {
        fun opened(url: String) = LinkRouter.route(LinkTarget.Video(url, "https://images.example/a.jpg"))
        assertEquals(Route.VideoPlayer("$speak&layout=mobile", "https://images.example/a.jpg"), opened(speak))
        assertEquals(Route.VideoPlayer("$speak&layout=desktop", "https://images.example/a.jpg"), opened("$speak&layout=desktop"), "a layout it names stays")
        assertEquals(Route.VideoPlayer(vimeo, "https://images.example/a.jpg"), opened(vimeo))
    }
}
