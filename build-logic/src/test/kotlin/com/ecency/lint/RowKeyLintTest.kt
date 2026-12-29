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
}
