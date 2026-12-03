package com.ecency.a11y

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The Android app's buttons are the wrappers in ui/Buttons.kt (README "Accessibility", Android "Button sizes"): they
 * draw at least 48 dp tall and turn a dialog's actions into pills. This scan fails when code reaches the Material
 * button past them, by import or by its full name, and when a dialog's confirm action colours its own text (the pill
 * decides it: red text on the blue pill is unreadable; a destructive confirm says `destructive = true`).
 * The scan reads source text with balanced brackets, no compiler: the inside of strings and comments is blanked first,
 * so a `}` or a URL in a label never moves a bracket.
 */
class ButtonSizeLintTest {
    private val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { it.resolve("src/config/locales/en-US.json").isFile }
    private val sources = root.resolve("androidApp/src/main/kotlin/com/ecency/app").walkTopDown()
        .filter { it.isFile && it.extension == "kt" && it.name != "Buttons.kt" }.sortedBy { it.path }.toList()

    private val material = Regex("""androidx\.compose\.material3\.(Button|OutlinedButton|TextButton)\b(?!Defaults|Colors|Elevation)""")
    private val confirmSlot = Regex("""confirmButton\s*=\s*\{""")
    private val ownColour = Regex("""\bcolor\s*=""")

    /** Problems in one file's [src]. */
    fun scan(name: String, src: String): List<String> {
        val out = mutableListOf<String>()
        val code = blank(src)
        material.findAll(code).forEach { m -> out += "$name:${line(code, m.range.first)}: ${m.value} bypasses ui/Buttons.kt" }
        confirmSlot.findAll(code).forEach { m ->
            val body = code.substring(m.range.last + 1, closing(name, code, m.range.last))
            if (ownColour.containsMatchIn(body)) out += "$name:${line(code, m.range.first)}: a dialog's confirm text sets its own colour"
        }
        return out
    }

    /**
     * [src] with every comment and the inside of every string literal replaced by spaces (newlines kept, so line
     * numbers hold): `"…"` with its escapes, raw triple quoted strings, `//` to the line's end, nested block comments. A
     * template inside a string is blanked with it (a label's text, not a slot's code).
     */
    fun blank(src: String): String {
        val out = StringBuilder(src)
        var i = 0
        fun blankTo(end: Int) { for (k in i until end) if (out[k] != '\n') out[k] = ' '; i = end }
        while (i < src.length) {
            when {
                src.startsWith("//", i) -> blankTo(src.indexOf('\n', i).let { if (it < 0) src.length else it })
                src.startsWith("/*", i) -> {
                    var depth = 0
                    var k = i
                    while (k < src.length) {
                        if (src.startsWith("/*", k)) { depth++; k += 2 } else if (src.startsWith("*/", k)) { depth--; k += 2; if (depth == 0) break } else k++
                    }
                    blankTo(k)
                }
                src.startsWith("\"\"\"", i) -> {
                    val end = src.indexOf("\"\"\"", i + 3).let { if (it < 0) src.length else it }
                    i += 3
                    blankTo(end)
                    i = minOf(end + 3, src.length)
                }
                src[i] == '"' -> {
                    val k = stringEnd(src, i)
                    i++
                    blankTo(minOf(k, src.length))
                    i = minOf(k + 1, src.length)
                }
                src[i] == '\'' -> {
                    // a char literal: '}' or '\''
                    val end = if (src.getOrNull(i + 1) == '\\') i + 3 else i + 2
                    if (src.getOrNull(end) == '\'') { i++; blankTo(end); i = end + 1 } else i++
                }
                else -> i++
            }
        }
        return out.toString()
    }

    /**
     * The index of the quote that closes the one-line string opening at [open] (or the line's end): past escapes and
     * past each `${...}` template, whose own strings may hold quotes and brackets.
     */
    private fun stringEnd(src: String, open: Int): Int {
        var k = open + 1
        while (k < src.length && src[k] != '"' && src[k] != '\n') {
            when {
                src[k] == '\\' -> k += 2
                src.startsWith("\${", k) -> {
                    var depth = 1
                    k += 2
                    while (k < src.length && depth > 0 && src[k] != '\n') {
                        when (src[k]) {
                            '"' -> k = stringEnd(src, k)
                            // a char literal: '}' or '\''
                            '\'' -> if (src.getOrNull(k + 1) == '\\') k += 3 else k += 2
                            '{' -> depth++
                            '}' -> depth--
                        }
                        k++
                    }
                }
                else -> k++
            }
        }
        return k
    }

    private fun line(src: String, at: Int) = src.substring(0, at).count { it == '\n' } + 1

    /** The index just past the bracket that closes the one at [open]. */
    private fun closing(name: String, src: String, open: Int): Int {
        var depth = 0
        for (i in open until src.length) {
            when (src[i]) {
                '{' -> depth++
                '}' -> if (--depth == 0) return i
            }
        }
        error("$name: unbalanced brackets after line ${line(src, open)}")
    }

    @Test
    fun theAppsButtonsAreTheWrappers() {
        val problems = sources.flatMap { scan(it.name, it.readText()) }
        assertEquals("", problems.joinToString("\n"))
    }

    @Test
    fun theScanBites() {
        assertEquals(1, scan("A.kt", "import androidx.compose.material3.TextButton\n").size)
        assertEquals(1, scan("A.kt", "androidx.compose.material3.Button(onClick = {}) { }\n").size)
        assertEquals(0, scan("A.kt", "import androidx.compose.material3.ButtonDefaults\n").size)
        assertEquals(1, scan("A.kt", "AlertDialog(confirmButton = { TextButton(onClick = {}) { Text(x, color = colors.redText) } })\n").size)
        assertEquals(0, scan("A.kt", "AlertDialog(confirmButton = { TextButton(destructive = true, onClick = {}) { Text(x) } }, dismissButton = { TextButton(onClick = {}) { Text(y, color = c) } })\n").size)
        // review: a URL or a bracket in a label is text, not code
        assertEquals(0, scan("A.kt", "AlertDialog(confirmButton = { TextButton(onClick = {}) { Text(\"https://ecency.com\") } },\n    dismissButton = { TextButton(onClick = {}) { Text(y, color = c) } })\n").size)
        assertEquals(0, scan("A.kt", "AlertDialog(confirmButton = { TextButton(onClick = {}) { Text(\"}\") } }, dismissButton = { TextButton(onClick = {}) { Text(y, color = c) } })\n").size)
        assertEquals(1, scan("A.kt", "AlertDialog(confirmButton = { TextButton(onClick = {}) { Text(\"}\", color = red) } })\n").size)
        // review: a string inside a template's expression is part of the outer string
        assertEquals(1, scan("A.kt", "AlertDialog(confirmButton = { Text(\"\${\"}\"}\", color = red) })\n").size)
        assertEquals(1, scan("A.kt", "AlertDialog(confirmButton = { Text(\"a\${f(\"}\", \"{\")}b\", color = red) })\n").size)
        assertEquals(1, scan("A.kt", "AlertDialog(confirmButton = { Text(\"\${'{'}\", color = red) })\n").size)
        // a real comment still hides what it says
        assertEquals(0, scan("A.kt", "// import androidx.compose.material3.TextButton\n/* androidx.compose.material3.Button( */\n").size)
    }
}
