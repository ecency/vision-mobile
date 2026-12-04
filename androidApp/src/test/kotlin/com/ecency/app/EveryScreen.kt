package com.ecency.app

import com.ecency.core.api.RankedSort
import com.ecency.core.api.repository.FeedSource
import com.ecency.core.app.AppScreen
import com.ecency.core.app.AppTab
import com.ecency.core.app.RouteName

/**
 * Every tab and every built screen, with fake data arguments, for the tests that walk the whole app
 * (`UniformBackgroundTest`, `LargeTextEveryScreenTest`). A new screen goes here. Left out: the PIN lock (an overlay with
 * its own tests), the QR scanner (the camera) and the plain web browser (a system browser tab); `EveryScreenTest` keeps
 * the list whole.
 */
object EveryScreen {
    /** [ready]: a test tag that shows once the screen's content has loaded (its first card), where it loads later. */
    class Route(val name: String, val tab: AppTab? = null, val screen: AppScreen? = null, val ready: String? = null)

    val routes = listOf(
        Route("feedTab", tab = AppTab.FEED, ready = "card:alice/trending-one"),
        Route("wavesTab", tab = AppTab.WAVES),
        Route("chatsTab", tab = AppTab.CHATS),
        Route("walletTab", tab = AppTab.WALLET),
        Route("notificationsTab", tab = AppTab.NOTIFICATION),
        Route("post", screen = AppScreen.Post("alice", "trending-one"), ready = "postActions"),
        Route("profile", screen = AppScreen.Profile("alice")),
        Route("follows", screen = AppScreen.Follows("alice", following = false)),
        Route("profileEdit", screen = AppScreen.ProfileEdit),
        Route("bookmarks", screen = AppScreen.Bookmarks()),
        Route("feed", screen = AppScreen.Feed(FeedSource.Ranked(RankedSort.TRENDING, "hive"), "#hive"), ready = "card:alice/trending-one"),
        Route("login", screen = AppScreen.Login),
        Route("settings", screen = AppScreen.Settings),
        Route("backupKeys", screen = AppScreen.BackupKeys),
        Route("emailDigests", screen = AppScreen.EmailDigests),
        Route("refer", screen = AppScreen.Refer),
        Route("perks", screen = AppScreen.Perks),
        Route("getPoints", screen = AppScreen.of(RouteName.BOOST)),
        Route("accountBoost", screen = AppScreen.of(RouteName.ACCOUNT_BOOST)),
        Route("spin", screen = AppScreen.SpinGame),
        Route("communities", screen = AppScreen.Communities),
        Route("community", screen = AppScreen.Community("hive-100001"), ready = "card:alice/trending-one"),
        Route("communityMembers", screen = AppScreen.CommunityMembers("hive-100001")),
        Route("communitySettings", screen = AppScreen.CommunitySettings("hive-100001")),
        Route("communityActivities", screen = AppScreen.CommunityActivities("hive-100001")),
        Route("search", screen = AppScreen.Search),
        Route("tagResult", screen = AppScreen.TagResult("hive"), ready = "card:alice/trending-one"),
        Route("voters", screen = AppScreen.Voters("alice", "trending-one")),
        Route("reblogs", screen = AppScreen.Reblogs("alice", "trending-one")),
        Route("editHistory", screen = AppScreen.EditHistory("alice", "trending-one")),
        Route("botComments", screen = AppScreen.BotComments("alice", "trending-one")),
        Route("editor", screen = AppScreen.of(RouteName.EDITOR)),
        Route("drafts", screen = AppScreen.Drafts()),
        Route("aiImage", screen = AppScreen.AiImageGenerator),
        Route("assetDetails", screen = AppScreen.AssetDetails("HIVE")),
        Route("transfer", screen = AppScreen.of(RouteName.TRANSFER)),
        Route("assetsSelect", screen = AppScreen.AssetsSelect),
        Route("trade", screen = AppScreen.Trade()),
        Route("redeem", screen = AppScreen.of(RouteName.REDEEM)),
        Route("register", screen = AppScreen.Register()),
        Route("accountList", screen = AppScreen.AccountList("Accounts", emptyList())),
        Route("chatThread", screen = AppScreen.ChatThread("ch-ecency", "O")),
        Route("explore", screen = AppScreen.Explore),
        Route("dappBrowser", screen = AppScreen.DappBrowser("https://dapp.example/")),
        Route("pending", screen = AppScreen.Pending(RouteName.POLL_WIZARD)),
    )
}
