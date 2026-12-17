package com.ecency.core.app

/**
 * A small celebration flair around the signed-in account's own avatar in the app's top bar (#3811), from the same
 * pick as the seasonal launcher icon ([LauncherIconModel]): it shows while seasonal icons are on, and needs no consent
 * (nothing outside the app changes). Drawn by both apps from these numbers, so they look alike.
 */
enum class FlairShape {
    /** Bulbs on a string around the avatar (string lights, lanterns, diyas). */
    BULBS,
    HEARTS,

    /** Small dots and squares scattered around the avatar. */
    CONFETTI,
}

/**
 * One mark around the avatar: [angle] in degrees clockwise from the top, its centre on the avatar's edge; [size] its
 * width as a fraction of the avatar's; [color] ARGB.
 */
data class FlairMark(val angle: Double, val size: Double, val color: Long)

data class AvatarFlair(
    val icon: LauncherIcon,
    val shape: FlairShape,
    val marks: List<FlairMark>,
    /** The string the bulbs hang on (ARGB), drawn along the avatar's edge; null for other shapes. */
    val stringColor: Long?,
)

object AvatarFlairs {
    private const val COUNT = 7

    /** Where the first mark sits: the upper left, so the garland reads as wrapped round, as a hand would hang it. */
    private const val START = 300.0

    fun of(icon: LauncherIcon): AvatarFlair? {
        val (shape, palette) = style(icon) ?: return null
        val step = 360.0 / COUNT
        val marks = List(COUNT) { i ->
            // confetti varies a little in size, bulbs and hearts are even
            val size = if (shape == FlairShape.CONFETTI) (if (i % 2 == 0) 0.2 else 0.15) else 0.22
            FlairMark((START + i * step) % 360.0, size, palette[i % palette.size])
        }
        return AvatarFlair(icon, shape, marks, if (shape == FlairShape.BULBS) palette.first() else null)
    }

    private fun style(icon: LauncherIcon): Pair<FlairShape, List<Long>>? = when (icon) {
        LauncherIcon.DEFAULT -> null
        LauncherIcon.CHRISTMAS -> FlairShape.BULBS to listOf(0xFFE8622C, 0xFF8FD3C8, 0xFFC38FCF, 0xFFF6C945, 0xFFE53935)
        LauncherIcon.YEAR_START -> FlairShape.CONFETTI to listOf(0xFFFFD54F, 0xFF42A5F5, 0xFFCFD8DC, 0xFFAB47BC)
        LauncherIcon.LUNAR_NEW_YEAR -> FlairShape.BULBS to listOf(0xFFD32F2F, 0xFFFFC107, 0xFFE53935)
        LauncherIcon.VALENTINES -> FlairShape.HEARTS to listOf(0xFFE53935, 0xFFF06292, 0xFFF8BBD0)
        LauncherIcon.RAMADAN_EID -> FlairShape.BULBS to listOf(0xFF26A69A, 0xFFFFC107, 0xFFFFF3E0)
        LauncherIcon.HIVE_DAY -> FlairShape.CONFETTI to listOf(0xFFE31337, 0xFF212121, 0xFFFFFFFF)
        LauncherIcon.NOWRUZ -> FlairShape.CONFETTI to listOf(0xFF66BB6A, 0xFFF48FB1, 0xFFFFEE58)
        LauncherIcon.HOLI -> FlairShape.CONFETTI to listOf(0xFFEC407A, 0xFFFFEB3B, 0xFF66BB6A, 0xFF29B6F6, 0xFFFFA726)
        LauncherIcon.EARTH_DAY -> FlairShape.CONFETTI to listOf(0xFF43A047, 0xFF1E88E5, 0xFF9CCC65)
        LauncherIcon.PIZZA_DAY -> FlairShape.CONFETTI to listOf(0xFFF57C00, 0xFFFDD835, 0xFFC62828)
        LauncherIcon.FOOTBALL -> FlairShape.CONFETTI to listOf(0xFFFFFFFF, 0xFF212121, 0xFF43A047)
        LauncherIcon.SUMMER_GAMES -> FlairShape.CONFETTI to listOf(0xFF1E88E5, 0xFFFDD835, 0xFF212121, 0xFF43A047, 0xFFE53935)
        LauncherIcon.PROGRAMMERS_DAY -> FlairShape.CONFETTI to listOf(0xFF00E676, 0xFF18FFFF, 0xFF263238)
        LauncherIcon.MID_AUTUMN -> FlairShape.BULBS to listOf(0xFFFB8C00, 0xFFFFCA28, 0xFFE53935)
        LauncherIcon.DIWALI -> FlairShape.BULBS to listOf(0xFFFF9800, 0xFFFFC107, 0xFFD81B60)
        LauncherIcon.HALLOWEEN -> FlairShape.BULBS to listOf(0xFFFF6D00, 0xFF7B1FA2, 0xFF76FF03)
        LauncherIcon.BLACK_FRIDAY -> FlairShape.CONFETTI to listOf(0xFF212121, 0xFFFFD600, 0xFFFFFFFF)
    }
}
