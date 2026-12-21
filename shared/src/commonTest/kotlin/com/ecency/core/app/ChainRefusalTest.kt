package com.ecency.core.app

import com.ecency.core.api.broadcast.BroadcastException
import com.ecency.core.api.broadcast.ChainRefusal
import com.ecency.core.api.rpc.RpcErrorException
import com.ecency.core.auth.AuthException
import com.ecency.core.l10n.L
import com.ecency.core.l10n.LocaleFormat
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Issue #3660: what hived (1.28.8) refuses, read the same way from the node, HiveSigner and HiveAuth. */
class ChainRefusalTest {
    @BeforeTest
    fun quiet() = ErrorReports.install({ CrashReporter.None }, { 0L })

    @AfterTest
    fun uninstall() = ErrorReports.install({ CrashReporter.None }, { 0L })

    private fun node(message: String, data: String? = null) =
        BroadcastException.from(RpcErrorException("condenser_api.broadcast_transaction", "node", -32000, message, data))

    private fun viaNode(message: String, data: String? = null) = AppError.fromBroadcast(node(message, data), "test.node")

    private fun viaHiveSigner(description: String) =
        AppError.from(AuthException.HiveSignerApi(500, "server_error", description), "test.hivesigner")

    private fun viaHiveAuth(detail: String) =
        AppError.from(AuthException.HiveAuth(AuthException.HiveAuth.Reason.ERROR, detail), "test.hiveauth")

    /** hived's own text (the rendered message, or the format with its context in `data`) for each refusal. */
    private val refusals = listOf(
        ChainRefusal.POST_COOLDOWN to "Assert Exception:( now - auth.last_root_post ) > HIVE_MIN_ROOT_COMMENT_INTERVAL: You may only post once every 5 minutes.",
        ChainRefusal.COMMENT_COOLDOWN to "Assert Exception: You may only comment once every 3 seconds.",
        ChainRefusal.EDIT_COOLDOWN to "Assert Exception: Can only perform one comment edit per block.",
        ChainRefusal.IDENTICAL_VOTE to "Assert Exception: Your current vote on this comment is identical to this vote.",
        ChainRefusal.IDENTICAL_VOTE to "Assert Exception: You have already voted in a similar way.",
        ChainRefusal.VOTE_TOO_SMALL to "Assert Exception: Voting weight is too small, please accumulate more voting power or Hive Power.",
        ChainRefusal.VOTE_TOO_SMALL to "Assert Exception: Account does not have enough power to vote.",
        // hived 1.28 (Sentry ECENCY-MOBILE-3S0, 3S1: sent as an app error with a code)
        ChainRefusal.VOTE_TOO_SMALL to "Assert Exception:voter.voting_manabar.has_mana( fc::uint128_to_int64( used_mana ) ): Account does not have enough mana to vote. voting_mana: 1000",
        ChainRefusal.VOTE_TOO_SMALL to "HiveSigner error server_error: Account does not have enough mana to vote. voting_mana: 1000 required_mana: 2000",
        ChainRefusal.VOTE_TOO_SMALL to "Assert Exception: Account does not have enough mana to downvote.",
        ChainRefusal.PAID_OUT to "Assert Exception: Votes evaluating for comment that is paid out is forbidden.",
        ChainRefusal.PAID_OUT to "Assert Exception: Updating parameters for comment that is paid out is forbidden.",
        ChainRefusal.PAID_OUT to "Assert Exception: Cannot delete comment after payout.",
        ChainRefusal.DELETE_VOTED to "Assert Exception: Cannot delete a comment with net positive votes.",
        ChainRefusal.DELETE_REPLIES to "Assert Exception: Cannot delete a comment with replies.",
        ChainRefusal.TITLE_TOO_LONG to "String is too large. Size: 262, Max: 255 {\"context\":\"Title size limit exceeded.\"}",
        ChainRefusal.BODY_EMPTY to "Assert Exception: Body is empty",
        ChainRefusal.NOT_UTF8 to "Assert Exception: Body not formatted in UTF8",
        ChainRefusal.NOT_UTF8 to "Assert Exception: JSON Metadata must be UTF-8",
        ChainRefusal.INVALID_JSON to "Assert Exception:fc::json::is_valid(json): JSON is not valid JSON",
        ChainRefusal.BENEFICIARIES_REFUSED to "Assert Exception: Beneficiaries must be specified in sorted order (account ascending)",
        ChainRefusal.OPTIONS_LOCKED to "Assert Exception: Comment already has beneficiaries specified.",
        ChainRefusal.OPTIONS_LOCKED to "Assert Exception: Comment must not have been voted on before specifying beneficiaries.",
        ChainRefusal.PAYOUT_RAISED to "Assert Exception: A comment cannot accept a greater payout.",
        ChainRefusal.INSUFFICIENT_FUNDS to "Assert Exception: Account does not have sufficient funds for transfer.",
        // Sentry ECENCY-MOBILE-3V2, 3VH, 3VD, 3V3, 3VP: the rewards were claimed after the account was read
        ChainRefusal.NOTHING_TO_CLAIM to "Assert Exception:op.reward_vests <= acnt.get_vest_rewards(): Cannot claim that much VESTS. Claim: 44257.757454 VESTS Actual: 0.000000 VESTS",
        ChainRefusal.NOTHING_TO_CLAIM to "Assert Exception: Cannot claim that much HIVE. Claim: 1.250 HIVE Actual: 0.000 HIVE",
        ChainRefusal.NOTHING_TO_CLAIM to "HiveSigner error server_error: Cannot claim that much VESTS. Claim: [object Object] Actual: [object Object]",
        // issue #3817: a delegation changed by less than hived's minimum, a post or comment no longer on the chain
        ChainRefusal.DELEGATION_TOO_SMALL to "Assert Exception:delta >= min_update: Hive Power decrease is not enough of a difference. min_update: {\"amount\":\"159843932\",\"precision\":6,\"nai\":\"@@000000037\"}",
        ChainRefusal.DELEGATION_TOO_SMALL to "Assert Exception: Hive Power increase is not enough of a difference. min_update: 159.843932 VESTS",
        ChainRefusal.DELEGATION_TOO_SMALL to "Assert Exception:op.vesting_shares >= min_delegation: Account must delegate a minimum of 1598.439320 VESTS",
        ChainRefusal.DELEGATION_TOO_SMALL to "HiveSigner error server_error: Delegation must be removed or leave minimum delegation amount of 1598.439320 VESTS",
        ChainRefusal.COMMENT_GONE to "Assert Exception:comment_ptr != nullptr: Comment with `id`/`permlink` 2615427/re-spike-20261218t181352792z not found",
        ChainRefusal.COMMENT_GONE to "HiveSigner error server_error: Comment with `id`/`permlink` 2624824/spike-post not found",
        ChainRefusal.MISSING_POSTING to "missing required posting authority:Missing Posting Authority spike-voter",
        ChainRefusal.MISSING_ACTIVE to "missing required active authority:Missing Active Authority spike-voter",
        ChainRefusal.MISSING_OWNER to "missing required owner authority:Missing Owner Authority spike-voter",
    )

    @Test
    fun everyRefusalReadsTheSameFromTheNodeHiveSignerAndHiveAuth() {
        for ((refusal, text) in refusals) {
            assertEquals(refusal, ChainRefusal.of(text), text)
            for (error in listOf(viaNode(text), viaHiveSigner(text), viaHiveAuth(text))) {
                assertEquals(refusal.message, error.message, text)
                assertEquals(refusal.kind, error.kind, text)
            }
        }
    }

    @Test
    fun hivedsQuotedConditionNeverDecides() {
        // hived's message quotes the C++ condition before its words; `comment_cashout` there must not read as paid out
        val withConditions = listOf(
            ChainRefusal.DELETE_VOTED to "Assert Exception:comment_cashout->get_net_rshares() <= 0: Cannot delete a comment with net positive votes.",
            ChainRefusal.DELETE_REPLIES to "Assert Exception:!comment_cashout->has_replies(): Cannot delete a comment with replies.",
            ChainRefusal.OPTIONS_LOCKED to "Assert Exception:!comment_cashout->has_votes(): One of the included comment options requires the comment to have no rshares allocated to it.",
            ChainRefusal.PAYOUT_RAISED to "Assert Exception:comment_cashout->get_max_accepted_payout() >= o.max_accepted_payout: A comment cannot accept a greater payout.",
            ChainRefusal.PAID_OUT to "Assert Exception:comment_cashout: Votes evaluating for comment that is paid out is forbidden.",
        )
        for ((refusal, text) in withConditions) {
            assertEquals(refusal, ChainRefusal.of(text), text)
            assertEquals(refusal.message, viaNode(text).message, text)
        }
        // an unknown refusal quotes hived's words, not its condition
        assertEquals(
            L.native.chainRefusal.refusedWith(reason = "Something new went wrong."),
            viaNode("Assert Exception:_db.head_block_time() < o.expiration: Something new went wrong.").message,
        )
    }

    @Test
    fun aPostsOwnTextInTheNodesDataNeverDecides() {
        // data's frames carry the transaction: a body that mentions RC must not open the Top up offer
        val data = "{\"stack\":[{\"format\":\"Beneficiaries must be specified in sorted order (account ascending)\",\"data\":{\"trx\":{\"body\":\"Please wait to transact; has 1 RC, needs 2 RC\"}}}]}"
        val e = node("Assert Exception", data)
        assertEquals(ChainRefusal.BENEFICIARIES_REFUSED, ChainRefusal.of(e))
        assertFalse(RcErrors.isInsufficientRc(e))
        // the node's message wins over its data, even over a refusal listed earlier
        val titleData = "{\"stack\":[{\"format\":\"Title size limit exceeded.\"}]}"
        assertEquals(ChainRefusal.BENEFICIARIES_REFUSED, ChainRefusal.of(node("Assert Exception: Beneficiaries must be specified in sorted order", titleData)))
    }

    @Test
    fun rcTextInTheNodesDataNeverOpensTheOfferOverTheRefusalItsMessageNames() {
        val rcData = "{\"stack\":[{\"format\":\"Please wait to transact or power up HIVE.\"}]}"
        assertFalse(RcErrors.isInsufficientRc(node("Assert Exception: Title size limit exceeded.", rcData)))
        // when the message names nothing, the data's RC assertion still does
        assertTrue(RcErrors.isInsufficientRc(node("Assert Exception", rcData)))
    }

    @Test
    fun theRefusalIsFoundInTheNodesDataToo() {
        // hived renders some asserts with placeholders and puts the words that matter in `data`
        assertEquals(ChainRefusal.TITLE_TOO_LONG.message, viaNode("Assert Exception", "{\"stack\":[{\"format\":\"Title size limit exceeded.\"}]}").message)
    }

    @Test
    fun anUnknownRefusalSaysTheNetworkRefusedItAndQuotesTheNode() {
        assertNull(ChainRefusal.of("Assert Exception: body is too odd"))
        val error = viaNode("Assert Exception: body is too odd")
        assertEquals(ErrorKind.REJECTED, error.kind)
        assertEquals(L.native.chainRefusal.refusedWith(reason = "Assert Exception: body is too odd"), error.message)
    }

    @Test
    fun resourceCreditsAreOneRuleForTheKindAndTheOfferWhicheverWaySigned() {
        val rc = "Account: spike-voter has 12 RC, needs 3400 RC. Please wait to transact or power up HIVE."
        val failures = listOf(
            node(rc),
            AuthException.HiveSignerApi(500, "server_error", rc),
            AuthException.HiveAuth(AuthException.HiveAuth.Reason.ERROR, rc),
        )
        for (e in failures) {
            assertEquals(ErrorKind.RESOURCE_CREDITS, AppError.from(e, "test.rc").kind, e::class.simpleName)
            assertTrue(RcErrors.isInsufficientRc(e), "the Top up / Boost offer opens for ${e::class.simpleName}")
        }
        // RN RC_SHORTFALL: "bandwidth" alone is not a shortfall, for the kind as for the offer
        val bandwidth = node("rejected: out of bandwidth")
        assertFalse(AppError.from(bandwidth, "test.rc").kind == ErrorKind.RESOURCE_CREDITS)
        assertFalse(RcErrors.isInsufficientRc(bandwidth))
    }

    @Test
    fun anExpiredHiveSignerLoginSaysSignInAgain() {
        val error = AppError.from(AuthException.HiveSignerApi(401, "invalid_grant", "The token has invalid role"), "test.hivesigner")
        assertEquals(ErrorKind.AUTH, error.kind)
        assertEquals(L.native.chainRefusal.hiveSignerExpired, error.message)
    }

    @Test
    fun anExpiredHiveSignerTokenAnsweredAsUnauthorizedClientSaysSignInAgain() {
        val error = AppError.from(AuthException.HiveSignerApi(401, "unauthorized_client", "The token has expired"), "test.hivesigner")
        assertEquals(L.native.chainRefusal.hiveSignerExpired, error.message)
        // a missing permission keeps its own copy
        val permission = viaHiveSigner("The app @ecency.app doesn't have permission to broadcast for @spike-voter")
        assertEquals(ChainRefusal.HIVESIGNER_NO_PERMISSION.message, permission.message)
    }

    @Test
    fun anUnknownRefusalHiveSignerRelayedIsQuotedLikeTheNodes() {
        val error = viaHiveSigner("Assert Exception:_db.head_block_time() < o.expiration: Something new went wrong.")
        assertEquals(ErrorKind.REJECTED, error.kind)
        assertEquals(L.native.chainRefusal.refusedWith(reason = "Something new went wrong."), error.message)
    }

    @Test
    fun aHiveAuthAnswerTheAppCouldNotReadStaysGeneric() {
        val error = AppError.from(AuthException.HiveAuth(AuthException.HiveAuth.Reason.INVALID_RESPONSE, "missing uuid"), "test.hiveauth")
        assertEquals(L.hiveauth.authFail, error.message)
    }

    @Test
    fun aHiveAuthWalletErrorKeepsTheWalletsReason() {
        val error = viaHiveAuth("The wallet could not reach a node")
        assertEquals(L.native.chainRefusal.walletRefused(reason = "The wallet could not reach a node"), error.message)
    }

    @Test
    fun aTransactionOverTheLimitNamesItsSizeAndTheLimitNeverAReply() {
        val error = AppError.fromBroadcast(BroadcastException.TooLarge(70_000), "test.size")
        assertEquals(L.native.chainRefusal.tooLarge(size = LocaleFormat.integer(69), max = LocaleFormat.integer(64)), error.message)
        assertFalse(error.message.contains("reply", ignoreCase = true))
    }
}
