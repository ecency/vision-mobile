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
    // any alpha in front (0xFF..., 0xCC..., #AA...)
    private val navy = Regex("""(?i)(?:0x|#)(?:[0-9A-F]{2})?(1E2835|2E3D51)\b""")

    private val sources = listOf("androidApp/src/main", "iosApp/EcencyApp", "iosApp/NotificationService", "iosApp/Widgets", "iosApp/ShareExtension", "shared/src/commonMain", "shared/src/androidMain", "shared/src/iosMain").flatMap { dir ->
        root.resolve(dir).walkTopDown().filter { it.isFile && it.extension in setOf("kt", "swift", "xml", "json") }.toList()
    }.sortedBy { it.path }

    /** [src] without its comments (`//` to the line's end, not a URL's `://`; block and XML comments), newlines kept. */
    fun code(src: String): String = src
        .replace(Regex("""/\*[\s\S]*?\*/|<!--[\s\S]*?-->""")) { m -> m.value.replace(Regex("[^\n]"), " ") }
        .replace(Regex("""(?<!:)//[^\n]*"""), "")

    fun scan(name: String, src: String): List<String> {
        val text = code(src)
        return navy.findAll(text).map { m -> "$name:${text.substring(0, m.range.first).count { it == '\n' } + 1}: ${m.value}" }.toList()
    }

    /** An asset catalog colour gives its components one by one (`"red" : "0x1E"`): either navy, all three matching. */
    fun catalogNavy(name: String, text: String): Boolean {
        if (name != "Contents.json") return false
        val component = Regex(""""(red|green|blue)"\s*:\s*"0x([0-9A-Fa-f]{2})"""")
        // each colour's components sit in one object
        return Regex("""\{[^{}]*\}""").findAll(text).any { obj ->
            val c = component.findAll(obj.value).associate { it.groupValues[1] to it.groupValues[2].uppercase() }
            c.size == 3 && "${c["red"]}${c["green"]}${c["blue"]}" in setOf("1E2835", "2E3D51")
        }
    }

    @Test
    fun theOldNavyIsDrawnNowhere() {
        val problems = sources.flatMap { f -> scan(f.relativeTo(root).path, f.readText()) + if (catalogNavy(f.name, f.readText())) listOf("${f.relativeTo(root).path}: navy colour") else emptyList() }
        assertEquals("", problems.joinToString("\n"))
    }

    @Test
    fun theScanBites() {
        assertEquals(1, scan("A.kt", "val bg = Color(0xFF1E2835)\n").size)
        assertEquals(1, scan("A.swift", "Color(hex: 0x2E3D51)\n").size)
        assertEquals(1, scan("a.xml", "<color name=\"x\">#1E2835</color>\n").size)
        // review: any alpha in front
        assertEquals(1, scan("A.kt", "val scrim = Color(0xCC1E2835)\n").size)
        assertEquals(1, scan("a.xml", "<color name=\"x\">#801E2835</color>\n").size)
        assertEquals(0, scan("A.kt", "// was 0xFF1E2835 in RN\nval bg = Color(0xFF131111)\n").size)
        assertEquals(0, scan("a.xml", "<!-- RN #2E3D51 -->\n").size)
        // review: a URL's // is not a comment
        assertEquals(1, scan("A.kt", "val u = \"https://ecency.com\"; val c = Color(0xFF2E3D51)\n").size)
        // review: an asset catalog colour, either navy, by all three components
        assertEquals(true, catalogNavy("Contents.json", "{ \"components\" : { \"alpha\" : \"1.000\", \"blue\" : \"0x51\", \"green\" : \"0x3D\", \"red\" : \"0x2E\" } }"))
        assertEquals(false, catalogNavy("Contents.json", "{ \"components\" : { \"alpha\" : \"1.000\", \"blue\" : \"0x11\", \"green\" : \"0x28\", \"red\" : \"0x1E\" } }"))
    }
}
