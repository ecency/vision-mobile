package com.ecency.a11y

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * #3784: the dark theme follows ecency.com's night palette (README "Themes"). RN 3.x's navy (`1E2835` page,
 * `2E3D51` surfaces) must not come back anywhere the apps draw it: theme tokens, the launch splash, widgets, the post
 * body theme or a screen's own colour. Comments may still name the old values (history), code may not.
 */
class NightPaletteLintTest {
    private val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { it.resolve("src/config/locales/en-US.json").isFile }
    private val navy = Regex("""(?i)(?:0x|#|0xFF)(1E2835|2E3D51)\b""")

    private val sources = listOf("androidApp/src/main", "iosApp/EcencyApp").flatMap { dir ->
        root.resolve(dir).walkTopDown().filter { it.isFile && it.extension in setOf("kt", "swift", "xml", "json") }.toList()
    }.sortedBy { it.path }

    /** [src] without its comments (`//` to the line's end, block and XML comments), newlines kept. */
    fun code(src: String): String = src
        .replace(Regex("""/\*[\s\S]*?\*/|<!--[\s\S]*?-->""")) { m -> m.value.replace(Regex("[^\n]"), " ") }
        .replace(Regex("""//[^\n]*"""), "")

    fun scan(name: String, src: String): List<String> {
        val text = code(src)
        return navy.findAll(text).map { m -> "$name:${text.substring(0, m.range.first).count { it == '\n' } + 1}: ${m.value}" }.toList()
    }

    /** An asset catalog colour gives its components as numbers: the navy as 0x1E 0x28 0x35. */
    private fun catalogNavy(f: File): Boolean =
        f.name == "Contents.json" && f.readText().replace(Regex("\\s"), "").let { it.contains("\"red\":\"0x1E\"") && it.contains("\"green\":\"0x28\"") }

    @Test
    fun theOldNavyIsDrawnNowhere() {
        val problems = sources.flatMap { f -> scan(f.relativeTo(root).path, f.readText()) + if (catalogNavy(f)) listOf("${f.relativeTo(root).path}: navy colour") else emptyList() }
        assertEquals("", problems.joinToString("\n"))
    }

    @Test
    fun theScanBites() {
        assertEquals(1, scan("A.kt", "val bg = Color(0xFF1E2835)\n").size)
        assertEquals(1, scan("A.swift", "Color(hex: 0x2E3D51)\n").size)
        assertEquals(1, scan("a.xml", "<color name=\"x\">#1E2835</color>\n").size)
        assertEquals(0, scan("A.kt", "// was 0xFF1E2835 in RN\nval bg = Color(0xFF131111)\n").size)
        assertEquals(0, scan("a.xml", "<!-- RN #2E3D51 -->\n").size)
    }
}
