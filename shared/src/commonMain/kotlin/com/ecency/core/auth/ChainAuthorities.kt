package com.ecency.core.auth

import com.ecency.core.api.rpc.HiveRpcClient
import com.ecency.core.api.rpc.NodeHealthTracker
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import com.ecency.core.hive.KeyRole

/** An account's public keys per role and its posting account auths, from `condenser_api.get_accounts`. */
data class ChainAuthorities(
    val username: String,
    val owner: List<String>,
    val active: List<String>,
    val posting: List<String>,
    val memo: String?,
    /** Apps with posting authority over the account (e.g. "ecency.app"). */
    val postingAccountAuths: List<String> = emptyList(),
    /** `weight_threshold` per role; a role that is not listed counts as 1. */
    val thresholds: Map<KeyRole, Int> = emptyMap(),
    /** Each key's weight per role; a key that is not listed counts as 1. */
    val weights: Map<KeyRole, Map<String, Int>> = emptyMap(),
    /** Each posting account auth's weight (unreadable: 0). */
    val postingAccountWeights: Map<String, Int> = emptyMap(),
    /** Accounts on the owner authority: they can hold it without any key of its own. */
    val ownerAccounts: List<String> = emptyList(),
    /** When the owner authority was changed last, in the chain's time (1970: never); null: the row does not say. */
    val lastOwnerUpdate: String? = null,
    /** The posting authority came whole: its threshold, its key list and its account list. */
    private val postingWhole: Boolean = false,
) {
    /**
     * Whether the posting authority was read whole: a row with a name and no posting authority, or one missing its
     * threshold, keys or account list, is no answer (a missing list would read as "nothing listed").
     */
    val hasPostingAuthority: Boolean get() = postingWhole && (thresholds[KeyRole.POSTING] ?: Int.MAX_VALUE) != Int.MAX_VALUE

    /** Whether [app] is listed with enough weight to post for the account by itself (what HiveSigner broadcasts need). */
    fun postingAppCanSignAlone(app: String): Boolean {
        val threshold = thresholds[KeyRole.POSTING] ?: return false
        val weight = postingAccountWeights[app] ?: return false
        return threshold > 0 && weight > 0 && weight >= threshold
    }

    /**
     * Whether [publicKey] alone satisfies [role]'s authority: it is one of the role's keys and its weight
     * reaches the role's `weight_threshold`. A key of a multi-signature authority (weight below the threshold)
     * is on the account and still cannot sign by itself. The memo key has no weights.
     */
    fun canSignAlone(role: KeyRole, publicKey: String): Boolean {
        if (publicKey !in keysFor(role)) return false
        if (role == KeyRole.MEMO) return true
        val weight = weights[role]?.get(publicKey) ?: 1
        val threshold = thresholds[role] ?: 1
        // a threshold of 0 or less is no authority the chain accepts, and a weight of 0 or less signs nothing
        return threshold > 0 && weight > 0 && weight >= threshold
    }

    fun keysFor(role: KeyRole): List<String> = when (role) {
        KeyRole.OWNER -> owner
        KeyRole.ACTIVE -> active
        KeyRole.POSTING -> posting
        KeyRole.MEMO -> listOfNotNull(memo?.takeIf { it.isNotEmpty() })
    }

    /** RN mobilePlatformAdapter.hasPostingAuthorization: ecency.app may post for the account. */
    fun grantsPostingTo(app: String = HiveSignerMessages.APP): Boolean = app in postingAccountAuths

    companion object {
        fun fromJson(element: JsonElement?): ChainAuthorities? {
            val o = element as? JsonObject ?: return null
            val name = o.text("name")?.takeIf { it.isNotBlank() } ?: return null
            fun auths(role: String, field: String) = named(o[role], field)
            val roles = listOf(KeyRole.OWNER to "owner", KeyRole.ACTIVE to "active", KeyRole.POSTING to "posting")
            fun weightsOf(role: String): Map<String, Int> = ((o[role] as? JsonObject)?.get("key_auths") as? JsonArray).orEmpty().mapNotNull { pair ->
                val key = ((pair as? JsonArray)?.getOrNull(0) as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
                // a weight that cannot be read counts as 0: such a key never passes as able to sign alone
                key to (((pair as? JsonArray)?.getOrNull(1) as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 0)
            }.toMap()
            return ChainAuthorities(
                username = name,
                owner = auths("owner", "key_auths"),
                active = auths("active", "key_auths"),
                posting = auths("posting", "key_auths"),
                memo = o.text("memo_key"),
                postingAccountAuths = auths("posting", "account_auths"),
                ownerAccounts = auths("owner", "account_auths"),
                lastOwnerUpdate = o.text("last_owner_update"),
                // an authority without a readable threshold is not one a single key can be trusted to satisfy
                thresholds = roles.associate { (role, field) ->
                    role to (((o[field] as? JsonObject)?.get("weight_threshold") as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: Int.MAX_VALUE)
                },
                weights = roles.associate { (role, field) -> role to weightsOf(field) },
                postingWhole = (o["posting"] as? JsonObject)?.let { it["key_auths"] is JsonArray && it["account_auths"] is JsonArray } == true,
                postingAccountWeights = ((o["posting"] as? JsonObject)?.get("account_auths") as? JsonArray).orEmpty().mapNotNull { pair ->
                    val name = ((pair as? JsonArray)?.getOrNull(0) as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
                    name to (((pair as? JsonArray)?.getOrNull(1) as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 0)
                }.toMap(),
            )
        }

        /** The keys of one authority as the chain writes it. */
        internal fun keysOf(authority: JsonElement?): List<String> = named(authority, "key_auths")

        private fun named(authority: JsonElement?, field: String): List<String> = ((authority as? JsonObject)?.get(field) as? JsonArray).orEmpty()
            .mapNotNull { ((it as? JsonArray)?.firstOrNull() as? JsonPrimitive)?.contentOrNull }

        private fun JsonObject.text(field: String): String? =
            runCatching { get(field)?.jsonPrimitive?.contentOrNull }.getOrNull()
    }
}

/** Looks up an account's authorities on chain (read-only). Null when the account does not exist. */
fun interface ChainAccounts {
    @Throws(Exception::class)
    suspend fun authorities(username: String): ChainAuthorities?

    /**
     * The authorities as two different nodes agree on them (the keys of every role, and the owner accounts), for a decision
     * that deletes a stored key: one node's answer is never enough, and a row that leaves out a role is no answer. Null when
     * both say the account does not exist. Throws [UnconfirmedChainRead] when fewer than two nodes answered or they disagree.
     * [ChainAuthorities.lastOwnerUpdate] is the later of the two.
     */
    @Throws(Exception::class)
    suspend fun confirmedAuthorities(username: String): ChainAuthorities? = throw UnconfirmedChainRead(username)

    /**
     * The keys of the owner authorities that were replaced lately: the chain lists them for 30 days, and for as long an
     * account can be recovered with them (`condenser_api.get_owner_history`). Two different nodes are asked, and what
     * either of them lists counts. Throws [UnconfirmedChainRead] when fewer than two answered.
     */
    @Throws(Exception::class)
    suspend fun formerOwnerKeys(username: String): Set<String> = throw UnconfirmedChainRead(username)

    /**
     * The account's whole row as two nodes on different hosts give it, for an operation that writes parts of it back
     * under the user's key: alike in what [read] takes from it (null: this row cannot be read, as if the node gave
     * none). When two differ, further hosts are asked until two agree, so one node that lags or answers wrongly does
     * not stand in the way. Throws [UnconfirmedChainRead] when no two do.
     */
    @Throws(Exception::class)
    suspend fun confirmedRow(username: String, read: (JsonObject) -> String?): JsonObject = throw UnconfirmedChainRead(username)
}

/** Two nodes could not be asked, or no two of them agree ([disagree]) about an account: nothing is decided. */
class UnconfirmedChainRead(val username: String, val disagree: Boolean = false) : com.ecency.core.api.EcencyException("the nodes did not agree about @$username")

/** [ChainAccounts] over the app's node pool: `condenser_api.get_accounts`. */
class RpcChainAccounts(private val client: HiveRpcClient) : ChainAccounts {
    @Throws(Exception::class)
    override suspend fun authorities(username: String): ChainAuthorities? {
        val result = client.call(
            "condenser_api.get_accounts",
            buildJsonArray { add(buildJsonArray { add(JsonPrimitive(username)) }) },
            validate = HiveRpcClient.IS_ARRAY,
        )
        return ChainAuthorities.fromJson(row(result, username))
    }

    @Throws(Exception::class)
    override suspend fun confirmedAuthorities(username: String): ChainAuthorities? {
        val answers = mutableListOf<ChainAuthorities?>()
        askHosts(username) { row ->
            if (row == null || namesEveryRole(row)) answers += ChainAuthorities.fromJson(row)
            answers.size == 2
        }
        if (answers.size < 2) throw UnconfirmedChainRead(username)
        val (first, second) = answers
        fun said(of: ChainAuthorities?) = of?.let { listOf(it.weights, it.thresholds, it.memo, it.ownerAccounts.toSet()) }
        if (said(first) != said(second)) throw UnconfirmedChainRead(username, disagree = true)
        val updates = listOfNotNull(first?.lastOwnerUpdate, second?.lastOwnerUpdate)
        return first?.copy(lastOwnerUpdate = updates.takeIf { it.size == 2 }?.max())
    }

    @Throws(Exception::class)
    override suspend fun formerOwnerKeys(username: String): Set<String> {
        val answers = mutableListOf<List<String>>()
        askHosts(GET_OWNER_HISTORY, buildJsonArray { add(JsonPrimitive(username)) }) { rows ->
            answers += rows.flatMap { ChainAuthorities.keysOf((it as? JsonObject)?.get("previous_owner_authority")) }
            answers.size == 2
        }
        if (answers.size < 2) throw UnconfirmedChainRead(username)
        return answers.flatten().toSet()
    }

    @Throws(Exception::class)
    override suspend fun confirmedRow(username: String, read: (JsonObject) -> String?): JsonObject {
        val seen = mutableSetOf<String>()
        var agreed: JsonObject? = null
        askHosts(username) { row ->
            val said = row?.let(read)
            if (said != null && !seen.add(said)) agreed = row
            agreed != null
        }
        return agreed ?: throw UnconfirmedChainRead(username, disagree = seen.size > 1)
    }

    /** [enough] gets the account's row of each answer (null: that node does not know the account). */
    private suspend fun askHosts(username: String, enough: (JsonObject?) -> Boolean) =
        askHosts(GET_ACCOUNTS, buildJsonArray { add(buildJsonArray { add(JsonPrimitive(username)) }) }) { enough(row(it, username)) }

    /**
     * Asks the nodes one by one, healthiest first and without failover, one answer per host, until [enough] came. Nodes
     * the pool knows to be down come last, so they do not hold the user up.
     */
    private suspend fun askHosts(method: String, params: JsonArray, enough: (JsonArray) -> Boolean) {
        val answered = mutableSetOf<String>()
        for (node in client.health.orderedNodes(client.nodes, NodeHealthTracker.apiOf(method), probe = false)) {
            val host = hostOf(node)
            if (host in answered) continue
            val result = try {
                client.ask(node, method, params, client.readTimeoutMillis)
            } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                throw e
            } catch (e: Exception) {
                // not reported: one node of several; the next node is asked and node health records it
                continue
            }
            if (result !is JsonArray) continue
            answered += host
            if (enough(result)) return
        }
    }

    /** A key of a role that is missing or unreadable would pass for one the account does not have. */
    private fun namesEveryRole(row: JsonObject): Boolean =
        listOf("owner", "active", "posting").all { ((row[it] as? JsonObject)?.get("key_auths") as? JsonArray)?.size == ChainAuthorities.keysOf(row[it]).size } &&
            !(row["memo_key"] as? JsonPrimitive)?.contentOrNull.isNullOrEmpty()

    private fun row(result: JsonElement, username: String): JsonObject? =
        (result as? JsonArray).orEmpty().filterIsInstance<JsonObject>().firstOrNull { (it["name"] as? JsonPrimitive)?.contentOrNull == username }

    private fun hostOf(node: String): String =
        node.substringAfter("://").substringBefore('/').substringBefore(':').lowercase()

    private companion object {
        const val GET_ACCOUNTS = "condenser_api.get_accounts"
        const val GET_OWNER_HISTORY = "condenser_api.get_owner_history"
    }
}
