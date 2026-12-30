package com.ecency.core.app

import com.ecency.core.api.rpc.HttpResult
import com.ecency.core.auth.AuthHttpRequest
import com.ecency.core.auth.CryptoJsCipher
import com.ecency.core.auth.FakeAuthHttp
import com.ecency.core.auth.HasSocket
import com.ecency.core.auth.HasSocketFactory
import com.ecency.core.auth.HiveSignerMessages
import com.ecency.core.hive.KeyRole
import com.ecency.core.hive.PrivateKey
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.io.encoding.Base64

/** Throwaway keys of the app-layer test accounts: every role derives from a public test password. */
object AppTestKeys {
    const val PASSWORD = "P5AppLayerThrowawayPasswordNotReal"
    fun key(user: String, role: KeyRole): PrivateKey = PrivateKey.fromLogin(user, PASSWORD, role)
    fun wif(user: String, role: KeyRole) = key(user, role).toWif()
    fun pub(user: String, role: KeyRole) = key(user, role).publicKey().toString()

    /** condenser_api.get_accounts JSON for [user] with every role's key; [postingApps] in posting account_auths. */
    fun accountJson(user: String, postingApps: List<String> = emptyList()): String {
        fun auth(role: KeyRole, apps: List<String> = emptyList()) =
            """{"weight_threshold":1,"account_auths":[${apps.joinToString(",") { "[\"$it\",1]" }}],"key_auths":[["${pub(user, role)}",1]]}"""
        return """{"name":"$user","owner":${auth(KeyRole.OWNER)},"active":${auth(KeyRole.ACTIVE)},"posting":${auth(KeyRole.POSTING, postingApps)},""" +
            """"memo_key":"${pub(user, KeyRole.MEMO)}","json_metadata":"","posting_json_metadata":"","reputation":0,"post_count":1,"last_owner_update":"1970-01-01T00:00:00"}"""
    }
}

/**
 * Ecency's token endpoint and HiveSigner's API, scripted: a signed code exchanges for tokens of its author,
 * `refresh-<user>` refreshes, `hs-code-<user>` is a HiveSigner OAuth code, a HiveAuth code exchanges for its
 * author. [down] makes every call a network failure, [refuse] answers 401.
 */
class FakeAuthBackend {
    var down = false
    var refuse = false

    /** Answers Ecency private API calls (`/private-api/...`); null leaves them to the token logic (HTTP 400). */
    var privateApi: ((AuthHttpRequest) -> HttpResult)? = null
    private val recorder = FakeAuthHttp { request -> answer(request) }

    /** Runs before a request is answered: suspend here to hold an answer back (a slow network). */
    var gate: (suspend (AuthHttpRequest) -> Unit)? = null
    val http = com.ecency.core.auth.AuthHttp { request ->
        gate?.invoke(request)
        recorder.send(request)
    }
    val sent: List<AuthHttpRequest> get() = recorder.sent

    /** Answers Ecency REST calls (private API, search, translation, polls) first; null falls through to the token fake. */
    var rest: ((AuthHttpRequest) -> HttpResult?)? = null

    private fun answer(request: AuthHttpRequest): HttpResult {
        rest?.invoke(request)?.let { return it }
        if (down) throw IllegalStateException("offline")
        if (request.url.contains("/private-api/")) privateApi?.let { return it(request) }
        if (refuse) return HttpResult(401, """{"error":"invalid_grant"}""")
        val body = Json.parseToJsonElement(request.body ?: "{}").jsonObject
        if (request.url.endsWith("/api/broadcast")) return HttpResult(200, """{"result":{"id":"hs-tx-1"}}""")
        val code = body["code"]?.jsonPrimitive?.content ?: return HttpResult(400, "{}")
        val user = when {
            code.startsWith("refresh-") -> code.removePrefix("refresh-")
            code.startsWith("hs-code-") -> code.removePrefix("hs-code-")
            else -> runCatching { HiveSignerMessages.decode(code).authors.first() }
                .recoverCatching { HiveSignerMessages.decode(code, standardBase64 = true).authors.first() }
                .getOrNull() ?: return HttpResult(400, "{}")
        }
        return FakeAuthHttp.tokens(user, access = "access-$user", refresh = "refresh-$user")
    }
}

/**
 * A HiveAuth relay double. `auth_req` gets an `auth_wait`; the test approves with [approveAuth] (it reads the
 * auth key from the wallet link, as a wallet would) or rejects. `sign_req` gets a `sign_wait` and, with
 * [autoApproveSign], a `sign_ack`.
 */
class FakeHasRelay : HasSocketFactory {
    val sent = mutableListOf<JsonObject>()
    private var channel = Channel<String>(Channel.UNLIMITED)
    var autoApproveSign = true
    var waitExpire = 4_000_000_000_000L

    /** False: a `sign_req` gets no answer at all (the relay has it, its `sign_wait` is still to come). */
    var answerSign = true

    /** When set, opening the relay waits for it (nothing is sent before). */
    var openGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null

    /** The HiveAuth key of an account, to read its sign requests as the wallet does (set by [TestApp]). */
    var keyOf: suspend (String) -> String? = { null }

    /** The operations of every sign request read, oldest first. */
    val signedOps = mutableListOf<kotlinx.serialization.json.JsonArray>()

    /**
     * True: the relay has no session of the account (its wallet never signed in here, or the relay forgot it): it passes
     * no sign request on until a wallet approved a sign in ([approveSignIn]), and not even then with [staysUnknown].
     */
    var noSession = false
    var staysUnknown = false

    /** The keys the wallet got with a sign in's link, by account. */
    private val linkKeys = mutableMapOf<String, String>()

    fun push(json: JsonObject) {
        channel.trySend(json.toString())
    }

    /** Speaks on the connection that is open now, also once the client opened another one: an answer goes where its request came from. */
    fun onThisConnection(): (JsonObject) -> Unit = channel.let { ch -> { json -> ch.trySend(json.toString()) } }

    /** When set, closing a connection waits for it. */
    var closeGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null

    /** What the relay answers an `attach_req` (after [drop]): `attach_ack` when true, `attach_nack` when false. */
    var attachAnswer = false

    /** The relay closes the open socket (the client sees it end and reattaches on a new one). */
    fun drop() {
        val old = channel
        channel = Channel(Channel.UNLIMITED)
        old.close()
    }

    /** Chat websockets (`/api/mattermost/websocket`) go here instead of the relay double. */
    var chat: HasSocketFactory? = null

    /** Every address opened (tests check where a token went). */
    val opened = mutableListOf<String>()

    override suspend fun open(host: String): HasSocket {
        opened += host
        if (chat == null || "/api/mattermost/websocket" !in host) openGate?.await()
        chat?.takeIf { "/api/mattermost/websocket" in host }?.let { return it.open(host) }
        val ch = channel
        return object : HasSocket {
            override suspend fun send(text: String) {
                val json = Json.parseToJsonElement(text).jsonObject
                sent += json
                when (json["cmd"]?.jsonPrimitive?.content) {
                    "attach_req" -> push(buildJsonObject { put("cmd", if (attachAnswer) "attach_ack" else "attach_nack"); put("uuid", json["uuid"]?.jsonPrimitive?.content ?: "") })
                    "auth_req" -> push(buildJsonObject { put("cmd", "auth_wait"); put("uuid", "auth-1"); put("expire", waitExpire) })
                    "sign_req" -> {
                        if (noSession) return push(buildJsonObject { put("cmd", "error"); put("error", "Account has not been connected through HAS") })
                        val key = json["account"]?.jsonPrimitive?.content?.let { linkKeys[it] ?: keyOf(it) }
                        val data = json["data"]?.jsonPrimitive?.content
                        if (key != null && data != null) {
                            runCatching { Json.parseToJsonElement(CryptoJsCipher.decrypt(data, key)).jsonObject["ops"] as kotlinx.serialization.json.JsonArray }
                                .getOrNull()?.let { signedOps += it }
                        }
                        if (!answerSign) return
                        push(buildJsonObject { put("cmd", "sign_wait"); put("uuid", "sign-1"); put("expire", waitExpire) })
                        if (autoApproveSign) push(buildJsonObject { put("cmd", "sign_ack"); put("uuid", "sign-1"); put("broadcast", true); put("data", TestApp.HAS_TX) })
                    }
                }
            }
            override val incoming: ReceiveChannel<String> = ch
            override suspend fun close() {
                closeGate?.await()
                ch.close()
                if (channel === ch) channel = Channel(Channel.UNLIMITED)
            }
        }
    }

    /** The wallet approves the login in [link], signing the challenge with [user]'s posting key. */
    fun approveAuth(link: String, user: String, signWith: PrivateKey) {
        val payload = Json.parseToJsonElement(Base64.Default.decode(link.substringAfter("auth_req/")).decodeToString()).jsonObject
        val key = payload["key"]!!.jsonPrimitive.content
        val req = sent.last { it["cmd"]?.jsonPrimitive?.content == "auth_req" }
        val challenge = Json.parseToJsonElement(CryptoJsCipher.decrypt(req["data"]!!.jsonPrimitive.content, key)).jsonObject["challenge"]!!
            .jsonObject["challenge"]!!.jsonPrimitive.content
        val signature = HiveSignerMessages.sign(challenge, signWith)
        val data = """{"token":"has-token-$user","expire":${waitExpire + 1},"challenge":{"challenge":"$signature","pubkey":"${signWith.publicKey()}"}}"""
        push(buildJsonObject { put("cmd", "auth_ack"); put("uuid", "auth-1"); put("data", CryptoJsCipher.encrypt(data, key)) })
    }

    /** What a sign in's [link] tells the wallet: the account, the key, the request. */
    fun linked(link: String): JsonObject = Json.parseToJsonElement(Base64.Default.decode(link.substringAfter("auth_req/")).decodeToString()).jsonObject

    /** The wallet approves the sign in of [link], which asked it to sign nothing. [expire] null: it names no end. */
    fun approveSignIn(link: String, token: String = "has-token-2", expire: Long? = waitExpire + 1) {
        val key = linked(link)["key"]!!.jsonPrimitive.content
        linkKeys[linked(link)["account"]!!.jsonPrimitive.content] = key
        noSession = staysUnknown
        push(buildJsonObject { put("cmd", "auth_ack"); put("uuid", "auth-1"); put("data", CryptoJsCipher.encrypt("""{"token":"$token"${expire?.let { ""","expire":$it""" }.orEmpty()}}""", key)) })
    }

    fun rejectAuth(link: String) {
        val key = Json.parseToJsonElement(Base64.Default.decode(link.substringAfter("auth_req/")).decodeToString()).jsonObject["key"]!!.jsonPrimitive.content
        push(buildJsonObject { put("cmd", "auth_nack"); put("uuid", "auth-1"); put("data", CryptoJsCipher.encrypt("auth-1", key)) })
    }
}
