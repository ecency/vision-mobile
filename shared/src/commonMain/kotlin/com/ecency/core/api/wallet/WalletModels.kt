package com.ecency.core.api.wallet

import com.ecency.core.api.model.arr
import com.ecency.core.api.model.asDouble
import com.ecency.core.api.model.obj
import com.ecency.core.api.model.str
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Where an asset lives (portfolio-v2 `layer`). */
enum class AssetLayer(val value: String) {
    POINTS("points"), HIVE("hive"), ENGINE("engine"), CHAIN("chain");

    companion object {
        fun of(value: String?): AssetLayer? = entries.firstOrNull { it.value == value?.lowercase() }
    }
}

/** The logos the portfolio API serves for the base assets, for an item that came without one. HBD has its own. */
object AssetIcons {
    private const val HIVE = "https://images.ecency.com/DQmb7w4JNXXPKyzYVk615xGSfMTKLArQ7R9kWapuiY8dNHW/hive_icon.png"
    private val known = mapOf(
        AssetLayer.POINTS to mapOf("POINTS" to "https://images.ecency.com/DQmRhnpQt7zzfS67uDGv6TPLGmKFhWfNFrDLECP4M3bRo4f/ecency_logo_2x.png"),
        AssetLayer.HIVE to mapOf(
            "HIVE" to HIVE,
            "HP" to HIVE,
            "HBD" to "https://images.ecency.com/DQmbXwGcbDvATn7x7XpZVPuYhB8YYTozDDvNtJanVpbdE8f/hbd_icon.png",
        ),
        AssetLayer.CHAIN to mapOf(
            "BNB" to "https://images.ecency.com/DQmezqZDiHN1NKYsLBWYwvBQ1mNhypkoe5w4JPwjeC3E4xH/bnb.png",
            "ETH" to "https://images.ecency.com/DQmebRVg81CP1kMeSEsMm8JHDMCu5Vkac5ndUHH4ppGSFU6/eth.png",
            "SOL" to "https://images.ecency.com/DQmZJJmjz38nQGwNDG7Fuo6dHbS6P29SN7FcNy1RcSbWaj1/solana.png",
            "BTC" to "https://images.ecency.com/DQmPKC8rkqjCdMLMtwayQ81Mj62pjVBj81ZZoZBVdiJSeeH/btc.png",
        ),
    )

    fun fallback(symbol: String, layer: AssetLayer): String? = known[layer]?.get(symbol.uppercase())
}

/** One extra row of an asset (portfolio-v2 `extraData`): label key, value text and optional sub value. */
data class AssetExtra(val dataKey: String, val value: String, val subValue: String? = null)

/**
 * One asset of the portfolio (SDK PortfolioItem). Every number is the server's: the wallet API computes balances,
 * fiat rates, APR, pending rewards and the actions per asset; the app formats them.
 */
data class PortfolioItem(
    val name: String,
    val symbol: String,
    val layer: AssetLayer,
    val balance: Double,
    val fiatRate: Double?,
    val currency: String,
    val precision: Int,
    val iconUrl: String? = null,
    val address: String? = null,
    val pendingRewards: Double = 0.0,
    val liquid: Double? = null,
    val savings: Double? = null,
    val staked: Double? = null,
    val apr: Double? = null,
    val actions: List<String> = emptyList(),
    val extraData: List<AssetExtra> = emptyList(),
    /** The balance could not be read: [balance] and the other figures say nothing then. */
    val unread: Boolean = false,
) {
    fun extra(key: String): AssetExtra? = extraData.firstOrNull { it.dataKey == key }

    companion object {
        /** The assets every account has, in RN's order (DEFAULT_ASSETS). */
        val OWN = linkedMapOf("POINTS" to AssetLayer.POINTS, "HP" to AssetLayer.HIVE, "HIVE" to AssetLayer.HIVE, "HBD" to AssetLayer.HIVE)

        /**
         * Another asset than a side chain token has [symbol]: one of the account's own ([OWN]) or one of [items]. The app
         * finds an asset by its symbol, so a side chain token only counts while nothing else has it (SDK 2.12.7).
         */
        fun isTaken(symbol: String, items: List<PortfolioItem>): Boolean =
            symbol.uppercase() in OWN || items.any { it.layer != AssetLayer.ENGINE && it.symbol.equals(symbol, ignoreCase = true) }

        /** One of the account's own assets that an answer lacks: it was not read. */
        internal fun unread(symbol: String, layer: AssetLayer, currency: String) =
            PortfolioItem(symbol, symbol, layer, 0.0, null, currency, 3, AssetIcons.fallback(symbol, layer), unread = true)

        /** SDK parseToken: tolerant, null without a symbol. */
        fun fromJson(element: JsonElement?, fallbackCurrency: String): PortfolioItem? {
            val o = element.obj() ?: return null
            val symbol = (o.str("symbol") ?: o.str("ticker"))?.takeIf { it.isNotBlank() } ?: return null
            val layer = AssetLayer.of(o.str("layer")) ?: return null
            fun num(k: String): Double? = o[k].asDouble()?.takeIf { it.isFinite() }
            val balance = num("balance") ?: num("accountBalance")
            // a coin of another chain that did not answer comes with a balance of 0 and an `error`
            val unread = balance == null || o.str("error") != null
            return PortfolioItem(
                name = o.str("name") ?: symbol,
                symbol = symbol,
                layer = layer,
                balance = if (unread) 0.0 else balance ?: 0.0,
                // Ecency Points carry no fiat value, whatever rate the server sends (#3804; SDK 2.11.1 parseToken, web
                // #2261): no fiat text, estimated value or share of the total. A rate of 0 is the server's "no price known"
                fiatRate = if (layer == AssetLayer.POINTS && symbol.uppercase() == "POINTS") null else num("fiatRate")?.takeIf { it > 0 },
                currency = (o.str("currency") ?: fallbackCurrency).uppercase(),
                precision = o["precision"].asDouble()?.toInt()?.takeIf { it in 0..18 } ?: 3,
                iconUrl = o.str("iconUrl")?.takeIf { it.startsWith("https://") } ?: AssetIcons.fallback(symbol, layer),
                address = o.str("address"),
                pendingRewards = num("pendingRewards") ?: 0.0,
                liquid = num("liquid"),
                savings = num("savings"),
                staked = num("staked"),
                apr = num("apr"),
                actions = o["actions"].arr().orEmpty().mapNotNull { a ->
                    when (a) {
                        is JsonPrimitive -> a.content.takeIf { a.isString }
                        else -> a.obj()?.str("id")
                    }
                },
                extraData = o["extraData"].arr().orEmpty().mapNotNull { e ->
                    val x = e.obj() ?: return@mapNotNull null
                    AssetExtra(x.str("dataKey") ?: return@mapNotNull null, x.str("value").orEmpty(), x.str("subValue"))
                },
                unread = unread,
            )
        }

        /** SDK extractTokens: the list under one of the known keys, at the root or under data/result/portfolio. */
        internal fun list(root: JsonElement?): List<JsonElement> {
            val keys = listOf("wallets", "tokens", "assets", "items", "portfolio", "balances")
            fun under(o: JsonObject?): List<JsonElement>? = o?.let { obj -> keys.firstNotNullOfOrNull { obj[it].arr()?.toList() } }
            root.arr()?.let { return it.toList() }
            val o = root.obj() ?: return emptyList()
            return under(o) ?: listOf("data", "result", "portfolio").firstNotNullOfOrNull { k -> o[k].arr()?.toList() ?: under(o[k].obj()) } ?: emptyList()
        }
    }
}

/** The account fields the wallet's screens need (condenser_api.get_accounts), amounts as the chain prints them. */
data class WalletAccount(
    val name: String,
    val balance: String = "0.000 HIVE",
    val hbdBalance: String = "0.000 HBD",
    val savingsBalance: String = "0.000 HIVE",
    val savingsHbdBalance: String = "0.000 HBD",
    val rewardHive: String = "0.000 HIVE",
    val rewardHbd: String = "0.000 HBD",
    val rewardVests: String = "0.000000 VESTS",
    /** The node sent all three reward fields (a missing one reads "0" above, which says nothing). */
    val rewardsSent: Boolean = true,
    val vestingShares: String = "0.000000 VESTS",
    val delegatedVestingShares: String = "0.000000 VESTS",
    val receivedVestingShares: String = "0.000000 VESTS",
    val vestingWithdrawRate: String = "0.000000 VESTS",
    /** Chain time of the next power down payment; "1969-12-31T23:59:59" when none runs. */
    val nextVestingWithdrawal: String = NO_WITHDRAWAL,
    /** Raw VESTS units (x 1e6). */
    val toWithdraw: Double = 0.0,
    val withdrawn: Double = 0.0,
    /** The profile's `tokens` list (posting_json_metadata), for the manage assets selection. */
    val profileTokens: List<ProfileToken> = emptyList(),
    /** The HIVE value of the unclaimed VESTS reward (chain `reward_vesting_hive`). */
    val rewardVestingHive: String = "0.000 HIVE",
) {
    val isPoweringDown: Boolean get() = nextVestingWithdrawal.isNotEmpty() && !nextVestingWithdrawal.startsWith("1969") && !nextVestingWithdrawal.startsWith("1970-01-01T00:00:00")

    companion object {
        const val NO_WITHDRAWAL = "1969-12-31T23:59:59"

        fun fromJson(element: JsonElement?): WalletAccount? {
            val o = element.obj() ?: return null
            val name = o.str("name")?.takeIf { it.isNotBlank() } ?: return null
            fun a(k: String, d: String) = o.str(k) ?: d
            return WalletAccount(
                name = name,
                balance = a("balance", "0.000 HIVE"),
                hbdBalance = a("hbd_balance", "0.000 HBD"),
                savingsBalance = a("savings_balance", "0.000 HIVE"),
                savingsHbdBalance = a("savings_hbd_balance", "0.000 HBD"),
                rewardHive = a("reward_hive_balance", "0.000 HIVE"),
                rewardHbd = a("reward_hbd_balance", "0.000 HBD"),
                rewardVests = a("reward_vesting_balance", "0.000000 VESTS"),
                vestingShares = a("vesting_shares", "0.000000 VESTS"),
                delegatedVestingShares = a("delegated_vesting_shares", "0.000000 VESTS"),
                receivedVestingShares = a("received_vesting_shares", "0.000000 VESTS"),
                vestingWithdrawRate = a("vesting_withdraw_rate", "0.000000 VESTS"),
                nextVestingWithdrawal = a("next_vesting_withdrawal", NO_WITHDRAWAL),
                toWithdraw = o["to_withdraw"].asDouble() ?: 0.0,
                withdrawn = o["withdrawn"].asDouble() ?: 0.0,
                profileTokens = ProfileToken.fromMetadata(o["posting_json_metadata"]),
                rewardVestingHive = a("reward_vesting_hive", "0.000 HIVE"),
                rewardsSent = listOf("reward_hive_balance", "reward_hbd_balance", "reward_vesting_balance").all { o.str(it) != null },
            )
        }
    }
}

/** One entry of `profile.tokens` (RN ProfileToken): `{symbol, type: ENGINE|HIVE|CHAIN, meta: {show, address?}}`. */
data class ProfileToken(val symbol: String, val type: String, val show: Boolean, val raw: JsonObject?) {
    companion object {
        /**
         * RN migrateSelectedTokens + populateSelectedAssets: the old `{engine: [...]}` object becomes ENGINE entries,
         * entries without meta show, duplicates by symbol and type are dropped.
         */
        fun fromMetadata(metadata: JsonElement?): List<ProfileToken> {
            val tokens = metadata.obj()?.get("profile").obj()?.get("tokens") ?: return emptyList()
            val list = tokens.arr()?.mapNotNull { t ->
                val o = t.obj() ?: return@mapNotNull null
                val symbol = o.str("symbol")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val type = o.str("type")?.uppercase() ?: "ENGINE"
                val show = o["meta"].obj()?.get("show")?.let { (it as? JsonPrimitive)?.content != "false" } ?: true
                ProfileToken(symbol, type, show, o)
            } ?: tokens.obj()?.get("engine").arr()?.mapNotNull { t ->
                val symbol = (t as? JsonPrimitive)?.content ?: t.obj()?.str("symbol") ?: return@mapNotNull null
                ProfileToken(symbol, "ENGINE", true, null)
            } ?: emptyList()
            return list.distinctBy { "${it.symbol}-${it.type}" }
        }
    }
}

/** Hive Power from VESTS (RN utils/conversions): vests / 1e6 * hivePerMVests. */
object Vests {
    fun toHp(vests: Double, hivePerMVests: Double): Double = if (vests == 0.0 || hivePerMVests == 0.0) 0.0 else vests / 1e6 * hivePerMVests

    fun fromHp(hp: Double, hivePerMVests: Double): Double = if (hp == 0.0 || hivePerMVests == 0.0) 0.0 else hp * 1e6 / hivePerMVests

    /** RN parseToken: the leading number of "1.234 HIVE" (0 when unreadable). */
    fun amount(asset: String?): Double = asset?.trim()?.substringBefore(' ')?.replace(",", "")?.toDoubleOrNull() ?: 0.0

    fun symbol(asset: String?): String = asset?.trim()?.substringAfter(' ', "").orEmpty().trim()
}
