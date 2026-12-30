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
 * [LegacyMigration.run] calls [scrub] only after a verified migration; it never touches anything else
 * (settings, drafts, cache stay for later imports). Names, texts and cached answers go with their account:
 * one's at its sign-out ([forgetTraces]), all of them at the PIN wipe ([wipe]).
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
     * The PIN wipe: the secrets, then whatever else tells of an account or was written in one. What stays is the
     * phone's own: the settings, which may still have to come over (`SettingsModel.importLegacy`), and which hints were
     * seen. As [scrub], it says whether there were secrets.
     */
    @Throws(LegacyImportError::class)
    fun wipe(storage: LegacyStorage): Boolean {
        val scrubbed = scrub(storage)
        val raw = storage.read(ROOT)
        // the names last: a wipe that was refused half way still finds the marks of each
        val root = raw?.let { json.parseToJsonElement(it).jsonObject }
        (ACCOUNTS_KEYS + root?.let(::listedNames).orEmpty().flatMap(::marks)).forEach(storage::remove)
        val left = root?.let(::withoutAccounts)
        if (left != root) storage.write(ROOT, left.toString())
        return scrubbed
    }

    /** What of persist:root is the phone's: no account's name, text or answer is in it. */
    private fun withoutAccounts(root: JsonObject): JsonObject {
        val reward = runCatching { reducer(root, EDITOR)?.get(REWARD) }.getOrNull()
        val editor = reward?.let { mapOf(EDITOR to JsonPrimitive(JsonObject(mapOf(REWARD to it)).toString())) }.orEmpty()
        return JsonObject(root.filterKeys { it in PHONES_PARTS } + editor)
    }

    /**
     * Deletes what the RN app kept of the accounts [names] beside what [forget] takes: their names and profiles, unsent
     * texts and marks, and all cached answers. Another account's entries and the phone's settings stay as they are, and so does
     * what cannot be read as RN wrote it. Each part goes on its own; it throws at the end when one was refused.
     */
    @Throws(LegacyImportError::class)
    fun forgetTraces(storage: LegacyStorage, names: Set<String>) {
        var refused: LegacyImportError? = null
        fun part(work: () -> Unit) = try {
            work()
        } catch (e: LegacyImportError) {
            refused = refused ?: e
        }
        // [left]: what stays of the value, null for nothing. A value none of them is named in is not taken apart
        fun edit(key: String, left: (JsonElement) -> JsonElement?) = part {
            val raw = storage.read(key)?.takeIf { raw -> names.any { it in raw } } ?: return@part
            val value = runCatching { json.parseToJsonElement(raw) }.getOrNull() ?: return@part
            val kept = runCatching { left(value) }.getOrElse { return@part }
            if (kept == null) storage.remove(key) else if (kept != value) storage.write(key, kept.toString())
        }
        edit(ROOT) { rootWithout(it.jsonObject, names) }
        edit(DRAFT) { list -> JsonArray((list as JsonArray).filterNot { isOf(names, null, it) }) }
        edit(PURCHASE) { it.takeUnless { p -> isOf(names, null, p) } }
        // whole: nothing here reads it, RN asks again, and it can be too large to be read
        part { storage.remove(ANSWERS) }
        names.flatMap(::marks).forEach { mark -> part { storage.remove(mark) } }
        refused?.let { throw it }
    }

    private fun rootWithout(root: JsonObject, names: Set<String>): JsonObject {
        val out = root.toMutableMap()
        fun change(name: String, left: (JsonObject) -> JsonObject?) {
            // one that does not parse stays, and the others go on
            val before = runCatching { reducer(root, name) }.getOrNull() ?: return
            val after = left(before)
            if (after == null) out -= name else if (after != before) out[name] = JsonPrimitive(after.toString())
        }
        change("account") { account ->
            val others = (account["otherAccounts"] as? JsonArray)?.filterNot { a -> (a as? JsonObject)?.let(::listedName) in names }
            val current = (account["currentAccount"] as? JsonObject)?.let(::listedName)
            // as at a sign-out in RN: the next account of the list takes its place. By its name: without a current account
            // that has one, the copies in the list count as signed out (LegacyImporter.listedOnly)
            val next = others.orEmpty().firstNotNullOfOrNull { a -> (a as? JsonObject)?.let { o -> listedName(o)?.let { JsonObject(o + ("name" to JsonPrimitive(it))) } } }
            JsonObject(
                account + listOfNotNull(
                    others?.let { "otherAccounts" to JsonArray(it) },
                    if (current in names) "currentAccount" to (next ?: JsonObject(emptyMap())) else null,
                    (account["prevLoggedInUsers"] as? JsonArray)?.let { l -> "prevLoggedInUsers" to JsonArray(l.filterNot { isOf(names, null, it) }) },
                ),
            )
        }
        val drafts = mutableSetOf<String>()
        change("cache") { cache ->
            JsonObject(
                cache.mapValues { (part, entries) ->
                    when (entries) {
                        is JsonObject -> JsonObject(entries.filterNot { (id, e) -> isOf(names, id, e).also { if (it && part in DRAFTS) drafts += id } })
                        // a Map, which RN keeps as pairs
                        is JsonArray -> JsonArray(entries.filterNot { e -> (e as? JsonArray)?.let { isOf(names, null, it.getOrNull(1)) } == true })
                        else -> entries
                    }
                },
            )
        }
        change(EDITOR) { editor ->
            JsonObject(editor.mapValues { (_, map) -> if (map is JsonObject) JsonObject(map.filterNot { (id, _) -> id in drafts || isOf(names, id, null) }) else map })
        }
        change("wallet") { wallet -> wallet.takeUnless { isOf(names, null, it) } }
        return JsonObject(out)
    }

    /** Whether an entry is one of [names]': by who wrote or did it, or by an id that ends with the name (`<what>_<username>`). */
    private fun isOf(names: Set<String>, id: String?, entry: JsonElement?): Boolean =
        listOfNotNull(id, (entry as? JsonPrimitive)?.contentOrNull).any { t -> names.any { t.endsWith("_$it") } } ||
            entry != null && listOf("author", "username").any { text(entry, it) in names }

    /** Every account of RN's list. */
    private fun listedNames(root: JsonObject): Set<String> = buildSet {
        fun collect(e: JsonElement): Unit = when (e) {
            is JsonObject -> listedName(e)?.let(::add).let { }
            is JsonArray -> e.forEach(::collect)
            else -> Unit
        }
        runCatching { reducer(root, "account") }.getOrNull()?.values?.forEach(::collect)
    }

    /** The keys RN named after an account (firstPublishDigest.ts, wavesOnboardingChecklist.tsx). */
    private fun marks(name: String) = listOf("first_publish_digest_$name", "waves_onboarding_$name")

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

    /** RN's old drafts (storage.ts), a signup that was paid for (name and e-mail), and the answers its queries had. */
    private const val DRAFT = "draft"
    private const val PURCHASE = "pendingAccountPurchaseMeta"
    private const val ANSWERS = "REACT_QUERY_OFFLINE_CACHE"

    /** Every value that is not a secret and tells of an account, or was typed in one. */
    private val ACCOUNTS_KEYS = listOf(DRAFT, PURCHASE, ANSWERS, "cache", "application", "temp-reply")

    /** The parts of persist:root that name no account; of [EDITOR] only [REWARD] is one. */
    private val PHONES_PARTS = setOf("_persist", "application", "walkthrough")
    private const val EDITOR = "editor"
    private const val REWARD = "defaultRewardType"

    /** The parts of RN's cache whose ids its editor's maps have too. */
    private val DRAFTS = setOf("draftsCollection", "replyCache")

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
