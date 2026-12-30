package com.ecency.core.app

/**
 * Small, non-secret app preferences (RN redux-persist values such as the feed tabs or the NSFW setting).
 * Android backs it with SharedPreferences, iOS with UserDefaults; tests and fresh environments use
 * [InMemoryPrefs]. Never put credentials here: those belong in the vault.
 */
interface Prefs {
    fun getString(key: String): String?

    /** Null removes the key. */
    fun putString(key: String, value: String?)

    /** Every stored key (the wipe finds the entries that name an account, [AccountPrefs]). */
    fun keys(): Set<String>

    /**
     * Returns once every change made so far outlives the app: the platforms write a change some time after [putString], and
     * an app that ends before loses it. Blocks: off the main thread.
     */
    fun flush() {}
}

/**
 * Preferences that name an account or what it read: the digest offer's "already offered" flag, the Waves
 * onboarding of an account, the posts whose translate banner was dismissed, the spotlights an account dismissed, the
 * streak its widget shows and the accounts whose stored keys are asked about. A wipe removes them, so nothing on the
 * device says who used it. Device settings without a name stay (rating counters, the waves vote weight).
 */
object AccountPrefs {
    val PREFIXES = listOf(
        DigestModel.OFFERED_PREFIX, WavesOnboardingModel.KEY_PREFIX, TranslateModel.DISMISSED_PREFIX, PointActivities.KEY_PREFIX,
        SpotlightModel.DISMISSED_PREFIX, ProposalVoteModel.KEY_PREFIX, GovernanceCardModel.KEY_PREFIX, PURCHASES_PREFIX, DigestTarget.PROMPT_PREFIX,
        RecapBannerModel.KEY_PREFIX, WidgetFeed.KEY_STREAK_PREFIX, OwnerKeysModel.CHECK, OwnerKeysModel.LATER,
    )

    /** Saved purchase targets (account names, a paid account's e-mail) and receipt marks ([PurchaseService]). */
    const val PURCHASES_PREFIX = "purchases."

    fun clear(prefs: Prefs) {
        prefs.keys().filter { key -> PREFIXES.any(key::startsWith) }.forEach { prefs.putString(it, null) }
    }
}

/** The account names kept under [key]; unreadable preferences read as none. */
internal fun Prefs.names(key: String): List<String> =
    runCatching { getString(key) }.getOrNull().orEmpty().split(',').filter { it.isNotEmpty() }

/** A preferences failure never breaks a sign-in, a start or a wipe: the names are then only not remembered. */
internal fun Prefs.putNames(key: String, names: List<String>) {
    runCatching { putString(key, names.distinct().joinToString(",").ifEmpty { null }) }
}

class InMemoryPrefs : Prefs {
    private val values = mutableMapOf<String, String>()

    override fun getString(key: String): String? = values[key]

    override fun putString(key: String, value: String?) {
        if (value == null) values.remove(key) else values[key] = value
    }

    override fun keys(): Set<String> = values.keys.toSet()
}
