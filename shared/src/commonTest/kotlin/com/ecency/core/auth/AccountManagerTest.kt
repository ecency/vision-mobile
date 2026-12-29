package com.ecency.core.auth

import com.ecency.core.api.rpc.HttpResult
import com.ecency.core.hive.KeyRole
import com.ecency.core.secure.AuthType
import com.ecency.core.secure.InMemorySecureStore
import com.ecency.core.secure.KeyVault
import com.ecency.core.secure.SecureStoreException
import com.ecency.core.secure.VaultAccount
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AccountManagerTest {
    private class Rig(scope: TestScope) {
        var http: (AuthHttpRequest) -> HttpResult = { FakeAuthHttp.tokens() }
        val secure = InMemorySecureStore()
        val vault = KeyVault(secure)
        val store = VaultAccountStore(vault, secure)
        val fake = FakeAuthHttp { http(it) }
        var now = 1_000_000L
        val chain = mutableMapOf(AuthGoldenVectors.USER to TestKeys.authorities())

        /** What the vault wrote for [username], as stored. */
        fun raw(username: String): String = secure.entries.getValue("account.$username").decodeToString()
        val manager = AccountManager(
            store,
            { chain[it] },
            EcencyTokenApi(fake, retryDelaysMillis = emptyList()),
            { now },
            StandardTestDispatcher(scope.testScheduler),
            beforeRemove = { beforeRemove(it) },
        )

        /** What the removal hook does (the app forgets the RN entries there). */
        var beforeRemove: (List<String>) -> Unit = {}

        fun other(name: String) {
            chain[name] = TestKeys.authorities().copy(username = name)
        }

        fun sentCode(index: Int = fake.sent.lastIndex) =
            Json.parseToJsonElement(fake.sent[index].body!!).jsonObject["code"]!!.jsonPrimitive.content
    }

    @Test
    fun keyLoginStoresKeysSessionAndSelectsTheAccount() = runTest {
        val rig = Rig(this)
        val summary = rig.manager.loginWithKey("@Spike-User", AuthGoldenVectors.PASSWORD)
        assertEquals(AuthType.MASTER_PASSWORD, summary.authType)
        assertEquals(setOf(KeyRole.POSTING, KeyRole.ACTIVE, KeyRole.MEMO), summary.storedKeys, "never the owner key")
        assertTrue(summary.isCurrent && summary.hasAccessToken)

        // The exchanged code is a HiveSigner code signed by the posting key: the least powerful key that works.
        val decoded = HiveSignerMessages.decode(rig.sentCode())
        assertEquals("code", decoded.type)
        assertEquals(TestKeys.pub(KeyRole.POSTING), HiveSignerMessages.recoverSigner(decoded.unsignedJson, decoded.signatures.single()).toString())

        val stored = rig.vault.account("spike-user")!!
        assertEquals(TestKeys.wif(KeyRole.POSTING), stored.postingKey)
        assertEquals(TestKeys.wif(KeyRole.ACTIVE), stored.activeKey)
        assertEquals(TestKeys.wif(KeyRole.MEMO), stored.memoKey)
        // neither the password nor the owner key it derives is anywhere in what the vault wrote
        val written = rig.raw("spike-user")
        assertFalse(AuthGoldenVectors.PASSWORD in written)
        assertFalse(TestKeys.wif(KeyRole.OWNER) in written)
        assertFalse("masterPassword" in written || "ownerKey" in written)
        assertEquals("access-1", stored.accessToken)
        assertEquals("spike-user", rig.vault.currentUsername())
        assertEquals(TokenSession("spike-user", "access-1", "refresh-1", 1_000_000 + 604_800_000), rig.store.session("spike-user"))
        assertEquals("access-1", rig.manager.code("spike-user"))
    }

    /** Sentry: most failed sign ins never succeed later; their input's shape says why, without the input. */
    @Test
    fun aFailedSignInKnowsTheShapeOfItsInput() = runTest {
        val rig = Rig(this)
        suspend fun shape(user: String, secret: String) = try {
            rig.manager.loginWithKey(user, secret)
            null
        } catch (e: AuthException) {
            e.input
        }
        assertEquals(LoginInputShape("email", "other"), shape("someone@mail.example", "hunter2hunter2"))
        assertEquals(LoginInputShape("space", "other"), shape("spike user", "hunter2hunter2"))
        assertEquals(LoginInputShape("short", "other"), shape("x", "hunter2hunter2"))
        assertEquals(LoginInputShape("long", "other"), shape("a-very-long-username-here", "hunter2hunter2"))
        assertEquals(LoginInputShape("digit_start", "other"), shape("1spike", "hunter2hunter2"))
        assertEquals(LoginInputShape("other_chars", "other"), shape("spike_user", "hunter2hunter2"))
        assertEquals(LoginInputShape("bad_start", "other"), shape(".spike", "hunter2hunter2"))
        assertEquals(LoginInputShape("bad_start", "other"), shape("-spike", "hunter2hunter2"))
        assertEquals(LoginInputShape("valid", "other"), shape("nobody-here", "hunter2hunter2"))
        assertEquals(LoginInputShape("valid", "words"), shape("spike-user", "twelve words of a phrase"))
        assertEquals(LoginInputShape("valid", "master"), shape("spike-user", "P5" + "K".repeat(50)))
        assertEquals(LoginInputShape("valid", "public_key"), shape("spike-user", "STM" + "8".repeat(50)))
        // copy noise inside a mistyped key keeps its shape (a pasted line break, a space)
        assertEquals(LoginInputShape("valid", "wif"), shape("spike-user", "5" + "K".repeat(20) + " \n" + "K".repeat(30)))
        assertEquals(LoginInputShape("valid", "master"), shape("spike-user", "P5" + "K".repeat(25) + " " + "K".repeat(25)))
        // nothing of the input is in it
        val input = shape("secret-name@mail.example", "hunter2hunter2").toString()
        assertFalse("secret-name" in input || "hunter2" in input)
    }

    @Test
    fun keyLoginFailuresStoreNothing() = runTest {
        val rig = Rig(this)
        assertFailsWith<AuthException.UnknownAccount> { rig.manager.loginWithKey("nobody-here", AuthGoldenVectors.PASSWORD) }
        assertFailsWith<AuthException.InvalidUsername> { rig.manager.loginWithKey("x", AuthGoldenVectors.PASSWORD) }
        assertFailsWith<AuthException.WrongPassword> { rig.manager.loginWithKey("spike-user", "wrong") }
        rig.http = { HttpResult(500, "") }
        assertFailsWith<AuthException.TokenExchangeFailed> { rig.manager.loginWithKey("spike-user", TestKeys.wif(KeyRole.POSTING)) }
        assertFalse(rig.manager.hasAnyAccount())
        assertTrue(rig.secure.entries.isEmpty())
    }

    @Test
    fun appLockAppliesWhileAnyAccountRemains() = runTest {
        val rig = Rig(this)
        rig.other("second-user")
        rig.manager.loginWithKey("spike-user", TestKeys.wif(KeyRole.POSTING))
        rig.http = { FakeAuthHttp.tokens(username = "second-user") }
        rig.manager.loginWithKey("second-user", TestKeys.wif(KeyRole.POSTING))
        assertEquals("second-user", rig.manager.current()?.username)

        // Signing out of the current account moves to the remaining one: the lock must stay on.
        assertEquals("spike-user", rig.manager.logout()?.username)
        assertTrue(rig.manager.hasAnyAccount())
        assertNull(rig.store.session("second-user"))
        assertFalse(rig.secure.entries.keys.any { it.endsWith("second-user") })

        assertNull(rig.manager.logout())
        assertFalse(rig.manager.hasAnyAccount())
        assertNull(rig.manager.current())
    }

    @Test
    fun switchAndRemove() = runTest {
        val rig = Rig(this)
        rig.other("second-user")
        rig.manager.loginWithKey("spike-user", TestKeys.wif(KeyRole.POSTING))
        rig.http = { FakeAuthHttp.tokens(username = "second-user") }
        rig.manager.loginWithKey("second-user", TestKeys.wif(KeyRole.POSTING))
        assertEquals("spike-user", rig.manager.switchTo("spike-user").username)
        assertFailsWith<AuthException.UnknownStoredAccount> { rig.manager.switchTo("third-user") }
        assertEquals("spike-user", rig.manager.remove("second-user")?.username)
        assertEquals(listOf("spike-user"), rig.manager.accounts().map { it.username })
        rig.manager.logoutAll()
        assertFalse(rig.manager.hasAnyAccount())
        assertTrue(rig.secure.entries.keys.none { it.startsWith("account.") || it.startsWith("auth.session.") })
    }

    @Test
    fun theRemovalHookRunsFirstAndAFailingHookRemovesNothing() = runTest {
        val rig = Rig(this)
        rig.other("second-user")
        rig.manager.loginWithKey("spike-user", TestKeys.wif(KeyRole.POSTING))
        rig.http = { FakeAuthHttp.tokens(username = "second-user") }
        rig.manager.loginWithKey("second-user", TestKeys.wif(KeyRole.POSTING))
        val seen = mutableListOf<Pair<List<String>, List<String>>>()
        rig.beforeRemove = { names -> seen += names to rig.vault.usernames() }
        rig.manager.remove("second-user")
        assertEquals(listOf(listOf("second-user") to listOf("second-user", "spike-user")), seen, "the hook runs before the account goes")
        rig.beforeRemove = { throw IllegalStateException("nothing recorded") }
        assertFailsWith<IllegalStateException> { rig.manager.remove("spike-user") }
        assertFailsWith<IllegalStateException> { rig.manager.logoutAll() }
        assertEquals(listOf("spike-user"), rig.vault.usernames(), "a failed hook keeps the account")
        seen.clear()
        rig.beforeRemove = { names -> seen += names to rig.vault.usernames() }
        rig.manager.logoutAll()
        assertEquals(listOf(listOf("spike-user") to listOf("spike-user")), seen)
        assertFalse(rig.manager.hasAnyAccount())
    }

    @Test
    fun hiveSignerCodeLoginUsesTheExchangedUsername() = runTest {
        val rig = Rig(this)
        val s = rig.manager.loginWithHiveSignerCode("oauth-code")
        assertEquals(AuthType.HIVE_SIGNER, s.authType)
        assertEquals(LoginMethod.HIVESIGNER, s.method)
        assertEquals(emptySet(), s.storedKeys)
        assertEquals("oauth-code", rig.sentCode())
        rig.http = { FakeAuthHttp.tokens(username = "ghost-user") }
        assertFailsWith<AuthException.UnknownAccount> { rig.manager.loginWithHiveSignerCode("c2") }
    }

    private fun transferLink(username: String = "spike-user") =
        AuthLinks.parse("ecency://auth-transfer?username=$username&accessToken=planted&refreshToken=r0&expiresIn=60") as AuthLink.AuthTransfer

    @Test
    fun authTransferRedeemsTheRefreshTokenBeforeStoring() = runTest {
        val rig = Rig(this)
        rig.manager.loginWithAuthTransfer(transferLink())
        // The handed-over refresh token is redeemed; the fresh session is stored, never the link's access token.
        assertEquals("r0", rig.sentCode())
        assertEquals(TokenSession("spike-user", "access-1", "refresh-1", 1_000_000 + 604_800_000), rig.store.session("spike-user"))
        assertEquals(AuthType.HIVE_SIGNER, rig.vault.account("spike-user")!!.authType)
    }

    @Test
    fun authTransferForAnotherAccountIsRefused() = runTest {
        val rig = Rig(this)
        rig.http = { FakeAuthHttp.tokens(username = "attacker") }
        val e = assertFailsWith<AuthException.AccountMismatch> { rig.manager.loginWithAuthTransfer(transferLink()) }
        assertEquals("spike-user", e.expected)
        assertEquals("attacker", e.actual)
        assertTrue(rig.secure.entries.isEmpty())
        // Unredeemable tokens store nothing either.
        rig.http = { HttpResult(401, """{"error":"invalid_grant"}""") }
        assertFailsWith<AuthException.TokenExchangeFailed> { rig.manager.loginWithAuthTransfer(transferLink()) }
        assertFalse(rig.manager.hasAnyAccount())
    }

    @Test
    fun authTransferNeverWipesAStoredKeyAccount() = runTest {
        val rig = Rig(this)
        rig.manager.loginWithKey("spike-user", AuthGoldenVectors.PASSWORD)
        assertEquals(AuthType.MASTER_PASSWORD, rig.manager.storedAccount("spike-user")?.authType)
        rig.http = { FakeAuthHttp.tokens(access = "access-2", refresh = "refresh-2") }
        val merged = rig.manager.loginWithAuthTransfer(transferLink())
        assertEquals(AuthType.MASTER_PASSWORD, merged.authType)
        assertEquals(setOf(KeyRole.POSTING, KeyRole.ACTIVE, KeyRole.MEMO), merged.storedKeys)
        val stored = rig.vault.account("spike-user")!!
        assertEquals(TestKeys.wif(KeyRole.ACTIVE), stored.activeKey)
        assertEquals("access-2", stored.accessToken)
        assertEquals("refresh-2", rig.store.session("spike-user")!!.refreshToken)
        assertNull(rig.manager.storedAccount("other-user"))
    }

    @Test
    fun hiveSignerCodeLoginKeepsAStoredKeyAccountsKeys() = runTest {
        val rig = Rig(this)
        rig.manager.loginWithKey("spike-user", TestKeys.wif(KeyRole.POSTING))
        rig.http = { FakeAuthHttp.tokens(access = "access-2") }
        val s = rig.manager.loginWithHiveSignerCode("oauth-code")
        assertEquals(AuthType.POSTING_KEY, s.authType)
        assertEquals(TestKeys.wif(KeyRole.POSTING), rig.vault.account("spike-user")!!.postingKey)
        assertEquals("access-2", rig.vault.account("spike-user")!!.accessToken)
    }

    @Test
    fun webCodeLoginIsBoundToTheLinkAccount() = runTest {
        val rig = Rig(this)
        val v = AuthGoldenVectors.messages.first { it.type == "code" }
        rig.now = v.millis
        val ok = AuthLink.CodeLogin("spike-user", v.code)
        assertEquals("spike-user", rig.manager.loginWithWebCode(ok).username)
        assertEquals(v.code, rig.sentCode())

        // Signed for spike-user, linked as someone else: refused before any exchange.
        rig.fake.sent.clear()
        rig.other("other-user")
        assertFailsWith<AuthException.InvalidLink> { rig.manager.loginWithWebCode(AuthLink.CodeLogin("other-user", v.code)) }
        assertTrue(rig.fake.sent.isEmpty())
        // The exchange must also answer for the link account.
        rig.http = { FakeAuthHttp.tokens(username = "other-user") }
        assertFailsWith<AuthException.AccountMismatch> { rig.manager.loginWithWebCode(ok) }
        assertFailsWith<AuthException.AccountMismatch> { rig.manager.loginWithHiveSignerCode("c", "spike-user") }
        // Expired, future and malformed codes.
        rig.http = { FakeAuthHttp.tokens() }
        rig.now = v.millis + 7 * 86_400_000L + 1
        assertFailsWith<AuthException.InvalidLink> { rig.manager.loginWithWebCode(ok) }
        rig.now = v.millis - 60 * 60_000 - 1
        assertFailsWith<AuthException.InvalidLink> { rig.manager.loginWithWebCode(ok) }
        assertFailsWith<AuthException.InvalidLink> { rig.manager.loginWithWebCode(AuthLink.CodeLogin("spike-user", null)) }
        assertFailsWith<AuthException.InvalidUsername> { rig.manager.loginWithWebCode(AuthLink.CodeLogin(null, v.code)) }
    }

    @Test
    fun corruptedEntriesKeepTheLockOnAndAreRemovedByLogoutAll() = runTest {
        val rig = Rig(this)
        rig.secure.putString("account.broken-user", "not json")
        assertTrue(rig.manager.accounts().isEmpty())
        assertTrue(rig.manager.hasAnyAccount())
        rig.manager.logoutAll()
        assertFalse(rig.manager.hasAnyAccount())
        assertTrue(rig.secure.entries.keys.none { it.startsWith("account.") })
    }

    @Test
    fun hiveAuthLoginStoresTheSession() = runTest {
        val rig = Rig(this)
        rig.manager.loginWithHiveAuth(HiveAuthLogin("spike-user", "code", "auth-key", "has-token", 5_000_000))
        val a = rig.vault.account("spike-user")!!
        assertEquals(AuthType.HIVE_AUTH, a.authType)
        assertEquals("auth-key", a.hiveAuthKey)
        assertEquals("has-token", a.hiveAuthToken)
        assertEquals(5_000_000, a.hiveAuthExpiry)
        rig.manager.updateHiveAuthSession("spike-user", null, 9_000_000)
        assertEquals("has-token", rig.vault.account("spike-user")!!.hiveAuthToken)
        assertEquals(9_000_000, rig.vault.account("spike-user")!!.hiveAuthExpiry)

        rig.http = { FakeAuthHttp.tokens(username = "someone-else") }
        assertFailsWith<AuthException.UnknownAccount> { rig.manager.loginWithHiveAuth(HiveAuthLogin("spike-user", "c", "k", null, 1)) }
    }

    @Test
    fun refreshFollowsRnRules() = runTest {
        val rig = Rig(this)
        rig.manager.loginWithKey("spike-user", TestKeys.wif(KeyRole.POSTING))

        rig.http = { FakeAuthHttp.tokens(access = "access-2", refresh = "refresh-2", expiresIn = 10) }
        assertEquals("access-2", rig.manager.refreshSession("spike-user"))
        assertEquals("refresh-1", rig.sentCode())
        assertEquals(TokenSession("spike-user", "access-2", "refresh-2", rig.now + 10_000), rig.store.session("spike-user"))

        // A failed refresh keeps a token that is still valid.
        rig.http = { HttpResult(500, "") }
        assertEquals("access-2", rig.manager.refreshSession("spike-user"))
        rig.now += 11_000
        // live test on a loaded device: an expired token whose refresh and fresh signing got no answer, a server error
        // or a 429 is not known to be refused: no "session expired", the token stays and the next refused call renews
        for (status in listOf(0, 500, 503, 429)) {
            rig.http = { if (status == 0) throw IllegalStateException("no connection") else HttpResult(status, "") }
            assertEquals("access-2", rig.manager.refreshSession("spike-user"), "status $status")
        }
        // refused (a 4xx other than 429) on both: the session is gone, the user is asked to sign in again
        rig.http = { HttpResult(401, """{"error":"invalid_grant"}""") }
        assertFailsWith<AuthException.SessionExpired> { rig.manager.refreshSession("spike-user") }
        assertNull(rig.manager.refreshSession("nobody-here"))
    }

    /** #3611: a private call answered 401 renews the session once, whatever the stored expiry says. */
    @Test
    fun aRejectedTokenIsRenewedOnceAndAnAlreadyRenewedOneIsReused() = runTest {
        val rig = Rig(this)
        rig.manager.loginWithKey("spike-user", TestKeys.wif(KeyRole.POSTING))
        // the stored token has not expired, yet the server refused it: the refresh token is exchanged anyway
        rig.http = { FakeAuthHttp.tokens(access = "access-2", refresh = "refresh-2", expiresIn = 10) }
        assertEquals("access-2", rig.manager.renewAfterRejection("spike-user", "access-1"))
        assertEquals("refresh-1", rig.sentCode())
        assertEquals("access-2", rig.vault.account("spike-user")!!.accessToken)
        // a second call that was refused with the old token gets the new one, without another exchange
        rig.http = { error("no second exchange") }
        assertEquals("access-2", rig.manager.renewAfterRejection("spike-user", "access-1"))
        // the refresh token is refused too: a key account signs a fresh code
        rig.http = { req -> if ("refresh-2" in req.body.orEmpty()) HttpResult(401, "") else FakeAuthHttp.tokens(access = "access-3", refresh = "refresh-3") }
        assertEquals("access-3", rig.manager.renewAfterRejection("spike-user", "access-2"))
        assertEquals("code", HiveSignerMessages.decode(rig.sentCode()).type)
        // no path could be tried to the end (server errors): not known to be refused, the session is left as it was
        rig.http = { HttpResult(500, "") }
        assertFailsWith<SessionRenewalUnavailable> { rig.manager.renewAfterRejection("spike-user", "access-3") }
        assertEquals("access-3", rig.vault.account("spike-user")!!.accessToken)
        // every path refused: null, and the stored session is left as it was
        rig.http = { HttpResult(400, "") }
        assertNull(rig.manager.renewAfterRejection("spike-user", "access-3"))
        assertEquals("access-3", rig.vault.account("spike-user")!!.accessToken)
        assertNull(rig.manager.renewAfterRejection("nobody-here", "x"))
    }

    /** Review of the release blockers: the start's renewal and a refused call's renewal never spend the refresh token twice. */
    @Test
    fun theStartRenewalAndARefusedCallShareOneExchange() = runTest {
        val rig = Rig(this)
        rig.manager.loginWithKey("spike-user", TestKeys.wif(KeyRole.POSTING))
        val before = rig.fake.sent.size
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        rig.fake.beforeAnswer = { gate.await() }
        rig.http = { FakeAuthHttp.tokens(access = "access-2", refresh = "refresh-2", expiresIn = 10) }
        val start = async { rig.manager.refreshSession("spike-user") }
        val refused = async { rig.manager.renewAfterRejection("spike-user", "access-1") }
        testScheduler.advanceUntilIdle()
        assertEquals(1, rig.fake.sent.size - before, "the second one waits for the first")
        gate.complete(Unit)
        assertEquals("access-2", start.await())
        assertEquals("access-2", refused.await(), "the refused call takes the token the start stored")
        assertEquals(1, rig.fake.sent.size - before, "one exchange of refresh-1 in all")
    }

    /** #3648 review: a refused call waiting for the renewal is never sent again with a session from a later sign-in. */
    @Test
    fun aRefusedCallOfASessionThatLeftGetsNoTokenFromTheNextSignIn() = runTest {
        val rig = Rig(this)
        rig.manager.loginWithKey("spike-user", TestKeys.wif(KeyRole.POSTING))
        // the start's renewal holds the lock, its exchange held open
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        var held = true
        rig.fake.beforeAnswer = { if (held) { held = false; gate.await() } }
        rig.http = { FakeAuthHttp.tokens(access = "access-start", refresh = "refresh-start") }
        val start = async { rig.manager.refreshSession("spike-user") }
        testScheduler.advanceUntilIdle()
        // a call refused with access-1 waits for the lock
        val refused = async { rig.manager.renewAfterRejection("spike-user", "access-1") }
        testScheduler.advanceUntilIdle()
        // meanwhile the account signs out and in again
        rig.manager.remove("spike-user")
        rig.http = { FakeAuthHttp.tokens(access = "access-new", refresh = "refresh-new") }
        rig.manager.loginWithKey("spike-user", TestKeys.wif(KeyRole.POSTING))
        assertEquals("access-new", rig.vault.account("spike-user")!!.accessToken)
        gate.complete(Unit)
        assertNull(start.await(), "the start's renewal of the session that left writes nothing")
        assertNull(refused.await(), "the old call is not resent with the new session")
        assertEquals("access-new", rig.vault.account("spike-user")!!.accessToken, "the new session is left as it is")
    }

    /** #3648 review: a call sent before a sign-out and in, refused after it, is not sent again with the new session. */
    @Test
    fun aCallSentBeforeASignOutAndInIsNotRenewedWithTheNewSession() = runTest {
        val rig = Rig(this)
        rig.manager.loginWithKey("spike-user", TestKeys.wif(KeyRole.POSTING))
        // the call goes out with access-1 under this mark
        val mark = rig.manager.sessionMark("spike-user")
        // while it is on its way the account signs out and in again
        rig.manager.remove("spike-user")
        rig.http = { FakeAuthHttp.tokens(access = "access-new", refresh = "refresh-new") }
        rig.manager.loginWithKey("spike-user", TestKeys.wif(KeyRole.POSTING))
        val sentBefore = rig.fake.sent.size
        // its 401 arrives now
        assertNull(rig.manager.renewAfterRejection("spike-user", "access-1", mark))
        assertEquals(sentBefore, rig.fake.sent.size, "no exchange for it either")
        // a call of the new session is renewed as usual
        rig.http = { FakeAuthHttp.tokens(access = "access-3", refresh = "refresh-3") }
        assertEquals("access-3", rig.manager.renewAfterRejection("spike-user", "access-new", rig.manager.sessionMark("spike-user")))
    }

    /** #3648 review: a renewal whose account left while its exchange ran stores nothing. */
    @Test
    fun aRenewalWhoseAccountLeftStoresNothing() = runTest {
        val rig = Rig(this)
        rig.manager.loginWithKey("spike-user", TestKeys.wif(KeyRole.POSTING))
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        rig.fake.beforeAnswer = { gate.await() }
        rig.http = { FakeAuthHttp.tokens(access = "access-2", refresh = "refresh-2") }
        val refused = async { rig.manager.renewAfterRejection("spike-user", "access-1") }
        testScheduler.advanceUntilIdle()
        rig.manager.remove("spike-user")
        gate.complete(Unit)
        assertNull(refused.await())
        assertNull(rig.vault.account("spike-user"), "nothing is written for an account that left")
    }

    @Test
    fun refreshForAnotherAccountIsNeverStored() = runTest {
        val rig = Rig(this)
        rig.manager.loginWithKey("spike-user", TestKeys.wif(KeyRole.POSTING))
        rig.http = { FakeAuthHttp.tokens(username = "attacker", access = "evil") }
        assertEquals("access-1", rig.manager.refreshSession("spike-user"))
        assertEquals("access-1", rig.vault.account("spike-user")!!.accessToken)
        rig.now += 604_800_001
        assertFailsWith<AuthException.SessionExpired> { rig.manager.refreshSession("spike-user") }
        assertEquals("access-1", rig.vault.account("spike-user")!!.accessToken)
    }

    @Test
    fun aMigratedHiveSignerAccountRenewsWithItsRnRefreshToken() = runTest {
        val rig = Rig(this)
        val sc = """[{"username":"spike-signer","accessToken":"stale","refreshToken":"dummy-rn-refresh","expireDate":"Thu Oct 29 2026 12:00:00 GMT+0000"}]"""
        val rn = com.ecency.core.legacy.MapLegacyStorage(
            mapOf("persist:root" to com.ecency.core.legacy.LegacyFixtures.PERSIST_ROOT, "user" to com.ecency.core.legacy.LegacyFixtures.USERS, "sc_accounts" to sc),
        )
        com.ecency.core.legacy.LegacyMigration.run(rig.vault, rn, com.ecency.core.legacy.LegacyFixtures.PIN_KEY, com.ecency.core.legacy.LegacyFixtures.DEFAULT_PIN, 16)
        assertNull(rn.read("sc_accounts"), "the RN copy is gone once the vault holds it")
        rig.http = { FakeAuthHttp.tokens(username = "spike-signer", access = "access-2", refresh = "refresh-2") }
        assertEquals("access-2", rig.manager.refreshSession("spike-signer"))
        assertEquals("dummy-rn-refresh", rig.sentCode())
        assertEquals("access-2", rig.vault.account("spike-signer")!!.accessToken)
    }

    /** RN's refresh token can come along without an access token (LegacyMigration): the start's renewal buys one with it. */
    @Test
    fun aMigratedAccountWithOnlyARefreshTokenRenewsWithIt() = runTest {
        val rig = Rig(this)
        rig.vault.save(VaultAccount("spike-user", AuthType.MEMO_KEY, memoKey = TestKeys.wif(KeyRole.MEMO)))
        VaultAccountStore.putSession(rig.secure, "spike-user", "dummy-rn-refresh", rig.now + 100_000)
        assertNull(rig.manager.code("spike-user"))
        // no answer: nothing to hand out yet, and nothing changes
        rig.http = { HttpResult(500, "") }
        assertNull(rig.manager.refreshSession("spike-user"))
        assertEquals("dummy-rn-refresh", rig.store.session("spike-user")?.refreshToken)
        // refused: the account can sign no session itself, so the user is asked to sign in again
        rig.http = { HttpResult(401, "") }
        assertFailsWith<AuthException.SessionExpired> { rig.manager.refreshSession("spike-user") }
        rig.http = { FakeAuthHttp.tokens(access = "access-2", refresh = "refresh-2") }
        assertEquals("access-2", rig.manager.refreshSession("spike-user"))
        assertEquals("dummy-rn-refresh", rig.sentCode())
        assertEquals("access-2", rig.manager.code("spike-user"))
        assertEquals("refresh-2", rig.store.session("spike-user")?.refreshToken)
    }

    @Test
    fun aMigratedKeyAccountWhoseRefreshTokenIsRefusedSignsAFreshSession() = runTest {
        val rig = Rig(this)
        rig.vault.save(VaultAccount("spike-user", AuthType.POSTING_KEY, postingKey = TestKeys.wif(KeyRole.POSTING)))
        VaultAccountStore.putSession(rig.secure, "spike-user", "dummy-rn-refresh", rig.now + 100_000)
        rig.http = { if ("dummy-rn-refresh" in it.body.orEmpty()) HttpResult(401, "") else FakeAuthHttp.tokens() }
        assertEquals("access-1", rig.manager.refreshSession("spike-user"))
        assertEquals("code", HiveSignerMessages.decode(rig.sentCode()).type)
        assertEquals("access-1", rig.manager.code("spike-user"))
    }

    @Test
    fun aMigratedKeyAccountWithoutRefreshTokenSignsAFreshSession() = runTest {
        val rig = Rig(this)
        // RN data without sc_accounts: spike-posting comes over with its Ecency token and no refresh token
        val rn = com.ecency.core.legacy.MapLegacyStorage(
            mapOf("persist:root" to com.ecency.core.legacy.LegacyFixtures.PERSIST_ROOT, "user" to com.ecency.core.legacy.LegacyFixtures.USERS),
        )
        com.ecency.core.legacy.LegacyMigration.run(rig.vault, rn, com.ecency.core.legacy.LegacyFixtures.PIN_KEY, com.ecency.core.legacy.LegacyFixtures.DEFAULT_PIN, 16)
        assertNull(rig.store.session("spike-posting")!!.refreshToken)
        rig.http = { FakeAuthHttp.tokens(username = "spike-posting", access = "access-2", refresh = "refresh-2") }
        assertEquals("access-2", rig.manager.refreshSession("spike-posting"))
        // a code signed with the stored posting key, and the session it bought can renew from now on
        val decoded = HiveSignerMessages.decode(rig.sentCode())
        assertEquals("code", decoded.type)
        assertEquals(
            com.ecency.core.hive.PrivateKey.fromWif(com.ecency.core.legacy.LegacyFixtures.POSTING_ONLY).publicKey().toString(),
            HiveSignerMessages.recoverSigner(decoded.unsignedJson, decoded.signatures.single()).toString(),
        )
        assertEquals("refresh-2", rig.store.session("spike-posting")!!.refreshToken)
    }

    @Test
    fun anExpiredKeySessionWhoseRefreshFailsSignsAgain() = runTest {
        val rig = Rig(this)
        rig.manager.loginWithKey("spike-user", TestKeys.wif(KeyRole.POSTING))
        rig.now += 604_800_001
        // the refresh token is refused, a freshly signed code is not
        rig.http = { if (rig.fake.sent.size == 2) HttpResult(500, "") else FakeAuthHttp.tokens(access = "access-3") }
        assertEquals("access-3", rig.manager.refreshSession("spike-user"))
        assertEquals("code", HiveSignerMessages.decode(rig.sentCode()).type)
    }

    @Test
    fun migratedAccountWithoutRefreshTokenKeepsItsToken() = runTest {
        val rig = Rig(this)
        rig.vault.save(VaultAccount("spike-user", AuthType.HIVE_SIGNER, accessToken = "legacy"))
        assertEquals("legacy", rig.manager.refreshSession("spike-user"))
        assertTrue(rig.fake.sent.isEmpty())
    }

    @Test
    fun keyAccountWithoutTokenGetsOne() = runTest {
        val rig = Rig(this)
        rig.vault.save(VaultAccount("spike-user", AuthType.POSTING_KEY, postingKey = TestKeys.wif(KeyRole.POSTING)))
        assertEquals("access-1", rig.manager.ensureKeySession("spike-user"))
        assertEquals("access-1", rig.vault.account("spike-user")!!.accessToken)
        assertEquals("access-1", rig.manager.ensureKeySession("spike-user"))
        assertEquals(1, rig.fake.sent.size)
        rig.vault.save(VaultAccount("other-user", AuthType.HIVE_SIGNER))
        assertNull(rig.manager.ensureKeySession("other-user"))
    }

    @Test
    fun ensureKeySessionNeverSignsWithTheMemoKeyOrABrokenKey() = runTest {
        val rig = Rig(this)
        rig.vault.save(VaultAccount("spike-user", AuthType.MEMO_KEY, memoKey = TestKeys.wif(KeyRole.MEMO)))
        assertNull(rig.manager.ensureKeySession("spike-user"))
        rig.vault.save(VaultAccount("spike-user", AuthType.POSTING_KEY, activeKey = "garbage", postingKey = TestKeys.wif(KeyRole.POSTING)))
        assertEquals("access-1", rig.manager.ensureKeySession("spike-user"))
        val decoded = HiveSignerMessages.decode(rig.sentCode())
        assertEquals(TestKeys.pub(KeyRole.POSTING), HiveSignerMessages.recoverSigner(decoded.unsignedJson, decoded.signatures.single()).toString())
        assertEquals(1, rig.fake.sent.size)
    }

    @Test
    fun anOwnerKeySignInIsRefusedAndStoresNothing() = runTest {
        val rig = Rig(this)
        assertFailsWith<AuthException.OwnerKeyOnly> { rig.manager.loginWithKey("spike-user", TestKeys.wif(KeyRole.OWNER)) }
        assertTrue(rig.vault.usernames().isEmpty())
        assertTrue(rig.fake.sent.isEmpty(), "no session is asked for")
        assertTrue(rig.secure.entries.values.none { TestKeys.wif(KeyRole.OWNER) in it.decodeToString() })
    }

    @Test
    fun nothingTheAccountManagerWritesEverHoldsAnOwnerKeyOrAMasterPassword() = runTest {
        val rig = Rig(this)
        rig.manager.loginWithKey("spike-user", AuthGoldenVectors.PASSWORD)
        rig.manager.importKeys("spike-user", AuthGoldenVectors.PASSWORD)
        rig.manager.importKeys("spike-user", TestKeys.wif(KeyRole.ACTIVE))
        assertFailsWith<AuthException.OwnerKeyOnly> { rig.manager.importKeys("spike-user", TestKeys.wif(KeyRole.OWNER)) }
        rig.manager.refreshSession("spike-user")
        val everything = rig.secure.entries.values.joinToString("\n") { it.decodeToString() }
        assertFalse(AuthGoldenVectors.PASSWORD in everything)
        assertFalse(TestKeys.wif(KeyRole.OWNER) in everything)
        assertFalse("masterPassword" in everything || "ownerKey" in everything)
        assertTrue(TestKeys.wif(KeyRole.ACTIVE) in everything && TestKeys.wif(KeyRole.POSTING) in everything && TestKeys.wif(KeyRole.MEMO) in everything)
    }

    @Test
    fun ensureKeySessionSignsWithPostingFirstAndActiveOnlyWithoutIt() = runTest {
        val rig = Rig(this)
        rig.vault.save(VaultAccount("spike-user", AuthType.MASTER_PASSWORD, postingKey = TestKeys.wif(KeyRole.POSTING), activeKey = TestKeys.wif(KeyRole.ACTIVE)))
        rig.manager.ensureKeySession("spike-user")
        var decoded = HiveSignerMessages.decode(rig.sentCode())
        assertEquals(TestKeys.pub(KeyRole.POSTING), HiveSignerMessages.recoverSigner(decoded.unsignedJson, decoded.signatures.single()).toString())
        rig.vault.save(VaultAccount("spike-user", AuthType.ACTIVE_KEY, activeKey = TestKeys.wif(KeyRole.ACTIVE)))
        rig.manager.ensureKeySession("spike-user")
        decoded = HiveSignerMessages.decode(rig.sentCode(1))
        assertEquals(TestKeys.pub(KeyRole.ACTIVE), HiveSignerMessages.recoverSigner(decoded.unsignedJson, decoded.signatures.single()).toString())
    }

    // ---- a renewal racing a removal (RN storage/authWriteGuard, 4ebf0f3da4 b3102e1dd7 db5b539d43) ----

    /** Starts a renewal of spike-user's session and holds its token request open until [release] completes. */
    private suspend fun TestScope.renewalHeldOpen(rig: Rig, call: suspend () -> String?): Pair<kotlinx.coroutines.Deferred<String?>, kotlinx.coroutines.CompletableDeferred<Unit>> {
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        rig.fake.beforeAnswer = { started.complete(Unit); release.await() }
        val renewal = async { call() }
        started.await()
        rig.fake.beforeAnswer = null
        return renewal to release
    }

    @Test
    fun aRenewalAnsweredAfterASignOutWritesNothing() = runTest {
        val rig = Rig(this)
        rig.manager.loginWithKey("spike-user", TestKeys.wif(KeyRole.POSTING))
        rig.http = { FakeAuthHttp.tokens(access = "access-2", refresh = "refresh-2") }
        val (renewal, release) = renewalHeldOpen(rig) { rig.manager.refreshSession("spike-user") }
        rig.manager.logout()
        release.complete(Unit)
        assertNull(renewal.await(), "a token that was not stored is not handed out")
        assertNull(rig.vault.account("spike-user"))
        assertTrue(rig.secure.entries.keys.none { "spike-user" in it }, "no entry is written back: ${rig.secure.entries.keys}")
    }

    @Test
    fun aRenewalNeverWritesOverTheSameAccountSignedInAgain() = runTest {
        val rig = Rig(this)
        rig.manager.loginWithKey("spike-user", TestKeys.wif(KeyRole.POSTING))
        rig.http = { FakeAuthHttp.tokens(access = "stale-access", refresh = "stale-refresh") }
        val (renewal, release) = renewalHeldOpen(rig) { rig.manager.refreshSession("spike-user") }
        rig.manager.logout()
        rig.http = { FakeAuthHttp.tokens(access = "fresh-access", refresh = "fresh-refresh") }
        rig.manager.loginWithKey("spike-user", TestKeys.wif(KeyRole.POSTING))
        rig.http = { FakeAuthHttp.tokens(access = "stale-access", refresh = "stale-refresh") }
        release.complete(Unit)
        assertNull(renewal.await())
        assertEquals(TokenSession("spike-user", "fresh-access", "fresh-refresh", rig.now + 604_800_000), rig.store.session("spike-user"))
    }

    @Test
    fun logoutAllAndTheWipeVoidEveryRenewalInFlight() = runTest {
        for (wipe in listOf(false, true)) {
            val rig = Rig(this)
            rig.manager.loginWithKey("spike-user", TestKeys.wif(KeyRole.POSTING))
            rig.http = { FakeAuthHttp.tokens(access = "stale-access", refresh = "stale-refresh") }
            val (renewal, release) = renewalHeldOpen(rig) { rig.manager.refreshSession("spike-user") }
            if (wipe) {
                rig.vault.wipe()
                rig.manager.accountsWiped()
            } else {
                rig.manager.logoutAll()
            }
            rig.http = { FakeAuthHttp.tokens(access = "fresh-access", refresh = "fresh-refresh") }
            rig.manager.loginWithKey("spike-user", TestKeys.wif(KeyRole.POSTING))
            release.complete(Unit)
            assertNull(renewal.await(), "wipe=$wipe")
            assertEquals("fresh-refresh", rig.store.session("spike-user")?.refreshToken, "wipe=$wipe")
        }
    }

    @Test
    fun anotherAccountLeavingKeepsThisRenewal() = runTest {
        val rig = Rig(this)
        rig.other("other-user")
        rig.manager.loginWithKey("other-user", TestKeys.wif(KeyRole.POSTING))
        rig.manager.loginWithKey("spike-user", TestKeys.wif(KeyRole.POSTING))
        rig.http = { FakeAuthHttp.tokens(access = "access-2", refresh = "refresh-2") }
        val (renewal, release) = renewalHeldOpen(rig) { rig.manager.refreshSession("spike-user") }
        rig.manager.remove("other-user")
        release.complete(Unit)
        assertEquals("access-2", renewal.await())
        assertEquals("refresh-2", rig.store.session("spike-user")?.refreshToken)
    }

    @Test
    fun aKeySessionSignedForAnAccountThatLeftIsNotStored() = runTest {
        val rig = Rig(this)
        rig.vault.save(VaultAccount("spike-user", AuthType.POSTING_KEY, postingKey = TestKeys.wif(KeyRole.POSTING)))
        rig.vault.setCurrentUsername("spike-user")
        rig.http = { FakeAuthHttp.tokens(access = "stale-access", refresh = "stale-refresh") }
        val (renewal, release) = renewalHeldOpen(rig) { rig.manager.ensureKeySession("spike-user") }
        rig.manager.logout()
        rig.http = { FakeAuthHttp.tokens(access = "fresh-access", refresh = "fresh-refresh") }
        rig.manager.loginWithKey("spike-user", TestKeys.wif(KeyRole.POSTING))
        release.complete(Unit)
        assertNull(renewal.await())
        assertEquals("fresh-access", rig.vault.account("spike-user")?.accessToken)
        assertEquals("fresh-refresh", rig.store.session("spike-user")?.refreshToken)
    }

    @Test
    fun aFailedRenewalOfAnAccountThatLeftReportsNoExpiredSession() = runTest {
        val rig = Rig(this)
        rig.manager.loginWithKey("spike-user", TestKeys.wif(KeyRole.POSTING))
        rig.now += 604_800_001 // expired: a failed renewal would say "session expired"
        rig.http = { HttpResult(500, "") }
        val (renewal, release) = renewalHeldOpen(rig) { rig.manager.refreshSession("spike-user") }
        rig.manager.logout()
        release.complete(Unit)
        assertNull(renewal.await())
    }

    @Test
    fun theWipeVoidsARenewalBeforeItRemovesAnything() = runTest {
        val rig = Rig(this)
        rig.manager.loginWithKey("spike-user", TestKeys.wif(KeyRole.POSTING))
        rig.http = { FakeAuthHttp.tokens(access = "stale-access", refresh = "stale-refresh") }
        val (renewal, release) = renewalHeldOpen(rig) { rig.manager.refreshSession("spike-user") }
        val lock = com.ecency.core.secure.PinLock(rig.vault, 16)
        var accountsAtHook = -1
        lock.beforeWipe = { accountsAtHook = rig.vault.usernames().size; rig.manager.accountsWiped() }
        lock.wipeAll() // no mark after it: the one before must be enough
        assertEquals(1, accountsAtHook, "the hook runs before anything is removed")
        rig.http = { FakeAuthHttp.tokens(access = "fresh-access", refresh = "fresh-refresh") }
        rig.manager.loginWithKey("spike-user", TestKeys.wif(KeyRole.POSTING))
        release.complete(Unit)
        assertNull(renewal.await())
        assertEquals("fresh-refresh", rig.store.session("spike-user")?.refreshToken)
    }

    // ---- RN #3600: key input and what an import keeps ----

    @Test
    fun aPublicKeyAtSignInIsNamedAndNotInvalidCredentials() = runTest {
        val rig = Rig(this)
        listOf(TestKeys.pub(KeyRole.ACTIVE), "${TestKeys.pub(KeyRole.POSTING)}\u200B", "\u00A0${TestKeys.pub(KeyRole.OWNER)}\n").forEach { input ->
            assertFailsWith<AuthException.PublicKeyGiven> { rig.manager.loginWithKey("spike-user", input) }
        }
        assertTrue(rig.vault.usernames().isEmpty())
        assertTrue(rig.fake.sent.isEmpty(), "no session is asked for")
    }

    @Test
    fun aPastedKeyWithChatAppCharactersSignsInAsThatKey() = runTest {
        val rig = Rig(this)
        val summary = rig.manager.loginWithKey("\u200B@Spike-User ", "\uFEFF${TestKeys.wif(KeyRole.POSTING)}\u200B\n")
        assertEquals(AuthType.POSTING_KEY, summary.authType)
        assertEquals(TestKeys.wif(KeyRole.POSTING), rig.vault.account("spike-user")!!.postingKey)
    }

    @Test
    fun importingAKeyKeepsTheTokenTheSessionAndHowAKeyAccountSignedIn() = runTest {
        val rig = Rig(this)
        rig.manager.loginWithKey("spike-user", TestKeys.wif(KeyRole.POSTING))
        val before = rig.store.session("spike-user")!!
        val imported = rig.manager.importKeys("spike-user", "${TestKeys.wif(KeyRole.ACTIVE)}\u200B")
        assertEquals(TestKeys.wif(KeyRole.ACTIVE), imported.activeKey)
        val stored = rig.vault.account("spike-user")!!
        assertEquals(AuthType.POSTING_KEY, stored.authType)
        assertEquals(TestKeys.wif(KeyRole.POSTING), stored.postingKey)
        assertEquals("access-1", stored.accessToken, "RN #3600 item 2: the import wrote an empty token over it")
        assertEquals(before, rig.store.session("spike-user"), "refresh token and expiry stay")
    }

    @Test
    fun importingAKeyKeepsAHiveAuthAccountsMethodKeyTokenAndExpiry() = runTest {
        val rig = Rig(this)
        val hiveAuth = VaultAccount("spike-user", AuthType.HIVE_AUTH, accessToken = "ecency-token", hiveAuthKey = "has-key", hiveAuthToken = "has-token", hiveAuthExpiry = 9_000_000_000L)
        rig.vault.save(hiveAuth)
        rig.vault.setCurrentUsername("spike-user")
        rig.manager.importKeys("spike-user", TestKeys.wif(KeyRole.ACTIVE))
        rig.manager.importKeys("spike-user", AuthGoldenVectors.PASSWORD)
        assertEquals(
            hiveAuth.copy(postingKey = TestKeys.wif(KeyRole.POSTING), activeKey = TestKeys.wif(KeyRole.ACTIVE), memoKey = TestKeys.wif(KeyRole.MEMO)),
            rig.vault.account("spike-user"),
            "RN #3600 item 3: still a HiveAuth account, with its key, token and expiry",
        )
    }

    @Test
    fun importingAKeyKeepsAHiveSignerAccountsMethodAndToken() = runTest {
        val rig = Rig(this)
        rig.vault.save(VaultAccount("spike-user", AuthType.HIVE_SIGNER, accessToken = "hs-token"))
        rig.vault.setCurrentUsername("spike-user")
        rig.manager.importKeys("spike-user", AuthGoldenVectors.PASSWORD)
        val stored = rig.vault.account("spike-user")!!
        assertEquals(AuthType.HIVE_SIGNER, stored.authType, "a full master import does not turn it into a key account")
        assertEquals("hs-token", stored.accessToken)
    }

    /** A key that is replaced may be the account's owner key: it stays in the entry, out of use, until somebody looked. */
    @Test
    fun keysASignInOrAnImportReplacesStayInTheEntryOutOfUse() = runTest {
        val old = VaultAccount("spike-user", AuthType.MASTER_PASSWORD, postingKey = "old-posting", activeKey = TestKeys.wif(KeyRole.ACTIVE), memoKey = "old-memo", accessToken = "t")
        val fromRn = old.copy(keysToCheck = listOf("old-owner"), keptByRn = true)
        suspend fun after(stored: VaultAccount = old, act: suspend AccountManager.() -> Unit): VaultAccount {
            val rig = Rig(this@runTest)
            rig.vault.save(stored)
            rig.vault.setCurrentUsername("spike-user")
            val told = mutableListOf<String>()
            rig.manager.onKeysToCheck = { told += it }
            rig.secure.afterPut = { name ->
                if (name == "account.spike-user") assertTrue("old-posting" in rig.raw("spike-user"), "no write leaves the entry without a key it had")
            }
            rig.manager.act()
            return rig.vault.account("spike-user")!!.also {
                assertEquals(if (it.keysToCheck.isEmpty()) emptyList() else listOf("spike-user"), told.distinct(), "told when there is something to check")
            }
        }
        val signedIn = after { loginWithKey("spike-user", TestKeys.wif(KeyRole.ACTIVE)) }
        assertEquals(listOf(null, TestKeys.wif(KeyRole.ACTIVE), null), signedIn.run { listOf(postingKey, activeKey, memoKey) })
        assertEquals(setOf("old-posting", "old-memo"), signedIn.keysToCheck.toSet(), "the key it signs in with is no replaced one")

        val login = HiveAuthLogin("spike-user", "code", "auth-key", "has-token", 5_000_000)
        val imported = after { importKeys("spike-user", AuthGoldenVectors.PASSWORD) }
        assertEquals(TestKeys.wif(KeyRole.POSTING), imported.postingKey)
        assertEquals(setOf("old-posting", "old-memo"), imported.keysToCheck.toSet())

        val again = after { loginWithHiveAuth(login); loginWithHiveAuth(login); loginWithKey("spike-user", TestKeys.wif(KeyRole.ACTIVE)) }
        assertEquals(listOf("old-memo", "old-posting"), again.keysToCheck.sorted(), "each once, and one that is in use again is out of the list")
        assertFalse(again.keptByRn)

        // an owner key the RN app kept stays, and stays known as that
        val ways = listOf<suspend AccountManager.() -> Unit>(
            { loginWithKey("spike-user", TestKeys.wif(KeyRole.ACTIVE)) }, { loginWithHiveAuth(login) }, { loginWithHiveSignerCode("oauth-code") }, { importKeys("spike-user", AuthGoldenVectors.PASSWORD) },
        )
        for ((n, way) in ways.withIndex()) {
            val kept = after(fromRn, way)
            assertTrue("old-owner" in kept.keysToCheck && kept.keptByRn, "sign-in $n")
        }
    }

    /** However an account is signed in to with HiveSigner or HiveAuth: the keys its user added stay where they are. */
    @Test
    fun aHiveSignerOrHiveAuthSignInKeepsTheKeysOfTheAccount() = runTest {
        val v = AuthGoldenVectors.messages.first { it.type == "code" }
        val signIns = listOf<Triple<String, AuthType, suspend AccountManager.() -> Unit>>(
            Triple("HiveSigner", AuthType.HIVE_SIGNER) { loginWithHiveSignerCode("oauth-code") },
            Triple("the e-mail's link", AuthType.HIVE_SIGNER) { loginWithWebCode(AuthLink.CodeLogin("spike-user", v.code)) },
            Triple("a QR code", AuthType.HIVE_SIGNER) { loginWithAuthTransfer(transferLink()) },
            Triple("HiveAuth", AuthType.HIVE_AUTH) { loginWithHiveAuth(HiveAuthLogin("spike-user", "code", "auth-key", "has-token", 5_000_000)) },
        )
        val keys = listOf(listOf("posting", "active", "memo"), listOf("posting", null, null), listOf(null, "active", null), listOf(null, null, "memo"))
        for ((name, type, signIn) in signIns) for (before in AuthType.entries) for ((posting, active, memo) in keys) {
            val what = "$name over $before with $posting, $active, $memo"
            val rig = Rig(this)
            rig.now = v.millis
            val stored = VaultAccount("spike-user", before, postingKey = posting, activeKey = active, memoKey = memo, accessToken = "old", keysToCheck = listOf("waits"), keptByRn = true)
            rig.vault.save(stored)
            rig.secure.afterPut = { if (it == "account.spike-user") assertEquals(stored.privateKeys, rig.vault.account("spike-user")!!.privateKeys, what) }
            rig.manager.signIn()
            val after = rig.vault.account("spike-user")!!
            assertEquals(listOf(posting, active, memo), after.run { listOf(postingKey, activeKey, memoKey) }, what)
            assertEquals(listOf("waits") to true, after.keysToCheck to after.keptByRn, what)
            assertNotEquals("old", after.accessToken, what)
            // a key account that can sign goes on doing so, with the new session of a HiveSigner sign-in
            val staysOne = type == AuthType.HIVE_SIGNER && before.loginMethod() == LoginMethod.KEY && (posting ?: active) != null
            assertEquals(if (staysOne) before else type, after.authType, what)
        }
    }

    @Test
    fun theLastKeyThatWaitedIsToldWhenItComesIntoUseAgain() = runTest {
        val active = TestKeys.wif(KeyRole.ACTIVE)
        val ways = listOf<suspend AccountManager.() -> Unit>({ loginWithKey("spike-user", active) }, { importKeys("spike-user", active) })
        for (way in ways) {
            val rig = Rig(this)
            rig.vault.save(VaultAccount("spike-user", AuthType.POSTING_KEY, keysToCheck = listOf(active)))
            rig.vault.setCurrentUsername("spike-user")
            val told = mutableListOf<String>()
            rig.manager.onKeysToCheck = { told += it }
            rig.manager.way()
            assertEquals(active to emptyList(), rig.vault.account("spike-user")!!.run { activeKey to keysToCheck })
            assertEquals(listOf("spike-user"), told, "what was said of it is over")
            rig.manager.way()
            assertEquals(1, told.size, "nothing waits and nothing did")
        }
    }

    @Test
    fun aSignInReplacesAnEntryThatIsDamagedButNoneThatCannotBeReadRightNow() = runTest {
        val signIns = listOf<suspend AccountManager.() -> Unit>(
            { loginWithKey("spike-user", TestKeys.wif(KeyRole.POSTING)) },
            { loginWithHiveAuth(HiveAuthLogin("spike-user", "code", "auth-key", "has-token", 5_000_000)) },
            { loginWithHiveSignerCode("oauth-code") },
        )
        for (signIn in signIns) {
            val rig = Rig(this)
            rig.secure.putString("account.spike-user", "damaged")
            rig.secure.failingReads["account.spike-user"] = SecureStoreException.Unavailable(-1)
            assertFailsWith<SecureStoreException.Unavailable> { rig.manager.signIn() }
            assertEquals("damaged", rig.raw("spike-user"))
            rig.secure.failingReads.clear()
            rig.manager.signIn()
            assertNotNull(rig.vault.account("spike-user")!!.accessToken)
        }
    }

    @Test
    fun aSavedKeyGoesFromWhereverItIsStoredAndNothingElseGoes() = runTest {
        val rig = Rig(this)
        val key = TestKeys.wif(KeyRole.OWNER)
        val account = VaultAccount(
            "spike-user", AuthType.MASTER_PASSWORD, postingKey = key, activeKey = TestKeys.wif(KeyRole.ACTIVE), memoKey = key, accessToken = "t",
            keysToCheck = listOf(TestKeys.stranger.toWif(), key),
        )
        rig.vault.save(account)
        assertEquals(emptySet(), rig.manager.removeKey("spike-user", TestKeys.pub(KeyRole.POSTING)))
        assertEquals(account, rig.vault.account("spike-user"))
        assertEquals(setOf(KeyRole.POSTING, KeyRole.MEMO), rig.manager.removeKey("spike-user", TestKeys.pub(KeyRole.OWNER)))
        val left = account.copy(postingKey = null, memoKey = null, keysToCheck = listOf(TestKeys.stranger.toWif()), savedOwnerKeys = listOf(TestKeys.pub(KeyRole.OWNER)))
        assertEquals(left, rig.vault.account("spike-user"))
        assertEquals(emptySet(), rig.manager.removeKey("nobody-here", TestKeys.pub(KeyRole.OWNER)))
    }

    @Test
    fun aPublicKeyAtImportIsNamedAndNothingChanges() = runTest {
        val rig = Rig(this)
        rig.manager.loginWithKey("spike-user", TestKeys.wif(KeyRole.POSTING))
        val before = rig.vault.account("spike-user")
        assertFailsWith<AuthException.PublicKeyGiven> { rig.manager.importKeys("spike-user", "${TestKeys.pub(KeyRole.ACTIVE)}\u200B") }
        assertEquals(before, rig.vault.account("spike-user"))
    }
}
