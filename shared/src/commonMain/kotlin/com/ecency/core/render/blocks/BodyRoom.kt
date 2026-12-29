package com.ecency.core.render.blocks

/**
 * The room text keeps in a post, a comment or a wave, in dp and points, the same in both apps. Quotes, lists and reply
 * levels move their text in while [LEAST] is left for it; what goes deeper stands in the room of what is around it.
 */
object BodyRoom {
    /** Least width of a column of text: about ten letters of the body's size. */
    const val LEAST = 90.0

    /** What a quote takes: 5 margin, the bar of 5, 5 padding and 30 on the far side. */
    const val QUOTE = 45.0

    /** A list's marker box. */
    const val LIST = 30.0

    /** A table cell's padding, both sides. */
    const val CELL = 20.0

    /** Whether a quote or list item that takes [frame] of [room] is drawn as one; if not, its blocks stand in [room]. */
    fun fits(frame: Double, room: Double): Boolean = room - frame >= LEAST

    /** How far a reply is moved in: [wanted], or as far as its text, [room] wide at the first level, allows. */
    fun indent(wanted: Double, room: Double): Double = minOf(wanted, maxOf(room - LEAST, 0.0))

    /** A list item without a marker box: [marker] in front of the text it starts with, or on a line of its own above. */
    fun marked(item: List<Block>, marker: String): List<Block> {
        fun before(inlines: List<Inline>) = listOf(Inline.Text("$marker ")) + inlines
        val at = item.indexOfFirst { it !is Block.Anchor }
        val first = when (val block = item.getOrNull(at)) {
            is Block.Paragraph -> listOf(block.copy(inlines = before(block.inlines)))
            is Block.Heading -> listOf(block.copy(inlines = before(block.inlines)))
            else -> listOfNotNull(Block.Paragraph(listOf(Inline.Text(marker))), block)
        }
        return item.take(maxOf(at, 0)) + first + item.drop(at + 1)
    }
}
