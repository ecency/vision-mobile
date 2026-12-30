package com.ecency.core.render.blocks

/**
 * Extra synthetic blocks for the renderer parity work (#3575): an animated GIF for the badge, a table
 * wide enough to scroll sideways and a justified paragraph. Kept apart from the main sample so the
 * HTML-generated sample can replace that one without touching these.
 */
object RendererSamples {
    /** Public domain animation (Wikimedia Commons, Newton's cradle) through the Ecency image proxy. */
    const val GIF =
        "https://images.ecency.com/p/C3TZR1g81UNcykK9RbpHBdii2wXA7k63h8DH93fAFVQ8QGTNk4JzkDubpLp4gjX4CyKwchd7SAatghsaxS3ksHmagFPrn6AaveEcMt7BunxW1xu5HSkWEjw?format=match&mode=fit"

    private fun p(text: String, style: BlockStyle = BlockStyle.Default) = Block.Paragraph(listOf(Inline.Text(text)), style)
    private fun row(header: Boolean, vararg cells: String) = Block.Table.Row(cells.map { Block.Table.Cell(header, listOf(p(it))) })

    /** A table with sides, a title over two columns and a cell over two rows, a list that goes on, and an Arabic quote and list. */
    private const val LAYOUT = "<h3>Lists and tables</h3>" +
        "<table><tr><th align=\"left\">Month</th><th colspan=\"2\">Rewards</th></tr>" +
        "<tr><td align=\"left\" rowspan=\"2\">October</td><td align=\"left\">Posts</td><td align=\"right\">1,204.120</td></tr>" +
        "<tr><td align=\"left\">Votes</td><td align=\"right\">35.004</td></tr></table>" +
        "<ol start=\"4\"><li>The fourth step</li><li>The fifth step</li></ol>" +
        "<blockquote><p>\u0645\u0631\u062D\u0628\u0627 \u0628\u0627\u0644\u0639\u0627\u0644\u0645</p></blockquote>" +
        "<ol><li>\u0623\u0648\u0644\u0627</li><li>\u062B\u0627\u0646\u064A\u0627</li></ol>" +
        "<audio src=\"https://example.com/song.mp3\"></audio>"

    val extras: List<Block> = listOf(
        Block.Heading(2, listOf(Inline.Text("Renderer extras"))),
        Block.Image(GIF, "sample animation"),
        Block.Table(
            listOf(
                row(true, "Week", "Posts", "Comments", "Votes", "Rewards"),
                row(false, "1", "12", "140", "1,204", "35.120 HBD"),
                row(false, "2", "9", "98", "877", "28.004 HBD"),
                // A cell that wraps over several lines: the sideways table must be as tall as its rows.
                row(false, "Infrastructure, APIs and data", "4", "51", "312", "9.870 HBD"),
                row(false, "Total", "25", "289", "2,393", "72.994 HBD"),
            ),
        ),
        p(
            "Justified paragraph text that runs long enough to wrap over several lines on a phone screen, so that both of its edges line up with the column.",
            BlockStyle(justify = true),
        ),
        Block.Paragraph(listOf(Inline.Text("Thanks "), Inline.Mention("hive.blog"), Inline.Text(" and "), Inline.Mention("ecency"), Inline.Text(" for reading."))),
        // A Speak voice player with a synthetic waveform (no stream: the demo plays nothing).
        Block.SpeakAudio("", 83_000, List(48) { i -> 0.15 + 0.85 * ((i * 37 + 11) % 17) / 16.0 }),
        Block.Details(listOf(Inline.Text("Spoiler")), listOf(p("Shown once the spoiler is open."))),
    ) + BlockBuilder.build(LAYOUT)
}
