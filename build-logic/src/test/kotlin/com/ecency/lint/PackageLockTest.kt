package com.ecency.lint

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import java.io.File

/** The iPhone app's packages are built from the exact commits in iosApp/Package.resolved (docs/release-builds.md). */
class PackageLockTest {
    private val repo = generateSequence(File("").absoluteFile) { it.parentFile }.first { it.resolve("iosApp/project.yml").isFile }

    @Test
    fun theLockNamesEveryPackageOfTheProjectInItsVersion() {
        val wanted = listOf("project.yml", "push-firebase.yml")
            .flatMap { Regex("""url: (\S+)\n(?:\s*#.*\n)*\s*exactVersion: (\S+)""").findAll(repo.resolve("iosApp/$it").readText()) }
            .associate { it.groupValues[1] to it.groupValues[2] }
        assertEquals(2, wanted.size, "Sentry and Firebase: $wanted")
        val lock = repo.resolve("iosApp/Package.resolved").takeIf { it.isFile }?.readText().orEmpty()
        val locked = Regex(""""location" : "([^"]+)",\s*"state" : \{\s*"revision" : "([0-9a-f]{40})",\s*"version" : "([^"]+)"""").findAll(lock)
            .associate { it.groupValues[1] to it.groupValues[3] }
        assertEquals(wanted, locked.filterKeys { it in wanted })
        assertEquals(Regex(""""identity" :""").findAll(lock).count(), locked.size, "each package has its commit")
    }

    @Test
    fun theStoreBuildTakesNothingElse() {
        assertTrue("cp Package.resolved " in repo.resolve("iosApp/project.yml").readText(), "the generated project gets the lock")
        val builds = Regex("""xcodebuild (archive|build)((?:.*\\\n)+)""").findAll(repo.resolve(".github/workflows/build-ios.yml").readText()).toList()
        assertEquals(2, builds.size)
        builds.forEach { assertTrue("-onlyUsePackageVersionsFromResolvedFile" in it.value, "xcodebuild ${it.groupValues[1]}") }
    }
}
