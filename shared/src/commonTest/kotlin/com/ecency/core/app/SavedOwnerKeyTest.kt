package com.ecency.core.app

import com.ecency.core.api.FakeTransport
import com.ecency.core.api.rpc.HttpResult
import com.ecency.core.auth.CryptoJsCipher
import com.ecency.core.hive.KeyRole
import com.ecency.core.legacy.LegacyImportError
import com.ecency.core.legacy.LegacyImporter
import com.ecency.core.legacy.LegacyStorage
import com.ecency.core.legacy.MapLegacyStorage
import com.ecency.core.secure.InMemorySecureStore
import com.ecency.core.secure.KeyVault
import com.ecency.core.secure.SecureStoreException
import com.ecency.core.secure.VaultAccount
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * An owner key its user saved and removed is gone from the RN app's storage too, also where the account's entry has to stay
 * for something else in it.
 */
class SavedOwnerKeyTest {
    private val alice = "spike-alice"
    private val bob = "spike-bob"
    private val pinKey = "saved-key-test-pin-key"
    private val pin = "2468"

    private fun sealed(value: String, with: String = pin): String {
        val stamped = JsonObject(mapOf("data" to JsonPrimitive(value), "stamp" to JsonPrimitive("995a06d5-ee54-407f-bb8e-e4af2ab2fe01")))
        return Base64.encode(CryptoJsCipher.encrypt(stamped.toString(), with).encodeToByteArray())
    }

    private fun wif(user: String, role: KeyRole) = AppTestKeys.wif(user, role)

    /** An entry as RN stores it, its secrets encrypted; those in [lost] with a PIN nobody has. */
    private fun entry(user: String, type: String, secrets: Map<String, String>, lost: Set<String> = emptySet()) = JsonObject(
        mapOf<String, JsonElement>("username" to JsonPrimitive(user), "authType" to JsonPrimitive(type)) +
            secrets.mapValues { (field, value) -> JsonPrimitive(if (field in lost) sealed(value, "9999") else sealed(value)) },
    )

    /** What RN's sign-in with the password stores. */
    private fun passwordEntry(user: String, lost: Set<String> = emptySet(), more: Map<String, String> = emptyMap()) = entry(
        user, "masterKey",
        mapOf(
            "masterKey" to AppTestKeys.PASSWORD, "postingKey" to wif(user, KeyRole.POSTING), "activeKey" to wif(user, KeyRole.ACTIVE),
            "memoKey" to wif(user, KeyRole.MEMO), "ownerKey" to wif(user, KeyRole.OWNER), "accessToken" to "token-$user",
        ) + more,
        lost,
    )

    /** The old storage with its switches: which writes it refuses, and what happens around each one. */
    private class OldStorage(val inner: MapLegacyStorage) : LegacyStorage by inner {
        var refuses: (String) -> Boolean = { false }
        var afterChange: () -> Unit = {}
        override fun write(key: String, value: String) = change(key) { inner.write(key, value) }
        override fun remove(key: String) = change(key) { inner.remove(key) }

        /** An older copy of the whole storage lies beside it. */
        var stale = false
        override fun hasStaleCopies() = stale
        override fun removeStaleCopies() = change(STALE) { stale = false }

        private fun change(key: String, act: () -> Unit) {
            if (refuses(key)) throw LegacyImportError.StorageUnreadable()
            act()
            afterChange()
        }

        companion object { const val STALE = "an older copy" }
    }

    /** RN's storage of [entries]: each in "user", again beside its account in the list, and the password as its sign-in leaves it there. */
    private fun oldStorage(vararg entries: JsonObject): OldStorage {
        fun listed(e: JsonObject) = JsonObject(
            mapOf("name" to e.getValue("username"), "local" to e) +
                if ("masterKey" in e) mapOf("password" to JsonPrimitive(AppTestKeys.PASSWORD)) else emptyMap(),
        )
        val account = JsonObject(mapOf("currentAccount" to listed(entries.first()), "otherAccounts" to JsonArray(entries.map(::listed))))
        val application = JsonObject(mapOf("pin" to JsonPrimitive(sealed(pin, pinKey)), "isPinCodeOpen" to JsonPrimitive(false)))
        val root = JsonObject(mapOf("application" to JsonPrimitive(application.toString()), "account" to JsonPrimitive(account.toString())))
        return OldStorage(MapLegacyStorage(mapOf("persist:root" to root.toString(), "user" to JsonArray(entries.toList()).toString())))
    }

    private fun OldStorage.entries(): List<JsonObject> = inner.values["user"]?.let { Json.parseToJsonElement(it).jsonArray }.orEmpty().map { it.jsonObject }

    private fun OldStorage.listed(): List<JsonObject> {
        val root = Json.parseToJsonElement(inner.values.getValue("persist:root")).jsonObject
        val account = Json.parseToJsonElement(root.getValue("account").jsonPrimitive.content).jsonObject
        return listOf(account.getValue("currentAccount").jsonObject) + account.getValue("otherAccounts").jsonArray.map { it.jsonObject }
    }

    /** Every secret of [user] that opens anywhere in the old storage. */
    private fun OldStorage.opens(user: String): Set<String> {
        fun text(o: JsonObject, field: String) = (o[field] as? JsonPrimitive)?.contentOrNull
        val mine = listed().filter { text(it, "name") == user }
        val sealed = entries().filter { text(it, "username") == user } + mine.mapNotNull { it["local"] as? JsonObject }
        return (sealed.flatMap { o -> o.keys.mapNotNull { LegacyImporter.decryptStamped(text(o, it).orEmpty(), pin) } } + mine.mapNotNull { text(it, "password") }).toSet()
    }

    private fun TestScope.start(rn: LegacyStorage, store: InMemorySecureStore = InMemorySecureStore(), prefs: Map<String, String> = emptyMap()): TestApp {
        val app = TestApp(this, legacy = LegacyMigrationSource(rn, pinKey, pin), store = store) { req ->
            val user = listOf(alice, bob).firstOrNull { "\"$it\"" in req.body }
            if (req.method == "condenser_api.get_accounts" && user != null) FakeTransport.result(req, "[${AppTestKeys.accountJson(user)}]") else HttpResult(500, "")
        }
        prefs.forEach { (name, value) -> app.env.prefs.putString(name, value) }
        app.env.rootPrompts
        app.env.session.start()
        app.env.appLock.start()
        testScheduler.advanceUntilIdle()
        return app
    }

    private fun TestApp.settings(): Map<String, String> = env.prefs.keys().associateWith { env.prefs.getString(it).orEmpty() }

    /** The app ended and is opened again. */
    private fun TestScope.nextStart(rn: LegacyStorage, before: TestApp): TestApp =
        start(rn, InMemorySecureStore().also { it.entries.putAll(before.store.entries) }, before.settings())

    private val TestApp.question: OwnerKeyQuestion? get() = env.ownerKeys.current.question
    private fun TestApp.stored(user: String = alice): VaultAccount = KeyVault(store).account(user)!!

    /** The user looks at the key they are asked about, says that it is saved, and yes. */
    private fun TestScope.saveAndRemove(app: TestApp, user: String = alice) {
        val question = assertNotNull(app.question, "the user is asked")
        assertEquals(user, question.account)
        app.env.ownerKeys.show()
        testScheduler.advanceUntilIdle()
        assertEquals(wif(user, KeyRole.OWNER), app.env.ownerKeys.current.shown?.text)
        app.env.ownerKeys.askRemove()
        app.env.ownerKeys.confirmRemove(question.id)
        testScheduler.advanceUntilIdle()
    }

    private fun assertGone(rn: OldStorage, user: String = alice, why: String = "") {
        val left = rn.opens(user)
        assertTrue(wif(user, KeyRole.OWNER) !in left, "the owner key still opens in the old storage $why")
        assertTrue(AppTestKeys.PASSWORD !in left, "the password it comes from still opens in the old storage $why")
    }

    @Test
    fun aSavedOwnerKeyLeavesAnEntryThatHasToStay() = runTest {
        val before = passwordEntry(alice, lost = setOf("memoKey"))
        val rn = oldStorage(before)
        val app = start(rn)
        assertEquals(listOf(before), rn.entries(), "one field does not open, so the entry stays")
        saveAndRemove(app)
        assertNull(app.question)
        assertGone(rn)
        val rest = JsonObject(before - setOf("masterKey", "ownerKey"))
        assertEquals(listOf(rest), rn.entries(), "everything else stays as it was")
        assertTrue(rn.listed().all { it["local"] == rest }, "in the copies too")

        // a later start opens the field: the entry can go, and nothing is asked again
        rn.inner.values["user"] = JsonArray(listOf(JsonObject(rest + ("memoKey" to JsonPrimitive(sealed(wif(alice, KeyRole.MEMO))))))).toString()
        val next = nextStart(rn, app)
        assertNull(next.question)
        assertEquals(emptyList(), rn.entries())
        assertEquals(listOf(KeyRole.POSTING, KeyRole.ACTIVE, KeyRole.MEMO).map { wif(alice, it) }, next.stored().privateKeys)
    }

    /** The key itself opened, the password it comes from did not: it is nothing new when that opens later. */
    @Test
    fun aPasswordThatOpensLaterBringsNoSavedOwnerKeyBack() = runTest {
        val secrets = mapOf("masterKey" to AppTestKeys.PASSWORD, "postingKey" to wif(alice, KeyRole.POSTING), "activeKey" to wif(alice, KeyRole.OWNER), "ownerKey" to wif(alice, KeyRole.OWNER), "accessToken" to "t")
        val rn = oldStorage(entry(alice, "ownerKey", secrets, lost = setOf("masterKey")))
        val app = start(rn)
        assertTrue(AppTestKeys.PASSWORD in rn.opens(alice), "beside the entry it is not encrypted")
        saveAndRemove(app)
        assertGone(rn)
        assertTrue("masterKey" in rn.entries().single(), "what does not open stays")
        // the user signs in again, which writes the account anew
        app.env.accounts.loginWithKey(alice, wif(alice, KeyRole.ACTIVE))
        testScheduler.advanceUntilIdle()

        rn.inner.values["user"] = JsonArray(rn.entries().map { JsonObject(it + ("masterKey" to JsonPrimitive(sealed(AppTestKeys.PASSWORD)))) }).toString()
        val next = nextStart(rn, app)
        assertNull(next.question, "its user answered that already")
        assertTrue(wif(alice, KeyRole.OWNER) !in next.stored().privateKeys)
        assertGone(rn)
    }

    /** An owner key the old app also filed for another role comes along, so it is no reason for its entry to stay. */
    @Test
    fun anOwnerKeyThatComesAlongHoldsNoEntryBack() = runTest {
        val secrets = mapOf("postingKey" to wif(alice, KeyRole.POSTING), "activeKey" to wif(alice, KeyRole.OWNER), "ownerKey" to wif(alice, KeyRole.OWNER), "accessToken" to "t")
        val rn = oldStorage(entry(alice, "ownerKey", secrets))
        val app = start(rn)
        assertEquals(listOf(wif(alice, KeyRole.OWNER)), app.stored().keysToCheck)
        assertEquals(emptyList(), rn.entries(), "the vault holds all of it")
        saveAndRemove(app)
        assertGone(rn)
        assertNull(nextStart(rn, app).question)
    }

    /** Who signed in to the old app with the owner key itself is asked about it too, and a sign-out says that it goes. */
    @Test
    fun anOwnerKeyWithoutAPasswordIsAskedAbout() = runTest {
        val rn = oldStorage(entry(alice, "ownerKey", mapOf("ownerKey" to wif(alice, KeyRole.OWNER), "accessToken" to "t")))
        val app = start(rn)
        assertEquals(OwnerKeyKind.FROM_RN, assertNotNull(app.question, "the user is asked").kind)
        assertTrue("owner key of @spike-alice" in app.env.ownerKeys.logoutMessage(null, listOf(alice)).orEmpty())
        assertEquals(alice, nextStart(rn, app).question?.account, "until they answer")
        saveAndRemove(app)
        assertGone(rn)
        assertNull(nextStart(rn, app).question)
    }

    /** The owner key was changed since the sign-in to the old app. The key from then is the account's active key all the same. */
    @Test
    fun aKeyTheOldAppFiledAsTheOwnerKeyStaysWhenItIsTheActiveKey() = runTest {
        val active = wif(alice, KeyRole.ACTIVE)
        val rn = oldStorage(entry(alice, "ownerKey", mapOf("ownerKey" to active, "accessToken" to "t")))
        val app = start(rn)
        assertEquals(active, app.stored().activeKey)
        assertEquals(listOf(active), app.stored().privateKeys)
        assertNull(app.question)
        assertNull(app.env.accountNotices.current.notice, "the account can sign")
        assertEquals(setOf(KeyRole.ACTIVE), app.env.session.current.accounts.single().storedKeys)
        assertEquals(emptyList(), rn.entries(), "the vault holds all of it")
        assertEquals(listOf(active), nextStart(rn, app).stored().privateKeys)
    }

    /** The password does not open in the entry, only beside it, and nothing else gives the account's other keys. It goes with the saved owner key, they stay. */
    @Test
    fun theOtherKeysOfAPasswordThatGoesStay() = runTest {
        val rn = oldStorage(entryWithoutItsPassword())
        val app = start(rn)
        assertEquals(listOf(KeyRole.POSTING, KeyRole.OWNER).map { wif(alice, it) }, app.stored().privateKeys)
        saveAndRemove(app)
        assertGone(rn)
        assertNull(app.question)
        assertEquals(listOf(KeyRole.POSTING, KeyRole.ACTIVE, KeyRole.MEMO).map { wif(alice, it) }, app.stored().keysInUse)
        assertEquals(emptyList(), app.stored().keysToCheck)
    }

    /** But for one that its user saved and removed earlier. */
    @Test
    fun aPasswordThatGoesBringsNoSavedKeyBack() = runTest {
        val rn = oldStorage(entryWithoutItsPassword())
        val app = start(rn)
        KeyVault(app.store).save(app.stored().copy(savedOwnerKeys = listOf(AppTestKeys.pub(alice, KeyRole.MEMO))))
        saveAndRemove(app)
        assertGone(rn)
        assertEquals(listOf(KeyRole.POSTING, KeyRole.ACTIVE).map { wif(alice, it) }, app.stored().privateKeys)
    }

    private fun entryWithoutItsPassword() = entry(
        alice, "ownerKey",
        mapOf("masterKey" to AppTestKeys.PASSWORD, "postingKey" to wif(alice, KeyRole.POSTING), "ownerKey" to wif(alice, KeyRole.OWNER), "accessToken" to "t"),
        lost = setOf("masterKey"),
    )

    /** The old entry gave nothing to sign in with. Its owner key is asked about as soon as its user signed in again, not only at the next start. */
    @Test
    fun aSignInAsksAboutTheOwnerKeyThatWasHeldBack() = runTest {
        val before = entry(alice, "ownerKey", mapOf("ownerKey" to wif(alice, KeyRole.OWNER)))
        val rn = oldStorage(before)
        val app = start(rn)
        assertNull(app.question)
        assertEquals(listOf(before), rn.entries())
        app.env.session.loginWithKey(alice, wif(alice, KeyRole.POSTING))
        testScheduler.advanceUntilIdle()
        assertEquals(alice, assertNotNull(app.question, "the user is asked").account)
        assertEquals(wif(alice, KeyRole.POSTING), app.stored().postingKey)
        saveAndRemove(app)
        assertGone(rn)
        assertNull(nextStart(rn, app).question)
    }

    /** Another account did not read back, so the import is done again at the next start. */
    @Test
    fun anImportThatIsRepeatedAsksNothingAboutASavedOwnerKey() = runTest {
        val rn = oldStorage(passwordEntry(alice), passwordEntry(bob))
        val store = InMemorySecureStore().apply { failingReads["account.$bob"] = SecureStoreException.Corrupted("account.$bob") }
        val app = start(rn, store)
        assertEquals(false, KeyVault(app.store).legacyImported())
        rn.stale = true
        saveAndRemove(app)
        assertTrue(rn.stale, "the other account is not brought over yet: no copy of it goes")
        val next = nextStart(rn, app)
        assertEquals(false, rn.stale)
        assertEquals(bob, next.question?.account, "only the other account's key is new")
        assertGone(rn)
        assertEquals(wif(alice, KeyRole.ACTIVE), next.stored().activeKey)
    }

    @Test
    fun aRemovalTheAppEndedInIsFinishedAtTheNextStart() = runTest {
        val rn = oldStorage(passwordEntry(alice, lost = setOf("memoKey")))
        val app = start(rn)
        // the phone after every single change the yes makes
        val phones = mutableListOf<Pair<Map<String, ByteArray>, Map<String, String>>>()
        val look = { phones += app.store.entries.toMap() to rn.inner.values.toMap() }
        app.store.afterPut = { look() }
        rn.afterChange = look
        saveAndRemove(app)
        assertTrue(phones.size > 2, "the vault and the old storage changed: ${phones.size}")
        for ((n, phone) in phones.withIndex()) {
            val there = OldStorage(MapLegacyStorage(phone.second))
            val next = start(there, InMemorySecureStore().also { it.entries.putAll(phone.first) }, app.settings())
            assertNull(next.question, "it was answered (after change $n)")
            assertTrue(wif(alice, KeyRole.OWNER) !in next.stored().privateKeys, "after change $n")
            assertGone(there, why = "after change $n")
        }
    }

    /** The entry is gone, the password beside the account is not yet: the cleaning after the import was refused half way. */
    @Test
    fun aRemovalTheAppEndedInTakesThePasswordInTheListToo() = runTest {
        val rn = oldStorage(passwordEntry(alice))
        rn.refuses = { it == "persist:root" }
        val app = start(rn)
        assertEquals(emptyList(), rn.entries())
        // the user signs in with one key, so the vault no longer holds all the password gives
        app.env.accounts.loginWithKey(alice, wif(alice, KeyRole.ACTIVE))
        testScheduler.advanceUntilIdle()
        var phone: Pair<Map<String, ByteArray>, Map<String, String>>? = null
        app.store.afterPut = { phone = phone ?: (app.store.entries.toMap() to rn.inner.values.toMap()) }
        rn.refuses = { false }
        saveAndRemove(app)
        assertGone(rn)

        val there = OldStorage(MapLegacyStorage(assertNotNull(phone).second))
        assertTrue(AppTestKeys.PASSWORD in there.opens(alice), "the app ended before the old storage changed")
        assertNull(start(there, InMemorySecureStore().also { it.entries.putAll(phone!!.first) }, app.settings()).question)
        assertGone(there)
    }

    @Test
    fun anOldStorageThatRefusesTheChangeKeepsTheKeyAndItsQuestion() = runTest {
        for (refused in listOf("user", "persist:root", OldStorage.STALE)) {
            val rn = oldStorage(passwordEntry(alice, lost = setOf("memoKey")))
            val app = start(rn)
            val before = app.stored()
            rn.stale = true
            rn.refuses = { it == refused }
            val id = app.question?.id
            saveAndRemove(app)
            assertEquals(before, app.stored(), "$refused: nothing was removed")
            assertEquals(id, app.question?.id, "$refused: the question stays")
            assertEquals(AppError.from(SecureStoreException.Unavailable(-1), "test").text, app.env.ownerKeys.current.error, "$refused: and says so, as for the vault")
            // also at the next start, when it still refuses
            assertEquals(alice, nextStart(rn, app).question?.account, refused)

            rn.refuses = { false }
            saveAndRemove(app)
            assertNull(app.question, refused)
            assertTrue(wif(alice, KeyRole.OWNER) !in app.stored().privateKeys, refused)
            assertGone(rn, why = refused)
            assertEquals(false, rn.stale)
        }
    }

    @Test
    fun anotherAccountWithTheSamePasswordOrKeyKeepsItsOwn() = runTest {
        // the other account's entry stays too, and holds the first one's owner key as its own
        val other = passwordEntry(bob, lost = setOf("memoKey"), more = mapOf("ownerKey" to wif(alice, KeyRole.OWNER)))
        val rn = oldStorage(passwordEntry(alice, lost = setOf("memoKey")), other)
        val app = start(rn)
        val before = app.stored(bob)
        saveAndRemove(app)
        assertGone(rn)
        assertEquals(other, rn.entries().single { it["username"] == JsonPrimitive(bob) })
        assertTrue(rn.listed().filter { it["name"] == JsonPrimitive(bob) }.all { it["local"] == other })
        assertEquals(before, app.stored(bob))
        assertEquals(bob, app.question?.account, "their own question comes next")
    }
}
