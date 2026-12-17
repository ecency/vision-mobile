package com.ecency.core.app

/**
 * A small decoration around the signed-in account's own avatar in the app's top bar for the Christmas and New Year
 * period, Dec 20 to Jan 2 (#3811): Christmas lights to Dec 30, then New Year confetti. Only that period, whatever
 * the launcher icon shows. It goes with the seasonal icons switch ([LauncherIconModel]) and needs no consent (nothing
 * outside the app changes). Drawn by both apps from these numbers, so they look alike.
 */
enum class FlairShape {
    /** Bulbs on a string around the avatar (Christmas lights). */
    BULBS,

    /** Small dots and squares scattered around the avatar. */
    CONFETTI,
}

/**
 * One mark around the avatar: [angle] in degrees clockwise from the top, its centre on the avatar's edge; [size] its
 * width as a fraction of the avatar's; [color] ARGB.
 */
data class FlairMark(val angle: Double, val size: Double, val color: Long)

data class AvatarFlair(
    val shape: FlairShape,
    val marks: List<FlairMark>,
    /** The string the bulbs hang on (ARGB), drawn along the avatar's edge; null for other shapes. */
    val stringColor: Long?,
)

object AvatarFlairs {
    private const val COUNT = 7

    /** Where the first mark sits: the upper left, so the garland reads as wrapped round, as a hand would hang it. */
    private const val START = 300.0

    private val LIGHTS = listOf(0xFFE8622C, 0xFF8FD3C8, 0xFFC38FCF, 0xFFF6C945, 0xFFE53935)
    private val CONFETTI = listOf(0xFFFFD54F, 0xFF42A5F5, 0xFFCFD8DC, 0xFFAB47BC)

    /** The flair for [day] (the phone's own date): Christmas lights Dec 20 to 30, confetti Dec 31 to Jan 2, else none. */
    fun on(day: CalendarDay): AvatarFlair? = when {
        day.month == 12 && day.day in 20..30 -> flair(FlairShape.BULBS, LIGHTS)
        (day.month == 12 && day.day == 31) || (day.month == 1 && day.day <= 2) -> flair(FlairShape.CONFETTI, CONFETTI)
        else -> null
    }

    private fun flair(shape: FlairShape, palette: List<Long>): AvatarFlair {
        val step = 360.0 / COUNT
        val marks = List(COUNT) { i ->
            // confetti varies a little in size, bulbs are even
            val size = if (shape == FlairShape.CONFETTI) (if (i % 2 == 0) 0.2 else 0.15) else 0.22
            FlairMark((START + i * step) % 360.0, size, palette[i % palette.size])
        }
        return AvatarFlair(shape, marks, if (shape == FlairShape.BULBS) palette.first() else null)
    }
}
