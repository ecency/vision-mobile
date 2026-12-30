package com.ecency.core.legacy

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Whether [value], the [field] of the account [name], is held elsewhere. A doubt is a no: nothing is deleted on one. */
typealias HeldElsewhere = (name: String, field: String, value: String) -> Boolean

/**
 * Deletes the key-bearing parts of the RN app's storage once the vault holds the accounts.
 * [LegacyMigration.run] calls it only after a verified migration; it never touches anything else
 * (settings, drafts, cache stay for later imports).
 *
 * Removed: copies that RN does not read ([LegacyStorage.hasStaleCopies]), "user" (PIN-encrypted keys and tokens), "sc_accounts" (HiveSigner tokens), "auth" (unsalted
 * PIN hash), and inside "persist:root" the encrypted app and unlock PINs (`application.pin`,
 * `application.encUnlockPin`), every account's `local` copy of its encrypted keys and the fields of
 * [SIGN_IN_FIELDS].
 *
 * `keep` (the migration) names accounts whose RN secrets have no other copy (not imported, or imported without some
 * of them): their entries in "user" and "sc_accounts" and their `local` copies stay, and so do entries without a
 * username (nothing could read them) and, while any entry or copy stays, the PINs that open them. A sign-in field goes,
 * for any account, once `held` says so. Null (the PIN wipe) removes all of it.
 */
object LegacyCleanup {
    private val SECRET_KEYS = listOf("user", "sc_accounts", "auth")

    /** Every value with secrets in it. */
    internal val KEYS: List<String> get() = SECRET_KEYS + ROOT

    /** Lists of per-account entries, keyed by "username". */
    private val ACCOUNT_LISTS = setOf("user", "sc_accounts")
    private val PIN_FIELDS = listOf("pin", "encUnlockPin")
    /** An account object's copy of its "user" entry. */
    private const val COPY = "local"
    /** The fields of an account object that the vault takes over. */
    private val SIGN_IN_FIELDS = listOf("password", TOKEN)
    internal const val TOKEN = "accessToken"
    private val json = Json { ignoreUnknownKeys = true }

    /** True when the storage still holds any of the secrets [scrub] removes. */
    @Throws(LegacyImportError::class)
    fun hasSecrets(storage: LegacyStorage, keep: Set<String>? = null, held: HeldElsewhere = { _, _, _ -> false }): Boolean =
        storage.hasStaleCopies() || SECRET_KEYS.any { key -> storage.read(key)?.let { scrubbed(key, it, keep) != it } == true } ||
            storage.read(ROOT)?.let { scrubbedRoot(it, pinsNeeded(storage, keep), scrubbedAccount(keep, held)) != it } == true

    /** @return true when anything was removed. */
    @Throws(LegacyImportError::class)
    fun scrub(storage: LegacyStorage, keep: Set<String>? = null, held: HeldElsewhere = { _, _, _ -> false }): Boolean {
        var changed = false
        // whole stale copies first (README "In-place upgrade from RN 3.x"): nothing reads them
        if (storage.hasStaleCopies()) {
            storage.removeStaleCopies()
            changed = true
        }
        for (key in SECRET_KEYS) {
            val raw = storage.read(key) ?: continue
            val left = scrubbed(key, raw, keep)
            if (left == raw) continue
            if (left == null) storage.remove(key) else storage.write(key, left)
            changed = true
        }
        val root = storage.read(ROOT) ?: return changed
        val scrubbed = scrubbedRoot(root, pinsNeeded(storage, keep), scrubbedAccount(keep, held))
        when {
            scrubbed == null -> storage.remove(ROOT) // unparsable: cannot keep the safe parts
            scrubbed != root -> storage.write(ROOT, scrubbed)
            else -> return changed
        }
        return true
    }

    /**
     * Deletes only the RN entries of [names] (accounts the user removed in the app): theirs in "user" and
     * "sc_accounts", their `local` copies and sign-in fields. The PINs and everything else stay.
     */
    @Throws(LegacyImportError::class)
    fun forget(storage: LegacyStorage, names: Set<String>) {
        for (key in ACCOUNT_LISTS) {
            val raw = storage.read(key) ?: continue
            val list = runCatching { json.parseToJsonElement(raw) as JsonArray }.getOrNull() ?: continue
            val left = list.filter { e -> text(e, "username")?.let { it in names } != true }
            if (left.size != list.size) storage.write(key, JsonArray(left).toString())
        }
        val root = storage.read(ROOT) ?: return
        val left = scrubbedRoot(root, keepPins = true) { account -> if (listedName(account) in names) without(account, SIGN_IN_FIELDS + COPY) else account } ?: return
        if (left != root) storage.write(ROOT, left)
    }

    /**
     * Deletes of the account [name] only the secrets that [gone] names, wherever they are: in its entries in "user", in their
     * `local` copies and beside those. Everything else stays as it is. One that was refused half way can be done again.
     */
    @Throws(LegacyImportError::class)
    fun forget(storage: LegacyStorage, name: String, gone: (String) -> Boolean) {
        fun among(o: JsonObject, fields: List<String>) = fields.filter { f -> text(o, f)?.let { it.isNotEmpty() && gone(it) } == true }
        fun left(e: JsonElement): JsonElement = if (e is JsonObject) without(e, among(e, LegacyImporter.SECRETS)) else e
        storage.read(USERS)?.let { raw ->
            val list = runCatching { json.parseToJsonElement(raw) as JsonArray }.getOrNull() ?: return@let
            val kept = JsonArray(list.map { if (text(it, "username") == name) left(it) else it })
            if (kept != list) storage.write(USERS, kept.toString())
        }
        val root = storage.read(ROOT) ?: return
        val kept = scrubbedRoot(root, keepPins = true) { account ->
            if (listedName(account) != name) return@scrubbedRoot account
            JsonObject(without(account, among(account, SIGN_IN_FIELDS)).mapValues { (field, value) -> if (field == COPY) left(value) else value })
        } ?: return
        if (kept != root) storage.write(ROOT, kept)
    }

    private const val ROOT = "persist:root"
    private const val USERS = "user"

    /** What stays of an account object: with [keep] null none of its secrets. */
    private fun scrubbedAccount(keep: Set<String>?, held: HeldElsewhere): (JsonObject) -> JsonObject = { account ->
        val name = listedName(account)
        val leaving = if (keep == null) {
            SIGN_IN_FIELDS + COPY
        } else {
            SIGN_IN_FIELDS.filter { f -> name != null && text(account, f)?.let { held(name, f, it) } == true } +
                listOfNotNull(COPY.takeIf { name == null || name !in keep })
        }
        without(account, leaving)
    }

    private fun without(o: JsonObject, fields: List<String>) = JsonObject(o - fields.toSet())

    /** Kept "user" entries are encrypted with one of the PINs (and so are kept copies: [scrubbedRoot]). */
    private fun pinsNeeded(storage: LegacyStorage, keep: Set<String>?): Boolean =
        keep != null && storage.read("user")?.let { scrubbed("user", it, keep) } != null

    /**
     * What stays of a secret key: null to remove it, else a list without the entries of accounts not in [keep].
     * A list that cannot be parsed is kept whole unless [keep] is null.
     */
    private fun scrubbed(key: String, raw: String, keep: Set<String>?): String? {
        if (keep == null || key !in ACCOUNT_LISTS) return null
        val list = runCatching { json.parseToJsonElement(raw) as JsonArray }.getOrNull() ?: return raw
        val left = list.filter { e -> text(e, "username")?.let { it in keep } ?: true }
        return when {
            left.isEmpty() -> null
            left.size == list.size -> raw
            else -> JsonArray(left).toString()
        }
    }

    /**
     * persist:root with each account object as [left] leaves it and without PINs, unless [keepPins] or a copy that
     * they open stays; null when it cannot be parsed.
     */
    private fun scrubbedRoot(raw: String, keepPins: Boolean, left: (JsonObject) -> JsonObject): String? = runCatching {
        val root = json.parseToJsonElement(raw).jsonObject
        val out = root.toMutableMap()
        val account = reducer(root, "account")
        val cleaned = account?.let { a -> JsonObject(a.mapValues { (_, v) -> eachAccount(v, left) }) }
        if (cleaned != account) out["account"] = JsonPrimitive(cleaned.toString())
        reducer(root, "application")?.let { app ->
            val pinsGo = !keepPins && cleaned?.values?.any(::hasCopy) != true
            if (pinsGo && PIN_FIELDS.any { it in app }) out["application"] = JsonPrimitive(JsonObject(app - PIN_FIELDS.toSet()).toString())
        }
        if (out == root) raw else JsonObject(out).toString()
    }.getOrNull()

    /** Whether an account object, or one in a list, still has its copy. */
    private fun hasCopy(e: JsonElement): Boolean = when (e) {
        is JsonObject -> COPY in e
        is JsonArray -> e.any(::hasCopy)
        else -> false
    }

    /** redux-persist v6 stores each reducer as a JSON string. */
    private fun reducer(root: JsonObject, name: String): JsonObject? =
        root[name]?.jsonPrimitive?.contentOrNull?.let { json.parseToJsonElement(it).jsonObject }

    /** An account object, or each one in a list, as [left] leaves it. */
    private fun eachAccount(e: JsonElement, left: (JsonObject) -> JsonObject): JsonElement = when (e) {
        is JsonObject -> left(e)
        is JsonArray -> JsonArray(e.map { eachAccount(it, left) })
        else -> e
    }

    /** RN's list knows some accounts by "username" alone (migrationHelpers.ts repairOtherAccountsData). */
    private fun listedName(account: JsonObject): String? = text(account, "name") ?: text(account, "username")

    private fun text(e: JsonElement, field: String): String? =
        runCatching { (e as? JsonObject)?.get(field)?.jsonPrimitive?.contentOrNull }.getOrNull()
}
