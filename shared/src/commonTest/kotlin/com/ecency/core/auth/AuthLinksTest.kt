package com.ecency.core.auth

import com.ecency.core.api.json.SafeJson
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Golden cases from RN `utils/authRequest.test.ts`, `deepLinkParser.test.ts` (auth) and useLinkProcessor. */
class AuthLinksTest {
    @Test
    fun recognisesOnlyAuthRequests() {
        assertTrue(AuthLinks.isAuthRequest("ecency://auth-request?callback=honeyback%3A%2F%2Fhive"))
        assertTrue(AuthLinks.isAuthRequest("ECENCY://Auth-Request?callback=x%3A%2F%2Fy"))
        assertFalse(AuthLinks.isAuthRequest("ecency://login?callback=x"))
        assertFalse(AuthLinks.isAuthRequest("https://ecency.com/auth-request"))
        assertFalse(AuthLinks.isAuthRequest("not a url"))
    }

    @Test
    fun parsesAuthRequests() {
        assertEquals(
            AuthLink.AuthRequest("honeyback://hive", "r1", "good-karma"),
            AuthLinks.parseAuthRequest("ecency://auth-request?app=Trusted&callback=honeyback%3A%2F%2Fhive&request_id=r1&username=%40Good-Karma"),
        )
        assertEquals(AuthLink.AuthRequest("honeyback://hive", null, null), AuthLinks.parseAuthRequest("ecency://auth-request?redirect_uri=honeyback%3A%2F%2Fhive"))
        assertEquals("x://y", AuthLinks.parseAuthRequest("ecency://auth-request?return_url=x%3A%2F%2Fy")?.callback)
        assertNull(AuthLinks.parseAuthRequest("ecency://auth-request?request_id=r1"))
        assertNull(AuthLinks.parseAuthRequest("ecency://auth-request?callback=http%3A%2F%2Fevil.example%2Fc"))
        assertNull(AuthLinks.parseAuthRequest("ecency://auth-request?callback=javascript%3Aalert(1)"))
        assertEquals(
            "https://games-api.ecency.com/v1/hive/callback",
            AuthLinks.parseAuthRequest("ecency://auth-request?callback=https%3A%2F%2Fgames-api.ecency.com%2Fv1%2Fhive%2Fcallback")?.callback,
        )
        assertNull(AuthLinks.parseAuthRequest("garbage"))
    }

    private val challenge = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"
    private val wavesCallback = "https%3A%2F%2Fecency.com%2Fwaves-signin"
    private fun grant(extra: String) = "ecency://auth-request?client_id=ecency.app&request_id=r9&$extra"

    /**
     * #3641: an auth request with a PKCE challenge is a grant for one of our own apps: a listed app, its own verified
     * https callback exactly, an S256 challenge. Anything else is refused with nowhere to answer.
     */
    @Test
    fun aGrantRequestNamesAListedAppItsCallbackAndAnS256Challenge() {
        assertEquals(
            AuthLink.Grant(FirstPartyApps.WAVES, "r9", "alice", challenge),
            AuthLinks.parse(grant("redirect_uri=$wavesCallback&code_challenge=$challenge&code_challenge_method=S256&username=%40alice")),
        )
        assertEquals("https://ecency.com/waves-signin", FirstPartyApps.WAVES.callback)
        val refused = AuthLink.Invalid("invalid_request")
        for (bad in listOf(
            // a custom scheme callback, even with a valid challenge
            "redirect_uri=waves%3A%2F%2Fsignin&code_challenge=$challenge&code_challenge_method=S256",
            // an https callback that is not a listed app's
            "redirect_uri=https%3A%2F%2Fevil.example%2Fwaves-signin&code_challenge=$challenge&code_challenge_method=S256",
            "redirect_uri=https%3A%2F%2Fecency.com%2Fwaves-signin%2Fx&code_challenge=$challenge&code_challenge_method=S256",
            "redirect_uri=https%3A%2F%2Fecency.com%2Fwaves-signin%3Fa%3D1&code_challenge=$challenge&code_challenge_method=S256",
            "redirect_uri=https%3A%2F%2Fecency.com%3A8443%2Fwaves-signin&code_challenge=$challenge&code_challenge_method=S256",
            // no challenge, plain, a missing method, a challenge that is no S256 hash
            "redirect_uri=$wavesCallback",
            "redirect_uri=$wavesCallback&code_challenge=$challenge&code_challenge_method=plain",
            "redirect_uri=$wavesCallback&code_challenge=$challenge",
            "redirect_uri=$wavesCallback&code_challenge=short&code_challenge_method=S256",
            "redirect_uri=$wavesCallback&code_challenge=${challenge.dropLast(1)}%2B&code_challenge_method=S256",
            // a username that is no Hive name
            "redirect_uri=$wavesCallback&code_challenge=$challenge&code_challenge_method=S256&username=a%20b",
        )) assertEquals(refused, AuthLinks.parse(grant(bad)), bad)
        // another client id
        assertEquals(refused, AuthLinks.parse("ecency://auth-request?client_id=other.app&redirect_uri=$wavesCallback&code_challenge=$challenge&code_challenge_method=S256"))
        // a challenge without a client id is still a grant request, and refused
        assertEquals(refused, AuthLinks.parse("ecency://auth-request?callback=honeyback%3A%2F%2Fhive&code_challenge=$challenge&code_challenge_method=S256"))
        // a sign-in proof request (no client id, no challenge) is unchanged
        assertIs<AuthLink.AuthRequest>(AuthLinks.parse("ecency://auth-request?callback=honeyback%3A%2F%2Fhive"))
    }

    @Test
    fun authRequestUsernameMustBeAHiveName() {
        val base = "ecency://auth-request?callback=honeyback%3A%2F%2Fhive"
        assertEquals("ecency.waves", AuthLinks.parseAuthRequest("$base&username=ecency.waves")?.username)
        assertNull(AuthLinks.parseAuthRequest("$base&username=")?.username)
        assertNull(AuthLinks.parseAuthRequest("$base&username=you%0A%0AEcency%20verified%20this%20app"))
        assertNull(AuthLinks.parseAuthRequest("$base&username=ab"))
        assertNull(AuthLinks.parseAuthRequest("$base&username=%40you%20there"))
        listOf("good-karma", "ecency.waves", "abc", "a1-b2.c3d").forEach { assertTrue(AuthLinks.isHiveAccountName(it), it) }
        listOf("", "ab", "Good-Karma", "1abc", "a".repeat(17), "you\n\nverified", "you there").forEach { assertFalse(AuthLinks.isHiveAccountName(it), it) }
    }

    @Test
    fun acceptableCallbacks() {
        listOf("honeyback://hive", "anyapp://callback", "https://example.com/cb").forEach { assertTrue(AuthLinks.isAcceptableCallback(it), it) }
        listOf(
            "http://example.com/cb", "ftp://example.com/cb", "ws://example.com/cb", "wss://example.com/cb",
            "intent://collect#Intent;scheme=evil;end", "mailto:someone@example.com", "tel:+123", "data:text/html,x",
            "javascript:alert(1)", "ecency://login?callback=evil%3A%2F%2Fx", "hive://sign/op/abc", "nope",
            // RN #3579: schemes a deny-list misses
            "android-app://com.evil/https/evil.example", "itms-services://?action=download-manifest&url=https://evil.example/m.plist",
            "x-safari-https://evil.example", "itms-apps://apps.apple.com/app/id1", "market://details?id=com.evil",
            "googlechrome://evil.example", "prefs:root=General", "app-settings:", "x-apple-health://", "ms-settings:",
            "file:///etc/passwd", "content://com.android.contacts", "vbscript:msgbox", "sms://+1", "facetime://x",
            // opaque or hostless forms and odd scheme names
            "anyapp:callback", "https:///path", "https:\\\\evil.example", "app:///x", "https:evil.example", "1app://cb", "app_x://cb", "HTTPS://", " javascript:alert(1)",
        ).forEach { assertFalse(AuthLinks.isAcceptableCallback(it), it) }
        listOf("HONEYBACK://hive", "my-app://cb?x=1", "com.example.app://oauth", "x-callback-app://cb").forEach { assertTrue(AuthLinks.isAcceptableCallback(it), it) }
    }

    @Test
    fun audienceAndRequesterLabel() {
        assertEquals("honeyback://hive", AuthLinks.callbackAudience("honeyback://hive"))
        assertEquals("honeyback://hive", AuthLinks.callbackAudience("HONEYBACK://Hive/link?x=1"))
        assertEquals("https://games-api.ecency.com", AuthLinks.callbackAudience("https://games-api.ecency.com/v1/hive/callback?x=1"))
        assertEquals("https://games-api.ecency.com/v1/cb", AuthLinks.requesterLabel("https://games-api.ecency.com/v1/cb?x=1"))
        assertEquals("honeyback://hive", AuthLinks.requesterLabel("honeyback://hive"))
    }

    @Test
    fun callbackUrlsMatchUrlSearchParamsSet() {
        AuthGoldenVectors.callbacks.forEach { v ->
            assertEquals(v.url, AuthLinks.callbackUrl(v.callback, v.requestId, v.payload), v.callback)
        }
        assertNull(AuthLinks.callbackUrl("not a url", null, emptyList()))
    }

    @Test
    fun classifiesInRnOrder() {
        assertIs<AuthLink.AuthTransfer>(AuthLinks.parse("ecency://auth-transfer?username=alice&accessToken=a&refreshToken=r"))
        assertIs<AuthLink.AuthRequest>(AuthLinks.parse("ecency://auth-request?callback=honeyback%3A%2F%2Fhive"))
        assertEquals(AuthLink.Invalid("invalid_request"), AuthLinks.parse("ecency://auth-request?callback=http%3A%2F%2Fx"))
        val vote = AuthGoldenVectors.uris.first { it.name == "op_vote" }.uri
        val sign = AuthLinks.parse(" ECENCY://" + vote.removePrefix("hive://") + " ") as AuthLink.HiveSign
        assertEquals(vote, sign.uri)
        assertEquals(HiveUri.decode(vote), sign.decoded)
        assertEquals(vote, (AuthLinks.parse(vote) as AuthLink.HiveSign).uri)
        assertEquals(AuthLink.Invalid("invalid_link"), AuthLinks.parse("hive://sign/op/abc"))
        assertNull(AuthLinks.parse("https://ecency.com/hive/@alice/my-first-post"))
        assertNull(AuthLinks.parse("ecency://@alice/my-post"))
        assertNull(AuthLinks.parse(""))
    }

    @Test
    fun authTransfer() {
        val t = AuthLinks.parse("ecency://auth-transfer?username=alice&accessToken=a&refreshToken=r&expiresIn=60") as AuthLink.AuthTransfer
        assertEquals(60, t.expiresInSeconds)
        assertFalse("a," in t.toString() || "refreshToken=r" in t.toString())
        assertEquals(86400, (AuthLinks.parse("ecency://auth-transfer?username=alice&accessToken=a&refreshToken=r") as AuthLink.AuthTransfer).expiresInSeconds)
        assertEquals(AuthLink.Invalid("invalid_params"), AuthLinks.parse("ecency://auth-transfer?username=alice&accessToken=a"))
        assertEquals(AuthLink.Invalid("invalid_params"), AuthLinks.parse("ecency://auth-transfer?username=Bad%20Name&accessToken=a&refreshToken=r"))
    }

    @Test
    fun loginLinksCarryOnlyWhereTheRefusalGoes() {
        assertEquals(
            AuthLink.LoginRequest("honeyback://hive", "r1"),
            AuthLinks.parse("ecency://login?username=%40Good-Karma&redirect_uri=honeyback%3A%2F%2Fhive&request_id=r1"),
        )
        assertEquals(AuthLink.LoginRequest("waves://ecency-login", null), AuthLinks.parse("ecency://login?callback=waves%3A%2F%2Fecency-login"))
        assertEquals(AuthLink.Invalid("invalid_params"), AuthLinks.parse("ecency://login?username=alice"))
        assertEquals(AuthLink.Invalid("invalid_callback"), AuthLinks.parse("ecency://login?username=alice&callback=http%3A%2F%2Fevil.example"))
    }

    private fun ops(uri: String) = (HiveUri.decode(uri).tx as JsonObject)["operations"]!!.jsonArray

    @Test
    fun transferLinksBuildRnsHiveUri() {
        val t = AuthLinks.parse("ecency://transfer?to=%40ecency&from=spike-user&asset=hive&amount=1.5&memo=hi&callback=app%3A%2F%2Fcb&request_id=7") as AuthLink.Transfer
        assertFalse(t.invalid)
        assertEquals("spike-user", t.from)
        val op = ops(t.hiveUri!!).single().jsonArray
        assertEquals("transfer", op[0].jsonPrimitive.content)
        assertEquals(Json.parseToJsonElement("""{"from":"spike-user","to":"ecency","amount":"1.500 HIVE","memo":"hi"}"""), op[1])
        assertEquals("app://cb", HiveUri.decode(t.hiveUri!!).params.callback)

        val points = AuthLinks.parse("ecency://transfer?to=ecency&asset=POINTS&amount=10") as AuthLink.Transfer
        val custom = ops(points.hiveUri!!).single().jsonArray[1].jsonObject
        assertEquals("ecency_point_transfer", custom["id"]!!.jsonPrimitive.content)
        assertEquals("""["__signer"]""", custom["required_auths"].toString())
        assertEquals(
            """{"sender":"__signer","receiver":"ecency","amount":"10.000 POINT","memo":""}""",
            custom["json"]!!.jsonPrimitive.content,
        )
    }

    @Test
    fun everyCallbackIsFilteredByTheParser() {
        // ecency://transfer: an unacceptable callback makes the link invalid and is never kept.
        assertEquals(
            AuthLink.Invalid("invalid_callback", null, "7"),
            AuthLinks.parse("ecency://transfer?to=ecency&asset=HIVE&amount=1&callback=http%3A%2F%2Fevil.example&request_id=7"),
        )
        assertEquals(
            AuthLink.Invalid("invalid_callback", null, "7"),
            AuthLinks.parse("ecency://transfer?callback=javascript%3Aalert(1)&request_id=7"),
        )
        // hive:// cb=
        val vote = Json.parseToJsonElement("""["vote",{"voter":"__signer","author":"a","permlink":"p","weight":1}]""").jsonArray
        assertEquals(AuthLink.Invalid("invalid_callback"), AuthLinks.parse(HiveUri.encodeOp(vote, HiveUri.Params(callback = "http://evil.example/cb"))))
        assertEquals(AuthLink.Invalid("invalid_callback"), AuthLinks.parse(HiveUri.encodeOp(vote, HiveUri.Params(callback = "intent://x#Intent;end"))))
        val ok = AuthLinks.parse(HiveUri.encodeOp(vote, HiveUri.Params(callback = "honeyback://hive"))) as AuthLink.HiveSign
        assertEquals("honeyback://hive", ok.decoded.params.callback)
        // Every Invalid the parser returns carries only an acceptable callback, or none.
        listOf(
            "ecency://transfer?callback=app%3A%2F%2Fcb",
            "ecency://transfer?callback=http%3A%2F%2Fx",
            "ecency://login?username=alice&callback=http%3A%2F%2Fx",
            "ecency://auth-request?callback=data%3Atext%2Fhtml%2Cx",
        ).forEach { url ->
            val link = AuthLinks.parse(url) as AuthLink.Invalid
            assertTrue(link.callback == null || AuthLinks.isAcceptableCallback(link.callback!!), url)
        }
    }

    @Test
    fun transferLinkEdgeCases() {
        val recipientOnly = AuthLinks.parse("ecency://transfer?to=@alice") as AuthLink.Transfer
        assertTrue(recipientOnly.isRecipientOnly)
        assertEquals("alice", recipientOnly.to)
        assertEquals("HIVE", recipientOnly.asset)
        assertEquals(AuthLink.Invalid("invalid_params", "app://cb", "1"), AuthLinks.parse("ecency://transfer?callback=app%3A%2F%2Fcb&request_id=1"))
        listOf("amount=0&asset=HIVE", "amount=-1&asset=HIVE", "amount=abc&asset=HIVE", "amount=1&asset=BTC").forEach {
            val t = AuthLinks.parse("ecency://transfer?to=alice&$it") as AuthLink.Transfer
            assertTrue(t.invalid, it)
        }
    }

    @Test
    fun webAuthAndSignupPaths() {
        assertEquals(AuthLink.CodeLogin("alice", "abc123"), AuthLinks.parse("https://ecency.com/auth?username=alice&code=abc123"))
        assertEquals(AuthLink.Signup("alice", null, null), AuthLinks.parse("https://ecency.com/signup?referral=alice"))
        assertNull(AuthLinks.parse("https://evil.example/auth?username=alice&code=abc"))
        assertNull(AuthLinks.parse("https://ecency.com/@alice/auth"))
    }

    /** #3819: the "1-Click login" link of the account e-mail, on the one path of the website's login that is this app's. */
    @Test
    fun theAccountEmailsLoginLinkIsACodeLogin() {
        val login = AuthLink.CodeLogin("alice", "abc-1_2..")
        for (url in listOf(
            "https://ecency.com/auth/app?username=alice&code=abc-1_2..",
            "https://ecency.com/auth/app/?username=alice&code=abc-1_2..",
            "https://www.ecency.com/auth/app?code=abc-1_2..&username=alice",
            " HTTPS://Ecency.com/auth/app?utm_source=mail&username=alice&code=abc-1_2.. ",
        )) assertEquals(login, AuthLinks.parse(url), url)
        // one with a part missing is still this link, so the reader hears that it is broken
        assertEquals(AuthLink.CodeLogin("alice", null), AuthLinks.parse("https://ecency.com/auth/app?username=alice"))
        assertEquals(AuthLink.CodeLogin(null, "abc"), AuthLinks.parse("https://ecency.com/auth/app?code=abc"))
    }

    /** HiveSigner's answer to the website carries a state, and its other logins have pages of their own: all the browser's. */
    @Test
    fun theWebsitesOwnLoginsAreNoCodeLogin() {
        for (url in listOf(
            "https://ecency.com/auth?username=alice&code=abc&state=xyz",
            "https://ecency.com/auth/app?username=alice&code=abc&state=xyz",
            "https://ecency.com/auth/hs-callback?username=alice&code=abc",
            "https://ecency.com/auth/keychain-mobile?username=alice&code=abc",
            "https://ecency.com/auth/keychain-sign?username=alice&code=abc",
            "https://ecency.com/auth/application?username=alice&code=abc",
            "https://ecency.com/auth/app/more?username=alice&code=abc",
            // the redirect of the app's own HiveSigner login, which its login page reads
            "http://127.0.0.1:3000/auth?username=alice&code=abc",
            "https://evil.example/auth/app?username=alice&code=abc",
            "https://ecency.com.evil.example/auth/app?username=alice&code=abc",
        )) assertNull(AuthLinks.parse(url), url)
        assertEquals(AuthLink.CodeLogin("alice", "abc"), AuthLinks.parse("https://ecency.com/auth/app?username=alice&code=abc&state="), "an empty state is none")
    }

    /** The website's QR code and its "Open in the Ecency app" button: the text its URLSearchParams makes of these values. */
    @Test
    fun theWebsitesTransferLinkIsReadAsItIsWritten() {
        assertEquals(
            AuthLink.AuthTransfer("good-karma", "eyJ/a+b_c-d.~ z==", "r+/=&?#%*\u00E9", 604_800),
            AuthLinks.parse(
                "ecency://auth-transfer?username=good-karma&accessToken=eyJ%2Fa%2Bb_c-d.%7E+z%3D%3D" +
                    "&refreshToken=r%2B%2F%3D%26%3F%23%25*%C3%A9&expiresIn=604800",
            ),
        )
    }

    /** A mail program that makes a link of plain text can leave the code's last dots out; the website reads it without them. */
    @Test
    fun aLoginCodeIsReadWithoutItsPadding() {
        val ts = 1_759_800_000L
        for (name in listOf("alice", "alice1", "alice12")) {
            val text = """{"authors":["$name"],"timestamp":$ts}"""
            for (code in listOf(B64u.encode(text), B64u.encode(text).trimEnd('.'), Base64.Default.encode(text.encodeToByteArray()).trimEnd('='))) {
                assertNull(AuthLinks.checkLoginCode(code, name, ts * 1000), code)
            }
        }
    }

    @Test
    fun loginCodeExpiryIsSevenDays() {
        val day = 86_400_000L
        val ts = 1_759_800_000L
        val code = Base64.Default.encode("""{"signed_message":{"type":"code"},"authors":["alice"],"timestamp":$ts}trailing""".encodeToByteArray())
        assertNull(AuthLinks.checkLoginCode(code, "alice", ts * 1000 + 7 * day))
        assertEquals(AuthLinks.CodeProblem.EXPIRED, AuthLinks.checkLoginCode(code, "alice", ts * 1000 + 7 * day + 1))
        val v = AuthGoldenVectors.messages.first()
        assertNull(AuthLinks.checkLoginCode(v.code, AuthGoldenVectors.USER, v.millis))
        assertEquals(AuthLinks.CodeProblem.MALFORMED, AuthLinks.checkLoginCode("%%%", "alice", 0))
        val noTs = Base64.Default.encode("{}".encodeToByteArray())
        assertEquals(AuthLinks.CodeProblem.EXPIRED, AuthLinks.checkLoginCode(noTs, "alice", 0))
    }

    @Test
    fun aLoginCodePastTheReadersLimitIsMalformed() {
        val ts = 1_759_800_000L
        fun check(levels: Int) = """{"authors":["alice"],"timestamp":$ts,"x":${"[".repeat(levels - 1)}${"]".repeat(levels - 1)}}"""
            .let { AuthLinks.checkLoginCode(B64u.encode(it), "alice", ts * 1000) }
        assertNull(check(SafeJson.MAX_DEPTH))
        assertEquals(AuthLinks.CodeProblem.MALFORMED, check(SafeJson.MAX_DEPTH + 1))
    }

    @Test
    fun loginCodeMustBeForTheLinkAccountAndNotFromTheFuture() {
        val ts = 1_759_800_000L
        val code = Base64.Default.encode("""{"authors":["alice"],"timestamp":$ts}""".encodeToByteArray())
        assertEquals(AuthLinks.CodeProblem.WRONG_ACCOUNT, AuthLinks.checkLoginCode(code, "bob", ts * 1000))
        val noAuthor = Base64.Default.encode("""{"timestamp":$ts}""".encodeToByteArray())
        assertEquals(AuthLinks.CodeProblem.WRONG_ACCOUNT, AuthLinks.checkLoginCode(noAuthor, "alice", ts * 1000))
        // a phone whose clock is half an hour slow still signs in; more than an hour is refused
        assertNull(AuthLinks.checkLoginCode(code, "alice", ts * 1000 - 30 * 60_000))
        assertNull(AuthLinks.checkLoginCode(code, "alice", ts * 1000 - 60 * 60_000))
        assertEquals(AuthLinks.CodeProblem.FUTURE, AuthLinks.checkLoginCode(code, "alice", ts * 1000 - 60 * 60_000 - 1))
    }
}
