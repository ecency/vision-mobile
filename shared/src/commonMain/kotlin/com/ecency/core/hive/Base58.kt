package com.ecency.core.hive

/**
 * Bitcoin-alphabet Base58, as used by Hive WIF keys and public keys and by the image proxy for addresses of up to
 * 2,048 characters. The long division runs in the largest steps a Long holds: four bytes against five digits.
 */
internal object Base58 {
    private const val ALPHABET = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
    private val INDEXES = IntArray(128) { -1 }.also { idx -> ALPHABET.forEachIndexed { i, c -> idx[c.code] = i } }

    private const val BYTES = 4
    private const val DIGITS = 5
    private const val FIVE_DIGITS = 58L * 58 * 58 * 58 * 58
    private const val FOUR_BYTES = 0xffffffffL

    fun encode(input: ByteArray): String {
        val zeros = input.indexOfFirst { it.toInt() != 0 }.let { if (it < 0) input.size else it }
        // the number so far in base 58^5, lowest first
        val limbs = LongArray((input.size - zeros) / 3 + 1)
        var used = 0
        var at = zeros
        while (at < input.size) {
            val end = minOf(at + BYTES, input.size)
            val shift = 8 * (end - at)
            var carry = 0L
            while (at < end) carry = (carry shl 8) or (input[at++].toLong() and 0xff)
            for (i in 0 until used) {
                carry += limbs[i] shl shift
                limbs[i] = carry % FIVE_DIGITS
                carry /= FIVE_DIGITS
            }
            while (carry > 0) {
                limbs[used++] = carry % FIVE_DIGITS
                carry /= FIVE_DIGITS
            }
        }
        val digits = CharArray(used * DIGITS)
        for (i in 0 until used) {
            var limb = limbs[i]
            repeat(DIGITS) { d ->
                digits[digits.size - 1 - i * DIGITS - d] = ALPHABET[(limb % 58).toInt()]
                limb /= 58
            }
        }
        // the highest limb may start with zero digits, which only leading zero bytes stand for
        return "1".repeat(zeros) + digits.concatToString().trimStart('1')
    }

    /**
     * A longer text is no key, memo or address and is refused unread. A key has about 50 characters, the longest memo the
     * chain takes 2,047, the longest proxied address 2,800.
     */
    const val MAX_LENGTH = 4_096

    fun decode(input: String): ByteArray {
        require(input.length <= MAX_LENGTH) { "too long for base58" }
        val zeros = input.indexOfFirst { it != '1' }.let { if (it < 0) input.length else it }
        // the number so far in base 2^32, lowest first
        val limbs = LongArray((input.length - zeros) / DIGITS + 1)
        var used = 0
        var at = zeros
        while (at < input.length) {
            val end = minOf(at + DIGITS, input.length)
            var carry = 0L
            var scale = 1L
            while (at < end) {
                val c = input[at++]
                val digit = if (c.code < 128) INDEXES[c.code] else -1
                require(digit >= 0) { "invalid base58 character" }
                carry = carry * 58 + digit
                scale *= 58
            }
            for (i in 0 until used) {
                carry += limbs[i] * scale
                limbs[i] = carry and FOUR_BYTES
                carry = carry ushr 32
            }
            if (carry > 0) limbs[used++] = carry
        }
        val bytes = ByteArray(used * BYTES) { b -> (limbs[used - 1 - b / BYTES] ushr (24 - 8 * (b % BYTES))).toByte() }
        val lead = bytes.indexOfFirst { it.toInt() != 0 }.let { if (it < 0) bytes.size else it }
        return ByteArray(zeros) + bytes.copyOfRange(lead, bytes.size)
    }
}
