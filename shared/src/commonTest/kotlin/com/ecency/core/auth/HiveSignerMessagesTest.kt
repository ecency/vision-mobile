package com.ecency.core.auth

import com.ecency.core.hive.KeyRole
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class HiveSignerMessagesTest {
    private val user = AuthGoldenVectors.USER
    private val key = TestKeys.key(KeyRole.POSTING)

    @Test
    fun messagesAndCodesMatchTheRnHelperByteForByte() {
        AuthGoldenVectors.messages.forEach { v ->
            assertEquals(v.message, HiveSignerMessages.message(v.type, v.audience, user, v.millis))
            val built = if (v.type == "code") HiveSignerMessages.code(user, key, v.millis)
            else HiveSignerMessages.loginProof(user, key, v.audience!!, v.millis)
            assertEquals(v.code, built, v.type)
        }
    }

    @Test
    fun sdkSignaturesRecoverToThePostingKey() {
        AuthGoldenVectors.messages.forEach { v ->
            assertEquals(AuthGoldenVectors.POSTING_PUBLIC, HiveSignerMessages.recoverSigner(v.message, v.sdkSignature).toString())
        }
    }

    @Test
    fun decodesACode() {
        val v = AuthGoldenVectors.messages.first { it.audience != null }
        val d = HiveSignerMessages.decode(v.code)
        assertEquals("login", d.type)
        assertEquals("ecency.app", d.app)
        assertEquals("honeyback://hive", d.audience)
        assertEquals(listOf(user), d.authors)
        assertEquals(v.millis / 1000.0, d.timestamp)
        assertEquals(v.message, d.unsignedJson)
        assertEquals(AuthGoldenVectors.POSTING_PUBLIC, HiveSignerMessages.recoverSigner(d.unsignedJson, d.signatures.single()).toString())
        assertFailsWith<AuthException.InvalidLink> { HiveSignerMessages.decode("%%%") }
        assertFailsWith<AuthException.InvalidLink> { HiveSignerMessages.decode(B64u.encode("[1]")) }
    }

    /**
     * #3641: Ecency signs a HiveSigner PKCE code for our own apps. Its bytes are HiveSigner's (hivesigner-ui #165, docs
     * "PKCE for mobile and desktop apps", "The code format"): the challenge and its method inside the signed message,
     * in that order, and whole seconds (a fraction reads as a time in the future there).
     */
    @Test
    fun aPkceCodeIsHiveSignersCodeByteForByte() {
        val challenge = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"
        val message = HiveSignerMessages.pkceMessage("alice", "myapp", challenge, 1_800_000_000_999L)
        assertEquals(
            "{\"signed_message\":{\"type\":\"code\",\"app\":\"myapp\",\"code_challenge\":\"E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM\"," +
                "\"code_challenge_method\":\"S256\"},\"authors\":[\"alice\"],\"timestamp\":1800000000}",
            message,
        )
        assertEquals(
            "8de0c7bf487c57a3f4b3a616d139c4c6a4a1a61411c7cd222cd796d924c22836",
            org.kotlincrypto.hash.sha2.SHA256().digest(message.encodeToByteArray()).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') },
        )
        val d = HiveSignerMessages.decode(HiveSignerMessages.pkceCode(user, key, "ecency.app", challenge, 1_800_000_000_999L))
        assertEquals("code", d.type)
        assertEquals("ecency.app", d.app)
        assertEquals(1_800_000_000.0, d.timestamp)
        assertEquals(HiveSignerMessages.pkceMessage(user, "ecency.app", challenge, 1_800_000_000_000L), d.unsignedJson)
        assertEquals(AuthGoldenVectors.POSTING_PUBLIC, HiveSignerMessages.recoverSigner(d.unsignedJson, d.signatures.single()).toString())
        // the challenge is signed: another challenge in the same code no longer verifies as the user's key
        val swapped = d.unsignedJson.replace(challenge, "A".repeat(43))
        kotlin.test.assertNotEquals(AuthGoldenVectors.POSTING_PUBLIC, HiveSignerMessages.recoverSigner(swapped, d.signatures.single()).toString())
    }

    @Test
    fun hiveAuthChallengeAndCodeMatchRn() {
        val challenge = HiveSignerMessages.hiveAuthChallenge(user, AuthGoldenVectors.HIVE_AUTH_MILLIS)
        assertEquals(AuthGoldenVectors.HIVE_AUTH_CHALLENGE, challenge)
        assertEquals(AuthGoldenVectors.HIVE_AUTH_SIGNATURE, HiveSignerMessages.sign(challenge, key))
        assertEquals(AuthGoldenVectors.HIVE_AUTH_CODE, HiveSignerMessages.hiveAuthCode(challenge, AuthGoldenVectors.HIVE_AUTH_SIGNATURE))
        assertEquals("refresh", HiveSignerMessages.decode(AuthGoldenVectors.HIVE_AUTH_CODE, standardBase64 = true).type)
    }
}
