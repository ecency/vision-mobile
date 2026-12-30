package com.ecency.core.legacy

import com.ecency.core.secure.AuthType
import com.ecency.core.secure.InMemorySecureStore
import com.ecency.core.secure.KeyVault
import com.ecency.core.secure.PinCheck
import com.ecency.core.secure.PinLock
import com.ecency.core.secure.SecureStore
import com.ecency.core.secure.SecureStoreException
import com.ecency.core.secure.VaultAccount
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Dies like a killed process after [putsLeft] successful writes. Intercepts put, which putString uses. */
private class DyingStore(val inner: InMemorySecureStore, var putsLeft: Int) : SecureStore by inner {
    override fun put(name: String, value: ByteArray) {
        if (putsLeft-- <= 0) throw IllegalStateException("killed")
        inner.put(name, value)
    }

    override fun putString(name: String, value: String) = put(name, value.encodeToByteArray())
}

class LegacyMigrationTest {
    private val rnData = mapOf("persist:root" to LegacyFixtures.PERSIST_ROOT, "user" to LegacyFixtures.USERS)
    private val rn = MapLegacyStorage(rnData + ("auth" to "{\"pinCode\":\"dummy-hash\"}") + ("sc_accounts" to "[]"))

    /** The same RN data without the two accounts whose RN entries must stay (owner-only, unreadable). */
    private val importableRn by lazy {
        MapLegacyStorage(
            rnData + ("auth" to "{\"pinCode\":\"dummy-hash\"}") + ("sc_accounts" to "[]") + ("user" to
                JsonArray(Json.parseToJsonElement(LegacyFixtures.USERS).jsonArray.filter { it.jsonObject["username"]!!.jsonPrimitive.content in usable }).toString()),
        )
    }
    private val store = InMemorySecureStore()
    private val vault = KeyVault(store)

    private fun run(
        storage: LegacyStorage = rn,
        pinKey: String = LegacyFixtures.PIN_KEY,
        target: KeyVault = vault,
        defaultPin: String? = LegacyFixtures.DEFAULT_PIN,
    ) = LegacyMigration.run(target, storage, pinKey, defaultPin, PIN_ITERATIONS)

    // "spike-owner" is an RN account whose only credential is an owner key (no token, no other key): nothing of
    // it may be stored, so it is skipped like an account without credentials (its RN entry stays, see below)
    private val usable = listOf("spike-default", "spike-has", "spike-master", "spike-posting", "spike-signer")

    private fun sharedKey(role: com.ecency.core.hive.KeyRole) = com.ecency.core.hive.PrivateKey.fromLogin("spike-shared", "pw", role).toWif()

    /** Imports an account whose owner key RN filed as the active and the memo key too. */
    private fun importSharedOwnerKey(into: KeyVault = vault): LegacyMigrationReport {
        val owner = sharedKey(com.ecency.core.hive.KeyRole.OWNER)
        val account = LegacyAccount(
            username = "spike-shared", authType = LegacyAuthType.ACTIVE_KEY, masterPassword = null,
            postingKey = sharedKey(com.ecency.core.hive.KeyRole.POSTING), activeKey = owner, memoKey = owner, ownerKey = owner, accessToken = "t",
            hiveAuthKey = null, hiveAuthToken = null, hiveAuthExpiry = 0, unreadable = emptyList(),
        )
        return LegacyMigration.migrate(LegacyImport(listOf(account), "spike-shared", pinLockEnabled = false), into, PIN_ITERATIONS)
    }

    @Test
    fun anAccountSignedInByHandBeforeTheImportWorkedIsNotReportedAsBroughtOver() {
        val withKeys = VaultAccount(
            "spike-shared", AuthType.ACTIVE_KEY, postingKey = sharedKey(com.ecency.core.hive.KeyRole.POSTING),
            activeKey = sharedKey(com.ecency.core.hive.KeyRole.ACTIVE), accessToken = "own",
        )
        for (own in listOf(withKeys, VaultAccount("spike-shared", AuthType.HIVE_SIGNER, accessToken = "own"))) {
            val target = KeyVault(InMemorySecureStore())
            target.save(own)
            val report = importSharedOwnerKey(target)
            assertEquals(own, target.account("spike-shared"))
            assertEquals(emptyList(), report.imported)
            assertEquals(listOf("spike-shared"), report.kept)
        }
    }

    @Test
    fun anRnKeyThatIsTheOwnerKeyRnStoredComesAlongOutOfUse() {
        val report = importSharedOwnerKey()
        val stored = vault.account("spike-shared")!!
        assertEquals(sharedKey(com.ecency.core.hive.KeyRole.POSTING), stored.postingKey)
        // the entry names its owner key: a key that is the same one signs nothing here, and its user is asked to save it
        assertNull(stored.activeKey)
        assertNull(stored.memoKey)
        assertEquals(listOf(sharedKey(com.ecency.core.hive.KeyRole.OWNER)), stored.keysToCheck, "once, whatever RN filed it as")
        assertFalse(sharedKey(com.ecency.core.hive.KeyRole.OWNER) in report.toString(), "names only")
    }

    /** RN data of one account it signed in with a password, whose owner key it also filed as the memo key. */
    private fun rnWithSharedOwnerKey(): MapLegacyStorage {
        val user = originalUser("spike-master").jsonObject.let { JsonObject(it + ("memoKey" to it.getValue("ownerKey"))) }
        val root = rootListing(JsonObject(mapOf("name" to JsonPrimitive("spike-master"), "local" to user)))
        return MapLegacyStorage(mapOf("persist:root" to root, "user" to JsonArray(listOf(user)).toString()))
    }

    @Test
    fun anRnEntryGoesOnlyOnceTheVaultHoldsTheOwnerKeyItFiledElsewhere() {
        val storage = rnWithSharedOwnerKey()
        assertFailsWith<IllegalStateException> { run(storage, target = KeyVault(DyingStore(store, 0))) }
        assertEquals(listOf("spike-master"), rnUsers(storage))
        assertNull(vault.account("spike-master"))
        run(storage)
        val stored = vault.account("spike-master")!!
        assertEquals(listOf(LegacyFixtures.OWNER), stored.keysToCheck)
        assertEquals(LegacyFixtures.MEMO, stored.memoKey, "the password's own memo key is the one in use")
        assertNoRnSecrets(storage)

        // an account that was here before, and a store that loses the write: read back, the key is not there
        vault.save(stored.copy(keysToCheck = emptyList()))
        store.putString("legacy.kept", """["spike-master"]""")
        val losing = object : SecureStore by store {
            override fun put(name: String, value: ByteArray) = if (name == "account.spike-master") Unit else store.put(name, value)
            override fun putString(name: String, value: String) = put(name, value.encodeToByteArray())
        }
        val again = rnWithSharedOwnerKey()
        run(again, target = KeyVault(losing))
        assertEquals(listOf("spike-master"), rnUsers(again))
    }

    /** RN data of one account, whose entry (and the copy beside it) is [user]. */
    private fun rnWith(user: JsonObject): MapLegacyStorage {
        val root = rootListing(JsonObject(mapOf("name" to user.getValue("username"), "local" to user)))
        return MapLegacyStorage(mapOf("persist:root" to root, "user" to JsonArray(listOf(user)).toString()))
    }

    /** An owner key stored beside a password that gives another one comes along itself. */
    @Test
    fun anOwnerKeyThePasswordDoesNotGiveComesAlongOutOfUse() {
        val storage = rnWith(JsonObject(originalUser("spike-master").jsonObject + ("ownerKey" to originalUser("spike-owner").jsonObject.getValue("ownerKey"))))
        assertFailsWith<IllegalStateException> { run(storage, target = KeyVault(DyingStore(store, 0))) }
        assertEquals(listOf("spike-master"), rnUsers(storage), "the vault holds nothing yet")
        run(storage)
        val stored = vault.account("spike-master")!!
        assertEquals(setOf(LegacyFixtures.OWNER_ONLY, LegacyFixtures.OWNER), stored.keysToCheck.toSet(), "the chain says which one it is")
        assertEquals(listOf(LegacyFixtures.POSTING, LegacyFixtures.ACTIVE, LegacyFixtures.MEMO), listOf(stored.postingKey, stored.activeKey, stored.memoKey))
        assertNoRnSecrets(storage)
    }

    /** RN's sign-in derives the owner key from the password like the other three (providers/hive/auth.ts getPrivateKeys). */
    @Test
    fun thePasswordsOwnerKeyComesAlongOutOfUse() {
        val user = originalUser("spike-master").jsonObject
        // as RN stores it, without the owner key beside the password, and in the account list alone
        for (storage in listOf(rnWith(user), rnWith(JsonObject(user - "ownerKey")), rnWith(user).apply { values["user"] = "[]" })) {
            val mem = InMemorySecureStore()
            val before = storage.values.toMap()
            assertFailsWith<IllegalStateException> { run(storage, target = KeyVault(DyingStore(mem, 0))) }
            assertEquals(before, storage.values, "the vault holds nothing yet")
            run(storage, target = KeyVault(mem))
            val stored = KeyVault(mem).account("spike-master")!!
            assertEquals(listOf(LegacyFixtures.POSTING, LegacyFixtures.ACTIVE, LegacyFixtures.MEMO), listOf(stored.postingKey, stored.activeKey, stored.memoKey))
            assertEquals(listOf(LegacyFixtures.OWNER), stored.keysToCheck)
            assertTrue(stored.keptByRn)
            assertTrue(mem.entries.values.none { LegacyFixtures.PASSWORD in it.decodeToString() }, "the password goes nowhere")
            assertNoRnSecrets(storage)
        }
    }

    /** RN's key import stores a password for a HiveSigner or HiveAuth account too, which stays one (getUpdatedUserKeys). */
    @Test
    fun thePasswordOfAnotherSignInBringsItsOwnerKeyToo() {
        for ((rnType, type) in listOf("steemConnect" to AuthType.HIVE_SIGNER, "hiveAuth" to AuthType.HIVE_AUTH)) {
            val storage = rnWith(JsonObject(originalUser("spike-master").jsonObject + ("authType" to JsonPrimitive(rnType))))
            val target = KeyVault(InMemorySecureStore())
            run(storage, target = target)
            val stored = target.account("spike-master")!!
            assertEquals(type to listOf(LegacyFixtures.OWNER), stored.authType to stored.keysToCheck)
            assertNoRnSecrets(storage)
        }
    }

    @Test
    fun aPasswordThatGivesNoKeyOfTheAccountBringsNothingAlong() {
        // the posting key beside it is another one: the password is not this account's (any more)
        val user = JsonObject(originalUser("spike-master").jsonObject - "ownerKey" + ("postingKey" to originalUser("spike-posting").jsonObject.getValue("postingKey")))
        val storage = rnWith(user)
        repeat(2) { run(storage) }
        val stored = vault.account("spike-master")!!
        assertEquals(LegacyFixtures.POSTING_ONLY, stored.postingKey)
        assertEquals(emptyList(), stored.keysToCheck)
        assertFalse(stored.keptByRn)
        assertEquals(JsonArray(listOf(user)).toString(), storage.read("user"))
    }

    private val signedInByHand = VaultAccount(
        "spike-master", AuthType.MASTER_PASSWORD, postingKey = LegacyFixtures.POSTING, activeKey = LegacyFixtures.ACTIVE, memoKey = LegacyFixtures.MEMO, accessToken = "own",
    )

    /** The account is there: signed in by hand, brought over by a run that was cut off, or its entry was held back. */
    @Test
    fun anAccountThatIsHereGetsThePasswordsOwnerKey() {
        for (laterRun in listOf(false, true)) {
            val mem = InMemorySecureStore()
            val target = KeyVault(mem)
            target.save(signedInByHand)
            if (laterRun) {
                mem.putString("legacy.kept", """["spike-master"]""")
                target.markLegacyImported()
            }
            val storage = rnWith(originalUser("spike-master").jsonObject)
            runCatching { run(storage, target = KeyVault(DyingStore(mem, 0))) }
            assertEquals(listOf("spike-master"), rnUsers(storage), "the vault does not hold its owner key yet")
            val report = run(storage, target = target)
            assertEquals(signedInByHand.copy(keysToCheck = listOf(LegacyFixtures.OWNER), keptByRn = true), target.account("spike-master"))
            // told either way, so that it is looked at
            assertEquals(if (laterRun) emptyList() else listOf("spike-master"), report.imported, "a first run counts what one that was cut off brought")
            assertEquals(if (laterRun) listOf("spike-master") else emptyList(), report.kept)
            assertNoRnSecrets(storage)
        }
    }

    /** The account RN had open does not come over: another one that does is signed in, also when a run that was cut off wrote it. */
    @Test
    fun aRunThatWasCutOffIsFinishedWithSomebodySignedIn() {
        val withOwnerKey = signedInByHand.copy(keysToCheck = listOf(LegacyFixtures.OWNER), keptByRn = true)
        for (here in listOf(null, signedInByHand, withOwnerKey)) {
            val target = KeyVault(InMemorySecureStore())
            here?.let(target::save)
            val users = JsonArray(listOf(originalUser("spike-master"))).toString()
            run(MapLegacyStorage(mapOf("persist:root" to rootListing(JsonObject(emptyMap())), "user" to users)), target = target)
            assertEquals(listOf(LegacyFixtures.OWNER), target.account("spike-master")!!.keysToCheck)
            assertEquals("spike-master", target.currentUsername(), "before the run: $here")
        }
    }

    /** What the account list still names gives an account no further key once the import is done. */
    @Test
    fun aFinishedImportGetsNoOwnerKeyLater() {
        vault.save(signedInByHand)
        vault.markLegacyImported()
        val storage = settingsAlone(rootListing(listed("spike-master", "password" to LegacyFixtures.PASSWORD)))
        val writes = store.writes
        val report = run(storage)
        assertEquals(signedInByHand, vault.account("spike-master"))
        assertEquals(writes, store.writes)
        assertTrue(report.alreadyDone && report.imported.isEmpty() && report.kept.isEmpty())
        assertFalse(LegacyFixtures.PASSWORD in storage.read("persist:root")!!)
    }

    @Test
    fun aFieldStaysWhileTheVaultLacksTheOwnerKeyItGives() {
        // the entry's own copy of the password does not open, its keys do
        val user = JsonObject(originalUser("spike-master").jsonObject - "ownerKey" + ("masterKey" to originalUser("spike-legacy").jsonObject.getValue("postingKey")))
        val storage = rnWith(user).apply {
            values["persist:root"] = rootListing(JsonObject(listed("spike-master", "password" to LegacyFixtures.PASSWORD) + ("local" to user)))
        }
        repeat(2) {
            run(storage)
            assertTrue(LegacyFixtures.PASSWORD in storage.read("persist:root")!!, "nothing else gives its owner key")
            assertEquals(JsonArray(listOf(user)).toString(), storage.read("user"))
        }
        vault.save(vault.account("spike-master")!!.copy(keysToCheck = listOf(LegacyFixtures.OWNER)))
        run(storage)
        assertFalse(LegacyFixtures.PASSWORD in storage.read("persist:root")!!)
    }

    @Test
    fun killedAtEveryWriteNeverDropsAnEntryWhoseOwnerKeyTheVaultLacks() {
        for (n in 0..14) {
            val mem = InMemorySecureStore()
            val storage = MapLegacyStorage(rnData + ("persist:root" to rootListing(listed("spike-master", "password" to LegacyFixtures.PASSWORD))))
            runCatching { run(storage, target = KeyVault(DyingStore(mem, n))) }
            if (LegacyFixtures.OWNER !in KeyVault(mem).account("spike-master")?.keysToCheck.orEmpty()) {
                assertEquals(originalUser("spike-master"), rnUser("spike-master", storage), "killed after $n writes")
                assertTrue(LegacyFixtures.PASSWORD in storage.read("persist:root")!!, "killed after $n writes")
            }
            run(storage, target = KeyVault(mem))
            assertEquals(listOf(LegacyFixtures.OWNER), KeyVault(mem).account("spike-master")?.keysToCheck, "killed after $n writes")
            assertFalse("spike-master" in rnUsers(storage) || LegacyFixtures.PASSWORD in storage.read("persist:root")!!, "killed after $n writes")
        }
    }

    /** RN data of an account signed in with the owner key itself: RN files that key and a token, and the key as typed beside the account (providers/hive/auth.ts). */
    private fun rnOwnerSignIn(): MapLegacyStorage {
        val user = JsonObject(originalUser("spike-owner").jsonObject + ("accessToken" to originalUser("spike-master").jsonObject.getValue("accessToken")))
        return rnWith(user).apply { values["persist:root"] = rootListing(JsonObject(listed("spike-owner", "password" to LegacyFixtures.OWNER_ONLY) + ("local" to user))) }
    }

    @Test
    fun anOwnerKeyWithoutItsPasswordComesAlongOutOfUse() {
        val besideOtherKeys = rnWith(JsonObject(originalUser("spike-master").jsonObject - "masterKey"))
        for ((name, key, storage) in listOf(Triple("spike-master", LegacyFixtures.OWNER, besideOtherKeys), Triple("spike-owner", LegacyFixtures.OWNER_ONLY, rnOwnerSignIn()))) {
            val mem = InMemorySecureStore()
            val before = storage.values.toMap()
            assertFailsWith<IllegalStateException> { run(storage, target = KeyVault(DyingStore(mem, 0))) }
            assertEquals(before, storage.values, "$name: the vault holds nothing yet")
            assertEquals(listOf(name), run(storage, target = KeyVault(mem)).imported)
            val stored = KeyVault(mem).account(name)!!
            assertEquals(listOf(key), stored.keysToCheck, name)
            assertTrue(stored.keptByRn, name)
            assertFalse(key in stored.keysInUse, "$name: it signs nothing")
            assertNoRnSecrets(storage)
            assertFalse(key in storage.read("persist:root")!!, "$name: the key as it was typed stayed in the list")
        }
    }

    /** An earlier version held the entry back for its owner key. */
    @Test
    fun anEntryHeldBackForItsOwnerKeyGoesOnceTheVaultHoldsIt() {
        val here = VaultAccount("spike-owner", AuthType.OWNER_KEY, accessToken = "own")
        vault.save(here)
        store.putString("legacy.kept", """["spike-owner"]""")
        vault.markLegacyImported()
        val storage = rnOwnerSignIn()
        store.failingWrites["account.spike-owner"] = SecureStoreException.Unavailable(-2)
        run(storage)
        assertEquals(listOf("spike-owner"), rnUsers(storage), "the vault did not take the key")
        store.failingWrites.clear()
        assertEquals(listOf("spike-owner"), run(storage).kept)
        assertEquals(here.copy(keysToCheck = listOf(LegacyFixtures.OWNER_ONLY), keptByRn = true), vault.account("spike-owner"))
        assertNoRnSecrets(storage)
    }

    /** An owner key alone makes no account here. Once somebody signed in to it, the key has an account to come along with. */
    @Test
    fun anAccountThatWasSignedInSinceTakesTheOwnerKeyOfItsEntry() {
        val storage = rnWith(originalUser("spike-owner").jsonObject)
        repeat(2) { run(storage) }
        assertNull(vault.account("spike-owner"))
        assertEquals(listOf("spike-owner"), rnUsers(storage))
        val here = VaultAccount("spike-owner", AuthType.POSTING_KEY, postingKey = LegacyFixtures.POSTING, accessToken = "own")
        vault.save(here)
        run(storage)
        assertEquals(here.copy(keysToCheck = listOf(LegacyFixtures.OWNER_ONLY), keptByRn = true), vault.account("spike-owner"))
        assertNoRnSecrets(storage)
    }

    /** The entry stays for a field that does not open; the owner key beside it is asked about all the same. */
    @Test
    fun anEntryThatDoesNotOpenWholeGivesItsOwnerKey() {
        val lost = originalUser("spike-legacy").jsonObject.getValue("postingKey")
        val user = JsonObject(originalUser("spike-owner").jsonObject + ("accessToken" to lost))
        val storage = rnWith(user)
        run(storage)
        assertNull(vault.account("spike-owner"))
        val here = VaultAccount("spike-owner", AuthType.POSTING_KEY, postingKey = LegacyFixtures.POSTING, accessToken = "own")
        vault.save(here)
        repeat(2) {
            run(storage)
            assertEquals(here.copy(keysToCheck = listOf(LegacyFixtures.OWNER_ONLY), keptByRn = true), vault.account("spike-owner"))
            assertEquals(JsonArray(listOf(user)).toString(), storage.read("user"))
        }
    }

    @Test
    fun aKeyThatDoesNotOpenKeepsItsEntryUntilItDoes() {
        // the active key is encrypted with the PIN a build without DEFAULT_PIN lacks, the posting key is not
        val user = JsonObject(originalUser("spike-posting").jsonObject + ("activeKey" to originalUser("spike-default").jsonObject.getValue("postingKey")))
        val storage = rnWith(user)
        repeat(3) { run(storage, defaultPin = null) }
        assertEquals(LegacyFixtures.POSTING_ONLY, vault.account("spike-posting")?.postingKey)
        assertNull(vault.account("spike-posting")?.activeKey)
        assertEquals(JsonArray(listOf(user)).toString(), storage.read("user"))
        run(storage)
        assertEquals(LegacyFixtures.DEFAULT_POSTING, vault.account("spike-posting")?.activeKey)
        assertNoRnSecrets(storage)
    }

    @Test
    fun aKeptListTheVaultDoesNotTakeMarksAndDeletesNothing() {
        // signed in by hand before the import worked, with another posting key: the entry holds one that the vault does not
        vault.save(VaultAccount("spike-posting", AuthType.POSTING_KEY, postingKey = "dummy-native-wif", accessToken = "own"))
        store.failingWrites["legacy.kept"] = SecureStoreException.Unavailable(-2)
        run()
        assertFalse(vault.legacyImported())
        assertEquals(rnData["user"], rn.read("user"))
        store.failingWrites.clear()
        repeat(2) { run() }
        assertEquals("dummy-native-wif", vault.account("spike-posting")?.postingKey)
        assertEquals(originalUser("spike-posting"), rnUser("spike-posting"))
    }

    /** An account's entry says that the account came over, so its refresh token is written before it. */
    @Test
    fun killedAtEveryWriteOfTheFirstRunNeverLosesARefreshToken() {
        val sessions = """[{"username":"spike-signer","accessToken":"stale","refreshToken":"dummy-rn-refresh","expireDate":"Thu Oct 29 2026 12:00:00 GMT+0000"}]"""
        for (n in 0..14) {
            val mem = InMemorySecureStore()
            val storage = MapLegacyStorage(rnData + ("sc_accounts" to sessions))
            runCatching { run(storage, target = KeyVault(DyingStore(mem, n))) }
            // the app opens on what is there: never the account alone, which would ask to sign in again
            if (KeyVault(mem).account("spike-signer") != null) {
                assertEquals("dummy-rn-refresh", com.ecency.core.auth.VaultAccountStore(KeyVault(mem), mem).session("spike-signer")?.refreshToken, "the account before its session, after $n writes")
            }
            run(storage, target = KeyVault(mem))
            assertEquals("dummy-rn-refresh", com.ecency.core.auth.VaultAccountStore(KeyVault(mem), mem).session("spike-signer")?.refreshToken, "killed after $n writes")
        }
    }

    @Test
    fun anAccountThatGetsAKeyItLackedIsReportedToo() {
        // as an earlier start left it: signed in, one RN entry held back
        val here = VaultAccount("spike-master", AuthType.MASTER_PASSWORD, postingKey = LegacyFixtures.POSTING, activeKey = LegacyFixtures.ACTIVE, accessToken = "own")
        vault.save(here)
        store.putString("legacy.kept", """["spike-master"]""")
        vault.markLegacyImported()
        val storage = rnWithSharedOwnerKey()
        val report = run(storage)
        assertEquals(here.copy(memoKey = LegacyFixtures.MEMO, keysToCheck = listOf(LegacyFixtures.OWNER), keptByRn = true), vault.account("spike-master"))
        assertEquals(listOf("spike-master"), report.kept)
        assertEquals(emptyList(), report.imported, "it was here before")
        assertNoRnSecrets(storage)
        assertEquals(emptyList(), run(rnWithSharedOwnerKey()).kept, "told by the run that settled it")
        // a run that ended before it could tell is made up for by the next
        store.putString("legacy.kept", """["spike-master"]""")
        assertEquals(listOf("spike-master"), run(rnWithSharedOwnerKey()).kept)
    }

    @Test
    fun everyUsableAccountMovesIntoTheVault() {
        val report = run()
        assertEquals(usable, report.imported.sorted())
        assertEquals(listOf("spike-legacy", "spike-owner"), report.skipped.sorted())
        assertEquals(mapOf("spike-legacy" to listOf("postingKey")), report.unreadable)
        assertEquals(usable, vault.usernames())

        val master = vault.account("spike-master")!!
        assertEquals(AuthType.MASTER_PASSWORD, master.authType)
        assertEquals(LegacyFixtures.POSTING, master.postingKey)
        assertEquals(LegacyFixtures.ACTIVE, master.activeKey)
        assertEquals(LegacyFixtures.MEMO, master.memoKey)
        // the master password goes nowhere, the owner key it gives comes along out of use: its user is asked to save it
        assertEquals(listOf(LegacyFixtures.OWNER), master.keysToCheck)
        assertTrue(master.keptByRn)
        val masterRaw = store.getString("account.spike-master")!!
        assertFalse(LegacyFixtures.PASSWORD in masterRaw)
        assertFalse("masterPassword" in masterRaw || "ownerKey" in masterRaw)
        assertEquals(LegacyFixtures.POSTING_ONLY, vault.account("spike-posting")!!.postingKey)
        assertEquals(LegacyFixtures.DEFAULT_POSTING, vault.account("spike-default")!!.postingKey)
        // the owner-key account brings nothing along: no entry, and its key is nowhere in the vault
        assertNull(vault.account("spike-owner"))
        assertTrue(store.entries.values.none { LegacyFixtures.OWNER_ONLY in it.decodeToString() })
        assertTrue(store.entries.values.none { LegacyFixtures.PASSWORD in it.decodeToString() })
        assertEquals(AuthType.HIVE_SIGNER, vault.account("spike-signer")!!.authType)
        val has = vault.account("spike-has")!!
        assertEquals(AuthType.HIVE_AUTH, has.authType)
        assertEquals("dummy-has-token", has.hiveAuthToken)
        assertEquals(1791288000000L, has.hiveAuthExpiry)

        assertEquals("spike-posting", vault.currentUsername())
        assertTrue(vault.pinLockEnabled())
        assertTrue(vault.legacyImported())
    }

    @Test
    fun rnSecretsAreDeletedAfterAVerifiedRun() {
        val rn = importableRn
        val report = run(storage = rn)
        assertTrue(report.rnSecretsRemoved)
        assertNull(rn.read("user"))
        assertNull(rn.read("auth"))
        assertNull(rn.read("sc_accounts"))
        val root = rn.read("persist:root")!!
        listOf("\\\"pin\\\"", "encUnlockPin", "local").forEach { assertFalse(root.contains(it), "persist:root keeps $it") }
        // Everything else stays.
        assertTrue(root.contains("spike-posting") && root.contains("isPinCodeOpen"))
        assertFalse(LegacyCleanup.hasSecrets(rn))
    }

    @Test
    fun aSecondRunNeitherDuplicatesNorLosesAccounts() {
        run()
        val before = vault.accounts()
        val writes = store.writes
        val again = run(storage = MapLegacyStorage(rnData))
        assertTrue(again.alreadyDone)
        assertTrue(again.imported.isEmpty())
        assertEquals(writes, store.writes, "a finished migration must not write the vault again")
        assertEquals(before, vault.accounts())
        assertEquals(usable, vault.usernames())
    }

    @Test
    fun killedAtEveryWriteResumesToTheFullSet() {
        for (n in 0..14) {
            val mem = InMemorySecureStore()
            val storage = MapLegacyStorage(rnData)
            runCatching { run(storage = storage, target = KeyVault(DyingStore(mem, n))) }
            if (!KeyVault(mem).legacyImported()) assertEquals(rnData["user"], storage.read("user"), "RN data deleted before the mark ($n)")
            run(storage = storage, target = KeyVault(mem))
            assertEquals(usable, KeyVault(mem).usernames(), "killed after $n writes")
            assertEquals(listOf("spike-legacy", "spike-owner"), rnUsers(storage).sorted(), "only the kept RN entries stay ($n)")
            assertEquals(PinCheck.Success, PinLock(KeyVault(mem), PIN_ITERATIONS).verify(LegacyFixtures.UNLOCK_PIN), "PIN after $n writes")
        }
    }

    @Test
    fun theRnUnlockPinBecomesTheVerifier() {
        val rn = importableRn
        val report = run(storage = rn)
        assertFalse(report.pinLockDropped)
        val lock = PinLock(KeyVault(store), PIN_ITERATIONS)
        assertTrue(lock.isEnabled())
        assertEquals(PinCheck.Wrong(1, 2), lock.verify(LegacyFixtures.PIN)) // the app PIN is not the unlock PIN
        assertEquals(PinCheck.Success, lock.verify(LegacyFixtures.UNLOCK_PIN))
        // a verifier, never the PIN, and the RN copies of the PIN are gone
        store.entries.values.forEach { assertFalse(LegacyFixtures.UNLOCK_PIN in it.decodeToString()) }
        assertFalse(rn.read("persist:root")!!.contains("encUnlockPin"))
    }

    @Test
    fun theRnBiometricSettingCarriesOverUnboundUntilACorrectPin() {
        val root = LegacyFixtures.PERSIST_ROOT.replace("\\\"isPinCodeOpen\\\":true", "\\\"isPinCodeOpen\\\":true,\\\"isBiometricEnabled\\\":true")
        assertTrue(root.contains("isBiometricEnabled"))
        run(storage = MapLegacyStorage(rnData + ("persist:root" to root)))
        val lock = PinLock(KeyVault(store), PIN_ITERATIONS)
        // on, but not offered until a correct PIN binds it to the biometrics enrolled now
        assertFalse(lock.isBiometricEnabled())
        assertTrue(lock.biometricNeedsBinding())
        lock.bindBiometric("enrolled-now")
        assertTrue(lock.isBiometricEnabled())
    }

    @Test
    fun withoutTheRnBiometricSettingBiometricsStayOff() {
        run()
        assertFalse(PinLock(KeyVault(store), PIN_ITERATIONS).biometricNeedsBinding())
    }

    @Test
    fun withoutEncUnlockPinTheAppPinIsTheUnlockPin() {
        val root = LegacyFixtures.PERSIST_ROOT.replace(Regex(""",\\"encUnlockPin\\":\\"[^\\]+\\""""), "")
        assertFalse(root.contains("encUnlockPin"))
        run(storage = MapLegacyStorage(rnData + ("persist:root" to root)))
        assertEquals(PinCheck.Success, PinLock(KeyVault(store), PIN_ITERATIONS).verify(LegacyFixtures.PIN))
    }

    @Test
    fun aPinThatDoesNotDecryptLeavesTheLockOff() {
        val root = LegacyFixtures.PERSIST_ROOT.replace(Regex("""(\\"encUnlockPin\\":\\")[^\\]+"""), "$1Z2FyYmFnZQ==")
        val report = run(storage = MapLegacyStorage(rnData + ("persist:root" to root)))
        assertTrue(report.pinLockDropped)
        assertFalse(PinLock(KeyVault(store), PIN_ITERATIONS).isEnabled())
        assertFalse(vault.pinLockEnabled())
        assertTrue("spike-posting" in vault.usernames())
    }

    @Test
    fun aLockThatWasOffStaysOffAndStoresNoPin() {
        val root = LegacyFixtures.PERSIST_ROOT.replace("\\\"isPinCodeOpen\\\":true", "\\\"isPinCodeOpen\\\":false")
        assertTrue(root.contains("isPinCodeOpen\\\":false"))
        run(storage = MapLegacyStorage(rnData + ("persist:root" to root)))
        assertFalse(PinLock(KeyVault(store), PIN_ITERATIONS).hasPin())
        assertFalse(vault.pinLockEnabled())
    }

    @Test
    fun anInterruptedRunCompletesWithoutOverwritingTheVault() {
        val changed = VaultAccount("spike-master", AuthType.POSTING_KEY, postingKey = "dummy-native-wif")
        vault.save(changed)
        val report = run()
        assertEquals(listOf("spike-master"), report.kept)
        assertEquals(usable - "spike-master", report.imported.sorted())
        // the keys of today stay; the owner key of the entry comes along out of use, so that its user is asked about it
        assertEquals(changed.copy(keysToCheck = listOf(LegacyFixtures.OWNER), keptByRn = true), vault.account("spike-master"))
        assertEquals(usable, vault.usernames())
    }

    @Test
    fun accountsRemovedAfterMigrationStayRemoved() {
        run()
        vault.remove("spike-signer")
        run(storage = MapLegacyStorage(rnData))
        assertFalse("spike-signer" in vault.usernames())
    }

    @Test
    fun aCurrentAccountChosenNativelyIsKept() {
        vault.save(VaultAccount("native-user", AuthType.POSTING_KEY, postingKey = "dummy-wif"))
        vault.setCurrentUsername("native-user")
        run()
        assertEquals("native-user", vault.currentUsername())
    }

    @Test
    fun aCorruptVaultEntryIsReplacedByTheRnCopy() {
        store.putString("account.spike-posting", "{broken")
        val report = run()
        assertTrue("spike-posting" in report.imported)
        assertEquals(LegacyFixtures.POSTING_ONLY, vault.account("spike-posting")!!.postingKey)
    }

    @Test
    fun corruptMetaDoesNotBlockTheMigration() {
        store.putString("vault.meta", "{broken")
        assertEquals(usable, run().imported.sorted())
        assertTrue(vault.legacyImported())
    }

    @Test
    fun noRnStorageAtAllIsDoneForGood() {
        val report = run(storage = MapLegacyStorage())
        assertFalse(report.alreadyDone)
        assertTrue(vault.legacyImported())
        assertTrue(vault.usernames().isEmpty())
    }

    @Test
    fun anAccountThatDoesNotReadBackIsNoDoneImport() {
        store.failingReads["account.spike-signer"] = SecureStoreException.Corrupted("account.spike-signer")
        val e = assertFailsWith<LegacyImportError.NotVerified> { run() }
        assertFalse("spike" in e.message.orEmpty(), "the message goes into error reports")
        assertFalse(vault.legacyImported())
        assertEquals(rnData["user"], rn.read("user"))
        store.failingReads.clear()
        run()
        assertEquals(usable, vault.usernames())
        assertTrue(vault.legacyImported())
    }

    /** With nothing brought over and nothing stored there is nothing to protect by stopping the start: the next run marks it. */
    @Test
    fun aMarkTheVaultDoesNotTakeOnlyFailsARunThatHasSomethingStored() {
        store.failingWrites["vault.meta"] = SecureStoreException.Unavailable(-2)
        run(storage = MapLegacyStorage())
        assertTrue(store.entries.isEmpty())
        vault.save(VaultAccount("spike-master", AuthType.POSTING_KEY, postingKey = LegacyFixtures.DEFAULT_POSTING))
        assertFailsWith<SecureStoreException.Unavailable> { run(storage = MapLegacyStorage()) }
        store.failingWrites.clear()
        run(storage = MapLegacyStorage())
        assertTrue(vault.legacyImported())
        assertEquals(listOf("spike-master"), vault.usernames())
    }

    @Test
    fun unreadableRnStorageIsNeverMarkedDone() {
        val locked = MapLegacyStorage(rnData).apply { unreadable = true }
        assertFailsWith<LegacyImportError.StorageUnreadable> { run(storage = locked) }
        assertFalse(vault.legacyImported())
        locked.unreadable = false
        assertEquals(usable, run(storage = locked).imported.sorted())
    }

    @Test
    fun aWrongPinKeyWritesNothingDeletesNothingAndCanRetry() {
        assertFailsWith<LegacyImportError.PinUnavailable> { run(pinKey = "not-the-pin-key") }
        assertEquals(0, store.writes)
        assertFalse(vault.legacyImported())
        assertEquals(LegacyFixtures.USERS, rn.read("user"))
        assertEquals(usable, run().imported.sorted())
    }

    @Test
    fun aFailedCleanupIsRetriedByTheNextRun() {
        val flaky = object : LegacyStorage by rn {
            var failRemove = true
            override fun remove(key: String) {
                if (failRemove) throw LegacyImportError.StorageUnreadable()
                rn.remove(key)
            }
        }
        assertFalse(run(storage = flaky).rnSecretsRemoved)
        assertTrue(vault.legacyImported())
        flaky.failRemove = false
        val again = run(storage = flaky)
        assertTrue(again.alreadyDone)
        assertTrue(again.rnSecretsRemoved)
        assertEquals(listOf("spike-legacy", "spike-owner"), rnUsers().sorted())
    }

    @Test
    fun theReportNamesAccountsNotSecrets() {
        val printed = run().toString()
        listOf(LegacyFixtures.PASSWORD, LegacyFixtures.POSTING, LegacyFixtures.ACTIVE, LegacyFixtures.POSTING_ONLY)
            .forEach { assertFalse(printed.contains(it)) }
    }

    private companion object {
        const val PIN_ITERATIONS = 16
        const val NOON_UTC = 1793275200000L // 2026-10-29T12:00:00Z

        /** The token in the fixture's HiveSigner entry. */
        const val SIGNER_TOKEN = "dummy-hivesigner-access-token"
    }

    /** Usernames left in the RN "user" list. */
    private fun rnUsers(storage: LegacyStorage = rn): List<String> =
        storage.read("user")?.let { Json.parseToJsonElement(it).jsonArray.map { u -> u.jsonObject["username"]!!.jsonPrimitive.content } }.orEmpty()

    private fun rnUser(name: String, storage: LegacyStorage = rn) =
        Json.parseToJsonElement(storage.read("user")!!).jsonArray.single { it.jsonObject["username"]!!.jsonPrimitive.content == name }

    private fun originalUser(name: String) =
        Json.parseToJsonElement(LegacyFixtures.USERS).jsonArray.single { it.jsonObject["username"]!!.jsonPrimitive.content == name }

    /** An account as RN's list holds it after a sign-in: its name in [field], its entry's copy, and [more] of the sign-in. */
    private fun listed(name: String, vararg more: Pair<String, String>, field: String = "name", local: Boolean = true) = JsonObject(
        mapOf(field to JsonPrimitive(name)) + (if (local) mapOf("local" to originalUser(name)) else emptyMap()) +
            more.associate { (k, v) -> k to JsonPrimitive(v) },
    )

    /** RN's settings and account list with [current] signed in and [others] beside it. */
    private fun rootListing(current: JsonObject, vararg others: JsonObject, change: (JsonObject) -> JsonObject = { it }): String {
        val root = Json.parseToJsonElement(LegacyFixtures.PERSIST_ROOT).jsonObject
        val account = change(JsonObject(mapOf("currentAccount" to current, "otherAccounts" to JsonArray(others.toList()))))
        return JsonObject(root + ("account" to JsonPrimitive(account.toString()))).toString()
    }

    /** RN's settings and account list alone: no entries, copies or PINs. */
    private fun settingsAlone(root: String): MapLegacyStorage {
        val parsed = Json.parseToJsonElement(root).jsonObject
        fun reducer(name: String) = Json.parseToJsonElement(parsed[name]!!.jsonPrimitive.content).jsonObject
        val account = reducer("account")
        val left = JsonObject(
            mapOf(
                "currentAccount" to JsonObject(account["currentAccount"]!!.jsonObject - "local"),
                "otherAccounts" to JsonArray(account["otherAccounts"]!!.jsonArray.map { JsonObject(it.jsonObject - "local") }),
            ),
        )
        return MapLegacyStorage(
            mapOf(
                "persist:root" to JsonObject(
                    parsed + ("account" to JsonPrimitive(left.toString())) +
                        ("application" to JsonPrimitive(JsonObject(reducer("application") - "pin" - "encUnlockPin").toString())),
                ).toString(),
            ),
        )
    }

    private val signInTexts = listOf(LegacyFixtures.PASSWORD, LegacyFixtures.POSTING_ONLY, LegacyFixtures.DEFAULT_POSTING, SIGNER_TOKEN)

    /** An account list as RN writes it, for four accounts that come over. */
    private fun rootAfterSignIns() = rootListing(
        listed("spike-posting", "password" to LegacyFixtures.POSTING_ONLY),
        listed("spike-master", "password" to LegacyFixtures.PASSWORD),
        listed("spike-signer", "accessToken" to SIGNER_TOKEN),
        // RN's own list knows some accounts by their username alone
        listed("spike-default", "password" to LegacyFixtures.DEFAULT_POSTING, field = "username"),
    )

    @Test
    fun theFieldsTheVaultTakesOverLeaveTheAccountObject() {
        val storage = MapLegacyStorage(importableRn.values + ("persist:root" to rootAfterSignIns()))
        signInTexts.forEach { assertTrue(it in storage.read("persist:root")!!) }
        run(storage)
        val root = storage.read("persist:root")!!
        signInTexts.forEach { assertFalse(it in root, "still in the account list") }
        assertFalse("password" in root || "accessToken" in root, root)
        assertEquals(LegacyFixtures.POSTING, vault.account("spike-master")!!.postingKey)
        // the list itself and the settings stay
        assertTrue(listOf("spike-posting", "spike-master", "spike-signer", "spike-default", "isPinCodeOpen", "_persist").all { it in root })
        assertFalse(run(storage).rnSecretsRemoved, "a clean storage is not written again")
    }

    @Test
    fun aLaterStartLooksAgainAndImportsNothing() {
        run(importableRn)
        val accounts = vault.accounts()
        val writes = store.writes
        val storage = settingsAlone(rootAfterSignIns())
        val report = run(storage)
        signInTexts.forEach { assertFalse(it in storage.read("persist:root")!!, "still in the account list") }
        // nothing is imported, asked or written again
        assertTrue(report.alreadyDone)
        assertTrue(report.imported.isEmpty() && report.skipped.isEmpty())
        assertEquals(accounts, vault.accounts())
        assertEquals(writes, store.writes)
    }

    @Test
    fun aTokenThatWasRenewedSinceGoesToo() {
        run(importableRn)
        val signedIn = vault.account("spike-signer")!!
        vault.save(signedIn.copy(accessToken = null))
        val storage = settingsAlone(rootAfterSignIns())
        run(storage)
        assertTrue(SIGNER_TOKEN in storage.read("persist:root")!!, "the only one there is")
        vault.save(signedIn.copy(accessToken = "dummy-renewed"))
        run(storage)
        assertFalse(SIGNER_TOKEN in storage.read("persist:root")!!)
    }

    @Test
    fun aFieldStaysWhileTheVaultLacksWhatItGives() {
        run(importableRn)
        val whole = vault.account("spike-master")!!
        vault.save(whole.copy(activeKey = null))
        val storage = settingsAlone(rootAfterSignIns())
        run(storage)
        assertTrue(LegacyFixtures.PASSWORD in storage.read("persist:root")!!, "the last copy of its active key")
        vault.save(whole)
        run(storage)
        assertFalse(LegacyFixtures.PASSWORD in storage.read("persist:root")!!)
    }

    /** Signed in with the old app again after the import: that entry goes without being brought over (README "Rollback"). */
    @Test
    fun anEntryThatGoesItselfIsNoCopyToCountOn() {
        vault.markLegacyImported()
        val storage = MapLegacyStorage(rnData + ("persist:root" to rootListing(listed("spike-default", "password" to LegacyFixtures.DEFAULT_POSTING))))
        run(storage)
        assertFalse("spike-default" in rnUsers(storage))
        assertTrue(LegacyFixtures.DEFAULT_POSTING in storage.read("persist:root")!!, "deleted together with the entry that held it")
    }

    @Test
    fun anEntryThatStaysLosesOnlyWhatItHoldsItself() {
        // the first entry has no key to sign in with and the vault keeps its own key for the second account: both entries stay in the RN storage
        val own = VaultAccount("spike-master", AuthType.POSTING_KEY, postingKey = "dummy-native-wif")
        vault.save(own)
        val storage = MapLegacyStorage(
            rnData + (
                "persist:root" to rootListing(
                    listed("spike-owner", "password" to LegacyFixtures.OWNER_ONLY), listed("spike-master", "password" to LegacyFixtures.PASSWORD),
                )
                ),
        )
        repeat(2) {
            run(storage)
            val root = storage.read("persist:root")!!
            assertFalse(LegacyFixtures.OWNER_ONLY in root || LegacyFixtures.PASSWORD in root)
            assertEquals(2, Regex("local").findAll(root).count(), "the copies of the entries that stay")
            for (name in listOf("spike-owner", "spike-master")) assertEquals(originalUser(name), rnUser(name, storage))
        }
        assertEquals(own.copy(keysToCheck = listOf(LegacyFixtures.OWNER), keptByRn = true), vault.account("spike-master"), "its owner key is asked about")
    }

    @Test
    fun whatNothingElseHoldsStaysUntilTheVaultHoldsIt() {
        val key = com.ecency.core.hive.PrivateKey.fromLogin("spike-legacy", "dummy", com.ecency.core.hive.KeyRole.POSTING).toWif()
        val other = com.ecency.core.hive.PrivateKey.fromLogin("spike-other", "dummy", com.ecency.core.hive.KeyRole.POSTING).toWif()
        val storage = MapLegacyStorage(
            rnData + (
                "persist:root" to rootListing(
                    listed("spike-posting", "password" to other), // the vault holds this account with another key
                    listed("spike-legacy", "password" to key), // its entry cannot be read
                    listed("spike-other", "password" to other, "accessToken" to "dummy-other-token", local = false), // RN had no entry for it
                )
                ),
        )
        fun left() = storage.read("persist:root")!!.let { root -> listOf(key, other, "dummy-other-token").map { t -> root.split(t).size - 1 } }
        run(storage)
        assertEquals(listOf(1, 2, 1), left(), "the last copy was deleted")
        run(storage)
        assertEquals(listOf(1, 2, 1), left(), "the last copy was deleted at a later start")
        // signed in with them here: the vault holds them now
        vault.save(VaultAccount("spike-legacy", AuthType.POSTING_KEY, postingKey = key))
        vault.save(VaultAccount("spike-other", AuthType.POSTING_KEY, postingKey = other))
        run(storage)
        assertEquals(listOf(0, 1, 0), left())
    }

    @Test
    fun aVaultThatCannotBeReadHoldsNothing() {
        run(importableRn)
        val storage = settingsAlone(rootAfterSignIns())
        store.failingReads["account.spike-master"] = SecureStoreException.Unavailable(-1)
        run(storage)
        assertTrue(LegacyFixtures.PASSWORD in storage.read("persist:root")!!, "deleted although the vault could not be read")
        assertFalse(LegacyFixtures.POSTING_ONLY in storage.read("persist:root")!!)
        store.failingReads.clear()
        run(storage)
        assertFalse(LegacyFixtures.PASSWORD in storage.read("persist:root")!!)
    }

    @Test
    fun aSignOutClearsTheAccountsFieldsInTheOldStorage() {
        run(importableRn)
        val storage = settingsAlone(rootAfterSignIns())
        LegacyMigration.forget(vault, storage, listOf("spike-master", "spike-default"))
        assertFalse(LegacyFixtures.PASSWORD in storage.read("persist:root")!!)
        assertFalse(LegacyFixtures.DEFAULT_POSTING in storage.read("persist:root")!!)
        assertTrue(LegacyFixtures.POSTING_ONLY in storage.read("persist:root")!!, "another account's")
        // an account that is not in the vault any more: gone at the next start
        val later = settingsAlone(rootAfterSignIns())
        listOf("spike-master", "spike-default").forEach(vault::remove)
        run(later)
        signInTexts.forEach { assertFalse(it in later.read("persist:root")!!) }
        assertFalse("spike-master" in vault.usernames())
    }

    /**
     * RN's storage with [root] and without the entries of [names]: accounts that are in its list only
     * (migrationHelpers.ts removes an entry before it signs the account in again).
     */
    private fun withoutEntries(vararg names: String, root: String) = MapLegacyStorage(
        importableRn.values + ("persist:root" to root) + (
            "user" to JsonArray(
                Json.parseToJsonElement(importableRn.values.getValue("user")).jsonArray.filter { it.jsonObject["username"]!!.jsonPrimitive.content !in names },
            ).toString()
            ),
    )

    @Test
    fun anAccountTheOldAppOnlyListsComesOverFromItsCopyThere() {
        val storage = withoutEntries(
            "spike-posting", "spike-default",
            root = rootListing(listed("spike-posting"), listed("spike-default", field = "username"), listed("spike-master")),
        )
        val report = run(storage)
        assertEquals(usable, report.imported.sorted())
        assertEquals(LegacyFixtures.POSTING_ONLY, vault.account("spike-posting")?.postingKey)
        assertEquals(LegacyFixtures.DEFAULT_POSTING, vault.account("spike-default")?.postingKey)
        assertEquals("spike-posting", vault.currentUsername())
        assertNoRnSecrets(storage)
        // the only account of the phone, with the lock it had
        for (entries in listOf(rnData + ("user" to "[]"), rnData - "user")) {
            val alone = KeyVault(InMemorySecureStore())
            val only = MapLegacyStorage(entries + ("persist:root" to rootListing(listed("spike-posting"))))
            run(only, target = alone)
            assertEquals(LegacyFixtures.POSTING_ONLY, alone.account("spike-posting")?.postingKey)
            assertEquals("spike-posting", alone.currentUsername())
            assertTrue(alone.pinLockEnabled())
            assertNoRnSecrets(only)
        }
    }

    /** RN writes a key added after the sign-in to the current account only, not to its place in the list. */
    @Test
    fun theCurrentAccountsCopyCountsBeforeTheOneInTheList() {
        val older = JsonObject(originalUser("spike-master").jsonObject - listOf("masterKey", "ownerKey", "activeKey", "memoKey").toSet())
        val root = rootListing(listed("spike-master"), JsonObject(mapOf("name" to JsonPrimitive("spike-master"), "local" to older)))
        run(MapLegacyStorage(rnData + ("user" to "[]") + ("persist:root" to root)))
        assertEquals(LegacyFixtures.ACTIVE, vault.account("spike-master")?.activeKey)
    }

    @Test
    fun aListedCopyTheVaultDoesNotTakeStaysWithThePinThatOpensIt() {
        // its posting key does not open, and there is no entry of any account
        val storage = MapLegacyStorage(rnData + ("user" to "[]") + ("persist:root" to rootListing(listed("spike-posting"), listed("spike-legacy"))))
        val report = run(storage)
        assertEquals(listOf("spike-posting"), report.imported)
        assertEquals(listOf("spike-legacy"), report.skipped)
        fun left() = Json.parseToJsonElement(Json.parseToJsonElement(storage.read("persist:root")!!).jsonObject["account"]!!.jsonPrimitive.content).jsonObject
        repeat(2) {
            assertEquals(originalUser("spike-legacy"), left()["otherAccounts"]!!.jsonArray.single().jsonObject["local"], "the last copy was deleted")
            assertFalse("local" in left()["currentAccount"]!!.jsonObject)
            assertTrue("encUnlockPin" in storage.read("persist:root")!!, "the PIN that opens it was deleted")
            run(storage)
        }
    }

    @Test
    fun aListedCopyAKilledStartLeftIsBroughtOverByTheNextOne() {
        for (n in 0..6) {
            val mem = InMemorySecureStore()
            val storage = MapLegacyStorage(rnData + ("user" to "[]") + ("persist:root" to rootListing(listed("spike-posting"))))
            runCatching { run(storage, target = KeyVault(DyingStore(mem, n))) }
            run(storage, target = KeyVault(mem))
            assertEquals(LegacyFixtures.POSTING_ONLY, KeyVault(mem).account("spike-posting")?.postingKey, "killed after $n writes")
            assertNoRnSecrets(storage)
        }
    }

    /** RN's current account without an entry, marked as signed out or not, beside RN's session [records]. */
    private fun currentWithoutEntry(markedOut: Boolean, records: String): MapLegacyStorage {
        val mark = JsonObject(mapOf("username" to JsonPrimitive("spike-default"), "isLoggedOut" to JsonPrimitive(markedOut)))
        val root = rootListing(listed("spike-default"), listed("spike-posting")) { JsonObject(it + ("prevLoggedInUsers" to JsonArray(listOf(mark)))) }
        return withoutEntries("spike-default", root = root).apply { values["sc_accounts"] = records }
    }

    /** A sign-out without a connection: RN takes the entry, the session record and the place in the list, and the account stays the current one. */
    @Test
    fun anAccountSignedOutInTheOldAppDoesNotComeBack() {
        val storage = currentWithoutEntry(markedOut = true, records = "[]")
        val report = run(storage)
        assertEquals(usable - "spike-default", report.imported.sorted())
        assertEquals(emptyList(), report.skipped)
        assertTrue(vault.currentUsername() in report.imported)
        assertNoRnSecrets(storage)
    }

    /** The mark alone is no proof of a sign-out: accounts in use can have it too. */
    @Test
    fun anAccountOnlyMarkedAsSignedOutInTheOldAppComesOver() {
        val record = """[{"username":"spike-default","accessToken":"stale","refreshToken":"dummy-rn-refresh","expireDate":"Thu Oct 29 2026 12:00:00 GMT+0000"}]"""
        for ((markedOut, records) in listOf(true to record, true to "{broken", false to "[]")) {
            val mem = InMemorySecureStore()
            val storage = currentWithoutEntry(markedOut, records)
            run(storage, target = KeyVault(mem))
            assertEquals(LegacyFixtures.DEFAULT_POSTING, KeyVault(mem).account("spike-default")?.postingKey, "$markedOut $records")
            assertEquals("spike-default", KeyVault(mem).currentUsername())
            assertFalse("\\\"local\\\"" in storage.read("persist:root")!!)
        }
    }

    /** Only signing the last account out, or removing all of them, leaves RN without a current account. */
    @Test
    fun theOldAppsListCountsOnlyWhileSomebodyIsSignedIn() {
        val storage = MapLegacyStorage(rnData + ("user" to "[]") + ("persist:root" to rootListing(JsonObject(emptyMap()), listed("spike-default"))))
        run(storage)
        assertTrue(vault.usernames().isEmpty() && vault.legacyImported())
        assertNoRnSecrets(storage)
    }

    @Test
    fun aListThatCannotBeReadIsNotTakenForAnEmptyOne() {
        for (root in listOf("{broken", """{"account":"{broken"}""")) {
            val storage = MapLegacyStorage(mapOf("user" to "[]", "persist:root" to root))
            assertFailsWith<LegacyImportError.Malformed>(root) { run(storage) }
            assertFalse(vault.legacyImported())
            assertEquals(mapOf("user" to "[]", "persist:root" to root), storage.values)
        }
    }

    /** A copy in the list goes with its account's entry, whether it opens or not. */
    @Test
    fun aCopyThatDoesNotOpenGoesOnceItsAccountCameOverFromItsEntry() {
        val old = JsonObject(mapOf("name" to JsonPrimitive("spike-posting"), "local" to JsonObject(originalUser("spike-legacy").jsonObject + ("username" to JsonPrimitive("spike-posting")))))
        val storage = MapLegacyStorage(importableRn.values + ("persist:root" to rootListing(listed("spike-default"), old)))
        // the cleanup is cut off between the entries and the list
        val stopped = object : LegacyStorage by storage {
            override fun write(key: String, value: String) = throw LegacyImportError.StorageUnreadable()
        }
        assertEquals(usable, run(stopped).imported.sorted())
        assertNull(storage.read("user"))
        assertTrue("\\\"local\\\"" in storage.read("persist:root")!!)
        assertTrue(run(storage).rnSecretsRemoved)
        assertNoRnSecrets(storage)
    }

    @Test
    fun aListedAccountWithoutASecretIsNoAccountToBringOver() {
        val empty = JsonObject(
            mapOf(
                "name" to JsonPrimitive("spike-other"),
                "local" to JsonObject(listOf("masterKey", "postingKey", "activeKey", "memoKey", "accessToken").associateWith { JsonPrimitive("") } + ("authType" to JsonPrimitive("postingKey"))),
            ),
        )
        val storage = MapLegacyStorage(importableRn.values + ("persist:root" to rootListing(listed("spike-posting"), empty)))
        val report = run(storage)
        assertEquals(usable, report.imported.sorted())
        assertEquals(emptyList(), report.skipped, "asked to sign in again")
        // and a phone that only has such an account has nothing to bring over
        val none = run(MapLegacyStorage(rnData + ("user" to "[]") + ("persist:root" to rootListing(empty))), target = KeyVault(InMemorySecureStore()))
        assertTrue(none.imported.isEmpty() && none.skipped.isEmpty())
    }

    @Test
    fun aFinishedImportTakesNoAccountFromTheList() {
        val storage = withoutEntries("spike-default", root = rootListing(listed("spike-posting"), listed("spike-default")))
        run(importableRn)
        vault.remove("spike-default")
        val before = vault.accounts()
        val report = run(storage)
        assertTrue(report.alreadyDone && report.imported.isEmpty() && report.skipped.isEmpty())
        assertEquals(before, vault.accounts())
    }

    /** The old settings can be large, and every start waits for this run: once the import is done it reads them for the cleanup only. */
    @Test
    fun aLaterStartReadsTheOldSettingsOnce() {
        val storage = importableRn
        run(storage)
        var reads = 0
        val counting = object : LegacyStorage by storage {
            override fun read(key: String) = storage.read(key).also { if (key == "persist:root") reads++ }
        }
        assertTrue(run(counting).alreadyDone)
        assertEquals(1, reads)
    }

    @Test
    fun anOwnerOnlyAccountKeepsItsRnEntry() {
        // there is no account here that could take its owner key, so the RN entry is the only copy: it stays, with the PIN it opens with
        run()
        assertTrue("spike-owner" in rnUsers(), "the owner-only account's RN entry was deleted")
        assertEquals(originalUser("spike-owner"), rnUser("spike-owner"))
        assertTrue(rn.read("persist:root")!!.contains("encUnlockPin"), "the PIN that opens it was deleted")
    }

    @Test
    fun anUnreadableAccountKeepsItsRnEntry() {
        run()
        assertTrue("spike-legacy" in rnUsers(), "the unreadable account's RN entry was deleted")
        assertEquals(originalUser("spike-legacy"), rnUser("spike-legacy"))
    }

    @Test
    fun importedAccountsLeaveTheRnStoreAndKeptOnesSurviveLaterRuns() {
        run()
        assertEquals(listOf("spike-legacy", "spike-owner"), rnUsers().sorted())
        assertNull(rn.read("auth"))
        // a later launch (marked done) cleans again but never the entries kept above
        run()
        assertEquals(listOf("spike-legacy", "spike-owner"), rnUsers().sorted())
    }

    /** After a wipe nothing of the old accounts stays or comes back: a cleaning that was refused is made up for, entries held back included. */
    @Test
    fun theStartAfterAWipeFinishesItsCleaning() {
        run()
        assertEquals(listOf("spike-legacy", "spike-owner"), rnUsers().sorted())
        rn.unreadable = true
        PinLock(vault, PIN_ITERATIONS).apply { afterWipe = { LegacyCleanup.scrub(rn) } }.wipeAll()
        assertTrue(run(target = KeyVault(store)).alreadyDone)
        rn.unreadable = false
        assertEquals(listOf("spike-legacy", "spike-owner"), rnUsers().sorted(), "nothing could be cleaned yet")
        val report = run(target = KeyVault(store))
        assertTrue(report.alreadyDone && report.rnSecretsRemoved)
        assertNoRnSecrets(rn)
        assertTrue(vault.usernames().isEmpty())
        // done: the next start has nothing to clean
        assertFalse(run(target = KeyVault(store)).rnSecretsRemoved)
    }

    @Test
    fun anRnStoreThatNoLongerOpensAfterTheMarkIsLeftWhole() {
        vault.markLegacyImported()
        val report = run(pinKey = "not-the-pin-key")
        assertTrue(report.alreadyDone)
        assertFalse(report.rnSecretsRemoved)
        assertEquals(LegacyFixtures.USERS, rn.read("user"))
        assertEquals(LegacyFixtures.PERSIST_ROOT, rn.read("persist:root"))
    }

    @Test
    fun theRnRefreshTokenAndExpiryComeAlong() {
        // RN setSCAccount: plain JSON, expireDate is Date.toString(); its accessToken is stale after a refresh
        val sc = """[{"username":"spike-signer","accessToken":"stale","refreshToken":"dummy-rn-refresh",""" +
            """"expireDate":"Thu Oct 29 2026 12:00:00 GMT+0000 (Coordinated Universal Time)"},""" +
            """{"username":"spike-posting","accessToken":"stale","refreshToken":"dummy-rn-refresh-2","expireDate":"Thu Oct 29 2026 17:30:00 GMT+0530"}]"""
        val report = run(storage = MapLegacyStorage(rnData + ("sc_accounts" to sc)))
        assertTrue("spike-signer" in report.imported)
        val sessions = com.ecency.core.auth.VaultAccountStore(vault, store)
        assertEquals(
            com.ecency.core.auth.TokenSession("spike-signer", "dummy-hivesigner-access-token", "dummy-rn-refresh", NOON_UTC),
            sessions.session("spike-signer"),
        )
        assertEquals(
            com.ecency.core.auth.TokenSession("spike-posting", "dummy-ecency-token-2", "dummy-rn-refresh-2", NOON_UTC),
            sessions.session("spike-posting"),
        )
        // a key account without an RN session is marked expired, so its first renewal signs a new one
        assertEquals(com.ecency.core.auth.TokenSession("spike-master", "dummy-ecency-token", null, 1), sessions.session("spike-master"))
        // a HiveSigner account without one keeps its token as it is: nothing could renew it
        val signerOnly = InMemorySecureStore()
        run(storage = MapLegacyStorage(rnData), target = KeyVault(signerOnly))
        assertEquals(
            com.ecency.core.auth.TokenSession("spike-signer", "dummy-hivesigner-access-token", null, 0),
            com.ecency.core.auth.VaultAccountStore(KeyVault(signerOnly), signerOnly).session("spike-signer"),
        )
    }

    /** RN data of one account it stored without an access token ([rnUserWithoutToken]), with its HiveSigner session. */
    private fun rnWithoutToken(refreshToken: String? = "dummy-rn-refresh", change: (Map<String, JsonElement>) -> Map<String, JsonElement> = { it }) =
        MapLegacyStorage(
            mapOf(
                "persist:root" to rootListing(listed("spike-default")),
                "user" to JsonArray(listOf(JsonObject(change(rnUserWithoutToken("spike-default"))))).toString(),
                "sc_accounts" to if (refreshToken == null) "[]" else
                    """[{"username":"spike-default","accessToken":"stale","refreshToken":"$refreshToken","expireDate":"Thu Oct 29 2026 12:00:00 GMT+0000"}]""",
            ),
        )

    private fun assertNoRnSecrets(storage: LegacyStorage) {
        assertNull(storage.read("user"))
        assertNull(storage.read("sc_accounts"))
        val root = storage.read("persist:root")!!
        assertFalse("encUnlockPin" in root || "\\\"pin\\\"" in root || "\\\"local\\\"" in root, "a PIN or key copy stayed")
    }

    @Test
    fun anAccountRnHadNoTokenForLeavesTheRnStoreOnceItsKeysMoved() {
        val storage = rnWithoutToken()
        val report = run(storage)
        assertEquals(listOf("spike-default"), report.imported)
        assertEquals(LegacyFixtures.DEFAULT_POSTING, vault.account("spike-default")!!.postingKey)
        assertEquals(emptyMap(), report.unreadable)
        assertNoRnSecrets(storage)
        // its RN session comes along: the only way to a new one for an account whose keys sign none
        assertEquals("dummy-rn-refresh", sessions().session("spike-default")?.refreshToken)
        assertEquals(NOON_UTC, sessions().session("spike-default")?.expiresAtMillis)
        run(storage)
        assertEquals(listOf("spike-default"), vault.usernames())
    }

    @Test
    fun anEntryHeldBackForItsMissingTokenGoesAtTheNextStart() {
        // the keys in the vault, the entry held back, a session signed since
        val stored = VaultAccount("spike-default", AuthType.POSTING_KEY, postingKey = LegacyFixtures.DEFAULT_POSTING, accessToken = "signed-since")
        vault.save(stored)
        sessions().saveSession(com.ecency.core.auth.TokenSession("spike-default", "signed-since", "refresh-since", 5))
        store.putString("legacy.kept", """["spike-default"]""")
        vault.markLegacyImported()
        val storage = rnWithoutToken()
        val report = run(storage)
        assertTrue(report.alreadyDone)
        assertEquals(emptyList(), report.imported)
        assertNoRnSecrets(storage)
        assertEquals(stored, vault.account("spike-default"))
        assertEquals(com.ecency.core.auth.TokenSession("spike-default", "signed-since", "refresh-since", 5), sessions().session("spike-default"))
        assertEquals("[]", keptList())
    }

    @Test
    fun theSessionOfAnEntryComesAlongBeforeTheEntryGoes() {
        vault.save(VaultAccount("spike-default", AuthType.POSTING_KEY, postingKey = LegacyFixtures.DEFAULT_POSTING))
        store.putString("legacy.kept", """["spike-default"]""")
        vault.markLegacyImported()
        // the vault does not take it: the RN entry stays for the next start
        val storage = rnWithoutToken()
        run(storage, target = KeyVault(DyingStore(store, 0)))
        assertEquals(listOf("spike-default"), rnUsers(storage))
        assertNull(sessions().session("spike-default"))
        run(storage)
        assertEquals("dummy-rn-refresh", sessions().session("spike-default")?.refreshToken)
        assertNoRnSecrets(storage)
    }

    @Test
    fun anAccountWithNeitherATokenNorAKeyStaysInTheRnStore() {
        val storage = rnWithoutToken { it + ("postingKey" to JsonPrimitive(RN_EMPTY_FIELD)) }
        val report = run(storage)
        assertEquals(listOf("spike-default"), report.skipped)
        assertEquals(listOf("spike-default"), rnUsers(storage))
        assertTrue(vault.usernames().isEmpty())
    }

    private fun sessions() = com.ecency.core.auth.VaultAccountStore(vault, store)

    @Test
    fun aUserEntryThatIsNotAnAccountIsKeptInTheRnStore() {
        val storage = MapLegacyStorage(rnData + ("user" to "[42," + LegacyFixtures.USERS.removePrefix("[")))
        assertEquals(usable, run(storage = storage).imported.sorted())
        val left = Json.parseToJsonElement(storage.read("user")!!).jsonArray
        assertTrue(left.any { it.toString() == "42" }, "the entry nothing could read was deleted")
        assertTrue(storage.read("persist:root")!!.contains("encUnlockPin"))
    }

    @Test
    fun aKeptEntryThatReadsLaterIsImportedBeforeItsRnCopyGoes() {
        // a build without DEFAULT_PIN cannot read spike-default: imported elsewhere, its entry is kept
        run(defaultPin = null)
        assertNull(vault.account("spike-default"))
        assertTrue("spike-default" in rnUsers())
        // a later build reads it: into the vault first, checked, and only then out of the RN storage
        val again = run()
        assertEquals(LegacyFixtures.DEFAULT_POSTING, vault.account("spike-default")?.postingKey, "a newly readable entry never reached the vault")
        assertEquals(listOf("spike-default"), again.imported)
        assertEquals(listOf("spike-legacy", "spike-owner"), rnUsers().sorted())
    }

    @Test
    fun aKeptEntryThatReadsLaterStaysWhenTheVaultWriteFails() {
        run(defaultPin = null)
        assertTrue("spike-default" in rnUsers())
        run(target = KeyVault(DyingStore(store, 0)))
        assertNull(vault.account("spike-default"))
        assertTrue("spike-default" in rnUsers(), "deleted although the vault never took it")
        assertEquals(originalUser("spike-default"), rnUser("spike-default"))
    }

    @Test
    fun aMalformedScAccountsListDoesNotBlockTheImport() {
        assertEquals(usable, run(storage = MapLegacyStorage(rnData + ("sc_accounts" to "{broken"))).imported.sorted())
        assertNull(com.ecency.core.auth.VaultAccountStore(vault, store).session("spike-signer")!!.refreshToken)
    }

    @Test
    fun anRnMasterAccountThatLacksAKeyGetsItDerivedFromThePasswordWhichIsNotKept() {
        // the same RN data, but the master account's active and memo keys cannot be read
        val users = kotlinx.serialization.json.Json.parseToJsonElement(LegacyFixtures.USERS) as kotlinx.serialization.json.JsonArray
        val withoutTwoKeys = kotlinx.serialization.json.JsonArray(users.map { u ->
            val o = u as kotlinx.serialization.json.JsonObject
            if ((o["username"] as? kotlinx.serialization.json.JsonPrimitive)?.content == "spike-master") kotlinx.serialization.json.JsonObject(o - "activeKey" - "memoKey") else o
        }).toString()
        val broken = MapLegacyStorage(mapOf("persist:root" to LegacyFixtures.PERSIST_ROOT, "user" to withoutTwoKeys))
        run(storage = broken)
        val master = vault.account("spike-master")!!
        assertEquals(LegacyFixtures.POSTING, master.postingKey, "a key RN stored is kept as it is")
        assertEquals(LegacyFixtures.ACTIVE, master.activeKey, "derived from the password")
        assertEquals(LegacyFixtures.MEMO, master.memoKey)
        assertTrue(store.entries.values.none { LegacyFixtures.PASSWORD in it.decodeToString() })
    }

    // the vault's "legacy.kept" list, as the migration writes it
    private fun keptList(s: InMemorySecureStore = store) = s.getString("legacy.kept")

    @Test
    fun anUnreadableKeptListDeletesNothing() {
        for (broken in listOf("{broken", "42", "[{\"a\":1}]")) {
            val mem = InMemorySecureStore()
            val storage = MapLegacyStorage(rnData)
            // spike-default is kept: this build cannot read it
            run(storage = storage, target = KeyVault(mem), defaultPin = null)
            assertTrue("spike-default" in rnUsers(storage))
            mem.putString("legacy.kept", broken)
            // a later build reads it, but cannot tell which entries were kept
            run(storage = storage, target = KeyVault(mem))
            assertTrue("spike-default" in rnUsers(storage), "deleted although the kept list could not be read ($broken)")
            assertEquals(originalUser("spike-default"), rnUser("spike-default", storage))
            assertEquals(broken, mem.getString("legacy.kept"), "the unreadable list is left for the next run")
        }
    }

    @Test
    fun aKeptListThatFailsToReadDeletesNothing() {
        val mem = InMemorySecureStore()
        val storage = MapLegacyStorage(rnData)
        run(storage = storage, target = KeyVault(mem), defaultPin = null)
        val failing = object : SecureStore by mem {
            override fun get(name: String): ByteArray? =
                if (name == "legacy.kept") throw com.ecency.core.secure.SecureStoreException.Corrupted(name) else mem.get(name)
            override fun getString(name: String): String? = get(name)?.decodeToString()
        }
        run(storage = storage, target = KeyVault(failing))
        assertTrue("spike-default" in rnUsers(storage), "deleted although the kept list could not be read")
        assertEquals(originalUser("spike-default"), rnUser("spike-default", storage))
    }

    @Test
    fun killedAtEveryWriteOfALaterRunNeverDropsAnEntryTheVaultLacks() {
        for (n in 0..6) {
            val mem = InMemorySecureStore()
            val storage = MapLegacyStorage(rnData)
            run(storage = storage, target = KeyVault(mem), defaultPin = null)
            runCatching { run(storage = storage, target = KeyVault(DyingStore(mem, n))) }
            if (KeyVault(mem).account("spike-default")?.postingKey != LegacyFixtures.DEFAULT_POSTING) {
                assertTrue("spike-default" in rnUsers(storage), "RN entry deleted before the vault held it ($n)")
            }
            run(storage = storage, target = KeyVault(mem))
            assertEquals(LegacyFixtures.DEFAULT_POSTING, KeyVault(mem).account("spike-default")?.postingKey, "killed after $n writes")
            assertEquals(listOf("spike-legacy", "spike-owner"), rnUsers(storage).sorted(), "only the kept RN entries stay ($n)")
        }
    }

    @Test
    fun killedAtEveryWriteOfTheFirstRunNeverDropsAnEntryWhoseKeysTheVaultDoesNotHold() {
        // signed in natively before the import with another key: the vault's wins, so the RN entry must stay
        val native = VaultAccount("spike-master", AuthType.POSTING_KEY, postingKey = "dummy-native-wif")
        for (n in 0..20) {
            val mem = InMemorySecureStore()
            KeyVault(mem).save(native)
            val storage = MapLegacyStorage(rnData)
            runCatching { run(storage = storage, target = KeyVault(DyingStore(mem, n))) }
            assertTrue("spike-master" in rnUsers(storage), "RN entry deleted by the killed run ($n)")
            run(storage = storage, target = KeyVault(mem))
            assertEquals(native.copy(keysToCheck = listOf(LegacyFixtures.OWNER), keptByRn = true), KeyVault(mem).account("spike-master"))
            assertTrue("spike-master" in rnUsers(storage), "RN entry deleted after a kill at write $n")
            assertEquals(originalUser("spike-master"), rnUser("spike-master", storage))
        }
    }

    @Test
    fun aSignedOutAccountIsNotImportedAgainAndItsRnEntryGoes() {
        vault.save(VaultAccount("spike-master", AuthType.POSTING_KEY, postingKey = "dummy-native-wif"))
        run()
        assertTrue("spike-master" in rnUsers(), "kept: its RN keys differ from the vault's")
        // the user signs it out in the app
        LegacyMigration.forget(vault, rn, listOf("spike-master"))
        vault.remove("spike-master")
        assertFalse("spike-master" in rnUsers(), "the signed-out account's RN entry stayed")
        run()
        assertNull(vault.account("spike-master"), "a signed-out account came back")
        assertEquals(listOf("spike-legacy", "spike-owner"), rnUsers().sorted())
        assertFalse("spike-master" in keptList().orEmpty())
    }

    @Test
    fun aSignOutWhoseRnScrubFailedIsStillNotUndone() {
        vault.save(VaultAccount("spike-master", AuthType.POSTING_KEY, postingKey = "dummy-native-wif"))
        run()
        // RN storage cannot be written at the sign-out (or the app dies right after the vault write)
        val stuck = object : LegacyStorage by rn {
            override fun write(key: String, value: String) = throw LegacyImportError.StorageUnreadable()
            override fun remove(key: String) = throw LegacyImportError.StorageUnreadable()
        }
        LegacyMigration.forget(vault, stuck, listOf("spike-master"))
        vault.remove("spike-master")
        assertTrue("spike-master" in rnUsers())
        run()
        assertNull(vault.account("spike-master"), "a signed-out account came back")
        assertFalse("spike-master" in rnUsers(), "the next run scrubs what the sign-out could not")
    }

    @Test
    fun aSignOutWhoseVaultRecordFailedIsStillNotUndone() {
        vault.save(VaultAccount("spike-master", AuthType.POSTING_KEY, postingKey = "dummy-native-wif"))
        run()
        // the vault refuses the record: the RN entry goes at once instead
        LegacyMigration.forget(KeyVault(DyingStore(store, 0)), rn, listOf("spike-master"))
        vault.remove("spike-master")
        run()
        assertNull(vault.account("spike-master"), "a signed-out account came back")
    }

    @Test
    fun aSignOutThatCanRecordNothingFailsBeforeAnythingGoes() {
        vault.save(VaultAccount("spike-master", AuthType.POSTING_KEY, postingKey = "dummy-native-wif"))
        run()
        val stuck = object : LegacyStorage by rn {
            override fun write(key: String, value: String) = throw LegacyImportError.StorageUnreadable()
        }
        assertFailsWith<Exception> { LegacyMigration.forget(KeyVault(DyingStore(store, 0)), stuck, listOf("spike-master")) }
        assertEquals(originalUser("spike-master"), rnUser("spike-master"))
    }

    /** #3609: a corrupted removal list and unreadable RN storage no longer refuse the sign-out, and the account stays out. */
    @Test
    fun aSignOutWithACorruptedListAndUnreadableRnStorageStillGoesAndStaysOut() {
        vault.save(VaultAccount("spike-master", AuthType.POSTING_KEY, postingKey = "dummy-native-wif"))
        run()
        store.putString("legacy.removed", "{corrupted")
        val stuck = object : LegacyStorage by rn {
            override fun write(key: String, value: String) = throw LegacyImportError.StorageUnreadable()
        }
        LegacyMigration.forget(vault, stuck, listOf("spike-master"))
        vault.remove("spike-master")
        run()
        assertNull(vault.account("spike-master"), "a signed-out account came back while the list is corrupted")
        // the list reads again later (rewritten, restored): the removal is still honoured
        store.putString("legacy.removed", "[]")
        run()
        assertNull(vault.account("spike-master"), "a signed-out account came back once the list read again")
    }

    /** What the RN app keeps beside the keys: settings of the phone, and names, texts and answers of [who]. */
    private fun rnWithTexts(vararg who: String): MapLegacyStorage {
        fun obj(e: Map<String, JsonElement>) = JsonObject(e)
        fun text(s: String) = JsonPrimitive(s)
        fun each(entry: (String) -> Pair<String, JsonElement>) = obj(who.associate(entry))
        val root = Json.parseToJsonElement(LegacyFixtures.PERSIST_ROOT).jsonObject
        val account = Json.parseToJsonElement(root.getValue("account").jsonPrimitive.content).jsonObject
        val cache = obj(
            mapOf(
                "draftsCollection" to obj(who.flatMap { n -> listOf("DEFAULT_USER_DRAFT_ID_$n" to n, "server-draft-of-$n-1" to n) }.associate { (id, n) -> id to obj(mapOf("author" to text(n), "body" to text("a text"))) }),
                "replyCache" to each { "someone/post-$it" to obj(mapOf("author" to text(it), "body" to text("a reply"))) },
                "pollVotesCollection" to each { "someone/poll-$it" to obj(mapOf("username" to text(it))) },
                "proposalsVoteMeta" to each { "342_$it" to obj(mapOf("processed" to JsonPrimitive(true))) },
                "pointActivities" to JsonArray(who.map { JsonArray(listOf(text("act-of-$it"), obj(mapOf("username" to text(it))))) }),
                "lastUpdate" to obj(mapOf("postPath" to text("DEFAULT_USER_DRAFT_ID_${who.last()}"), "type" to text("draft"))),
            ),
        )
        val editor = obj(
            mapOf(
                "beneficiariesMap" to obj(who.flatMap { listOf("DEFAULT_USER_DRAFT_ID_$it", "server-draft-of-$it-1") }.associateWith { JsonArray(emptyList()) }),
                "caretMap" to each { "DEFAULT_USER_DRAFT_ID_$it" to JsonPrimitive(3) },
                "defaultRewardType" to text("sp"),
            ),
        )
        val listed = JsonObject(account + ("prevLoggedInUsers" to JsonArray(who.map { obj(mapOf("username" to text(it), "isLoggedOut" to JsonPrimitive(false))) })))
        val more = mapOf(
            "account" to listed, "cache" to cache, "editor" to editor, "wallet" to obj(mapOf("username" to text(who.last()))),
            "walkthrough" to obj(mapOf("walkthroughMap" to JsonArray(listOf(JsonArray(listOf(JsonPrimitive(2), obj(mapOf("isShown" to JsonPrimitive(true))))))))),
        )
        val queries = who.map { obj(mapOf("queryKey" to JsonArray(listOf(text("accounts"), text("full"), text(it))), "state" to text("cached"))) }
        val marks = who.flatMap { listOf("waves_onboarding_$it" to "{}", "first_publish_digest_$it" to "{}") }
        return MapLegacyStorage(
            rnData + marks + mapOf(
                "persist:root" to JsonObject(root + more.mapValues { text(it.value.toString()) }).toString(),
                "settings" to """{"server":"https://rpc.mine.example"}""", "locale_auto_detected" to "1",
                "draft" to JsonArray(who.map { obj(mapOf("username" to text(it), "body" to text("an old text"))) }).toString(),
                "pendingAccountPurchaseMeta" to """{"username":"${who.last()}","email":"mail@author.example","referral":""}""",
                "REACT_QUERY_OFFLINE_CACHE" to obj(mapOf("clientState" to obj(mapOf("queries" to JsonArray(queries), "mutations" to JsonArray(emptyList()))))).toString(),
            ),
        )
    }

    /** Everything stored that names [who], by its key. */
    private fun MapLegacyStorage.naming(who: String) = values.filterValues { who in it }.keys + values.keys.filter { who in it }

    @Test
    fun aWipeLeavesNoNameAndNoTextOfTheOldApp() {
        val rn = rnWithTexts("spike-posting", "spike-master")
        run(storage = rn)
        val settings = LegacySettingsReader.read(rn)
        assertEquals("sp", settings?.defaultReward)
        assertEquals(setOf(2), settings?.walkthroughShown)
        // the start after the wipe cleans what the wipe could not
        rn.unreadable = true
        PinLock(vault, PIN_ITERATIONS).apply { afterWipe = { LegacyCleanup.wipe(rn) } }.wipeAll()
        run(storage = rn, target = KeyVault(store))
        rn.unreadable = false
        assertEquals(emptyList(), KeyVault(store).usernames(), "the wipe went ahead")
        assertTrue(KeyVault(store).cleaningDue())
        run(storage = rn, target = KeyVault(store))
        assertFalse(KeyVault(store).cleaningDue())
        assertEquals(setOf("persist:root", "settings", "locale_auto_detected"), rn.values.keys, "what the old app's storage still has")
        assertEquals(emptySet(), rn.naming("spike-") + rn.naming("someone") + rn.naming("a text"))
        // the settings of the phone may still have to come over
        assertEquals(settings, LegacySettingsReader.read(rn))
    }

    @Test
    fun aSignOutTakesTheAccountsOwnTextsAndNothingOfAnother() {
        val rn = rnWithTexts("spike-posting", "spike-master")
        run(storage = rn)
        val alone = rnWithTexts("spike-posting").also { run(storage = it, target = KeyVault(InMemorySecureStore())) }
        LegacyMigration.forget(vault, rn, listOf("spike-master"))
        vault.remove("spike-master")
        assertEquals(emptySet(), rn.naming("spike-master"), "the account is still named")
        fun part(storage: MapLegacyStorage, name: String) =
            Json.parseToJsonElement(storage.values.getValue("persist:root")).jsonObject.getValue(name).jsonPrimitive.content.let(Json::parseToJsonElement)
        // the other account has all it had, and so has the phone
        val cache = JsonObject(part(rn, "cache").jsonObject - "lastUpdate")
        assertEquals(JsonObject(part(alone, "cache").jsonObject - "lastUpdate"), cache)
        listOf("editor", "walkthrough", "application").forEach { assertEquals(part(alone, it), part(rn, it), it) }
        assertEquals("spike-posting", part(rn, "account").jsonObject.getValue("currentAccount").jsonObject.getValue("name").jsonPrimitive.content)
        listOf("draft", "settings", "locale_auto_detected", "waves_onboarding_spike-posting").forEach { assertEquals(alone.values[it], rn.values[it], it) }
        // the answers the old app had cached are nobody's text, and it asks for them again
        assertFalse("REACT_QUERY_OFFLINE_CACHE" in rn.values)
        // the one RN had open: the next one of its list takes the place, as at a sign-out there
        LegacyMigration.forget(vault, rn, listOf("spike-posting"))
        assertEquals(emptySet(), rn.naming("spike-posting"))
        assertEquals(JsonObject(emptyMap()), part(rn, "account").jsonObject.getValue("currentAccount"))
    }

    @Test
    fun aSignOutLeavesTheListReadableForAnAccountThatStillWaits() {
        // its posting key does not open, so its copy in the list is the only one; RN's list knows the one before it by its username alone
        val root = rootListing(listed("spike-posting"), listed("spike-signer", field = "username", local = false), listed("spike-legacy"))
        val rn = MapLegacyStorage(rnData + ("user" to "[]") + ("persist:root" to root))
        assertEquals(listOf("spike-legacy"), run(storage = rn).skipped)
        LegacyMigration.forget(vault, rn, listOf("spike-posting"))
        vault.remove("spike-posting")
        fun account() = Json.parseToJsonElement(Json.parseToJsonElement(rn.read("persist:root")!!).jsonObject["account"]!!.jsonPrimitive.content).jsonObject
        repeat(2) {
            run(storage = rn)
            assertEquals(originalUser("spike-legacy"), account()["otherAccounts"]!!.jsonArray.last().jsonObject["local"], "the last copy was deleted")
            assertTrue("spike-legacy" in keptList().orEmpty())
        }
        assertEquals("spike-signer", account()["currentAccount"]!!.jsonObject["name"]?.jsonPrimitive?.content)
    }

    @Test
    fun cachedAnswersThatCannotBeReadGoAtASignOut() {
        val rn = rnWithTexts("spike-posting", "spike-master")
        run(storage = rn)
        var writes = 0
        val large = object : LegacyStorage by rn {
            override fun read(key: String) = if (key == "REACT_QUERY_OFFLINE_CACHE" && key in rn.values) throw LegacyImportError.StorageUnreadable() else rn.read(key)
            override fun write(key: String, value: String) = rn.write(key, value).also { writes++ }
        }
        LegacyMigration.forget(vault, large, listOf("spike-master"))
        vault.remove("spike-master")
        assertFalse("REACT_QUERY_OFFLINE_CACHE" in rn.values)
        writes = 0
        run(storage = large)
        assertEquals(0, writes, "it is done")
        assertEquals(emptySet(), rn.naming("spike-master"))
    }

    @Test
    fun theOldAppsTextsOfAnAccountStayUntilTheImportIsDone() {
        val rn = rnWithTexts("spike-posting", "spike-master")
        // signed in by hand while the import does not work, then signed out
        assertFailsWith<LegacyImportError> { run(storage = rn, pinKey = "not-the-pin-key") }
        // its keys go at once, as ever
        val before = rn.naming("spike-master") - "user"
        LegacyMigration.forget(vault, rn, listOf("spike-master"))
        assertEquals(before, rn.naming("spike-master"))
        assertTrue("a text" in rn.values.getValue("persist:root"))
        run(storage = rn)
        assertEquals(listOf("spike-posting"), vault.usernames().filter { it in listOf("spike-posting", "spike-master") })
        assertEquals(emptySet(), rn.naming("spike-master"))
        assertTrue(rn.naming("spike-posting").containsAll(listOf("persist:root", "draft")))
    }

    @Test
    fun aSignOutGoesOnWhenTheOldAppsTextsCannotBeDeleted() {
        val rn = rnWithTexts("spike-posting", "spike-master")
        run(storage = rn)
        val stuck = object : LegacyStorage by rn {
            override fun write(key: String, value: String) = throw LegacyImportError.StorageUnreadable()
            override fun remove(key: String) = throw LegacyImportError.StorageUnreadable()
        }
        LegacyMigration.forget(vault, stuck, listOf("spike-master"))
        vault.remove("spike-master")
        run(storage = stuck)
        assertTrue(rn.naming("spike-master").isNotEmpty())
        // the first start that can do it makes up for it, once
        run(storage = rn)
        assertEquals(emptySet(), rn.naming("spike-master"))
        val left = rn.values.toMap()
        run(storage = rn)
        assertEquals(left, rn.values.toMap())
    }

    @Test
    fun anAccountSignedOutBeforeTheImportIsNotImported() {
        // signed in natively while the RN data could not be opened yet, then signed out
        vault.save(VaultAccount("spike-posting", AuthType.POSTING_KEY, postingKey = "dummy-native-wif"))
        val locked = MapLegacyStorage(rnData).apply { unreadable = true }
        LegacyMigration.forget(vault, locked, listOf("spike-posting"))
        vault.remove("spike-posting")
        locked.unreadable = false
        run(storage = locked)
        assertNull(vault.account("spike-posting"), "a signed-out account came back")
        assertFalse("spike-posting" in rnUsers(locked))
    }
}
