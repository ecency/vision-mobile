package com.ecency.lint

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The iPhone's search bars correct and capitalize what is typed unless told: a corrected account name or token symbol
 * finds nobody. The search bars for names take one helper (`nameSearch`, Screens/Components.swift), as Android's fields
 * take `NameKeyboard`.
 */
class NameSearchLintTest {
    private val app = generateSequence(File("").absoluteFile) { it.parentFile }.first { it.resolve("src/config/locales/en-US.json").isFile }.resolve("iosApp/EcencyApp")

    @Test
    fun searchBarsForNamesCorrectNothing() {
        val bars = app.walkTopDown().filter { it.isFile && it.extension == "swift" }
            .flatMap { f -> Regex("""\bsearchable\s*\(""").findAll(f.readText()).map { f.name } }.sorted().toList()
        // the editor's community search takes words ("photography"), where a correction helps
        assertEquals(listOf("Components.swift", "EditorViews.swift"), bars, "files with a search bar: one for names takes nameSearch(text:prompt:)")
        val helper = app.resolve("Screens/Components.swift").readText().substringAfter("func nameSearch(", "").substringBefore("\n    }\n")
        for (told in listOf(".autocorrectionDisabled()", ".textInputAutocapitalization(.never)")) assertEquals(1, helper.split(told).size - 1, told)
    }
}
