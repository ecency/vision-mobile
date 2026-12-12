package com.ecency.core.l10n

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Sentry (a fatal crash on one Android phone): the key table's check failed (4660 entries counted, 2747 built in) inside
 * a push's notification text, and the uncaught check took the app down. A table that fails its check is reported and
 * left out (no key index: lookups by key fall back; a language: English), never a crash.
 */
class L10nTableFailureTest {
    private val corrupt = { L10nTables.decode(arrayOf("a\u0000b\u0000c\u0000"), 2) }

    @Test
    fun aKeyTableThatFailsItsCheckIndexesNothing() {
        assertEquals(emptyMap(), L10n.keyIndexOf(corrupt))
    }

    @Test
    fun aLanguageTableThatFailsItsCheckFallsBackToEnglish() {
        assertNull(L10n.tableOrEnglish("de-DE", corrupt))
    }

    @Test
    fun aGoodTableIsKept() {
        assertEquals(mapOf("a" to 0, "b" to 1), L10n.keyIndexOf { L10nTables.decode(arrayOf("a\u0000b\u0000"), 2) })
    }
}
