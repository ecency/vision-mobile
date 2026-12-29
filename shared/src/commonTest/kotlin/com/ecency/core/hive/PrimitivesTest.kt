package com.ecency.core.hive

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class PrimitivesTest {
    @Test
    fun ripemd160StandardVectors() {
        mapOf(
            "" to "9c1185a5c5e9fc54612808977ee8f548b2258d31",
            "abc" to "8eb208f7e05d987a9b044a8e98c6b087f15a0bfc",
            "message digest" to "5d0689ef49d2fae572b881b123a85ffa21595f36",
            "abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq" to "12a053384a9c0c88e405a06c27dcf49ada62eb2b",
            "a".repeat(1_000_000) to "52783243c1697bdbe16d37f97f68f08325dc1528",
        ).forEach { (input, expected) ->
            assertEquals(expected, Ripemd160.digest(input.encodeToByteArray()).toHex(), "len ${input.length}")
        }
    }

    @Test
    fun base58KnownValuesAndLeadingZeros() {
        assertEquals("StV1DL6CwTryKyV", Base58.encode("hello world".encodeToByteArray()))
        assertEquals("112", Base58.encode(byteArrayOf(0, 0, 1)))
        assertContentEquals(byteArrayOf(0, 0, 1), Base58.decode("112"))
        assertFailsWith<IllegalArgumentException> { Base58.decode("0OIl") }
        assertEquals(Base58.MAX_LENGTH, Base58.decode("1".repeat(Base58.MAX_LENGTH)).size)
        assertFailsWith<IllegalArgumentException>("too long to be read") { Base58.decode("1".repeat(Base58.MAX_LENGTH + 1)) }
    }

    /** The step by step division Base58 is defined by, against the one the app uses, for every length up to a few keys and one long input. */
    @Test
    fun base58MatchesDivisionDigitByDigit() {
        val alphabet = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
        fun plain(input: ByteArray): String {
            val digits = ArrayList<Int>()
            for (byte in input) {
                var carry = byte.toInt() and 0xff
                for (i in digits.indices) {
                    carry += digits[i] shl 8
                    digits[i] = carry % 58
                    carry /= 58
                }
                while (carry > 0) {
                    digits += carry % 58
                    carry /= 58
                }
            }
            return "1".repeat(input.takeWhile { it.toInt() == 0 }.size) + digits.reversed().joinToString("") { alphabet[it].toString() }
        }
        val random = Random(58)
        for (length in (0..100) + 1500) {
            val cases = listOf(random.nextBytes(length), ByteArray(length) { 0xff.toByte() }, ByteArray(length), ByteArray(length / 2) + random.nextBytes(length - length / 2))
            for (input in cases) {
                val expected = plain(input)
                assertEquals(expected, Base58.encode(input), input.toHex())
                assertContentEquals(input, Base58.decode(expected), expected)
            }
        }
    }

    @Test
    fun varintUsesSevenBitGroups() {
        fun enc(v: Int) = HiveWriter().apply { varint32(v) }.toByteArray().toHex()
        assertEquals("00", enc(0))
        assertEquals("7f", enc(127))
        assertEquals("8001", enc(128))
        assertEquals("ac02", enc(300))
    }

    @Test
    fun chainTimeIsUtcEpochSeconds() {
        assertEquals(0L, ChainTime.toEpochSeconds("1970-01-01T00:00:00"))
        assertEquals(951782400L, ChainTime.toEpochSeconds("2000-02-29T00:00:00"))
        assertEquals(1791288000L, ChainTime.toEpochSeconds("2026-10-06T12:00:00"))
        assertFailsWith<IllegalArgumentException> { ChainTime.toEpochSeconds("2026-10-06T12:00:00Z") }
    }
}
