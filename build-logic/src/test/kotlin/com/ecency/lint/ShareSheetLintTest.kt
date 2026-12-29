package com.ecency.lint

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * An iPad shows the system share sheet as a popover, and UIKit takes one only with the view it points at. One helper of
 * the iOS app makes the sheet and gives it that view (`SystemShare`, Screens/PostMenu.swift): all other code calls it.
 */
class ShareSheetLintTest {
    private val app = generateSequence(File("").absoluteFile) { it.parentFile }.first { it.resolve("src/config/locales/en-US.json").isFile }.resolve("iosApp/EcencyApp")

    @Test
    fun everyShareSheetComesFromTheSharedHelper() {
        val made = app.walkTopDown().filter { it.isFile && it.extension == "swift" }
            .flatMap { f -> Regex("""UIActivityViewController\s*(\.init\s*)?\(""").findAll(f.readText()).map { f.name } }.sorted().toList()
        assertEquals(listOf("PostMenu.swift"), made, "files that make a share sheet: call SystemShare.present instead")
        val helper = app.resolve("Screens/PostMenu.swift").readText().substringAfter("enum SystemShare {", "").substringBefore("\n}\n")
        assertEquals(1, Regex("""popoverPresentationController\?\.sourceView = """).findAll(helper).count(), "SystemShare says where the popover points")
    }
}
