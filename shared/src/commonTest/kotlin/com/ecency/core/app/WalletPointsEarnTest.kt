package com.ecency.core.app

import com.ecency.core.l10n.L10n
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** The ways to earn points key their list rows by id: two labels can share one translation (de-DE "Einloggen", ECENCY-MOBILE-454). */
class WalletPointsEarnTest {
    @AfterTest
    fun english() = L10n.setLanguage(L10n.SOURCE)

    @Test
    fun theIdsAreUniqueAndTheSameInEveryLanguage() {
        val english = WalletCopy.POINTS_EARN.map { it.id }
        assertEquals(english.size, english.toSet().size, "duplicate ids: $english")
        L10n.setLanguage("de-DE")
        assertEquals(english, WalletCopy.POINTS_EARN.map { it.id })
    }
}
