package com.ecency.core.app

import com.ecency.core.api.rpc.HttpResult
import com.ecency.core.auth.AuthHttp
import com.ecency.core.auth.HasSocket
import com.ecency.core.auth.HasSocketFactory
import com.ecency.core.auth.HiveSignerMessages
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Offline stand-ins for the fake-data runs of the apps (iOS `-fakeData`, UI tests, screenshots): nothing leaves
 * the process. A locally signed code exchanges for tokens of its author, `refresh-<user>` refreshes, every
 * HiveSigner API call is refused; the HiveAuth relay puts every request in the waiting state for
 * [waitMillis] and never approves it. Debug use only: the apps never pass it in release builds.
 */
object DemoAuthServices {
    /** The offline chat of the latest demo run (debug triggers: someone types, a message arrives). */
    var chat: DemoChat? = null
        private set

    fun create(nowMillis: () -> Long, waitMillis: Long = 5 * 60_000): AuthServices {
        val demoChat = DemoChat(nowMillis).also { chat = it }
        val http = AuthHttp { request ->
            if (demoChat.holdSignIn && "/api/mattermost/bootstrap" in request.url) delay(120_000)
            DemoRetry.answer(request.url, request.body, nowMillis())?.let { return@AuthHttp it }
            demoChat.http(request)?.let { return@AuthHttp it }
            DemoWallet.http(request.url, request.body)?.let { return@AuthHttp it }
            demoBlog(request.method, request.url, request.body)?.let { return@AuthHttp it }
            if ("/dmca/dmca-" in request.url) return@AuthHttp demoTakedown(request.url)
            demoRecap(request.url, request.body)?.let { return@AuthHttp it }
            demoPrivateApi(request.url, nowMillis(), request.body)?.let { return@AuthHttp it }
            // the email digest sheet: no subscription yet, and a subscribe that waits for its confirmation mail
            if ("/api/newsletter/" in request.url) {
                return@AuthHttp when {
                    request.url.endsWith("/unsubscribe-all") -> {
                        demoDigests = "[]"
                        HttpResult(200, "{}")
                    }
                    else -> when (request.method) {
                    "GET" -> HttpResult(200, """{"subscriptions":$demoDigests}""")
                    "POST" -> HttpResult(200, """{"status":"pending_confirmation"}""")
                    else -> HttpResult(200, "{}")
                    }
                }
            }
            // compose translation: the text comes back marked, nothing reaches the translation service
            if (request.url.endsWith("/translate")) return@AuthHttp demoTranslate(request.body)
            // the update check: only when a demo run asks for the prompt
            if (request.url == com.ecency.core.api.ecency.OnboardingApi.RELEASES_URL) {
                return@AuthHttp demoReleaseTag?.let { HttpResult(200, """{"tag_name":"$it"}""") } ?: HttpResult(503, "offline")
            }
            // the search screen: one synthetic page (fake authors, made-up text)
            // a query with "nohits" finds nothing and one with "slowload" stays loading (empty and loading state tests)
            if (request.url.endsWith("/search-api/search")) {
                val body = request.body.orEmpty()
                if ("slowload" in body) delay(120_000)
                return@AuthHttp HttpResult(200, if ("nohits" in body) """{"took":1,"hits":0,"results":[]}""" else demoSearch())
            }
            // promote's suggestions (as the iOS fake)
            if (request.url.endsWith("/search-api/search-path")) {
                return@AuthHttp HttpResult(200, """["spike-alice/fake-post-1","spike-alice/fake-post-2"]""")
            }
            if (!request.url.endsWith("/auth-api/hs-token-refresh")) return@AuthHttp HttpResult(503, "offline")
            val code = runCatching { Json.parseToJsonElement(request.body ?: "{}").jsonObject["code"]?.jsonPrimitive?.content }.getOrNull().orEmpty()
            // a refresh token "offline-..." gets no answer, as without a connection
            if (code.startsWith("offline-")) return@AuthHttp HttpResult(503, "offline")
            val user = if (code.startsWith("refresh-")) code.removePrefix("refresh-")
            else runCatching { HiveSignerMessages.decode(code).authors.first() }.getOrNull()
            if (user == null) HttpResult(400, "{}")
            else HttpResult(200, """{"username":"$user","access_token":"demo-access-$user","refresh_token":"refresh-$user","expires_in":604800}""")
        }
        val sockets = HasSocketFactory { host ->
            if (DemoChat.WEBSOCKET_PATH in host) return@HasSocketFactory demoChat.socket()
            val incoming = Channel<String>(Channel.UNLIMITED)
            object : HasSocket {
                override suspend fun send(text: String) {
                    val cmd = if ("\"auth_req\"" in text) "auth_wait" else if ("\"sign_req\"" in text) "sign_wait" else return
                    incoming.trySend("""{"cmd":"$cmd","uuid":"demo-request","expire":${nowMillis() + waitMillis}}""")
                }
                override val incoming: ReceiveChannel<String> = incoming
                override suspend fun close() { incoming.close() }
            }
        }
        return AuthServices(http, sockets)
    }

    private fun demoAssist(body: String?): HttpResult {
        val action = runCatching { Json.parseToJsonElement(body ?: "{}").jsonObject["action"]?.jsonPrimitive?.content }.getOrNull().orEmpty()
        val output = when (action) {
            "generate_title" -> """["A synthetic title","Another demo title"]"""
            "suggest_tags" -> """["demo","spike","fixture"]"""
            else -> "This is a synthetic answer of the demo assistant. Nothing was sent anywhere and nothing was charged."
        }
        return HttpResult(200, """{"action":"$action","output":${kotlinx.serialization.json.JsonPrimitive(output)},"cost":0,"is_free":true}""")
    }

    private fun demoTranslate(body: String?): HttpResult {
        val q = runCatching { Json.parseToJsonElement(body ?: "{}").jsonObject["q"]?.jsonPrimitive?.content }.getOrNull().orEmpty()
        return HttpResult(200, """{"translatedText":${kotlinx.serialization.json.JsonPrimitive("(demo translation) $q")}}""")
    }

    /** Accounts whose free Pro blog was claimed in this run (#3636). */
    val demoBlogs: MutableSet<String> = mutableSetOf()

    /**
     * The Pro blog (#3636): the hosting lookup (none until claimed) and the claim, which makes it. A demo access token
     * names its account (`demo-access-<user>`, as both apps seed them): only a Pro member's claim is made. A code
     * without that prefix (a test's `demo`) names none, so the claim answers without an address and the app shows the
     * claimant's own.
     */
    private fun demoBlog(method: String, url: String, body: String?): HttpResult? {
        if (method == "GET" && "/v1/tenants/" in url) {
            val user = url.substringAfterLast("/").lowercase()
            return if (user in demoBlogs) {
                HttpResult(200, """{"username":"$user","subscriptionStatus":"active","blogUrl":"${com.ecency.core.api.ecency.HostingApi.blogUrl(user)}"}""")
            } else {
                HttpResult(404, """{"error":"Tenant not found"}""")
            }
        }
        if (!url.endsWith("/api/hosting/claim-blog")) return null
        val code = runCatching { Json.parseToJsonElement(body ?: "{}").jsonObject["code"]?.jsonPrimitive?.content }.getOrNull().orEmpty()
        val user = code.removePrefix("demo-access-").takeIf { code.startsWith("demo-access-") }?.lowercase()
        if (user != null && user !in demoProMembers) return HttpResult(403, """{"error":"Ecency Pro membership required"}""")
        val created = user == null || demoBlogs.add(user)
        return HttpResult(200, """{"created":$created,"tenant":{}}""")
    }

    /** The demo recaps their owners hid in this run (#3811), as `account/year`: one account's never hides another's. */
    val demoRecapHidden: MutableSet<String> = mutableSetOf()

    /**
     * The year recap (#3811), synthetic: 2026 is a full year and 2025 a quiet one for every demo account, a community has
     * a 2026 recap and too few posts in 2025. The owner is the account the code names
     * (`demo-access-<user>`), else the seeded current account. Nothing reaches the recap API.
     */
    private fun demoRecap(url: String, body: String?): HttpResult? {
        val path = url.substringAfter("/private-api/recap/", "").takeIf { it.isNotEmpty() } ?: return null
        val o = runCatching { Json.parseToJsonElement(body ?: "{}").jsonObject }.getOrNull()
        val code = o?.get("code")?.jsonPrimitive?.content.orEmpty()
        val year = o?.get("year")?.jsonPrimitive?.content?.toIntOrNull() ?: 2026
        val owner = code.removePrefix("demo-access-").takeIf { code.startsWith("demo-access-") } ?: "spike-alice"
        fun meta(y: Int) = """{"year":$y,"computed_at":"2026-12-17T03:20:00Z","final":${y < 2026}}"""
        return when {
            path == "owner" -> HttpResult(
                200,
                """{"meta":${meta(year)},"hidden":${"$owner/$year" in demoRecapHidden},"recap":${demoRecapJson(owner, year).dropLast(1)},""" +
                    """"rewards":{"author_hp":1834.2,"author_hbd":42.5,"author_hive":0,"curation_hp":612.7},"points_activity":8450.5,"points_delegation":1200}}""",
            )
            path == "visibility" -> {
                val hidden = o?.get("hidden")?.jsonPrimitive?.content == "true"
                if (hidden) demoRecapHidden += "$owner/$year" else demoRecapHidden -= "$owner/$year"
                HttpResult(200, """{"hidden":$hidden}""")
            }
            "/community/" in path -> {
                val y = path.substringBefore("/").toIntOrNull() ?: return HttpResult(404, """{"reason":"not_found"}""")
                val name = path.substringAfterLast("/")
                if (y != 2026) return HttpResult(404, """{"reason":"too_few_posts","posts":4}""")
                HttpResult(
                    200,
                    """{"meta":${meta(y)},"recap":{"community":"$name","year":$y,"posts":1240,"comments":5310,"active_authors":312,""" +
                        """"first_time_authors":41,"commenters":804,"busiest_month":11,"months":[60,72,95,101,88,97,110,121,99,130,140,127],""" +
                        """"top_posts":[{"author":"spike-carol","permlink":"fake-post-1","title":"A synthetic walk through the market","image":null,"votes":412,"comments":38},""" +
                        """{"author":"spike-bob","permlink":"fake-post-2","title":"Notes from a made-up trip","image":null,"votes":305,"comments":21}],""" +
                        """"top_authors":[{"account":"spike-carol","posts":64},{"account":"spike-bob","posts":51}],""" +
                        """"most_replies":[{"account":"spike-alice","comments":233},{"account":"spike-dave","comments":187}]}}""",
                )
            }
            else -> {
                val y = path.substringBefore("/").toIntOrNull()
                val user = path.substringAfter("/")
                when {
                    y == null || y !in 2025..2026 -> HttpResult(404, """{"reason":"not_found"}""")
                    user !in setOf("spike-alice", "spike-bob", "spike-carol") -> HttpResult(404, """{"reason":"not_eligible"}""")
                    "$user/$y" in demoRecapHidden -> HttpResult(404, """{"reason":"hidden"}""")
                    else -> HttpResult(200, """{"meta":${meta(y)},"recap":${demoRecapJson(user, y)}}""")
                }
            }
        }
    }

    private fun demoRecapJson(user: String, year: Int): String = if (year == 2025) {
        """{"account":"$user","year":2025,"light":true,"persona":"regular","posts":3,"comments":12,"waves":0,"words":1840,""" +
            """"ecency_posts":3,"active_days":9,"longest_streak":1,"votes_cast":58,"new_followers":4,"quests_done":0,"first_day":"2025-03-02",""" +
            """"member_since":"2021-06-14","busiest_month":3,"busiest_weekday":5,"months":[0,0,4,2,1,0,3,0,2,1,2,0],"previous_year_posts":null,""" +
            """"top_percent":{},"top_posts":[{"permlink":"fake-post-1","title":"A first synthetic post","image":null,"community":null,"created":"2025-03-02T10:00:00","votes":21,"comments":4}],""" +
            """"supporters":[],"supported":[],"communities":[]}"""
    } else {
        """{"account":"$user","year":2026,"light":false,"persona":"builder","posts":148,"comments":2310,"waves":412,"words":186420,""" +
            """"ecency_posts":140,"active_days":301,"longest_streak":47,"votes_cast":8350,"new_followers":215,"quests_done":184,""" +
            """"first_day":"2026-01-02","member_since":"2021-06-14","busiest_month":10,"busiest_weekday":2,""" +
            """"months":[10,12,11,14,9,13,12,15,11,16,14,11],"previous_year_posts":3,"top_percent":{"posts":6,"comments":4,"waves":12,"words":3},""" +
            """"top_posts":[{"permlink":"fake-post-1","title":"A synthetic walk through the market","image":null,"community":"hive-125125","created":"2026-08-30T04:12:36","votes":412,"comments":38}],""" +
            """"supporters":[{"account":"spike-carol","votes":214,"replies":96},{"account":"spike-bob","votes":187,"replies":61},{"account":"spike-dave","votes":120,"replies":44}],""" +
            """"supported":[{"account":"spike-carol","votes":160,"replies":80}],""" +
            """"communities":[{"community":"hive-125125","posts":64,"comments":880,"authors":740,"author_rank":3,"commenter_top_percent":2},""" +
            """{"community":"hive-174695","posts":12,"comments":95,"authors":310,"author_rank":null,"commenter_top_percent":9}]}"""
    }

    /** Synthetic answers of the Ecency private API calls the profile area makes (bookmarks, favourites, tags, Pro). */
    private fun demoPrivateApi(url: String, nowMillis: Long, body: String? = null): HttpResult? {
        val path = url.substringAfter("/private-api/", "").takeIf { it.isNotEmpty() } ?: return null
        fun wrapped(data: String) = HttpResult(200, """{"data":$data,"pagination":{"total":2,"limit":20,"offset":0,"has_next":${DemoRetry.on && "offset=0" in path}}}""")
        return when {
            path == "notifications" -> HttpResult(200, demoNotifications(nowMillis / 1000))
            path == "notifications/unread" -> HttpResult(200, """{"count":3}""")
            path == "notifications/mark" -> HttpResult(200, """{"unread":0}""")
            path.startsWith("leaderboard/") -> HttpResult(
                200,
                """[{"_id":"spike-alice","count":42,"points":"310.500","quests_done":true},{"_id":"spike-bob","count":31,"points":"275.250"},""" +
                    """{"_id":"spike-carol","count":18,"points":"120.000"}]""",
            )
            // waves and shorts: synthetic rows shaped like the combined feed's, so demo runs never show live content
            path.startsWith("promoted-entries") -> HttpResult(200, "[]")
            path == "public/bots" -> HttpResult(200, "[]")
            path.startsWith("waves/trending/tags") -> HttpResult(200, """[{"tag":"hive","posts":12},{"tag":"art","posts":7},{"tag":"photography","posts":3}]""")
            path.startsWith("waves/shorts") -> HttpResult(
                200,
                if ("cursor=" in path) "[]"
                // the second one is marked as explicit: covered until it is tapped
                else (listOf(demoWave("spike-carol", "clip-one", "A synthetic short", video = true), demoWave("spike-bob", "clip-two", "Another synthetic short", video = true).dropLast(1) + ""","nsfw":true}""") + DemoRetry.moreOfAPage(20)).joinToString(",", "[", "]"),
            )
            path.startsWith("waves/feed") -> HttpResult(
                200,
                when {
                    "cursor=" in path -> "[]"
                    "following=" in path -> "[${demoWave("spike-bob", "wave-following", "A wave from someone you follow")}]"
                    "tag=" in path -> "[${demoWave("spike-carol", "wave-tagged", "Only waves with this tag show here #hive")}]"
                    else -> listOf(
                        demoWave("spike-carol", "wave-one", "Good morning from the waves feed #hive"),
                        demoWave("spike-bob", "wave-two", "Second wave with a [link](https://ecency.com/@spike-alice/fake-post-1) inside"),
                        // three pictures in a row: one image set, a carousel (#3787)
                        demoWave("spike-carol", "wave-three", "Third wave with three pictures" + DemoHiveTransport.CAROUSEL_IMAGES.joinToString("") { "\n\n![picture]($it)" }),
                    ).joinToString(",", "[", "]")
                },
            )
            // accounts and shell gaps: signup (nothing is created), referrals, the deletion request, announcements
            path == "account-create" -> HttpResult(200, "")
            path == "request-delete" -> HttpResult(200, "{}")
            path.startsWith("referrals/") && path.endsWith("/stats") -> HttpResult(200, """{"total":3,"rewarded":1}""")
            path.startsWith("referrals/") -> HttpResult(
                200,
                if ("max_id=" in path) "[]"
                else """[{"id":3,"referral":"demo","username":"spike-carol","rewarded":1,"created":"2026-09-20T10:00:00+00:00"},""" +
                    """{"id":2,"referral":"demo","username":"spike-dave","rewarded":0,"created":"2026-09-28T10:00:00+00:00"},""" +
                    """{"id":1,"referral":"demo","username":"spike-bob","rewarded":0,"created":"2026-10-02T10:00:00+00:00"}]""",
            )
            path == "announcements" -> HttpResult(200, demoAnnouncements)
            path == "spotlights" -> HttpResult(200, demoSpotlights)
            // waves gaps: one quest already done today, and the check-in is taken
            path == "quests" -> HttpResult(200, demoQuests)
            // perks: a spin with a synthetic key until it was claimed in this run, then those of a demo pack; nothing is paid
            path == "get-game" -> HttpResult(
                200,
                if (!demoSpinUsed) """{"status":1,"key":"demo-spin-key","remaining":1,"next_date":"2099-01-01T05:04:03Z","wait_secs":0}"""
                else if (demoPackSpins > 0) """{"status":3,"key":"demo-pack-key","remaining":$demoPackSpins,"next_date":"2099-01-01T05:04:03Z","wait_secs":0}"""
                else """{"status":18,"remaining":0,"next_date":"2099-01-01T05:04:03Z","wait_secs":0}""",
            )
            path == "post-game" -> HttpResult(200, """{"score":25}""").also { if (demoSpinUsed) demoPackSpins-- else demoSpinUsed = true }
            path == "streak-freeze/buy" -> HttpResult(200, """{"owned":2,"points":950.5}""")
            path == "usr-activity" -> HttpResult(200, "{}")
            path.startsWith("pro-members") -> HttpResult(200, buildJsonObject {
                put("members", buildJsonArray { demoProMembers.forEach { add(JsonPrimitive(it)) } })
                put("count", demoProMembers.size)
            }.toString())
            // a demo Pro purchase puts its account on the roster (Ecency's Pro fulfilment), a pack adds its spins; nothing is charged
            path == "purchase-order" -> {
                if (demoOrderLost > 0) {
                    demoOrderLost--
                    throw IllegalStateException("demo: the order's answer was lost")
                }
                HttpResult(demoOrderStatus, demoOrderBody).also {
                    val o = runCatching { Json.parseToJsonElement(body ?: "{}").jsonObject }.getOrNull()
                    if (demoOrderStatus == 201 && !demoOrdersWait) when (o?.get("product")?.jsonPrimitive?.content) {
                        PurchaseSkus.PRO -> o["user"]?.jsonPrimitive?.content?.let { demoProMembers += it }
                        PurchaseSkus.SPINS -> demoPackSpins += 5
                    }
                }
            }
            path.startsWith("favorites-check") -> HttpResult(200, "false")
            path.startsWith("bookmarks?") -> wrapped("""[{"_id":"demo-b1","author":"spike-alice","permlink":"fake-post-1","timestamp":2},{"_id":"demo-b2","author":"spike-bob","permlink":"fake-post-2","timestamp":1}]""")
            path.startsWith("favorites?") -> wrapped(demoFavorites.mapIndexed { i, a -> """{"_id":"demo-f$i","account":${JsonPrimitive(a)},"timestamp":${demoFavorites.size - i}}""" }.joinToString(",", "[", "]"))
            // the transfer favourites sheet's add: kept for this run only
            path == "favorites-add" -> HttpResult(200, "{}").also {
                runCatching { Json.parseToJsonElement(body ?: "{}").jsonObject["account"]?.jsonPrimitive?.content }.getOrNull()
                    ?.takeIf { it.isNotEmpty() && it !in demoFavorites }?.let { demoFavorites += it }
            }
            path.startsWith("favorite-tags?") -> wrapped("""[{"tag":"photography"},{"tag":"spike"}]""")
            // editor area: drafts, schedules, gallery, snippets, support settings
            path.startsWith("drafts-add") -> HttpResult(200, """{"drafts":[{"_id":"demo-d9","title":"Saved","body":"","tags":"","modified":"2026-10-06T10:00:00.000Z","meta":{}}]}""")
            path == "drafts" -> HttpResult(200, DEMO_DRAFTS.joinToString(",", "[", "]"))
            path.startsWith("drafts?") -> {
                // paged as the API pages: the older drafts come as the list scrolls (#3782)
                val offset = Regex("offset=(\\d+)").find(path)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                val limit = Regex("limit=(\\d+)").find(path)?.groupValues?.get(1)?.toIntOrNull() ?: 20
                val page = DEMO_DRAFTS.drop(offset).take(limit).joinToString(",", "[", "]")
                HttpResult(200, """{"data":$page,"pagination":{"total":${DEMO_DRAFTS.size},"limit":$limit,"offset":$offset,"has_next":${offset + limit < DEMO_DRAFTS.size}}}""")
            }
            path.startsWith("schedules?") -> wrapped("""[{"_id":"demo-s1","title":"Scheduled fixture","body":"Goes out later.","permlink":"scheduled-fixture","tags_arr":["spike"],"schedule":"2026-11-01T10:00:00+00:00","status":1}]""")
            path.startsWith("images?") -> wrapped("""[{"_id":"demo-i1","url":"https://images.ecency.com/demo/one.jpg","created":"2026-10-01"},{"_id":"demo-i2","url":"https://images.ecency.com/demo/two.jpg","created":"2026-10-02"}]""")
            path.startsWith("fragments?") -> wrapped("""[{"id":"demo-f1","title":"Footer","body":"Thanks for reading!"},{"id":"demo-f2","title":"Disclaimer","body":"Synthetic fixture text."}]""")
            // paid AI features: synthetic prices, balance and answers; nothing is charged anywhere
            // the Points API also carries the Pro membership: demo members until a fixed synthetic date
            path == "points" -> {
                val user = runCatching { Json.parseToJsonElement(body ?: "{}").jsonObject["username"]?.jsonPrimitive?.content }.getOrNull()
                val pro = if (user != null && user.lowercase() in demoProMembers) """{"active":true,"expires":"$DEMO_PRO_EXPIRES"}""" else """{"active":false,"expires":null}"""
                HttpResult(200, """{"points":"1,250.500","unclaimed_points":"0.000","pro":$pro}""")
            }
            path == "ai-assist-price" -> HttpResult(
                200,
                """[{"action":"improve","cost":5,"free_limit":3,"free_remaining":2},{"action":"suggest_tags","cost":2,"free_limit":3,"free_remaining":0},""" +
                    """{"action":"generate_title","cost":2,"free_limit":3,"free_remaining":0},{"action":"summarize","cost":3,"free_limit":3,"free_remaining":0},""" +
                    """{"action":"check_grammar","cost":3,"free_limit":3,"free_remaining":0}]""",
            )
            path == "ai-assist" -> demoAssist(body)
            path == "ai-generate-price" -> HttpResult(
                200,
                """{"prices":[{"aspect_ratio":"1:1","cost":150},{"aspect_ratio":"4:3","cost":150},{"aspect_ratio":"16:9","cost":200}],""" +
                    """"power":[{"power":1,"multiplier":1},{"power":2,"multiplier":2},{"power":4,"multiplier":4}]}""",
            )
            path == "ai-transcribe-price" -> HttpResult(200, """{"unit_seconds":30,"unit_cost":15,"free_limit":0,"free_remaining":0,"max_seconds":300,"max_bytes":26214400}""")
            path == "ai-transcribe" -> HttpResult(200, """{"text":"This sentence stands in for a transcript in the demo.","units":1,"cost":15}""")
            path == "ai-generate-image" -> HttpResult(200, """{"url":"https://images.ecency.com/demo/generated.png","cost":150}""")
            // Listen: synthetic status and unlock (nothing is charged, the audio URLs lead nowhere)
            path == "listen-status" -> HttpResult(200, demoListenStatus(body, unlock = false))
            path == "listen" -> HttpResult(200, demoListenStatus(body, unlock = true))
            path == "support-settings" -> HttpResult(200, demoSupport)
            // the settings' "Support Ecency" card: the saved percents stay for the run
            path == "support-settings-update" -> {
                val o = runCatching { Json.parseToJsonElement(body ?: "{}").jsonObject }.getOrNull()
                demoSupport = """{"beneficiary_percent":${o?.get("beneficiary_percent") ?: 0},"curation_percent":${o?.get("curation_percent") ?: 0}}"""
                HttpResult(200, demoSupport)
            }
            else -> HttpResult(200, "{}")
        }
    }

    /** Demo Listen progress per post: posts unlocked in this run move one step per status poll until ready. */
    private val demoListen = mutableMapOf<String, Int>()

    /**
     * fake-post-1 is unlocked and ready for a signed-in reader, fake-post-2 is being made (42%), every other post is
     * locked until it is unlocked here (then: in line, 40%, ready). Visitors see every post locked.
     */
    private fun demoListenStatus(body: String?, unlock: Boolean): String {
        val o = runCatching { Json.parseToJsonElement(body ?: "{}").jsonObject }.getOrNull()
        val permlink = o?.get("permlink")?.jsonPrimitive?.content.orEmpty()
        val reader = o?.get("code") != null
        val langs = """"languages":[{"lang":"en","share":0.8,"seconds":168},{"lang":"de","share":0.2,"seconds":44}]"""
        fun ready() = """{"cost":50,"unlocked":true,"status":"ready",$langs,"tracks":[""" +
            """{"lang":"en","seconds":168,"url":"https://audio.invalid/demo/$permlink-en.mp3"},{"lang":"de","seconds":44,"url":"https://audio.invalid/demo/$permlink-de.mp3"}]}"""
        fun preparing(extra: String) = """{"cost":50,"unlocked":true,"status":"preparing",$langs,$extra}"""
        if (!reader) return """{"cost":50,"unlocked":false,"status":"none",$langs}"""
        return when {
            permlink == "fake-post-1" -> ready()
            permlink == "fake-post-2" -> preparing("\"progress\":0.42")
            unlock -> {
                demoListen[permlink] = 0
                preparing("\"queued_ahead\":1")
            }
            permlink in demoListen -> {
                val step = demoListen.getValue(permlink) + 1
                demoListen[permlink] = step
                when (step) {
                    1 -> preparing("\"queued_ahead\":0")
                    2 -> preparing("\"progress\":0.4")
                    else -> ready()
                }
            }
            else -> """{"cost":50,"unlocked":false,"status":"none",$langs}"""
        }
    }

    /** The demo account's "Support Ecency" percents (settings). */
    var demoSupport: String = """{"beneficiary_percent":0,"curation_percent":0}"""

    /** The quests demo runs show: one quest done today and no streak, unless a run sets [SAMPLE_QUESTS]. */
    var demoQuests: String = """{"daily":[{"id":"vote","progress":1},{"id":"post","progress":0}],"streak":{"current":0}}"""

    /** Quests with a streak and a freeze in reserve, for the perks screenshots and UI tests. */
    const val SAMPLE_QUESTS =
        """{"daily":[{"id":"checkin","progress":1},{"id":"post","progress":0},{"id":"comment","progress":2},{"id":"vote","progress":6},{"id":"reblog","progress":1}],""" +
            """"weekly":[{"id":"post","progress":3},{"id":"comment","progress":9},{"id":"vote","progress":31}],"monthly":[{"id":"post","progress":12}],""" +
            """"streak":{"current":5,"best":12,"at_risk":false,"freezes_owned":1}}"""

    /** When every demo member's synthetic membership ends (the Points API's `pro.expires`). */
    const val DEMO_PRO_EXPIRES = "2027-07-27T12:00:00+00:00"

    /** The demo Pro roster: spike-alice, and every account a demo Pro purchase was ordered for in this run. */
    val demoProMembers: MutableSet<String> = mutableSetOf("spike-alice")

    /** The demo account's favourite accounts; the transfer favourites sheet adds to it. */
    val demoFavorites: MutableList<String> = mutableListOf("spike-carol", "spike-dave")

    /** Debug `demoNoPro`: nobody is Pro until a demo purchase (the Pro card's non-member screenshots and UI tests). */
    fun clearDemoPro() = demoProMembers.clear()

    /** How many demo purchase orders lose their answer (a network failure after Ecency stored them; tests). */
    var demoOrderLost: Int = 0

    /** What the demo purchase order answers once nothing is lost: 201, or 409 for a receipt Ecency already has (tests). */
    var demoOrderStatus: Int = 201

    /** The body of that answer (a 422 `receipt_held` carries the order number; tests). */
    var demoOrderBody: String = "{}"

    /** Debug `demoOrdersWait`: an accepted demo order delivers nothing yet, as while Ecency's queue is behind. */
    var demoOrdersWait: Boolean = false

    /** The demo spin was claimed in this run. */
    var demoSpinUsed: Boolean = false

    /** The spins left of the packs bought in this run. */
    private var demoPackSpins = 0

    /** The email digest subscriptions demo runs list (none unless a run sets [SAMPLE_DIGESTS]). */
    var demoDigests: String = "[]"

    /** Two synthetic subscriptions under one made-up address, for the email digests screen's screenshots and UI tests. */
    const val SAMPLE_DIGESTS =
        """[{"id":"d1","email":"reader@example.com","type":"own","target":"spike-alice","cadence":"weekly","status":"active"},""" +
            """{"id":"d2","email":"reader@example.com","type":"creator","target":"spike-bob","cadence":"monthly","status":"pending_confirmation"}]"""

    /** Text typed into the promote post field when a demo run opens the promotion (the apps' `demoPromoteQuery`
     *  option), so its path suggestions can be shot without typing; used once. */
    var demoPromoteQuery: String? = null

    /** What `/private-api/spotlights` answers in demo runs; empty unless a run sets it (the apps' `demoSpotlight` option). */
    var demoSpotlights: String = "[]"

    /** Demo runs with a post of the feed and an account taken down (the apps' `demoTakedowns` option); else nothing is. */
    var demoTakedowns: Boolean = false

    private fun demoTakedown(url: String): HttpResult {
        val list = url.substringAfterLast("dmca-").removeSuffix(".json")
        val name = if (!demoTakedowns) null else when (list) { "posts" -> "@spike-bob/fake-post-2"; "accounts" -> "spike-dave"; else -> null }
        return HttpResult(200, """{"$list":[${name?.let { "\"$it\"" }.orEmpty()}]}""")
    }

    /** One synthetic feature spotlight for every signed-in account (UI tests, screenshots). */
    const val SAMPLE_SPOTLIGHT =
        """[{"id":"demo-waves","feature":"waves","title":"Say it in a wave","description":"Short posts with images, polls and video, in the Waves tab.","button_text":"Learn more","button_link":"https://ecency.com/faq","platforms":["mobile"],"weight":1}]"""

    /** What `/private-api/announcements` answers in demo runs; empty unless a run sets it (the apps' `demoAnnouncement` option). */
    var demoAnnouncements: String = "[]"

    /** The release tag the update check sees in demo runs; null: no answer, no prompt. */
    var demoReleaseTag: String? = null

    /** A synthetic announcement with an in-app link, for screenshots and UI tests. */
    const val SAMPLE_ANNOUNCEMENT =
        """[{"id":"demo-announce-1","title":"Community call this Friday","description":"Join the monthly community call and bring your questions.","button_text":"Read more","button_link":"/@spike-alice/fake-post-1","auth":false}]"""

    /** One synthetic row per notification type the list renders (fake accounts, made-up text). */
    private fun demoNotifications(t: Long): String {
        return """[
            {"id":"n-1","type":"vote","source":"spike-bob","read":0,"timestamp":${t - 60},"author":"spike-alice","permlink":"fake-post-1","title":"A synthetic post","weight":10000},
            {"id":"n-2","type":"reply","source":"spike-carol","read":0,"timestamp":${t - 3600},"author":"spike-carol","permlink":"re-fake-post-1","parent_title":"A synthetic post","parent_permlink":"fake-post-1"},
            {"id":"n-3","type":"mention","source":"spike-dave","read":0,"timestamp":${t - 7200},"author":"spike-dave","permlink":"fake-post-2","title":"Mentioning you","post":true},
            {"id":"n-4","type":"follow","source":"spike-bob","read":1,"timestamp":${t - 86400},"follower":"spike-bob","following":"spike-alice"},
            {"id":"n-5","type":"transfer","source":"spike-carol","read":1,"timestamp":${t - 2 * 86400},"amount":"1.000 HIVE"},
            {"id":"n-6","type":"reblog","source":"spike-dave","read":1,"timestamp":${t - 3 * 86400},"author":"spike-alice","permlink":"fake-post-1","title":"A synthetic post"},
            {"id":"n-7","type":"delegations","source":"spike-bob","read":1,"timestamp":${t - 4 * 86400},"amount":"5000000000"},
            {"id":"n-8","type":"payouts","source":"spike-alice","read":1,"timestamp":${t - 5 * 86400},"amount_usd":"1.25","author":"spike-alice","permlink":"fake-post-1"},
            {"id":"n-9","type":"weekly_earnings","source":"spike-alice","read":1,"timestamp":${t - 6 * 86400},"total_usd":"4.20","author_usd":"3.00","curation_usd":"1.20"},
            {"id":"n-10","type":"account_update","source":"spike-alice","read":1,"timestamp":${t - 9 * 86400},"keys_changed":["posting"]}
        ]"""
    }

    /** The demo account's drafts, newest first: two fixtures, then 28 older ones, so the list has two pages of 20. */
    private val DEMO_DRAFTS: List<String> = listOf(
        """{"_id":"demo-d1","title":"Draft fixture","body":"A synthetic draft body with **bold** text.","tags":"spike photography","modified":"2026-10-05T10:00:00.000Z","created":"2026-10-05T10:00:00.000Z","meta":{"rewardType":"sp"}}""",
        """{"_id":"demo-t1","title":"Weekly update","body":"## This week","tags":"spike","modified":"2026-10-04T10:00:00.000Z","created":"2026-10-04T10:00:00.000Z","meta":{"postTemplate":true,"templateName":"Weekly"}}""",
    ) + (1..28).map { i ->
        val day = (28 - i + 1).toString().padStart(2, '0')
        // the oldest has a poll that is over by now (its editor asks for a new end)
        val meta = if (i == 28) """{"poll":{"title":"Tea or coffee?","choices":["Tea","Coffee"],"endTime":"2026-09-08T10:00:00.000Z"}}""" else "{}"
        """{"_id":"demo-o$i","title":"Older draft $i","body":"An older synthetic draft.","tags":"spike","modified":"2026-09-${day}T10:00:00.000Z","created":"2026-09-${day}T10:00:00.000Z","meta":$meta}"""
    }

    internal fun demoWave(author: String, permlink: String, body: String, video: Boolean = false): String =
        """{"id":1,"author":"$author","permlink":"$permlink","title":"","body":${Json.encodeToString(body)},"json_metadata":{"app":"ecency/4.0.0-mobile","tags":["waves"]},""" +
            """"timestamp":"2026-10-06T11:00:00+00:00","pending_payout_value":"0.250 HBD","net_votes":3,"children":2,"tip_count":0,"host":"ecency.waves","_cursor":"c-$permlink"""" +
            (if (video) ""","video":{"platform":"3speak","author":"$author","permlink":"$permlink","embed_url":"https://play.3speak.tv/embed?v=$author/$permlink","thumbnail_url":null,"duration_secs":20}""" else "") + "}"

    private fun demoSearch(): String = (1..3).joinToString(",", "{\"took\":1,\"hits\":3,\"results\":[", "]}") {
        "{\"author\":\"spike-bob\",\"permlink\":\"search-hit-$it\",\"title\":\"Search fixture $it\",\"category\":\"hive-100001\"," +
            "\"children\":$it,\"author_rep\":\"55.00\",\"body_marked\":\"A synthetic <mark>result</mark> number $it.\",\"payout\":$it," +
            "\"up_votes\":${it * 2},\"created_at\":\"2026-10-01T10:00:00+00:00\",\"depth\":0}"
    }

    /**
     * The demo transfer sent from Kotlin: a JsonArray handed to Swift and back arrives as a bare list object whose
     * content Kotlin cannot read, so Swift never passes operations itself. [actionId] null: no action journal.
     */
    @Throws(Exception::class)
    suspend fun broadcastTransfer(signing: SigningModel, from: String, to: String, actionId: String?): com.ecency.core.auth.SignedBroadcast {
        val ops = transferOps(from, to)
        return if (actionId != null) signing.broadcast(from, ops, com.ecency.core.hive.KeyRole.ACTIVE, actionId)
        else signing.broadcast(from, ops, com.ecency.core.hive.KeyRole.ACTIVE)
    }

    /** A 0.001 HIVE transfer (active authority) for the fake-data signing demo; the fake node refuses broadcasts. */
    fun transferOps(from: String, to: String): kotlinx.serialization.json.JsonArray = kotlinx.serialization.json.JsonArray(
        listOf(
            com.ecency.core.api.broadcast.OperationJson.encode(
                com.ecency.core.hive.Transfer(from, to, com.ecency.core.hive.Asset.parse("0.001 HIVE"), ""),
            ),
        ),
    )

    /**
     * Debug demo: a 0.001 HIVE transfer from the current account, which needs the active key, so the auth upgrade
     * sheet shows. Nothing is broadcast unless the user enters a key.
     */
    @Throws(kotlin.coroutines.cancellation.CancellationException::class)
    suspend fun demoUpgrade(env: AppEnvironment) {
        val user = env.session.current.username ?: return
        runCatching { env.signing.broadcast(user, transferOps(user, "spike-bob"), com.ecency.core.hive.KeyRole.ACTIVE, env.idempotencyKey()) }
    }

    /**
     * Debug demo, before the lock starts: the current account's stored key (of a public throwaway password) is its owner key
     * too, so the app asks about it ([OwnerKeysModel]). [step] goes on from there by itself: `shown`, `copy` and `remove`
     * open that far, `both` gives every demo account such a key, anything else stays at the question. An account whose key is
     * not the demo's keeps it: a debug build may hold one of its user's own.
     */
    @Throws(Exception::class)
    fun demoOwnerKey(env: AppEnvironment, step: String) {
        env.prefs.putNames(OwnerKeysModel.LATER, emptyList())
        if (step.startsWith("oldapp")) return demoKeptOwnerKey(env, step.removePrefix("oldapp").removePrefix("-"))
        val vault = env.vault.vault
        fun key(of: String, role: com.ecency.core.hive.KeyRole) = com.ecency.core.hive.PrivateKey.fromLogin(of, DemoHiveTransport.PASSWORD, role).toWif()
        val accounts = vault.accounts().filter { a ->
            (step == "both" || a.username == vault.currentUsername()) &&
                a.postingKey in setOf(key(a.username, com.ecency.core.hive.KeyRole.POSTING), key(a.username, com.ecency.core.hive.KeyRole.OWNER))
        }
        for (account in accounts) vault.save(account.copy(postingKey = key(account.username, com.ecency.core.hive.KeyRole.OWNER)))
        env.prefs.putNames(OwnerKeysModel.CHECK, accounts.map { it.username })
        goOnTo(step, env)
    }

    /** [demoOwnerKey]'s `oldapp`, `oldapp-shown`, ...: the same about a key the RN app kept, for accounts with the demo's key. */
    private fun demoKeptOwnerKey(env: AppEnvironment, step: String) {
        val vault = env.vault.vault
        for (account in vault.accounts()) {
            fun key(role: com.ecency.core.hive.KeyRole) = com.ecency.core.hive.PrivateKey.fromLogin(account.username, DemoHiveTransport.PASSWORD, role).toWif()
            val (posting, owner) = key(com.ecency.core.hive.KeyRole.POSTING) to key(com.ecency.core.hive.KeyRole.OWNER)
            if (step != "both" && account.username != vault.currentUsername() || account.postingKey !in setOf(posting, owner)) continue
            vault.save(account.copy(postingKey = posting).keeping(listOf(owner), fromRn = true))
        }
        goOnTo(step, env)
    }

    private fun goOnTo(step: String, env: AppEnvironment) {
        if (step !in setOf("shown", "copy", "remove")) return
        val keys = env.ownerKeys
        CoroutineScope(env.dispatchers.main).launch {
            env.rootPrompts.state.first { it.prompt == RootPrompt.OWNER_KEY }
            keys.show()
            keys.state.first { it.shown != null }
            if (step == "copy") keys.askCopy()
            if (step == "remove") keys.askRemove()
        }
    }
}
