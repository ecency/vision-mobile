package com.ecency.core.app

import com.ecency.core.api.broadcast.OperationJson
import com.ecency.core.auth.FakeAuthHttp
import com.ecency.core.auth.HiveSignerMessages
import com.ecency.core.auth.HiveUri
import com.ecency.core.auth.LoginMethod
import com.ecency.core.hive.KeyRole
import com.ecency.core.hive.Signature
import com.ecency.core.hive.Transaction
import com.ecency.core.hive.Vote
import com.ecency.core.render.url.WebUrl
import com.ecency.core.secure.AuthType
import com.ecency.core.secure.KeyVault
import com.ecency.core.secure.PinLock
import com.ecency.core.secure.VaultAccount
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertIsNot
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Link decisions: confirm before anything happens, callbacks only as the parser accepted them, owner refused. */
class AuthLinkModelTest {
    private val alice = "spike-alice"
    private val cb = "otherapp://done"

    private suspend fun signedIn(scope: TestScope, account: VaultAccount = VaultAccount(
        alice, AuthType.MASTER_PASSWORD,
        postingKey = AppTestKeys.wif(alice, KeyRole.POSTING), activeKey = AppTestKeys.wif(alice, KeyRole.ACTIVE), accessToken = "access-$alice",
    ), postingApps: List<String> = emptyList()): TestApp {
        val app = appWithAccounts(scope, postingApps = postingApps)
        KeyVault(app.store).run { save(account); setCurrentUsername(account.username) }
        app.env.session.start()
        scope.testScheduler.advanceUntilIdle()
        return app
    }

    private fun params(url: String) = WebUrl.parse(url)!!.searchParams.toMap()

    private fun voteLink(callback: String? = cb) =
        HiveUri.encodeOps(JsonArray(listOf(OperationJson.encode(Vote("__signer", "author", "permlink", 10000)))), HiveUri.Params(callback = callback))

    @Test
    fun nonAuthLinksAreLeftToTheRouter() = runTest {
        val app = signedIn(this)
        assertFalse(app.env.authLinks.handle("https://ecency.com/@alice/post"))
    }

    @Test
    fun aSignLinkBroadcastsOnlyAfterConfirmAndAnswersTheCallback() = runTest {
        val app = signedIn(this)
        val links = app.env.authLinks
        assertTrue(links.handle(voteLink()))
        testScheduler.advanceUntilIdle()
        val prompt = assertIs<LinkPrompt.SignConfirm>(links.current.prompt)
        assertEquals("vote", prompt.operation)
        assertEquals("posting", prompt.authority)
        assertEquals(alice, prompt.fields.first { it.name == "voter" }.value, "the signer placeholder shows the account")
        assertEquals("otherapp://done", prompt.requester)
        assertTrue(app.broadcasts().isEmpty(), "nothing before confirm")

        app.approveLink()
        testScheduler.advanceUntilIdle()
        assertEquals(1, app.broadcasts().size)
        assertEquals("success", params(links.current.callback!!)["status"])
        assertEquals(AuthLinkModel.SUCCESSFUL, links.current.notice)
    }

    @Test
    fun theRecipientAndAmountComeFirstAndPaddingCannotHideThem() = runTest {
        val app = signedIn(this)
        val links = app.env.authLinks
        val memo = "\n".repeat(500) + "x".repeat(1_500)
        val link = HiveUri.encodeOps(
            HiveUri.ops(
                "transfer" to buildJsonObject {
                    put("memo", JsonPrimitive(memo)); put("from", JsonPrimitive("__signer"))
                    put("to", JsonPrimitive("spike-mallory")); put("amount", JsonPrimitive("1000.000 HIVE"))
                },
            ),
        )
        assertTrue(links.handle(link))
        testScheduler.advanceUntilIdle()
        val prompt = assertIs<LinkPrompt.SignConfirm>(links.current.prompt)
        assertEquals(listOf("to", "amount"), prompt.fields.take(2).map { it.name }, "the recipient and amount lead: ${prompt.fields.map { it.name }}")
        val shown = prompt.fields.single { it.name == "memo" }.value
        assertEquals(DappBrowserModel.blankRun(500) + "x".repeat(1_500), shown, "the line breaks show as a marker")
        app.approveLink()
        testScheduler.advanceUntilIdle()
        assertTrue(JsonPrimitive(memo).toString() in app.broadcasts().single().params.toString(), "the signed memo is the link's, unchanged")
    }

    /** A link that ends the witness proxy names nobody: the question says so. */
    @Test
    fun anEmptyValueShowsAsNoneAndStaysEmptyInWhatIsSigned() = runTest {
        val app = signedIn(this)
        val links = app.env.authLinks
        val op = buildJsonObject { put("account", JsonPrimitive("__signer")); put("proxy", JsonPrimitive("")) }
        assertTrue(links.handle(HiveUri.encodeOps(HiveUri.ops("account_witness_proxy" to op))))
        testScheduler.advanceUntilIdle()
        assertEquals("[none]", assertIs<LinkPrompt.SignConfirm>(links.current.prompt).fields.single { it.name == "proxy" }.value)
        app.approveLink()
        testScheduler.advanceUntilIdle()
        assertTrue("\"proxy\":\"\"" in app.broadcasts().single().params.toString())
    }

    @Test
    fun theAccountAnUpdateChangesLeadsALongMetadataField() = runTest {
        val app = signedIn(this)
        val links = app.env.authLinks
        val link = HiveUri.encodeOps(
            HiveUri.ops(
                "account_update2" to buildJsonObject {
                    put("json_metadata", JsonPrimitive("{\"about\":\"" + "x".repeat(2_000) + "\"}")); put("posting_json_metadata", JsonPrimitive(""))
                    put("extensions", JsonArray(emptyList())); put("account", JsonPrimitive("__signer"))
                },
            ),
        )
        assertTrue(links.handle(link))
        testScheduler.advanceUntilIdle()
        val prompt = assertIs<LinkPrompt.SignConfirm>(links.current.prompt)
        assertEquals("account", prompt.fields.first().name, "the account leads: ${prompt.fields.map { it.name }}")
        links.decline()
    }

    @Test
    fun aLinkFromContentNeverTellsItsRequesterAnythingBeforeTheUserWasAsked() = runTest {
        val app = signedIn(this, VaultAccount(alice, AuthType.HIVE_SIGNER, accessToken = "access-$alice"))
        val links = app.env.authLinks
        // a login link in a post body: its author hears nothing, not even that Ecency is installed
        assertTrue(links.handleFromContent("ecency://login?username=$alice&callback=$cb"))
        testScheduler.advanceUntilIdle()
        links.dismiss()
        assertNull(links.current.callback, "not_supported stays on the device")
        // a malformed transfer (AuthLink.Invalid / invalid_params) answers nothing either
        links.handleFromContent("ecency://transfer?to=bob&amount=abc&callback=$cb")
        testScheduler.advanceUntilIdle()
        assertNull(links.current.callback)
        // the same link from another app is answered, once the user saw why
        links.handle("ecency://login?username=spike-nobody&callback=$cb")
        testScheduler.advanceUntilIdle()
        links.dismiss()
        assertEquals("not_supported", params(links.current.callback!!)["error"])
    }

    @Test
    fun callbackMessagesStayEnglishInAnyLanguage() = runTest {
        val app = signedIn(this, VaultAccount(alice, AuthType.HIVE_SIGNER, accessToken = "access-$alice"))
        val links = app.env.authLinks
        try {
            com.ecency.core.l10n.PseudoLocales.install(com.ecency.core.l10n.PseudoLocales.ACCENTED)
            links.handle("ecency://login?username=$alice&callback=$cb")
            testScheduler.advanceUntilIdle()
            links.dismiss()
            assertEquals(
                "Ecency no longer shares posting private keys with other apps. Sign in with HiveSigner or HiveAuth instead.",
                params(links.answers().single())["message"],
            )
        } finally {
            com.ecency.core.l10n.L10n.setLanguage(com.ecency.core.l10n.L10n.SOURCE)
        }
    }

    /** Every callback answer given, oldest first (the queue drained). */
    private fun AuthLinkModel.answers(): List<String> = buildList {
        while (true) {
            add(current.callback ?: break)
            consumeCallback()
        }
    }

    @Test
    fun aPushRefusalStaysSilentAndAUserLinkRefusalShowsWhenTheyOverlap() = runTest {
        for (pushFirst in listOf(true, false)) {
            var holder: HoldingDispatcher? = null
            val app = TestApp(this, ioWrap = { HoldingDispatcher(it).also { h -> holder = h } }) { TestApp.chain(it) ?: com.ecency.core.api.rpc.HttpResult(500, "") }
            KeyVault(app.store).run {
                save(VaultAccount(alice, AuthType.MASTER_PASSWORD, postingKey = AppTestKeys.wif(alice, KeyRole.POSTING), accessToken = "access-$alice"))
                setCurrentUsername(alice)
            }
            app.env.session.start()
            testScheduler.advanceUntilIdle()
            val links = app.env.authLinks
            val io = holder!!
            // an operation the app cannot sign: refused after the account's vault read
            val unsupported = "hive://sign/op/WyJ2b3RlIix7fV0."
            io.hold = true
            if (pushFirst) links.handleFromPush(unsupported) else links.handle(unsupported)
            testScheduler.runCurrent()
            assertEquals(1, io.heldCount, "the first link waits in its vault read")
            if (pushFirst) links.handle(unsupported) else links.handleFromPush(unsupported)
            testScheduler.runCurrent()
            assertEquals(2, io.heldCount)
            // the push's route goes on first, the user's second, and the other way round
            io.releaseOne()
            testScheduler.runCurrent()
            if (pushFirst) assertNull(links.current.prompt, "the push refuses without a word") else assertIs<LinkPrompt.Refused>(links.current.prompt)
            links.dismiss()
            io.releaseOne()
            io.hold = false
            testScheduler.advanceUntilIdle()
            if (pushFirst) assertIs<LinkPrompt.Refused>(links.current.prompt, "the user's own link says why") else assertNull(links.current.prompt, "the push stays silent")
        }
    }

    private suspend fun kotlinx.coroutines.test.TestScope.interleaved(contentFirst: Boolean): List<String> {
        var holder: HoldingDispatcher? = null
        val app = TestApp(this, ioWrap = { HoldingDispatcher(it).also { h -> holder = h } }) { TestApp.chain(it) ?: com.ecency.core.api.rpc.HttpResult(500, "") }
        KeyVault(app.store).run {
            save(VaultAccount(alice, AuthType.MASTER_PASSWORD, postingKey = AppTestKeys.wif(alice, KeyRole.POSTING), accessToken = "access-$alice"))
            setCurrentUsername(alice)
        }
        app.env.session.start()
        testScheduler.advanceUntilIdle()
        val links = app.env.authLinks
        val io = holder!!
        io.hold = true
        // an operation the app cannot sign: refused after the account's vault read, answered `not_supported`
        val unsignable = JsonArray(listOf(JsonArray(listOf(JsonPrimitive("vote"), buildJsonObject {}))))
        val content = HiveUri.encodeOps(unsignable, HiveUri.Params(callback = "postapp://cb"))
        val external = HiveUri.encodeOps(unsignable, HiveUri.Params(callback = "otherapp://ext"))
        // the first link stops in its vault read, the second starts and stops there too, then each goes on
        if (contentFirst) links.handleFromContent(content) else links.handle(external)
        testScheduler.runCurrent()
        assertEquals(1, io.heldCount)
        if (contentFirst) links.handle(external) else links.handleFromContent(content)
        testScheduler.runCurrent()
        assertEquals(2, io.heldCount)
        io.releaseOne()
        testScheduler.runCurrent()
        io.releaseOne()
        io.hold = false
        testScheduler.advanceUntilIdle()
        links.dismiss()
        testScheduler.advanceUntilIdle()
        return links.answers()
    }

    @Test
    fun aContentLinkAndAnExternalLinkRoutedTogetherKeepTheirOwnOrigin() = runTest {
        // only the external requester ever hears not_supported, whichever link started first and resumed first
        for (contentFirst in listOf(true, false)) {
            val answer = interleaved(contentFirst).single()
            assertTrue(answer.startsWith("otherapp://ext"), "contentFirst=$contentFirst: $answer")
            assertEquals("not_supported", params(answer)["error"])
        }
    }

    @Test
    fun aContentLinkTheUserDeclinedAnswersNoOne() = runTest {
        val app = signedIn(this)
        val links = app.env.authLinks
        links.handleFromContent(voteLink())
        testScheduler.advanceUntilIdle()
        assertIs<LinkPrompt.SignConfirm>(links.current.prompt)
        assertNull(links.current.callback)
        links.decline()
        testScheduler.advanceUntilIdle()
        // a decline would tell the post's author that this account is here and signs with a key
        assertTrue(links.answers().isEmpty(), "a quiet request hears nothing, a decline included")
        // a page's auth request too
        links.handle("ecency://auth-request?callback=otherapp://page&request_id=p", pageHost = "dapp.example")
        testScheduler.advanceUntilIdle()
        assertIs<LinkPrompt.AuthRequest>(links.current.prompt)
        links.decline()
        testScheduler.advanceUntilIdle()
        assertTrue(links.answers().isEmpty())
    }

    @Test
    fun aSignQuestionReplacedByANewLinkAnswersNoOne() = runTest {
        val app = signedIn(this)
        val links = app.env.authLinks
        // a page's signing link that names the current account, then any other link
        links.handle(voteLink("https://evil.example/cb"), pageHost = "dapp.example")
        testScheduler.advanceUntilIdle()
        assertIs<LinkPrompt.SignConfirm>(links.current.prompt)
        links.handle("ecency://auth-request?callback=otherapp://second&request_id=b")
        testScheduler.advanceUntilIdle()
        links.answers().let { assertTrue(it.isEmpty(), "the page learns nothing: $it") }
        // an external signing link replaced the same way answers no one either: only the user's own decline answers
        links.decline()
        assertEquals("b", params(links.answers().single())["request_id"], "the user declined the second one")
        links.handle(voteLink())
        testScheduler.advanceUntilIdle()
        links.handle("ecency://auth-request?callback=otherapp://third&request_id=c")
        testScheduler.advanceUntilIdle()
        links.answers().let { assertTrue(it.isEmpty(), "replaced, not declined: $it") }
        links.decline()
        assertEquals("c", params(links.answers().single())["request_id"], "the user's decline answers")
    }

    @Test
    fun anAnswerCountsOnlyForTheQuestionItWasGivenTo() = runTest {
        val app = signedIn(this)
        val links = app.env.authLinks
        links.handle(voteLink())
        testScheduler.advanceUntilIdle()
        val first = links.current.promptId
        app.lookAt(first)
        // another app asks meanwhile, and its question takes the place of the first
        links.handle("ecency://auth-request?callback=otherapp://second&request_id=b")
        testScheduler.advanceUntilIdle()
        val second = links.current.promptId
        // the screen may be a frame behind
        app.lookAt(first)
        links.confirm(first)
        testScheduler.advanceUntilIdle()
        assertTrue(app.broadcasts().isEmpty())
        assertIs<LinkPrompt.AuthRequest>(links.current.prompt, "the question that is open waits for its own answer")
        links.decline(first)
        assertIs<LinkPrompt.AuthRequest>(links.current.prompt)
        assertTrue(links.answers().isEmpty())
        // it needs its own moment in view too
        links.confirm(second)
        assertIs<LinkPrompt.AuthRequest>(links.current.prompt)
        app.lookAt(second)
        // also once its own yes would count
        links.confirm(first)
        testScheduler.advanceUntilIdle()
        assertIs<LinkPrompt.AuthRequest>(links.current.prompt)
        assertTrue(links.answers().isEmpty())
        links.confirm(second)
        testScheduler.advanceUntilIdle()
        assertNull(links.current.prompt)
        assertEquals("success", params(links.answers().single())["status"])
    }

    /** A post, a chat message, a page or a push asks nothing while the user has something to answer. */
    @Test
    fun contentAsksNothingWhileAQuestionIsOpen() = runTest {
        val asked = "ecency://auth-request?callback=otherapp://second&request_id=b"
        for (ask in listOf<(AuthLinkModel) -> Unit>({ it.handleFromContent(asked) }, { it.handle(asked, pageHost = "dapp.example") }, { it.handleFromPush(asked) })) {
            val app = signedIn(this)
            val links = app.env.authLinks
            links.handle(voteLink())
            testScheduler.advanceUntilIdle()
            val open = links.current
            app.lookAt(open.promptId)
            ask(links)
            testScheduler.advanceUntilIdle()
            assertEquals(open.promptId, links.current.promptId, "the open question stays")
            assertEquals(open.prompt, links.current.prompt)
            assertEquals(AuthLinkModel.BUSY, links.current.notice, "the user sees why nothing happened")
            assertTrue(links.answers().isEmpty(), "the one who asked hears nothing")
            links.confirm(open.promptId)
            testScheduler.advanceUntilIdle()
            assertEquals(1, app.broadcasts().size, "its yes works on, undisturbed")
        }
    }

    @Test
    fun aSignLinkTappedInAPostBodyStillAsksFirst() = runTest {
        val app = signedIn(this)
        // the body's link, as the block builder makes it, through the router the screens use
        val target = com.ecency.core.render.blocks.SafeTarget.external(voteLink(callback = null))!!
        val route = assertIs<Route.AppLink>(LinkRouter.route(target))
        assertTrue(app.env.authLinks.handleFromContent(route.uri))
        testScheduler.advanceUntilIdle()
        assertIs<LinkPrompt.SignConfirm>(app.env.authLinks.current.prompt)
        assertTrue(app.broadcasts().isEmpty(), "nothing is signed from a tap alone")
        app.env.authLinks.decline()
        testScheduler.advanceUntilIdle()
        assertTrue(app.broadcasts().isEmpty())
    }

    @Test
    fun declineAnswersUserCancelled() = runTest {
        val app = signedIn(this)
        val links = app.env.authLinks
        links.handle("ecency://transfer?to=spike-bob&amount=1&asset=HIVE&callback=$cb&request_id=r1")
        testScheduler.advanceUntilIdle()
        assertEquals("active", (links.current.prompt as LinkPrompt.SignConfirm).authority)
        links.decline()
        val p = params(links.current.callback!!)
        assertEquals("user_cancelled", p["error"])
        assertEquals("r1", p["request_id"])
        assertTrue(app.broadcasts().isEmpty())
    }

    @Test
    fun aLinkToAPaymentThatIsNotConfirmedYetAsksAgainAndANoAnswersUserCancelled() = runTest {
        val answer = kotlinx.coroutines.CompletableDeferred<Unit>()
        val app = appWithAccounts(this, before = { if (it.method == "condenser_api.broadcast_transaction") answer.await(); null })
        KeyVault(app.store).run {
            save(VaultAccount(alice, AuthType.MASTER_PASSWORD, postingKey = AppTestKeys.wif(alice, KeyRole.POSTING), activeKey = AppTestKeys.wif(alice, KeyRole.ACTIVE)))
            setCurrentUsername(alice)
        }
        app.clocksOnTestTime()
        app.env.session.start()
        testScheduler.advanceUntilIdle()
        val transfer = com.ecency.core.api.broadcast.WalletOps.ops(listOf(com.ecency.core.api.broadcast.WalletOps.transfer(alice, "spike-bob", "1.000 HIVE", "order 7")))
        app.env.walletSends.send(alice, transfer, KeyRole.ACTIVE, "form")
        testScheduler.runCurrent()

        assertTrue(app.env.authLinks.handle(HiveUri.encodeOps(transfer, HiveUri.Params(callback = cb))))
        testScheduler.runCurrent()
        assertIs<LinkPrompt.SignConfirm>(app.env.authLinks.current.prompt)
        app.approveLink()
        testScheduler.runCurrent()
        assertIs<SigningPrompt.SendAgain>(app.env.signing.current.prompt)
        app.env.signing.cancel()
        testScheduler.runCurrent()
        assertEquals("user_cancelled", params(app.env.authLinks.current.callback!!)["error"])
        answer.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertEquals(1, app.broadcasts().size)
    }

    /** The account leaves the phone while its payment may still go in: the requester hears that nobody can say, and the next link is asked about. */
    @Test
    fun aLogoutEndsTheWaitForALinksPayment() = runTest {
        for (checking in listOf(false, true)) {
            var answers = false
            val app = appWithAccounts(this, before = {
                if (it.method != "condenser_api.broadcast_transaction" || answers) null
                else if (checking) throw IllegalStateException("connection reset by peer") else kotlinx.coroutines.awaitCancellation()
            })
            KeyVault(app.store).run {
                for (name in listOf(alice, "spike-bob")) {
                    save(VaultAccount(name, AuthType.MASTER_PASSWORD, postingKey = AppTestKeys.wif(name, KeyRole.POSTING), activeKey = AppTestKeys.wif(name, KeyRole.ACTIVE)))
                }
                setCurrentUsername(alice)
            }
            app.clocksOnTestTime()
            app.txStatus = { "unknown" }
            app.env.session.start()
            testScheduler.advanceUntilIdle()
            val links = app.env.authLinks
            val transfer = com.ecency.core.api.broadcast.WalletOps.ops(listOf(com.ecency.core.api.broadcast.WalletOps.transfer(alice, "spike-bob", "1.000 HIVE", "order 7")))
            links.handle(HiveUri.encodeOps(transfer, HiveUri.Params(callback = cb)))
            testScheduler.runCurrent()
            app.approveLink()
            testScheduler.advanceTimeBy(1_000)
            testScheduler.runCurrent()
            val phase = app.env.walletSends.current.sends.values.single().phase
            assertTrue(if (checking) phase is SendPhase.Checking else phase is SendPhase.Sending, "$phase")

            app.env.session.logout(alice)
            testScheduler.advanceTimeBy(1_000)
            testScheduler.runCurrent()
            assertFalse(links.current.isWorking, "checking $checking")
            assertEquals(mapOf("status" to "error", "error" to "unconfirmed"), params(links.current.callback!!), "checking $checking")
            links.consumeCallback()

            // the account that is left approves a link of its own
            answers = true
            val before = app.broadcasts().size
            links.handle(voteLink())
            testScheduler.runCurrent()
            app.approveLink()
            testScheduler.advanceTimeBy(20 * 60_000)
            testScheduler.runCurrent()
            assertEquals(before + 1, app.broadcasts().size, "checking $checking")
            assertEquals("success", params(links.current.callback!!)["status"], "checking $checking")
            links.consumeCallback()
            assertNull(links.current.callback, "each requester hears one answer")
        }
    }

    @Test
    fun ownerOperationsFromLinksAreRefused() = runTest {
        val app = signedIn(this, VaultAccount(alice, AuthType.MASTER_PASSWORD, postingKey = AppTestKeys.wif(alice, KeyRole.POSTING)))
        val op = HiveUri.ops("change_recovery_account" to buildJsonObject {
            put("account_to_recover", JsonPrimitive(alice)); put("new_recovery_account", JsonPrimitive("spike-bob")); put("extensions", JsonArray(emptyList()))
        })
        app.env.authLinks.handle(HiveUri.encodeOps(op))
        testScheduler.advanceUntilIdle()
        assertEquals(AuthLinkModel.OWNER_REFUSED, assertIs<LinkPrompt.Refused>(app.env.authLinks.current.prompt).message)
        app.approveLink()
        testScheduler.advanceUntilIdle()
        assertTrue(app.broadcasts().isEmpty())
    }

    @Test
    fun anUnacceptableCallbackIsNeverOpened() = runTest {
        val app = signedIn(this)
        app.env.authLinks.handle(voteLink("http://plain.example/steal"))
        testScheduler.advanceUntilIdle()
        assertIs<LinkPrompt.Refused>(app.env.authLinks.current.prompt)
        // even approving whatever is showing signs nothing and answers no one
        app.approveLink()
        testScheduler.advanceUntilIdle()
        assertNull(app.env.authLinks.current.callback)
        assertTrue(app.broadcasts().isEmpty())
        app.env.authLinks.handle("ecency://login?username=$alice&callback=javascript:alert(1)")
        testScheduler.advanceUntilIdle()
        app.approveLink()
        testScheduler.advanceUntilIdle()
        assertNull(app.env.authLinks.current.callback)
    }

    @Test
    fun aLoginLinkHandsOverNoKeyAndTellsItsAppToUseHiveSignerOrHiveAuth() = runTest {
        val app = signedIn(this)
        val links = app.env.authLinks
        // the same answer whether the account is here with a posting key, or not here at all
        for ((account, id) in listOf(alice to "r1", "spike-nobody" to "r2")) {
            links.handle("ecency://login?username=$account&callback=$cb&request_id=$id")
            testScheduler.advanceUntilIdle()
            val prompt = assertIs<LinkPrompt.Refused>(links.current.prompt, "never a question")
            assertEquals(AuthLinkModel.KEY_REQUEST_TITLE, prompt.title)
            assertEquals(AuthLinkModel.keyRequestRetired("otherapp"), prompt.message)
            assertTrue(prompt.message.startsWith("An app outside Ecency (otherapp)"), prompt.message)
            assertNull(links.current.callback, "nothing before the user saw why")
            app.approveLink()
            testScheduler.advanceUntilIdle()
            val p = params(links.answers().single())
            assertEquals(mapOf("status" to "error", "error" to "not_supported", "message" to CallbackText.KEYS_NOT_SHARED, "request_id" to id), p)
        }
        assertTrue(app.transport.sent.none { it.method == "condenser_api.get_accounts" }, "nothing is read for it")
    }

    @Test
    fun aLoginLinkFromContentNeverHandsOverTheKey() = runTest {
        val app = signedIn(this)
        val links = app.env.authLinks
        val link = "ecency://login?username=$alice&callback=$cb"
        for (open in listOf<() -> Unit>({ links.handleFromContent(link) }, { links.handle(link, pageHost = "dapp.example") }, { links.handleFromPush(link) })) {
            open()
            testScheduler.advanceUntilIdle()
            (links.current.prompt as? LinkPrompt.Refused)?.let { assertEquals(AuthLinkModel.KEY_REQUEST_CONTENT, it.message) }
            app.approveLink()
            links.dismiss()
            testScheduler.advanceUntilIdle()
            assertTrue(links.answers().isEmpty(), "a link from content hears nothing")
        }
    }

    @Test
    fun authRequestAnswersWithAProofNotAKey() = runTest {
        val app = signedIn(this)
        val links = app.env.authLinks
        links.handle("ecency://auth-request?callback=$cb&request_id=r3")
        testScheduler.advanceUntilIdle()
        assertIs<LinkPrompt.AuthRequest>(links.current.prompt)
        app.approveLink()
        testScheduler.advanceUntilIdle()
        val p = params(links.current.callback!!)
        assertEquals(alice, p["username"])
        assertNull(p["posting_key"])
        val proof = HiveSignerMessages.decode(p["code"]!!)
        assertEquals("login", proof.type)
        assertEquals("otherapp://done", proof.audience)
    }

    private val challenge = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"
    private val granted = listOf("ecency.app")
    private val wavesGrant = "ecency://auth-request?client_id=ecency.app&redirect_uri=https%3A%2F%2Fecency.com%2Fwaves-signin" +
        "&code_challenge=$challenge&code_challenge_method=S256&request_id=g1"

    /**
     * #3641: a grant request from a listed app asks first, naming the app from the list, and only Approve answers its
     * verified callback with a HiveSigner PKCE code for ecency.app that carries the challenge: never a key or a token.
     */
    @Test
    fun aGrantFromAListedAppAnswersWithASignedPkceCodeOnlyAfterApprove() = runTest {
        val app = signedIn(this, postingApps = granted)
        val links = app.env.authLinks
        links.handle(wavesGrant)
        testScheduler.advanceUntilIdle()
        val prompt = assertIs<LinkPrompt.Grant>(links.current.prompt)
        assertEquals("Waves", prompt.appName)
        assertEquals(alice, prompt.username)
        assertNull(links.current.callback, "nothing answers before Approve")
        app.approveLink()
        testScheduler.advanceUntilIdle()
        val answer = links.current.callback!!
        assertTrue(answer.startsWith("https://ecency.com/waves-signin?"), answer)
        val p = params(answer)
        assertEquals("success", p["status"])
        assertEquals(alice, p["username"])
        assertEquals("g1", p["request_id"])
        assertEquals(setOf("status", "username", "code", "request_id"), p.keys, "a code only: no key, no token")
        val code = HiveSignerMessages.decode(p["code"]!!)
        assertEquals("code", code.type)
        assertEquals("ecency.app", code.app)
        assertEquals(listOf(alice), code.authors)
        assertTrue(code.unsignedJson.contains("\"code_challenge\":\"$challenge\",\"code_challenge_method\":\"S256\""), code.unsignedJson)
        assertEquals(
            com.ecency.core.hive.PrivateKey.fromWif(AppTestKeys.wif(alice, KeyRole.POSTING)).publicKey().toString(),
            HiveSignerMessages.recoverSigner(code.unsignedJson, code.signatures.single()).toString(),
        )
    }

    /** #3641: the reader picks which of the accounts here signs in to the app; the code is that account's. */
    @Test
    fun theGrantSignsInTheAccountTheReaderPicks() = runTest {
        val app = signedIn(this, postingApps = granted)
        val bob = "spike-bob"
        KeyVault(app.store).save(VaultAccount(bob, AuthType.POSTING_KEY, postingKey = AppTestKeys.wif(bob, KeyRole.POSTING), accessToken = "access-$bob"))
        app.env.session.start()
        testScheduler.advanceUntilIdle()
        val links = app.env.authLinks
        links.handle(wavesGrant)
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(alice, bob), assertIs<LinkPrompt.Grant>(links.current.prompt).accounts.sorted())
        links.chooseGrantAccount(bob)
        assertEquals(bob, assertIs<LinkPrompt.Grant>(links.current.prompt).username)
        links.chooseGrantAccount("not-here")
        assertEquals(bob, assertIs<LinkPrompt.Grant>(links.current.prompt).username, "only an account here can be picked")
        app.approveLink()
        testScheduler.advanceUntilIdle()
        val p = params(links.current.callback!!)
        assertEquals(bob, p["username"])
        assertEquals(listOf(bob), HiveSignerMessages.decode(p["code"]!!).authors)
    }

    /** #3641: Decline tells the app the reader said no, and nothing else. */
    @Test
    fun aDeclinedGrantAnswersUserCancelled() = runTest {
        val app = signedIn(this, postingApps = granted)
        val links = app.env.authLinks
        links.handle(wavesGrant)
        testScheduler.advanceUntilIdle()
        links.decline()
        val p = params(links.current.callback!!)
        assertEquals(mapOf("status" to "error", "error" to "user_cancelled", "request_id" to "g1"), p)
    }

    /**
     * #3641: a grant request from content (a post, a chat, a web page, a push) is refused before any prompt and answers
     * no one, as is a request with a custom scheme callback, an unlisted app or no challenge.
     */
    @Test
    fun aGrantFromContentOrWithoutItsChecksIsRefusedBeforeAnyPrompt() = runTest {
        val app = signedIn(this, postingApps = granted)
        val links = app.env.authLinks
        fun refusedSilently(open: () -> Boolean) {
            assertTrue(open())
            testScheduler.advanceUntilIdle()
            // refused (or, for a push, nothing shown): never a grant, nor the sign-in proof prompt it once fell into
            val prompt = links.current.prompt
            assertTrue(prompt == null || prompt is LinkPrompt.Refused, prompt.toString())
            assertNull(links.current.callback)
            links.dismiss()
        }
        refusedSilently { links.handleFromContent(wavesGrant) }
        refusedSilently { links.handle(wavesGrant, pageHost = "dapp.example") }
        refusedSilently { links.handleFromPush(wavesGrant) }
        refusedSilently { links.handle(wavesGrant.replace("https%3A%2F%2Fecency.com%2Fwaves-signin", "waves%3A%2F%2Fsignin")) }
        refusedSilently { links.handle(wavesGrant.replace("https%3A%2F%2Fecency.com", "https%3A%2F%2Fevil.example")) }
        refusedSilently { links.handle(wavesGrant.replace("&code_challenge=$challenge", "")) }
    }

    /**
     * #3641: where the platform reports which app opened the link (iOS, sourceApplication), a grant is answered only
     * when that is the listed app's own bundle; another sender, or none, is refused before any prompt.
     */
    @Test
    fun whereTheSenderIsReportedOnlyTheListedAppGetsTheGrant() = runTest {
        val app = signedIn(this, postingApps = granted)
        val links = app.env.authLinks
        links.sourceAppsReported = true
        for (sender in listOf("com.example.impostor", null)) {
            links.handleFromApp(wavesGrant, sender)
            testScheduler.advanceUntilIdle()
            assertIs<LinkPrompt.Refused>(links.current.prompt, "$sender")
            assertNull(links.current.callback)
            links.dismiss()
        }
        // handle() without a sender, on a platform that reports one, is refused as well
        links.handle(wavesGrant)
        testScheduler.advanceUntilIdle()
        assertIs<LinkPrompt.Refused>(links.current.prompt)
        links.dismiss()
        links.handleFromApp(wavesGrant, "com.ecency.waves")
        testScheduler.advanceUntilIdle()
        assertIs<LinkPrompt.Grant>(links.current.prompt)
    }

    /** #3641: an account without its posting key here (HiveSigner, HiveAuth, active key only) is told to use HiveSigner. */

    /**
     * #3641: HiveSigner broadcasts for an account only when its posting authority lists ecency.app. An account that
     * has not granted it is asked once more after Approve; Grant makes the posting grant (signed with the active
     * authority), and only then does the app get its code.
     */
    @Test
    fun aGrantForAnAccountWithoutTheAppsPostingAuthorityAsksToGrantItFirst() = runTest {
        val app = signedIn(this)
        val links = app.env.authLinks
        links.handle(wavesGrant)
        testScheduler.advanceUntilIdle()
        app.approveLink()
        testScheduler.advanceUntilIdle()
        val ask = assertIs<LinkPrompt.GrantAuthority>(links.current.prompt)
        assertEquals("Waves", ask.appName)
        assertEquals(alice, ask.username)
        assertNull(links.current.callback, "no code before the authority is there")
        assertTrue(app.broadcasts().isEmpty())
        app.approveLink()
        testScheduler.advanceUntilIdle()
        val update = app.broadcasts().single().body
        assertTrue("account_update" in update && "ecency.app" in update, update)
        val p = params(links.current.callback!!)
        assertEquals("success", p["status"])
        assertEquals(listOf(alice), HiveSignerMessages.decode(p["code"]!!).authors)
    }

    /** #3641: declining the posting authority answers user_cancelled and changes nothing on the chain. */
    @Test
    fun declinedPostingAuthorityAnswersUserCancelled() = runTest {
        val app = signedIn(this)
        val links = app.env.authLinks
        links.handle(wavesGrant)
        testScheduler.advanceUntilIdle()
        app.approveLink()
        testScheduler.advanceUntilIdle()
        assertIs<LinkPrompt.GrantAuthority>(links.current.prompt)
        links.decline()
        testScheduler.advanceUntilIdle()
        assertEquals(mapOf("status" to "error", "error" to "user_cancelled", "request_id" to "g1"), params(links.current.callback!!))
        assertTrue(app.broadcasts().isEmpty())
    }

    /** #3641: with the PIN lock on, the PIN is asked before the code is signed; closing the pad sends no code. */
    @Test
    fun aGrantAsksThePinAndAClosedPadSendsNoCode() = runTest {
        val app = signedIn(this, postingApps = granted)
        PinLock(KeyVault(app.store), 16).setPin("1234")
        app.env.appLock.start()
        testScheduler.advanceUntilIdle()
        "1234".forEach { app.env.appLock.enterDigit(it - '0') }
        testScheduler.advanceUntilIdle()
        val links = app.env.authLinks
        links.handle(wavesGrant)
        testScheduler.advanceUntilIdle()
        app.approveLink()
        testScheduler.advanceUntilIdle()
        assertNull(links.current.callback, "the pad is open: nothing sent yet")
        app.env.appLock.cancel()
        testScheduler.advanceUntilIdle()
        assertEquals(mapOf("status" to "error", "error" to "pin_required", "request_id" to "g1"), params(links.current.callback!!))
    }

    /** #3641: an account logged out between the prompt and Approve signs nothing. */
    @Test
    fun aGrantForAnAccountLoggedOutMeanwhileAnswersNotLoggedIn() = runTest {
        val app = signedIn(this, postingApps = granted)
        val bob = "spike-bob"
        KeyVault(app.store).save(VaultAccount(bob, AuthType.POSTING_KEY, postingKey = AppTestKeys.wif(bob, KeyRole.POSTING), accessToken = "access-$bob"))
        app.env.session.start()
        testScheduler.advanceUntilIdle()
        val links = app.env.authLinks
        links.handle(wavesGrant)
        testScheduler.advanceUntilIdle()
        links.chooseGrantAccount(bob)
        app.env.session.logout(bob)
        testScheduler.advanceUntilIdle()
        app.approveLink()
        testScheduler.advanceUntilIdle()
        val answers = links.answers().map { params(it) }
        assertTrue(answers.none { "code" in it }, answers.toString())
        assertEquals("not_logged_in", answers.single()["error"])
    }

    /**
     * #3641: the consent follows the accounts here: another account that leaves drops out of the picker; when the
     * account it names leaves, the prompt goes and the app hears not_logged_in, as Approve would answer (it never
     * moves to another account).
     */
    @Test
    fun aGrantPromptDropsAccountsThatLeftAndAnswersNotLoggedInWhenItsOwnLeaves() = runTest {
        val app = signedIn(this, postingApps = granted)
        val bob = "spike-bob"
        KeyVault(app.store).save(VaultAccount(bob, AuthType.POSTING_KEY, postingKey = AppTestKeys.wif(bob, KeyRole.POSTING), accessToken = "access-$bob"))
        app.env.session.start()
        testScheduler.advanceUntilIdle()
        val links = app.env.authLinks
        links.handle(wavesGrant)
        testScheduler.advanceUntilIdle()
        links.chooseGrantAccount(bob)
        app.env.session.logout(alice)
        testScheduler.advanceUntilIdle()
        val prompt = assertIs<LinkPrompt.Grant>(links.current.prompt)
        assertEquals(bob, prompt.username)
        assertEquals(listOf(bob), prompt.accounts)
        assertTrue(links.answers().isEmpty())
        app.env.session.logout(bob)
        testScheduler.advanceUntilIdle()
        assertNull(links.current.prompt)
        assertEquals("not_logged_in", links.answers().map { params(it) }.single()["error"])
    }

    /**
     * #3641: "Allow Waves to post" for an account that left goes away and answers not_logged_in: no key sheet asks
     * for the active key of an account that is no longer here, and nothing is broadcast.
     */
    @Test
    fun theAuthorityQuestionForAnAccountThatLeftAnswersNotLoggedIn() = runTest {
        val app = signedIn(this)
        val links = app.env.authLinks
        links.handle(wavesGrant)
        testScheduler.advanceUntilIdle()
        app.approveLink()
        testScheduler.advanceUntilIdle()
        assertIs<LinkPrompt.GrantAuthority>(links.current.prompt)
        app.env.session.logout(alice)
        testScheduler.advanceUntilIdle()
        assertNull(links.current.prompt)
        app.approveLink()
        testScheduler.advanceUntilIdle()
        assertTrue(app.broadcasts().isEmpty())
        assertEquals("not_logged_in", links.answers().map { params(it) }.single()["error"])
    }

    /**
     * #3641: a grant is answered only after the user was asked: one that arrives while another link runs, or one
     * still waiting behind the lock when another link replaces it, sends nothing to the app's callback (its sender
     * was never checked, and the callback is the real app's).
     */
    @Test
    fun aGrantNeverAskedAboutAnswersNoOne() = runTest {
        val app = signedIn(this, postingApps = granted)
        val links = app.env.authLinks
        links.handle("ecency://auth-request?callback=$cb&request_id=a")
        testScheduler.advanceUntilIdle()
        app.approveLink()
        links.handle(wavesGrant)
        testScheduler.advanceUntilIdle()
        assertTrue(links.answers().none { it.startsWith("https://ecency.com/waves-signin") })
    }

    @Test
    fun aGrantWaitingBehindTheLockAnswersNoOneWhenReplaced() = runTest {
        val app = signedIn(this, postingApps = granted)
        val links = app.env.authLinks
        PinLock(KeyVault(app.store), 16).setPin("1234")
        app.env.appLock.start()
        testScheduler.advanceUntilIdle()
        assertTrue(app.env.appLock.current.isLocked)
        links.handle(wavesGrant)
        testScheduler.advanceUntilIdle()
        links.handle("ecency://auth-request?callback=$cb&request_id=b")
        testScheduler.advanceUntilIdle()
        assertTrue(links.answers().none { it.startsWith("https://ecency.com/waves-signin") })
    }

    /** RN parseAuthRequestDeeplink ignores client_id: a sign-in proof request that carries one stays a proof request. */
    @Test
    fun aProofRequestWithAClientIdIsStillAProofRequest() = runTest {
        val app = signedIn(this)
        app.env.authLinks.handle("ecency://auth-request?callback=$cb&client_id=ecency.app")
        testScheduler.advanceUntilIdle()
        assertIs<LinkPrompt.AuthRequest>(app.env.authLinks.current.prompt)
    }

    /** #3641: only accounts whose posting key is here can sign the code: the picker leaves the others out. */
    @Test
    fun theGrantPickerListsOnlyAccountsThatCanSign() = runTest {
        val app = signedIn(this, postingApps = granted)
        KeyVault(app.store).save(VaultAccount("spike-bob", AuthType.HIVE_SIGNER, accessToken = "access-bob"))
        app.env.session.start()
        testScheduler.advanceUntilIdle()
        app.env.authLinks.handle(wavesGrant)
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(alice), assertIs<LinkPrompt.Grant>(app.env.authLinks.current.prompt).accounts)
    }

    private val proofRequest = "ecency://auth-request?callback=$cb&request_id=p1"

    /** What the app behind [link] hears once the user approved it for [alice], who signs in with [type] and has [key] here. */
    private suspend fun TestScope.approved(link: String, type: AuthType, key: String, apps: List<String> = granted, chain: suspend (com.ecency.core.api.Sent) -> com.ecency.core.api.rpc.HttpResult? = { null }): Map<String, String> {
        val app = appWithAccounts(this, postingApps = apps, before = chain)
        KeyVault(app.store).run { save(VaultAccount(alice, type, postingKey = key, accessToken = "access-$alice")); setCurrentUsername(alice) }
        app.env.session.start()
        testScheduler.advanceUntilIdle()
        val links = app.env.authLinks
        links.handle(link)
        testScheduler.advanceUntilIdle()
        app.approveLink()
        testScheduler.advanceUntilIdle()
        assertIsNot<LinkPrompt.GrantAuthority>(links.current.prompt, "no authority is asked for")
        return params(links.answers().single())
    }

    /**
     * An account that signs in through HiveSigner or HiveAuth keeps a posting key its user added, and no sign-in checks it
     * again. Changed on Hive since, it signs nobody in: the other app goes on in HiveSigner, as without a key.
     */
    @Test
    fun anAddedPostingKeyThatWasChangedSinceSendsTheAppToHiveSigner() = runTest {
        val changed = com.ecency.core.hive.PrivateKey.fromSeed("a posting key of before").toWif()
        for (type in listOf(AuthType.HIVE_SIGNER, AuthType.HIVE_AUTH)) {
            for (link in listOf(proofRequest, wavesGrant)) for (apps in listOf(granted, emptyList())) {
                val answer = approved(link, type, changed, apps)
                assertEquals(listOf("error", "use_hivesigner", null), listOf(answer["status"], answer["error"], answer["code"]), "$type $link")
            }
        }
    }

    /** The one that still is the account's signs as before; a key account's, which its sign-in checked, is not looked up. */
    @Test
    fun anAddedPostingKeyOfTheAccountStillSigns() = runTest {
        val key = AppTestKeys.wif(alice, KeyRole.POSTING)
        for (type in listOf(AuthType.HIVE_SIGNER, AuthType.HIVE_AUTH, AuthType.POSTING_KEY)) for (link in listOf(proofRequest, wavesGrant)) {
            val answer = approved(link, type, key)
            assertEquals("success", answer["status"], "$type $link")
            val code = HiveSignerMessages.decode(answer.getValue("code"))
            assertEquals(AppTestKeys.pub(alice, KeyRole.POSTING), HiveSignerMessages.recoverSigner(code.unsignedJson, code.signatures.single()).toString())
        }
        var reads = 0
        approved(proofRequest, AuthType.POSTING_KEY, key) { if (it.method == "condenser_api.get_accounts") reads++; null }
        val asBefore = reads
        approved(proofRequest, AuthType.HIVE_SIGNER, key) { if (it.method == "condenser_api.get_accounts") reads++; null }
        assertEquals(asBefore + 1, reads - asBefore, "one read more than for a key account")
    }

    /** The account left the phone while its keys were read: no proof of it goes out. */
    @Test
    fun aProofForAnAccountLoggedOutMeanwhileAnswersNotLoggedIn() = runTest {
        val read = kotlinx.coroutines.CompletableDeferred<Unit>()
        var asked = false
        val app = appWithAccounts(this, before = { if (asked && it.method == "condenser_api.get_accounts") read.await(); null })
        KeyVault(app.store).run {
            save(VaultAccount(alice, AuthType.HIVE_SIGNER, postingKey = AppTestKeys.wif(alice, KeyRole.POSTING), accessToken = "access-$alice"))
            setCurrentUsername(alice)
        }
        app.env.session.start()
        testScheduler.advanceUntilIdle()
        val links = app.env.authLinks
        links.handle(proofRequest)
        testScheduler.advanceUntilIdle()
        asked = true
        app.approveLink()
        testScheduler.runCurrent()
        app.env.session.logout(alice)
        read.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertEquals("not_logged_in", links.answers().map { params(it) }.single()["error"])
    }

    /** Nobody can tell whether the added key still is one: each request is answered as it is for any account. */
    @Test
    fun anAddedPostingKeyThatCannotBeCheckedChangesNoAnswer() = runTest {
        val key = AppTestKeys.wif(alice, KeyRole.POSTING)
        val answers = listOf<(com.ecency.core.api.Sent) -> com.ecency.core.api.rpc.HttpResult>(
            { com.ecency.core.api.rpc.HttpResult(500, "") },
            { com.ecency.core.api.FakeTransport.result(it, "[]") },
            { com.ecency.core.api.FakeTransport.result(it, """[{"name":"$alice"}]""") },
        )
        for (read in answers) {
            val chain: suspend (com.ecency.core.api.Sent) -> com.ecency.core.api.rpc.HttpResult? = { if (it.method == "condenser_api.get_accounts") read(it) else null }
            assertEquals("success", approved(proofRequest, AuthType.HIVE_SIGNER, key, chain = chain)["status"])
            assertEquals("network_error", approved(wavesGrant, AuthType.HIVE_SIGNER, key, chain = chain)["error"])
        }
    }

    /** #3641: the account read after the PIN fails or comes back empty: the app hears network_error, never silence. */
    @Test
    fun aFailedAuthorityReadAnswersNetworkError() = runTest {
        failedRead { req -> com.ecency.core.api.rpc.HttpResult(500, "") }
        failedRead { req -> com.ecency.core.api.FakeTransport.result(req, "[]") }
        // a row with a name and no authorities is no answer either: never the permission question
        failedRead { req -> com.ecency.core.api.FakeTransport.result(req, """[{"name":"$alice"}]""") }
        // a posting authority missing its account list or its key list is not a whole answer either
        val full = AppTestKeys.accountJson(alice, listOf("ecency.app"))
        failedRead { req -> com.ecency.core.api.FakeTransport.result(req, "[" + full.replace(Regex("(\"posting\":\\{\"weight_threshold\":1),\"account_auths\":\\[\\[\"ecency.app\",1]]"), "$1") + "]") }
        failedRead { req -> com.ecency.core.api.FakeTransport.result(req, "[" + full.replace(Regex("(\"posting\":\\{[^}]*?\\]\\]),\"key_auths\":\\[\\[[^\\]]*]]"), "$1") + "]") }
    }

    /**
     * #3641: ecency.app listed with less weight than the posting threshold cannot post for the account: no code
     * (Waves would sign in and never post), and the grant cannot fix a weight, so the user is told.
     */
    @Test
    fun anAppListedBelowThePostingThresholdGetsNoCode() = runTest {
        val row = AppTestKeys.accountJson(alice, listOf("ecency.app")).let { json ->
            val at = json.indexOf("\"posting\":")
            json.substring(0, at) + json.substring(at).replaceFirst("\"weight_threshold\":1", "\"weight_threshold\":2")
                .replaceFirst("\",1]]}", "\",2]]}")
        }
        val app = appWithAccounts(this, before = { req ->
            if (req.method == "condenser_api.get_accounts") com.ecency.core.api.FakeTransport.result(req, "[$row]") else null
        })
        KeyVault(app.store).run {
            save(VaultAccount(alice, AuthType.MASTER_PASSWORD, postingKey = AppTestKeys.wif(alice, KeyRole.POSTING), activeKey = AppTestKeys.wif(alice, KeyRole.ACTIVE), accessToken = "access-$alice"))
            setCurrentUsername(alice)
        }
        app.env.session.start()
        testScheduler.advanceUntilIdle()
        val links = app.env.authLinks
        links.handle(wavesGrant)
        testScheduler.advanceUntilIdle()
        app.approveLink()
        testScheduler.advanceUntilIdle()
        assertIs<LinkPrompt.Refused>(links.current.prompt)
        val answers = links.answers().map { params(it) }
        assertTrue(answers.none { "code" in it }, answers.toString())
        assertEquals("authority_too_low", answers.single()["error"])
        assertTrue(app.broadcasts().isEmpty())
    }

    /** #3641: two servers that do not agree: nothing is signed, and the app hears a definite no. */
    @Test
    fun aGrantForAnAppNeedsTwoServersThatAgree() = runTest {
        val app = appWithAccounts(this, before = { req ->
            if (req.method == "condenser_api.get_accounts" && req.node == com.ecency.core.api.NODES[0]) com.ecency.core.api.FakeTransport.result(req, "[${AppTestKeys.accountJson(alice, listOf("someone.else"))}]") else null
        })
        KeyVault(app.store).run {
            save(VaultAccount(alice, AuthType.MASTER_PASSWORD, postingKey = AppTestKeys.wif(alice, KeyRole.POSTING), activeKey = AppTestKeys.wif(alice, KeyRole.ACTIVE), accessToken = "access-$alice"))
            setCurrentUsername(alice)
        }
        app.env.session.start()
        testScheduler.advanceUntilIdle()
        val links = app.env.authLinks
        links.handle(wavesGrant)
        testScheduler.advanceUntilIdle()
        app.approveLink()
        testScheduler.advanceUntilIdle()
        assertIs<LinkPrompt.GrantAuthority>(links.current.prompt)
        app.approveLink()
        testScheduler.advanceUntilIdle()
        assertTrue(app.broadcasts().isEmpty(), app.broadcasts().toString())
        assertEquals("authority_not_granted", links.answers().map { params(it) }.single()["error"])
    }

    /** #3641: the authority grant's broadcast is lost on the way: the app hears network_error, not a definite no. */
    @Test
    fun aLostAuthorityBroadcastAnswersNetworkError() = runTest {
        val app = appWithAccounts(this, before = { req ->
            if (req.method == "condenser_api.broadcast_transaction") com.ecency.core.api.rpc.HttpResult(503, "") else null
        })
        KeyVault(app.store).run {
            save(VaultAccount(alice, AuthType.MASTER_PASSWORD, postingKey = AppTestKeys.wif(alice, KeyRole.POSTING), activeKey = AppTestKeys.wif(alice, KeyRole.ACTIVE), accessToken = "access-$alice"))
            setCurrentUsername(alice)
        }
        app.env.session.start()
        testScheduler.advanceUntilIdle()
        val links = app.env.authLinks
        links.handle(wavesGrant)
        testScheduler.advanceUntilIdle()
        app.approveLink()
        testScheduler.advanceUntilIdle()
        assertIs<LinkPrompt.GrantAuthority>(links.current.prompt)
        app.approveLink()
        testScheduler.advanceUntilIdle()
        assertEquals("network_error", links.answers().map { params(it) }.single()["error"])
        assertIs<LinkPrompt.Refused>(links.current.prompt, "the app heard its answer, so nothing is asked again")
    }

    private suspend fun kotlinx.coroutines.test.TestScope.failedRead(answer: (com.ecency.core.api.Sent) -> com.ecency.core.api.rpc.HttpResult) {
        var failReads = false
        val app = appWithAccounts(this, before = { req ->
            if (failReads && req.method == "condenser_api.get_accounts") answer(req) else null
        })
        KeyVault(app.store).run {
            save(VaultAccount(alice, AuthType.MASTER_PASSWORD, postingKey = AppTestKeys.wif(alice, KeyRole.POSTING), accessToken = "access-$alice"))
            setCurrentUsername(alice)
        }
        app.env.session.start()
        testScheduler.advanceUntilIdle()
        val links = app.env.authLinks
        links.handle(wavesGrant)
        testScheduler.advanceUntilIdle()
        failReads = true
        app.approveLink()
        testScheduler.advanceUntilIdle()
        val answer = links.answers().map { params(it) }.single { it["status"] != null }
        assertEquals("network_error", answer["error"])
    }

    /**
     * #3641: a request naming a listed app's callback in any of the three callback parameters is a grant request,
     * so a sign-in proof is never sent to the app's callback (the proof parser reads them in another order).
     */
    @Test
    fun anyListedCallbackMakesItAGrantRequest() = runTest {
        val app = signedIn(this, postingApps = granted)
        val links = app.env.authLinks
        for (url in listOf(
            "ecency://auth-request?callback=https%3A%2F%2Fecency.com%2Fwaves-signin&redirect_uri=https%3A%2F%2Fx.example&request_id=1",
            "ecency://auth-request?return_url=https%3A%2F%2Fecency.com%2Fwaves-signin&callback=otherapp%3A%2F%2Fdone&request_id=1",
        )) {
            links.handle(url)
            testScheduler.advanceUntilIdle()
            assertFalse(links.current.prompt is LinkPrompt.AuthRequest, url)
            assertNull(links.current.callback, url)
            links.dismiss()
        }
    }

    /**
     * #3641: where the platform cannot deliver the answer to the app (Android: not installed, or not signed with its
     * certificate), the request is refused before any question, so no one grants an authority for nothing.
     */
    @Test
    fun aGrantTheAppCannotReceiveIsRefusedBeforeAnyQuestion() = runTest {
        val app = signedIn(this)
        val links = app.env.authLinks
        links.canAnswer = { false }
        links.handle(wavesGrant)
        testScheduler.advanceUntilIdle()
        assertIs<LinkPrompt.Refused>(links.current.prompt)
        assertNull(links.current.callback)
    }

    /** #3641: closing the active key sheet during the authority grant is a cancel: the app hears user_cancelled. */
    @Test
    fun closingTheKeySheetDuringTheAuthorityGrantAnswersUserCancelled() = runTest {
        val app = signedIn(this, VaultAccount(alice, AuthType.POSTING_KEY, postingKey = AppTestKeys.wif(alice, KeyRole.POSTING), accessToken = "access-$alice"))
        val links = app.env.authLinks
        links.handle(wavesGrant)
        testScheduler.advanceUntilIdle()
        app.approveLink()
        testScheduler.advanceUntilIdle()
        assertIs<LinkPrompt.GrantAuthority>(links.current.prompt)
        app.approveLink()
        testScheduler.advanceUntilIdle()
        assertIs<SigningPrompt.AuthUpgrade>(app.env.signing.current.prompt, "the active key is asked for")
        app.env.signing.cancel()
        testScheduler.advanceUntilIdle()
        assertEquals("user_cancelled", params(links.answers().single())["error"])
        assertTrue(app.broadcasts().isEmpty())
    }

    @Test
    fun aGrantForAnAccountWithoutItsPostingKeyAnswersUseHiveSigner() = runTest {
        val app = signedIn(this, VaultAccount(alice, AuthType.ACTIVE_KEY, activeKey = AppTestKeys.wif(alice, KeyRole.ACTIVE), accessToken = "access-$alice"), postingApps = granted)
        app.env.authLinks.handle(wavesGrant)
        testScheduler.advanceUntilIdle()
        app.approveLink()
        testScheduler.advanceUntilIdle()
        assertEquals("use_hivesigner", params(app.env.authLinks.current.callback!!)["error"])
    }

    @Test
    fun authTransferAsksFirstAndSaysWhenTheAccountIsHere() = runTest {
        val app = signedIn(this)
        val links = app.env.authLinks
        links.handle("ecency://auth-transfer?username=$alice&accessToken=a&refreshToken=refresh-$alice&expiresIn=100")
        testScheduler.advanceUntilIdle()
        assertTrue(assertIs<LinkPrompt.AuthTransfer>(links.current.prompt).accountStored)
        links.decline()
        assertEquals(AuthType.MASTER_PASSWORD, KeyVault(app.store).account(alice)!!.authType)

        links.handle("ecency://auth-transfer?username=$alice&accessToken=a&refreshToken=refresh-$alice&expiresIn=100")
        testScheduler.advanceUntilIdle()
        app.approveLink()
        testScheduler.advanceUntilIdle()
        val stored = KeyVault(app.store).account(alice)!!
        assertEquals(AuthType.MASTER_PASSWORD, stored.authType, "a stored key account keeps its keys")
        assertEquals(AppTestKeys.wif(alice, KeyRole.POSTING), stored.postingKey)
    }

    /** A link that signs an account in on this device counts only from outside the app, never from what someone wrote. */
    @Test
    fun contentCannotSignTheReaderIn() = runTest {
        val app = signedIn(this)
        val links = app.env.authLinks
        val code = HiveSignerMessages.code("spike-bob", AppTestKeys.key("spike-bob", KeyRole.POSTING), TestApp.NOW)
        for (link in listOf(
            "ecency://auth-transfer?username=spike-bob&accessToken=a&refreshToken=refresh-spike-bob&expiresIn=100",
            "https://ecency.com/auth?username=spike-bob&code=$code",
            "https://ecency.com/auth/app?username=spike-bob&code=$code",
        )) {
            for (open in listOf<() -> Boolean>({ links.handleFromContent(link) }, { links.handle(link, pageHost = "dapp.example") })) {
                assertTrue(open())
                testScheduler.advanceUntilIdle()
                assertEquals(LinkPrompt.Refused(AuthLinkModel.GRANT_REFUSED_TITLE, AuthLinkModel.SIGN_IN_FROM_CONTENT), links.current.prompt)
                links.dismiss()
            }
            links.handleFromPush(link)
            testScheduler.advanceUntilIdle()
            assertNull(links.current.prompt, "a push shows nothing")
            links.handle(link)
            testScheduler.advanceUntilIdle()
            assertFalse(links.current.prompt is LinkPrompt.Refused?, "from outside the app it asks as ever")
            links.decline()
        }
        assertEquals(alice, app.env.session.current.username)
    }

    @Test
    fun webCodeLoginChecksTheCodeFirst() = runTest {
        val app = appWithAccounts(this)
        app.env.session.start()
        val links = app.env.authLinks
        val old = HiveSignerMessages.code(alice, AppTestKeys.key(alice, KeyRole.POSTING), TestApp.NOW - 8L * 24 * 3600 * 1000)
        links.handle("https://ecency.com/auth?username=$alice&code=$old")
        testScheduler.advanceUntilIdle()
        assertEquals(AuthLinkModel.DEEP_LOGIN_EXPIRED, assertIs<LinkPrompt.Refused>(links.current.prompt).message)

        val fresh = HiveSignerMessages.code(alice, AppTestKeys.key(alice, KeyRole.POSTING), TestApp.NOW)
        links.handle("https://ecency.com/auth?username=$alice&code=$fresh")
        testScheduler.advanceUntilIdle()
        assertEquals(alice, assertIs<LinkPrompt.CodeLogin>(links.current.prompt).username)
        assertNull(app.env.session.current.username)
        app.approveLink()
        testScheduler.advanceUntilIdle()
        assertEquals(alice, app.env.session.current.username)
    }

    // ---- #3819: the "1-Click login" of the account e-mail ----

    private fun emailLink(user: String, code: String = HiveSignerMessages.code(user, AppTestKeys.key(user, KeyRole.POSTING), TestApp.NOW)) =
        "https://ecency.com/auth/app?username=$user&code=$code"

    /** What the website's QR code holds, and its "Open in the Ecency app" button opens. */
    private fun transferLink(user: String) = "ecency://auth-transfer?username=$user&accessToken=a%2Bb%2Fc%3D%3D&refreshToken=refresh-$user&expiresIn=604800"

    /** The codes and refresh tokens that went out to be exchanged. */
    private fun TestApp.exchanged(): List<String> = authBackend.sent.filter { "hs-token-refresh" in it.url }.map { Json.parseToJsonElement(it.body!!).jsonObject["code"]!!.jsonPrimitive.content }

    @Test
    fun theEmailLinkSendsNothingBeforeTheTapAndOneExchangeForIt() = runTest {
        val app = appWithAccounts(this)
        app.env.session.start()
        testScheduler.advanceUntilIdle()
        val links = app.env.authLinks
        val code = HiveSignerMessages.code(alice, AppTestKeys.key(alice, KeyRole.POSTING), TestApp.NOW)
        assertTrue(links.handle(emailLink(alice, code)))
        testScheduler.advanceUntilIdle()
        assertEquals(LinkPrompt.CodeLogin(alice), links.current.prompt)
        links.confirm(links.current.promptId)
        testScheduler.advanceUntilIdle()
        assertEquals(LinkPrompt.CodeLogin(alice), links.current.prompt, "a tap before the question was in view for a moment is none")
        links.decline()
        testScheduler.advanceUntilIdle()
        assertNull(links.current.prompt)
        assertNull(app.env.session.current.username)
        assertEquals(emptyList(), app.exchanged())

        links.handle(emailLink(alice, code))
        testScheduler.advanceUntilIdle()
        val id = links.current.promptId
        app.approveLink()
        links.confirm(id)
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(code), app.exchanged())
        assertEquals(alice, app.env.session.current.username)
        assertEquals(AuthType.HIVE_SIGNER, KeyVault(app.store).account(alice)!!.authType)
    }

    @Test
    fun theEmailLinkIsRefusedWithoutItsAccountOrACodeThatCounts() = runTest {
        val app = appWithAccounts(this)
        app.env.session.start()
        val links = app.env.authLinks
        fun code(user: String, millis: Long) = HiveSignerMessages.code(user, AppTestKeys.key(user, KeyRole.POSTING), millis)
        val malformed = AuthLinkModel.DEEP_LOGIN_MALFORMED
        for ((link, reason) in listOf(
            "https://ecency.com/auth/app" to malformed,
            "https://ecency.com/auth/app?username=$alice" to malformed,
            "https://ecency.com/auth/app?code=${code(alice, TestApp.NOW)}" to malformed,
            emailLink(alice, "abc") to malformed,
            emailLink(alice, code("spike-bob", TestApp.NOW)) to malformed,
            emailLink(alice, code(alice, TestApp.NOW - 8L * 24 * 3600 * 1000)) to AuthLinkModel.DEEP_LOGIN_EXPIRED,
        )) {
            assertTrue(links.handle(link), link)
            testScheduler.advanceUntilIdle()
            assertEquals(LinkPrompt.Refused(AuthLinkModel.FAIL_TITLE, reason), links.current.prompt, link)
            links.dismiss()
        }
        assertEquals(emptyList(), app.exchanged())
    }

    @Test
    fun anAnswerForAnotherAccountSignsNobodyIn() = runTest {
        for (link in listOf(emailLink("spike-bob"), transferLink("spike-bob"))) {
            val app = signedIn(this)
            app.authBackend.rest = { if ("hs-token-refresh" in it.url) FakeAuthHttp.tokens("spike-carol", access = "access-spike-carol", refresh = "refresh-spike-carol") else null }
            app.env.authLinks.handle(link)
            testScheduler.advanceUntilIdle()
            app.approveLink()
            testScheduler.advanceUntilIdle()
            assertEquals(AuthLinkModel.FAIL_TITLE, assertIs<LinkPrompt.Refused>(app.env.authLinks.current.prompt).title)
            assertEquals(alice, app.env.session.current.username)
            assertEquals(listOf(alice), KeyVault(app.store).usernames())
        }
    }

    /** The website's page keeps its buttons when the exchange fails; here the question comes again, a new one for a new tap. */
    @Test
    fun aSignInTheNetworkFailedIsAskedAgainAndOneTheServerRefusedIsNot() = runTest {
        for ((link, question) in listOf(emailLink("spike-bob") to LinkPrompt.CodeLogin("spike-bob"), transferLink("spike-bob") to LinkPrompt.AuthTransfer("spike-bob", false))) {
            val app = signedIn(this)
            val links = app.env.authLinks
            links.handle(link)
            testScheduler.advanceUntilIdle()
            val first = links.current.promptId
            app.authBackend.down = true
            app.approveLink()
            testScheduler.advanceUntilIdle()
            assertEquals(question, links.current.prompt)
            assertEquals(AppError.NETWORK_MESSAGE, links.current.error)
            assertNotEquals(first, links.current.promptId)
            assertFalse(links.current.isWorking)
            assertEquals(alice, app.env.session.current.username)
            val sent = app.exchanged().size
            links.confirm(first)
            links.confirm(links.current.promptId)
            testScheduler.advanceUntilIdle()
            assertEquals(sent, app.exchanged().size, "a tap that comes too early, or was for the first question, sends nothing")

            assertNull(links.current.navigation, "nobody signed in yet")

            app.authBackend.down = false
            app.approveLink()
            testScheduler.advanceUntilIdle()
            assertNull(links.current.prompt)
            assertNull(links.current.error)
            assertEquals("spike-bob", app.env.session.current.username)
            assertEquals(LinkNavigation.SignedIn, links.current.navigation, "a login screen still open closes")

            app.authBackend.refuse = true
            links.handle(link)
            testScheduler.advanceUntilIdle()
            app.approveLink()
            testScheduler.advanceUntilIdle()
            assertEquals(AuthLinkModel.FAIL_TITLE, assertIs<LinkPrompt.Refused>(links.current.prompt).title)
        }
    }

    /** The login screen closes then, so a HiveAuth request still waiting on it ends as when the user closes it. */
    @Test
    fun aSignInByLinkEndsTheHiveAuthRequestOfTheLoginScreen() = runTest {
        for (link in listOf(emailLink("spike-bob"), transferLink("spike-bob"))) {
            val app = signedIn(this)
            val session = app.env.session
            session.startHiveAuth(alice)
            testScheduler.runCurrent()
            val request = assertNotNull(session.current.hiveAuth?.link)
            app.env.authLinks.handle(link)
            testScheduler.runCurrent()
            app.approveLink()
            testScheduler.runCurrent()
            assertEquals("spike-bob", session.current.username)
            app.relay.approveAuth(request, alice, AppTestKeys.key(alice, KeyRole.POSTING))
            testScheduler.advanceUntilIdle()
            assertEquals("spike-bob", session.current.username)
            assertNull(session.current.hiveAuth)
        }
    }

    @Test
    fun theEmailLinkThatStartsTheAppWaitsForTheAccountsAndTheLock() = runTest {
        val app = appWithAccounts(this)
        KeyVault(app.store).run {
            save(VaultAccount(alice, AuthType.MASTER_PASSWORD, postingKey = AppTestKeys.wif(alice, KeyRole.POSTING), accessToken = "access-$alice"))
            setCurrentUsername(alice)
            PinLock(this, 16).setPin("1234")
        }
        val links = app.env.authLinks
        assertTrue(links.handle(emailLink("spike-bob")))
        testScheduler.advanceUntilIdle()
        assertNull(links.current.prompt, "the accounts were not read yet")
        app.env.appLock.start()
        app.env.session.start()
        testScheduler.advanceUntilIdle()
        assertTrue(app.env.appLock.current.isLocked)
        assertNull(links.current.prompt, "nothing shows behind the lock")
        "1234".forEach { app.env.appLock.enterDigit(it - '0') }
        testScheduler.advanceUntilIdle()
        assertEquals(LinkPrompt.CodeLogin("spike-bob"), links.current.prompt)
        app.approveLink()
        testScheduler.advanceUntilIdle()
        assertEquals("spike-bob", app.env.session.current.username)
    }

    @Test
    fun theEmailLinkAddsItsAccountOrKeepsTheKeysOfOneThatIsHere() = runTest {
        val app = signedIn(this)
        val links = app.env.authLinks
        links.handle(emailLink("spike-bob"))
        testScheduler.advanceUntilIdle()
        links.decline()
        testScheduler.advanceUntilIdle()
        assertEquals(alice, app.env.session.current.username, "Cancel keeps the present account")

        links.handle(emailLink("spike-bob"))
        testScheduler.advanceUntilIdle()
        app.approveLink()
        testScheduler.advanceUntilIdle()
        assertEquals("spike-bob", app.env.session.current.username)

        links.handle(emailLink(alice))
        testScheduler.advanceUntilIdle()
        app.approveLink()
        testScheduler.advanceUntilIdle()
        assertEquals(alice, app.env.session.current.username)
        val stored = KeyVault(app.store).account(alice)!!
        assertEquals(AuthType.MASTER_PASSWORD, stored.authType)
        assertEquals(AppTestKeys.wif(alice, KeyRole.ACTIVE), stored.activeKey)
        assertEquals(setOf(alice, "spike-bob"), KeyVault(app.store).usernames().toSet())
    }

    /** Over a sign-in that is here the question names it, and what [AccountCopy.authTransferStored] says of it is what Approve does. */
    @Test
    fun theEmailLinkNamesTheSignInThatIsHereAndDoesWhatItSays() = runTest {
        val key = VaultAccount(alice, AuthType.POSTING_KEY, postingKey = AppTestKeys.wif(alice, KeyRole.POSTING), accessToken = "old")
        // the questions speak of the session and of how the account signs, so the keys that were added to it stay
        val signer = key.copy(authType = AuthType.HIVE_SIGNER, activeKey = AppTestKeys.wif(alice, KeyRole.ACTIVE))
        for ((stored, method, after) in listOf(
            Triple(key, LoginMethod.KEY, key),
            Triple(signer, LoginMethod.HIVESIGNER, signer),
            Triple(signer.copy(authType = AuthType.HIVE_AUTH, hiveAuthKey = "k", hiveAuthToken = "t"), LoginMethod.HIVEAUTH, signer),
        )) {
            val app = signedIn(this, stored)
            app.env.authLinks.handle(emailLink(alice))
            testScheduler.advanceUntilIdle()
            assertEquals(LinkPrompt.CodeLogin(alice, method), app.env.authLinks.current.prompt)
            assertEquals(stored, KeyVault(app.store).account(alice), "nothing changes before Approve")
            app.approveLink()
            testScheduler.advanceUntilIdle()
            val now = KeyVault(app.store).account(alice)!!
            assertNotEquals("old", now.accessToken)
            assertEquals(after.copy(accessToken = now.accessToken), now, "$method")
        }
    }

    @Test
    fun theEmailLinkOpenedTwiceIsOneQuestionAndAsksAgainLater() = runTest {
        val app = appWithAccounts(this)
        app.env.session.start()
        testScheduler.advanceUntilIdle()
        val links = app.env.authLinks
        links.handle(emailLink(alice))
        testScheduler.advanceUntilIdle()
        val first = links.current.promptId
        app.lookAt(first)
        links.handle(emailLink(alice))
        testScheduler.advanceUntilIdle()
        assertNotEquals(first, links.current.promptId)
        links.confirm(first)
        testScheduler.advanceUntilIdle()
        assertEquals(emptyList(), app.exchanged(), "the first question is gone")
        app.approveLink()
        testScheduler.advanceUntilIdle()
        assertEquals(alice, app.env.session.current.username)

        links.handle(emailLink(alice))
        testScheduler.advanceUntilIdle()
        assertEquals(LinkPrompt.CodeLogin(alice, LoginMethod.HIVESIGNER), links.current.prompt)
        app.approveLink()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(alice), KeyVault(app.store).usernames())
    }

    @Test
    fun signedOutSignLinksGoToLoginAndSignupOpensTheWeb() = runTest {
        val app = appWithAccounts(this)
        app.env.session.start()
        testScheduler.advanceUntilIdle()
        app.env.authLinks.handle(voteLink())
        testScheduler.advanceUntilIdle()
        assertIs<LinkNavigation.Login>(app.env.authLinks.current.navigation)
        app.env.authLinks.handle("https://ecency.com/signup?referral=spike-bob")
        testScheduler.advanceUntilIdle()
        assertEquals("https://ecency.com/signup?referral=spike-bob", assertIs<LinkNavigation.Signup>(app.env.authLinks.current.navigation).url)
    }

    @Test
    fun keyAccountsAreRefusedOperationsTheAppCannotSignBeforeAnyPrompt() = runTest {
        val app = signedIn(this)
        // (every operation links accept has a serializer since #3635; an extension the chain does not know has none)
        val op = HiveUri.ops("recurrent_transfer" to buildJsonObject {
            put("from", JsonPrimitive("__signer")); put("to", JsonPrimitive("spike-bob")); put("amount", JsonPrimitive("1.000 HIVE")); put("memo", JsonPrimitive(""))
            put("recurrence", JsonPrimitive(24)); put("executions", JsonPrimitive(2))
            put("extensions", Json.parseToJsonElement("""[[2,{"pair_id":1}]]"""))
        })
        app.env.authLinks.handle(HiveUri.encodeOps(op, HiveUri.Params(callback = cb)))
        testScheduler.advanceUntilIdle()
        assertEquals(AuthLinkModel.NOT_SUPPORTED, assertIs<LinkPrompt.Refused>(app.env.authLinks.current.prompt).message)
        assertEquals("not_supported", params(app.env.authLinks.current.callback!!)["error"])
    }

    @Test
    fun accountControlLinksAreRefusedForEveryAccountType() = runTest {
        // #3635: the dApp bridge's account-control rule, for key, HiveSigner and HiveAuth accounts alike, before any prompt
        val ops = listOf(
            """["account_create",{"fee":"3.000 HIVE","creator":"__signer","new_account_name":"spike-new","owner":{},"active":{},"posting":{},"memo_key":"STM1","json_metadata":""}]""",
            """["create_claimed_account",{"creator":"__signer","new_account_name":"spike-new","owner":{},"active":{},"posting":{},"memo_key":"STM1","json_metadata":"","extensions":[]}]""",
            """["claim_account",{"creator":"__signer","fee":"0.000 HIVE","extensions":[]}]""",
            """["change_recovery_account",{"account_to_recover":"__signer","new_recovery_account":"spike-bob","extensions":[]}]""",
            """["witness_update",{"owner":"__signer","url":"x","block_signing_key":"STM1","props":{},"fee":"0.000 HIVE"}]""",
            """["witness_set_properties",{"owner":"__signer","props":[],"extensions":[]}]""",
        )
        for (account in listOf(
            VaultAccount(alice, AuthType.MASTER_PASSWORD, postingKey = AppTestKeys.wif(alice, KeyRole.POSTING), activeKey = AppTestKeys.wif(alice, KeyRole.ACTIVE), accessToken = "access-$alice"),
            VaultAccount(alice, AuthType.HIVE_SIGNER, accessToken = "access-$alice"),
            VaultAccount(alice, AuthType.HIVE_AUTH, hiveAuthKey = "k", hiveAuthToken = "t", hiveAuthExpiry = TestApp.NOW + 60_000_000, accessToken = "access-$alice"),
        )) {
            for (op in ops) {
                val app = signedIn(this, account)
                app.env.authLinks.handle(HiveUri.encodeOps(JsonArray(listOf(Json.parseToJsonElement(op))), HiveUri.Params(callback = cb)))
                testScheduler.advanceUntilIdle()
                val what = "${account.authType} $op"
                assertEquals(AuthLinkModel.INVALID_OP_TITLE, assertIs<LinkPrompt.Refused>(app.env.authLinks.current.prompt, what).title, what)
                app.approveLink()
                testScheduler.advanceUntilIdle()
                assertTrue(app.broadcasts().isEmpty(), what)
                assertNull(app.env.authLinks.current.prompt as? LinkPrompt.SignConfirm, what)
            }
        }
    }

    @Test
    fun proposalAndOrderLinksReachTheConfirmationAndSignExactlyWhatItShows() = runTest {
        // #3635: key accounts sign these on the device now; the confirmation lists exactly the fields that are signed
        // ("125.5 HBD" is signed as "125.500 HBD", and that is what it shows)
        val links = listOf(
            "create_proposal" to """{"creator":"__signer","receiver":"spike-bob","start_date":"2026-11-01T00:00:00","end_date":"2027-05-01T00:00:00","daily_pay":"125.5 HBD","subject":"A proposal","permlink":"a-proposal","extensions":[]}""",
            "limit_order_create2" to """{"owner":"","orderid":7,"amount_to_sell":"10.000 HIVE","exchange_rate":{"base":"1.000 HIVE","quote":"0.250 HBD"},"fill_or_kill":false,"expiration":"2026-11-02T12:00:00"}""",
            // one of several schedules to a person: the pair id is on the confirmation and in the signature
            "recurrent_transfer" to """{"from":"__signer","to":"spike-bob","amount":"1.000 HIVE","memo":"rent","recurrence":24,"executions":2,"extensions":[{"type":1,"value":{"pair_id":7}}]}""",
        )
        for ((name, body) in links) {
            val app = signedIn(this)
            app.env.authLinks.handle(HiveUri.encodeOps(JsonArray(listOf(Json.parseToJsonElement("""["$name",$body]"""))), HiveUri.Params(callback = cb)))
            testScheduler.advanceUntilIdle()
            val prompt = assertIs<LinkPrompt.SignConfirm>(app.env.authLinks.current.prompt, name)
            assertEquals(name, prompt.operation)
            assertEquals("active", prompt.authority, name)
            assertTrue(app.broadcasts().isEmpty(), "nothing before confirm")
            app.approveLink()
            testScheduler.advanceUntilIdle()
            val tx = app.broadcasts().single().params.jsonArray.single().jsonObject
            val sent = tx["operations"]!!.jsonArray.single().jsonArray
            assertEquals(name, sent[0].jsonPrimitive.content)
            val shown = prompt.fields.associate { it.name to it.value }
            val signed = sent[1].jsonObject.mapValues { (_, v) -> (v as? JsonPrimitive)?.content ?: v.toString() }
            assertEquals(signed, shown, "$name: the confirmation shows exactly the signed fields")
            assertEquals(alice, signed[when (name) { "create_proposal" -> "creator"; "recurrent_transfer" -> "from"; else -> "owner" }])
            // and the signature is the account's active key over those operations
            val t = Transaction(
                tx["ref_block_num"]!!.jsonPrimitive.content.toInt(), tx["ref_block_prefix"]!!.jsonPrimitive.content.toLong(),
                tx["expiration"]!!.jsonPrimitive.content, listOf(OperationJson.decode(sent)),
            )
            assertEquals(AppTestKeys.pub(alice, KeyRole.ACTIVE), Signature.fromHex(tx["signatures"]!!.jsonArray.single().jsonPrimitive.content).recover(t.digest()).toString())
            assertEquals("success", params(app.env.authLinks.current.callback!!)["status"])
        }
    }

    @Test
    fun walletOperationsFromLinksAreSignableByKeyAccountsNow() = runTest {
        // the wallet wave added their serializers: a delegation link asks for confirmation instead of being refused
        val app = signedIn(this)
        val op = HiveUri.ops("delegate_vesting_shares" to buildJsonObject {
            put("delegator", JsonPrimitive("__signer")); put("delegatee", JsonPrimitive("spike-bob")); put("vesting_shares", JsonPrimitive("1.000000 VESTS"))
        })
        app.env.authLinks.handle(HiveUri.encodeOps(op, HiveUri.Params(callback = cb)))
        testScheduler.advanceUntilIdle()
        assertIs<LinkPrompt.SignConfirm>(app.env.authLinks.current.prompt)
    }

    @Test
    fun aRefusalReplacedByANewLinkNeverAnswersItsRequester() = runTest {
        val app = signedIn(this, VaultAccount(alice, AuthType.HIVE_SIGNER, accessToken = "access-$alice"))
        val links = app.env.authLinks
        // two login links in a row: the user never closed the first refusal
        links.handle("ecency://login?username=spike-nobody&callback=otherapp://first&request_id=a")
        testScheduler.advanceUntilIdle()
        assertIs<LinkPrompt.Refused>(links.current.prompt)
        links.handle("ecency://login?username=spike-nobody2&callback=otherapp://second&request_id=b")
        testScheduler.advanceUntilIdle()
        links.answers().let { assertTrue(it.isEmpty(), "the first requester hears nothing: $it") }
        links.dismiss()
        testScheduler.advanceUntilIdle()
        val answer = params(links.answers().single())
        assertEquals("b", answer["request_id"], "only the refusal the user closed answers")
        assertEquals("not_supported", answer["error"])
    }

    @Test
    fun aSecondLinkReplacesTheOpenQuestionWithoutAnsweringIt() = runTest {
        val app = signedIn(this)
        val links = app.env.authLinks
        links.handle("ecency://auth-request?callback=otherapp://first&request_id=a")
        testScheduler.advanceUntilIdle()
        links.handle("ecency://auth-request?callback=otherapp://second&request_id=b")
        testScheduler.advanceUntilIdle()
        assertNull(links.current.callback, "the replaced question answers no one: the user did not decline it")
        assertIs<LinkPrompt.AuthRequest>(links.current.prompt)
        // while the approved request runs, a third link is told the app is busy
        app.approveLink()
        links.handle("ecency://auth-request?callback=otherapp://third&request_id=c")
        assertEquals(AuthLinkModel.BUSY, links.current.notice)
        testScheduler.advanceUntilIdle()
        val answers = buildList { while (links.current.callback != null) { add(params(links.current.callback!!)); links.consumeCallback() } }
        assertTrue(answers.any { it["request_id"] == "c" && it["error"] == "busy" }, answers.toString())
        assertTrue(answers.any { it["request_id"] == "b" && it["status"] == "success" }, answers.toString())
    }

    @Test
    fun linksWaitWhileTheAppIsLocked() = runTest {
        val app = signedIn(this)
        PinLock(KeyVault(app.store), 16).setPin("1234")
        app.env.appLock.start()
        testScheduler.advanceUntilIdle()
        assertTrue(app.env.appLock.current.isLocked)
        app.env.authLinks.handle(voteLink())
        testScheduler.advanceUntilIdle()
        assertNull(app.env.authLinks.current.prompt, "nothing shows behind the lock")
        "1234".forEach { app.env.appLock.enterDigit(it - '0') }
        testScheduler.advanceUntilIdle()
        assertIs<LinkPrompt.SignConfirm>(app.env.authLinks.current.prompt)
    }

    @Test
    fun authTransferNamesTheStoredMethod() = runTest {
        val app = signedIn(this, VaultAccount(alice, AuthType.HIVE_AUTH, hiveAuthKey = "k", accessToken = "access-$alice"))
        app.env.authLinks.handle("ecency://auth-transfer?username=$alice&accessToken=a&refreshToken=refresh-$alice")
        testScheduler.advanceUntilIdle()
        assertEquals(LoginMethod.HIVEAUTH, assertIs<LinkPrompt.AuthTransfer>(app.env.authLinks.current.prompt).storedMethod)
    }

    @Test
    fun aProofIsNeverSignedWithTheActiveKey() = runTest {
        val app = signedIn(this, VaultAccount(alice, AuthType.ACTIVE_KEY, activeKey = AppTestKeys.wif(alice, KeyRole.ACTIVE), accessToken = "access-$alice"))
        app.env.authLinks.handle("ecency://auth-request?callback=$cb")
        testScheduler.advanceUntilIdle()
        app.approveLink()
        testScheduler.advanceUntilIdle()
        assertEquals("use_hivesigner", params(app.env.authLinks.current.callback!!)["error"])
    }

    @Test
    fun aTransferFromAnotherAccountIsRefusedBeforeThePrompt() = runTest {
        val app = signedIn(this)
        app.env.authLinks.handle("ecency://transfer?to=spike-bob&from=spike-carol&amount=1&asset=HIVE&callback=$cb")
        testScheduler.advanceUntilIdle()
        assertIs<LinkPrompt.Refused>(app.env.authLinks.current.prompt)
        assertEquals("account_mismatch", params(app.env.authLinks.current.callback!!)["error"])
    }

    @Test
    fun aLinkWaitingBehindTheLockIsDeclinedWhenAnotherArrives() = runTest {
        val app = signedIn(this)
        PinLock(KeyVault(app.store), 16).setPin("1234")
        app.env.appLock.start()
        testScheduler.advanceUntilIdle()
        val links = app.env.authLinks
        links.handle("ecency://auth-request?callback=otherapp://first&request_id=a")
        testScheduler.advanceUntilIdle()
        links.handle("ecency://auth-request?callback=otherapp://second&request_id=b")
        testScheduler.advanceUntilIdle()
        val first = params(links.current.callback!!)
        assertEquals("a", first["request_id"])
        assertEquals("user_cancelled", first["error"])
        links.consumeCallback()
        "1234".forEach { app.env.appLock.enterDigit(it - '0') }
        testScheduler.advanceUntilIdle()
        assertIs<LinkPrompt.AuthRequest>(links.current.prompt)
        links.decline()
        assertEquals("b", params(links.current.callback!!)["request_id"], "the prompt belongs to the second link")
    }

    @Test
    fun aReplacedWaitingLinkNeverActsAfterTheUnlock() = runTest {
        val app = signedIn(this)
        PinLock(KeyVault(app.store), 16).setPin("1234")
        app.env.appLock.start()
        testScheduler.advanceUntilIdle()
        val links = app.env.authLinks
        links.handle("https://ecency.com/signup?referral=spike-bob")
        testScheduler.advanceUntilIdle()
        links.handle("ecency://auth-request?callback=otherapp://second&request_id=b")
        testScheduler.advanceUntilIdle()
        "1234".forEach { app.env.appLock.enterDigit(it - '0') }
        testScheduler.advanceUntilIdle()
        assertNull(links.current.navigation, "the first link's job was cancelled")
        assertIs<LinkPrompt.AuthRequest>(links.current.prompt)
    }

    @Test
    fun linksWaitWhileTheLockStartFailedClosed() = runTest {
        val app = signedIn(this)
        app.store.namesUnavailable = true
        app.env.appLock.start()
        testScheduler.advanceUntilIdle()
        assertNotNull(app.env.appLock.current.error, "the lock failed closed")
        app.store.namesUnavailable = false
        app.env.authLinks.handle(voteLink())
        testScheduler.advanceUntilIdle()
        assertNull(app.env.authLinks.current.prompt, "nothing routes while the lock state is unknown")
        app.env.appLock.start()
        testScheduler.advanceUntilIdle()
        assertIs<LinkPrompt.SignConfirm>(app.env.authLinks.current.prompt)
    }
}
