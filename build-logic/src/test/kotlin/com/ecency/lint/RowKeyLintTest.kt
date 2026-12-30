package com.ecency.lint

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A row is told apart from its neighbours by an id, a name on the chain or its place, never by a text of the app: two
 * texts can be the same in one of the languages, and the row then stands for another one.
 */
class RowKeyLintTest {
    private val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { it.resolve("src/config/locales/en-US.json").isFile }
    private val key = Regex("""(ForEach|List)\(.*id: \\\S*\.(label|title|text|device)\b|key = \{.*\.(label|title|text|device) *}""")

    @Test
    fun noListIsKeyedByAShownText() {
        val keyed = listOf("iosApp/EcencyApp", "androidApp/src/main").flatMap { root.resolve(it).walkTopDown() }
            .filter { it.extension in setOf("swift", "kt") }
            .flatMap { f -> f.readLines().withIndex().filter { key.containsMatchIn(it.value) }.map { "${f.name}:${it.index + 1}" } }
        assertEquals(emptyList(), keyed)
    }

    /** Where the block that opens at or after [from] in this text starts and ends. */
    private fun String.block(from: Int): IntRange {
        val start = indexOf('{', from).coerceAtLeast(from)
        var open = 0
        for (i in start until length) {
            if (this[i] == '{') open++
            if (this[i] == '}' && --open == 0) return start..i
        }
        return start until length
    }

    /** The end of the arguments whose bracket is at [from]. */
    private fun String.argumentsEnd(from: Int): Int {
        var open = 0
        for (i in from until length) {
            if (this[i] == '(') open++
            if (this[i] == ')' && --open == 0) return i
        }
        return length
    }

    /**
     * In a list with fixed rows the key of a row of data starts with a word and a colon, or is a post's key, which has a
     * slash.
     */
    @Test
    fun aRowOfDataIsNeverKeyedAsAFixedRow() {
        val list = Regex("""\bLazy(Column|Row|VerticalGrid)\(""")
        val fixed = Regex("""\bitem\(key = "[^:"]*"""")
        val rows = Regex("""\bitems(Indexed)?\(.*key = (\{.*)""")
        val apart = Regex("""^\{( \w+(, \w+)? ->)? ("[^"]*:|.*[kK]ey\.toString\(\) })""")
        val alike = root.resolve("androidApp/src/main").walkTopDown().filter { it.extension == "kt" }.flatMap { f ->
            val text = f.readText()
            val lists = list.findAll(text).map { text.block(text.argumentsEnd(it.range.last)) }.toList()
            fun listOf(at: Int) = lists.filter { at in it }.minByOrNull { it.last - it.first }
            val withFixed = fixed.findAll(text).mapNotNull { listOf(it.range.first) }.toSet()
            rows.findAll(text).filter { listOf(it.range.first) in withFixed && !apart.containsMatchIn(it.groupValues[2]) }
                .map { m -> "${f.name}:${text.take(m.range.first).count { it == '\n' } + 1}" }
        }.toList()
        assertEquals(emptyList(), alike)
    }
}
