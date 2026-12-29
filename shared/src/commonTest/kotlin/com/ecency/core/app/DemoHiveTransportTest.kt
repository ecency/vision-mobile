package com.ecency.core.app

import com.ecency.core.api.EcencyApi
import com.ecency.core.api.FakeTransport
import com.ecency.core.api.RankedSort
import com.ecency.core.api.repository.FeedSource
import com.ecency.core.api.AccountPostsSort
import com.ecency.core.hive.KeyRole
import com.ecency.core.hive.PrivateKey
import com.ecency.core.secure.AuthType
import com.ecency.core.secure.KeyVault
import com.ecency.core.secure.VaultAccount
import com.ecency.core.render.blocks.Block
import com.ecency.core.render.blocks.Inline
import com.ecency.core.render.blocks.LinkTarget
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The debug demo node: synthetic answers the app's own readers accept, and nothing that could reach a chain. */
class DemoHiveTransportTest {
    private val demo = DemoHiveTransport { 1_791_288_000L }
    private val api = EcencyApi(listOf("https://demo-hive.invalid"), demo)

    @Test
    fun aBroadcastIsRefusedAsTheChainWouldNotAsAnUnreachableNode() {
        // a 5xx may have reached a node (the send would wait as undecided); the demo's refusal is the chain's verdict
        for (method in listOf("condenser_api.broadcast_transaction", "condenser_api.broadcast_transaction_synchronous", "network_broadcast_api.broadcast_transaction")) {
            val r = demo.answer("""{"jsonrpc":"2.0","method":"$method","params":[{}],"id":7}""")
            assertEquals(200, r.status, method)
            assertTrue("\"error\"" in r.body && "\"id\":7" in r.body, "$method: ${r.body}")
        }
    }

    /** The owner key demo gives the seeded accounts a throwaway key; an account signed in with a key of its own keeps it. */
    @Test
    fun theOwnerKeyDemoLeavesAnAccountOfTheUserAlone() = runTest {
        val app = TestApp(this) { FakeTransport.error(it, -32603, "down") }
        val vault = KeyVault(app.store)
        fun demoKey(role: KeyRole) = PrivateKey.fromLogin("spike-alice", DemoHiveTransport.PASSWORD, role).toWif()
        val own = PrivateKey.fromSeed("a key of the user's own").toWif()
        vault.save(VaultAccount("spike-alice", AuthType.POSTING_KEY, postingKey = demoKey(KeyRole.POSTING)))
        vault.save(VaultAccount("spike-bob", AuthType.POSTING_KEY, postingKey = own))
        vault.save(VaultAccount("spike-carol", AuthType.HIVE_SIGNER, accessToken = "token"))
        vault.setCurrentUsername("spike-alice")
        // the second time as after a relaunch: the seeded account has the demo's owner key already
        repeat(2) {
            DemoAuthServices.demoOwnerKey(app.env, "both")
            assertEquals(listOf(demoKey(KeyRole.OWNER), own, null), listOf("spike-alice", "spike-bob", "spike-carol").map { vault.account(it)!!.postingKey })
        }
        assertEquals(listOf("spike-alice"), app.env.prefs.names(OwnerKeysModel.CHECK))
    }

    /** Delegate RC's reads (the iOS UI test draws them): 64 billion to delegate, no delegation yet. */
    @Test
    fun theRcDelegationReadsAcceptTheSyntheticAnswers() = runTest {
        val rc = kotlin.test.assertNotNull(api.hive.rcDelegator(DemoHiveTransport.AUTHORS[0]))
        assertEquals(64_000_000_000, rc.delegable(1_791_288_000L))
        assertEquals(0L, api.hive.rcDelegated(DemoHiveTransport.AUTHORS[0], DemoHiveTransport.AUTHORS[1]))
    }

    @Test
    fun theAppsReadersAcceptTheSyntheticAnswers() = runTest {
        val trending = api.feeds.page(FeedSource.Ranked(RankedSort.TRENDING), null, "spike-alice")
        assertEquals(6, trending.posts.size)
        assertTrue(trending.posts.all { it.author in DemoHiveTransport.AUTHORS })
        val following = api.feeds.page(FeedSource.Account("spike-alice", AccountPostsSort.FEED), null, "spike-alice")
        assertEquals(6, following.posts.size, "the Following feed of an account that exists nowhere else")
        assertNotNull(api.posts.getPost("spike-bob", "fake-post-2", "spike-alice"))
        val account = assertNotNull(api.accounts.getAccount("spike-carol"))
        assertEquals("Spike Carol", account.profile.displayName)
        assertNotNull(api.accounts.getProfile("spike-carol"))
        assertNull(api.accounts.getAccount("someone-real"), "only the made-up accounts exist")
    }

    /** The profile's Comments and Replies tabs list comments (replies to posts), not the account's posts. */
    @Test
    fun theProfilesCommentsAndRepliesTabsListComments() = runTest {
        val comments = api.feeds.page(FeedSource.Account("spike-bob", AccountPostsSort.COMMENTS), null, "spike-alice").posts
        assertTrue(comments.isNotEmpty(), "the Comments tab has demo comments")
        assertTrue(comments.all { it.author == "spike-bob" && !it.parentAuthor.isNullOrEmpty() && it.parentAuthor != "spike-bob" }, "comments of spike-bob on others' posts")
        assertEquals(listOf(false, false, true), comments.map { it.isMuted }, "the third is gray, for the muted row")
        val replies = api.feeds.page(FeedSource.Account("spike-alice", AccountPostsSort.REPLIES), null, "spike-alice").posts
        assertTrue(replies.isNotEmpty() && replies.all { it.author != "spike-alice" && it.parentAuthor == "spike-alice" }, "replies of others to spike-alice")
    }

    /** #3799: the moderated thread of the screenshots: a lure on the hiveio blacklist, a gray comment and a plain one. */
    @Test
    fun theModeratedThreadHasALureOnTheBlacklistAGrayAndAPlainComment() = runTest {
        assertEquals(listOf(DemoHiveTransport.LURE), api.hive.followList("hiveio", "blacklisted"))
        assertEquals(emptyList(), api.hive.followList("ecency", "muted"))
        val thread = assertNotNull(api.hive.discussion("spike-bob", "moderated-thread", "spike-alice"))
        assertEquals(
            listOf("spike-bob/moderated-thread" to false, "${DemoHiveTransport.LURE}/re-lure" to false, "spike-carol/re-gray" to true, "spike-dave/re-plain" to false),
            thread.map { "${it.author}/${it.permlink}" to it.isMuted },
        )
        assertEquals("spike-bob", assertNotNull(api.hive.post("spike-bob", "moderated-thread", "spike-alice")).author)
    }

    /** Review (CodeRabbit): a comment of the moderated thread opens as itself (Open thread), with no replies. */
    @Test
    fun aModeratedThreadCommentOpensAsItself() = runTest {
        for ((key, body) in listOf("${DemoHiveTransport.LURE}/re-lure" to "A lure comment.", "spike-carol/re-gray" to "A gray comment.", "spike-dave/re-plain" to "A plain comment.")) {
            val (author, permlink) = key.split("/")
            assertEquals(body, assertNotNull(api.hive.post(author, permlink, "spike-alice")).body, key)
            assertEquals(listOf(key), assertNotNull(api.hive.discussion(author, permlink, "spike-alice")).map { "${it.author}/${it.permlink}" }, key)
        }
    }

    /** The post for screenshots of videos that no longer play: each is a link, the picture stays, and only the video that plays has a player. */
    @Test
    fun thePostWithGonePlayersHasLinksAndOnePlayer() = runTest {
        val post = assertNotNull(api.hive.post("spike-alice", "fake-post-gone-players", "spike-alice"))
        val blocks = RenderHelperPostBodyRenderer().blocks(post)
        val external = blocks.filterIsInstance<Block.Paragraph>().flatMap { it.inlines }.filterIsInstance<Inline.Link>().map { it.target }
        assertEquals(
            listOf(
                "https://d.tube/v/spike-bob/abc12345", "https://emb.d.tube/#!/spike-bob/abc12345", "https://www.vimm.tv/spike-bob/embed",
                "https://cdn.dapplr.in/file/dapplr-videos/spike-bob/abc12345.mp4",
            ).map { LinkTarget.External(it) },
            external,
        )
        assertEquals(LinkTarget.External("https://d.tube/#!/v/spike-bob/abc12345"), blocks.filterIsInstance<Block.Image>().single().link)
        assertEquals("spike-bob" to "fake-post-2", blocks.filterIsInstance<Block.PostPreview>().single().let { it.author to it.permlink })
        assertEquals("aaaaaaaaaaa", blocks.filterIsInstance<Block.Video>().single().youtubeId)
    }

    /** Opening a listed comment reads it again (get_post, get_discussion): the same comment, not a made-up root post. */
    @Test
    fun aListedCommentOpensAsTheSameComment() = runTest {
        val listed = api.feeds.page(FeedSource.Account("spike-bob", AccountPostsSort.COMMENTS), null, "spike-alice").posts +
            api.feeds.page(FeedSource.Account("spike-alice", AccountPostsSort.REPLIES), null, "spike-alice").posts
        for (c in listed) {
            val key = "${c.author}/${c.permlink}"
            val post = assertNotNull(api.hive.post(c.author, c.permlink, "spike-alice"), key)
            assertEquals(listOf(c.body, c.parentAuthor, c.parentPermlink, c.depth, c.children), listOf(post.body, post.parentAuthor, post.parentPermlink, post.depth, post.children), key)
            val thread = assertNotNull(api.hive.discussion(c.author, c.permlink, "spike-alice"), key)
            val head = assertNotNull(thread.firstOrNull { it.author == c.author && it.permlink == c.permlink }, key)
            assertEquals(listOf(c.body, c.parentAuthor, c.depth), listOf(head.body, head.parentAuthor, head.depth), key)
            val below = thread.filter { it !== head }
            assertEquals(c.children, below.size, "$key: its replies, and only them")
            assertTrue(below.all { it.parentAuthor == c.author && it.parentPermlink == c.permlink && it.depth == c.depth + 1 }, "$key: $below")
            // a reply opens as itself too
            for (r in below) {
                val rkey = "${r.author}/${r.permlink}"
                val opened = assertNotNull(api.hive.post(r.author, r.permlink, "spike-alice"), rkey)
                assertEquals(listOf(r.body, r.parentAuthor, r.parentPermlink, r.depth), listOf(opened.body, opened.parentAuthor, opened.parentPermlink, opened.depth), rkey)
                assertEquals(listOf(rkey), assertNotNull(api.hive.discussion(r.author, r.permlink, "spike-alice"), rkey).map { "${it.author}/${it.permlink}" })
            }
        }
    }

    /** Keys that only look like a demo comment's (no parent name, a signed number) open the generic post, as on iOS. */
    @Test
    fun onlyDemoCommentKeysOpenAsComments() = runTest {
        for (permlink in listOf("re-fake-post-1", "re-spike-alice-fake-post-+1", "re-spike-alice-fake-post-4", "re-spike-bob-fake-post-1")) {
            assertNull(assertNotNull(api.hive.post("spike-bob", permlink, "spike-alice"), permlink).parentAuthor, permlink)
        }
        assertEquals("spike-alice", api.hive.post("spike-bob", "re-spike-alice-fake-post-1", "spike-alice")?.parentAuthor)
    }

    /** As the chain: delegations in name order from the name asked, at most the limit (the delegation form reads one by name). */
    @Test
    fun theDemoDelegationsStartFromTheNameAskedAndKeepTheLimit() = runTest {
        suspend fun names(from: String, limit: Int) = api.client.call(
            "condenser_api.get_vesting_delegations",
            kotlinx.serialization.json.buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("spike-alice")); add(kotlinx.serialization.json.JsonPrimitive(from)); add(kotlinx.serialization.json.JsonPrimitive(limit)) },
        ).toString().let { Regex("\"delegatee\":\"([^\"]+)\"").findAll(it).map { m -> m.groupValues[1] }.toList() }
        assertEquals(listOf("spike-carol"), names("spike-carol", 1))
        assertEquals(listOf("spike-bob"), names("spike-bob", 1))
        assertEquals(listOf("spike-carol"), names("spike-bz", 1))
        assertEquals(listOf("spike-bob", "spike-carol"), names("", 1000))
        assertEquals(emptyList(), names("spike-dan", 1))
    }

    @Test
    fun theDemoTransactionIsInABlockWithTheDemoTransfer() = runTest {
        // what a HiveAuth send looks up once the wallet answered: where the transaction is, then its operations
        assertEquals("within_irreversible_block", api.hive.transactionStatus(DemoWallet.DEMO_TX_ID, null))
        val ops = assertNotNull(api.hive.transactionOperations(DemoWallet.DEMO_TX_ID))
        assertTrue(SigningModel.sameOperations(DemoAuthServices.transferOps("spike-alice", "spike-bob"), ops), "$ops")
        // any other transaction is not known (an undecided send stays undecided)
        assertEquals("unknown", api.hive.transactionStatus("ab".repeat(20), null))
        assertNull(runCatching { api.hive.transactionOperations("ab".repeat(20)) }.getOrNull())
    }

    /** The debug argument for the question about a key the RN app kept: the accounts keep what they sign with. */
    @Test
    fun theDemoOfAKeyTheOldAppKeptGoesAsFarAsItsStepSays() = runTest {
        fun demoKey(user: String, role: KeyRole) = PrivateKey.fromLogin(user, DemoHiveTransport.PASSWORD, role).toWif()
        val own = PrivateKey.fromSeed("a key of the user's own").toWif()
        for (step in listOf("oldapp", "oldapp-shown", "oldapp-copy", "oldapp-remove", "oldapp-both")) {
            val app = TestApp(this) { demo.answer(it.body) }
            val vault = KeyVault(app.store)
            val inUse = mapOf("spike-alice" to demoKey("spike-alice", KeyRole.POSTING), "spike-bob" to demoKey("spike-bob", KeyRole.POSTING), "spike-carol" to own)
            inUse.forEach { (user, key) -> vault.save(VaultAccount(user, AuthType.POSTING_KEY, postingKey = key)) }
            vault.setCurrentUsername("spike-alice")
            DemoAuthServices.demoOwnerKey(app.env, step)
            app.env.rootPrompts
            app.env.session.start()
            app.env.appLock.start()
            testScheduler.advanceUntilIdle()
            val state = app.env.ownerKeys.current
            assertEquals("spike-alice" to OwnerKeyKind.FROM_RN, state.question?.run { account to kind }, step)
            assertEquals(step in setOf("oldapp-shown", "oldapp-copy", "oldapp-remove"), state.shown != null, step)
            assertEquals(listOf(step == "oldapp-copy", step == "oldapp-remove"), listOf(state.copyAsks, state.removeAsks), step)
            val asked = if (step == "oldapp-both") setOf("spike-alice", "spike-bob") else setOf("spike-alice")
            for ((user, key) in inUse) {
                val stored = vault.account(user)!!
                assertEquals(key to if (user in asked) listOf(demoKey(user, KeyRole.OWNER)) else emptyList(), stored.postingKey to stored.keysToCheck, "$step: $user")
            }
        }
    }

    @Test
    fun nothingADemoRunDoesCanReachAChain() {
        // chain state is unavailable; broadcasts are refused with the chain's kind of error (no result, nothing sent)
        assertEquals(503, demo.answer("""{"jsonrpc":"2.0","id":1,"method":"condenser_api.get_dynamic_global_properties","params":[]}""").status)
        for (method in listOf("condenser_api.broadcast_transaction", "network_broadcast_api.broadcast_transaction")) {
            val body = demo.answer("""{"jsonrpc":"2.0","id":1,"method":"$method","params":[]}""").body
            assertTrue("\"error\"" in body && "\"result\"" !in body, method)
        }
        assertEquals(400, demo.answer("not json").status)
    }
}
