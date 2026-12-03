package com.ecency.a11y

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The Android app's buttons are the wrappers in ui/Buttons.kt (README "Accessibility", Android "Button sizes"): they
 * draw at least 48 dp tall and turn a dialog's actions into pills. This scan fails when code reaches the Material
 * button past them, by import or by its full name, and when a dialog's confirm action colours its own text (the pill
 * decides it: red text on the blue pill is unreadable; a destructive confirm says `destructive = true`).
 * The scan reads source text with balanced brackets, no compiler.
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
        val code = src.lines().joinToString("\n") { it.substringBefore("//") }
        material.findAll(code).forEach { m -> out += "$name:${line(code, m.range.first)}: ${m.value} bypasses ui/Buttons.kt" }
        confirmSlot.findAll(code).forEach { m ->
            val body = code.substring(m.range.last + 1, closing(name, code, m.range.last))
            if (ownColour.containsMatchIn(body)) out += "$name:${line(code, m.range.first)}: a dialog's confirm text sets its own colour"
        }
        return out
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
    }
}
