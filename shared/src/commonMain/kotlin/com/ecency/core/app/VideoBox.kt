package com.ecency.core.app

/** The player's box in the video sheet, sized as RN did (`videoPlayerView.tsx`, `providers/speak/embed.ts`). */
object VideoBox {
    private const val WIDE = 9.0 / 16
    private const val UPRIGHT = 16.0 / 9

    /** A thumbnail not taller than this beside its width says nothing about the video. */
    private const val SQUARE = 1.05
    private const val SPEAK_LAYOUT = 4.0 / 3

    private val speak = Regex("3speak\\.tv", RegexOption.IGNORE_CASE)
    private val layout = Regex("[?&]layout=", RegexOption.IGNORE_CASE)

    /** [embedUrl], with 3Speak's page asked for in its tall layout, which [ratio] expects. */
    fun url(embedUrl: String): String {
        if (!speak.containsMatchIn(embedUrl) || layout.containsMatchIn(embedUrl)) return embedUrl
        val base = embedUrl.substringBefore('#')
        return base + (if ('?' in base) "&" else "?") + "layout=mobile" + embedUrl.substring(base.length)
    }

    /** The box's height for a width of 1; the thumbnail's size is 0 while it is not known. */
    fun ratio(embedUrl: String, thumbnailWidth: Int, thumbnailHeight: Int): Double {
        if (speak.containsMatchIn(embedUrl)) return SPEAK_LAYOUT
        if (thumbnailWidth <= 0 || thumbnailHeight <= 0) return WIDE
        val ratio = thumbnailHeight.toDouble() / thumbnailWidth
        return if (ratio > SQUARE) minOf(ratio, UPRIGHT) else WIDE
    }
}
