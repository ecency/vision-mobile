package com.ecency.core.auth

/**
 * The coarse shape of a failed sign in's input, for error reports: never the text, nor its length. Most installs
 * whose sign in failed were not seen signed in later (Sentry 4.0.x), and the reports said nothing of why.
 */
data class LoginInputShape(val username: String, val secret: String?) {
    companion object {
        private val EMAIL = Regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")
        private val HIVE_CHARS = Regex("^[a-z0-9.-]+$")

        fun of(usernameInput: String, secretInput: String?): LoginInputShape =
            LoginInputShape(username(usernameInput), secretInput?.let(::secret))

        /** email, space, short, long, other_chars, digit_start, bad_start (a dot or dash first), or valid (the app's rule). */
        internal fun username(input: String): String {
            val name = KeyInput.edges(input).replace(Regex("^@+"), "").lowercase()
            return when {
                EMAIL.matches(name) -> "email"
                name.any(Char::isWhitespace) -> "space"
                name.length < 3 -> "short"
                name.length > 16 -> "long"
                !HIVE_CHARS.matches(name) -> "other_chars"
                name.first().isDigit() -> "digit_start"
                com.ecency.core.secure.KeyVault.isValidUsername(name) -> "valid"
                else -> "bad_start"
            }
        }

        /** wif, master, public_key, words (a phrase, not a Hive secret), or other. */
        internal fun secret(input: String): String {
            // copy noise inside a mistyped key (a line break, a space) does not change its shape
            val s = KeyInput.edges(input).filterNot(KeyInput::isNoise)
            return when {
                KeyLogin.looksLikeWif(s) -> "wif"
                s.startsWith("STM") && s.length in 50..56 -> "public_key"
                s.startsWith("P5") && s.length in 50..54 -> "master"
                KeyInput.edges(input).any(Char::isWhitespace) -> "words"
                else -> "other"
            }
        }
    }
}
