#if DEBUG
import EcencyCore
import Foundation

/// Debug-only transport behind `-fakeData YES`: answers the read calls the slice makes from synthetic
/// fixtures (made-up accounts and text, no real user content) so UI tests run offline and
/// deterministically. Account lookups answer for the fake authors (throwaway keys); every broadcast fails, so
/// nothing can reach a chain.
final class FakeHiveTransport: NSObject, RpcTransport {
    static let authors = ["spike-alice", "spike-bob", "spike-carol", "spike-dave", "spike-erin", "spike-frank"]

    /// A post whose body links two others, drawn as post link cards (#3705; as DemoHiveTransport's LINKING_BODY).
    static let linkingPermlink = "fake-post-links"
    static let linkingBody = """
    ## Further reading

    Two earlier posts on the same subject:

    https://ecency.com/hive-100001/@spike-bob/fake-post-2

    https://ecency.com/hive-100001/@spike-carol/fake-post-3

    Thanks for reading.
    """

    /// The body of a fake post: the few posts with one of their own, `body` for every other.
    static func body(of permlink: String) -> String {
        switch permlink {
        case linkingPermlink: linkingBody
        case DemoHiveTransport.companion.GONE_PLAYERS_PERMLINK: DemoHiveTransport.companion.GONE_PLAYERS_BODY
        default: body
        }
    }

    /// Markdown for every fake post: a heading, text, a mention, an external link on its own line and a video.
    /// Ecency's own site illustrations: they load through the image proxy, so a carousel shows pictures (#3787).
    static let carouselImages = ["https://ecency.com/assets/illustration-decentralization.png", "https://ecency.com/assets/ecency-wallet1.jpg", "https://ecency.com/assets/cover-fallback-day.png"]

    static let body = """
    ## Spike fixture

    This post is synthetic test content for the native app. Hi @spike-bob, thanks for reading.

    [Example link](https://example.com/spike)

    A second paragraph with **bold** and *italic* text, long enough to wrap over a few lines on a phone screen.

    https://www.youtube.com/watch?v=aaaaaaaaaaa
    """

    func post(url: String, body: String, completionHandler: @escaping (HttpResult?, Error?) -> Void) {
        if DemoNetwork.intercept(url, body, completionHandler) { return }
        completionHandler(answerSync(body), nil)
    }

    /// The wallet's reads first (synthetic balances, history and market rows shared with Android's demo runs), then the rest.
    func answerSync(_ body: String) -> HttpResult {
        DemoWallet.shared.answer(requestBody: body) ?? Self.answer(body)
    }

    static func answer(_ requestBody: String) -> HttpResult {
        guard let data = requestBody.data(using: .utf8),
              let request = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let method = request["method"] as? String else {
            return HttpResult(status: 400, body: "bad request")
        }
        let id = request["id"] ?? 0
        let params = request["params"] as? [String: Any] ?? [:]
        // broadcasts: refused as the chain refuses one (hived's assertion), as DemoHiveTransport; a 5xx or a proxy's own
        // error could mean the transaction landed and would leave the send undecided
        if method.hasSuffix(".broadcast_transaction") || method.hasSuffix(".broadcast_transaction_synchronous") {
            // -demoUndecided YES (Android's `--ez demoUndecided true`): no answer to a broadcast, the check-your-wallet state
            if UserDefaults.standard.bool(forKey: "demoUndecided") { return HttpResult(status: 503, body: "") }
            let refusal: [String: Any] = ["jsonrpc": "2.0", "error": ["code": -32000, "message": "Assert Exception:false: fake transport: broadcasts are not available offline"], "id": id]
            let json = (try? JSONSerialization.data(withJSONObject: refusal)).flatMap { String(data: $0, encoding: .utf8) } ?? "{}"
            return HttpResult(status: 200, body: json)
        }
        // the fake node serves the vote-free bridge v2 reads: the v1 answer without its voter list (voteFree)
        let v2 = method.hasPrefix("bridge.") && method.hasSuffix("_v2")
        let result: Any
        switch v2 ? String(method.dropLast(3)) : method {
        case "bridge.get_ranked_posts":
            result = (params["start_author"] as? String).map { $0.isEmpty } ?? true ? feed(tag: params["tag"] as? String) : []
        case "bridge.get_account_posts":
            let account = params["account"] as? String ?? "spike-alice"
            let sort = params["sort"] as? String ?? ""
            result = (params["start_author"] as? String).map { $0.isEmpty } ?? true
                ? (sort == "comments" || sort == "replies" ? comments(account: account, replies: sort == "replies") : feed(author: account))
                : []
        case "bridge.get_post":
            let author = params["author"] as? String ?? ""
            let permlink = params["permlink"] as? String ?? ""
            result = Self.speakVideoPost(author: author, permlink: permlink)
                ?? Self.moderatedThread(author: author, permlink: permlink)?["\(author)/\(permlink)"]
                ?? demoThread(author: author, permlink: permlink)?.first
                ?? discussion(rootAuthor: author, rootPermlink: permlink)["\(author)/\(permlink)"]
                ?? entry(author: author, permlink: permlink)
        case "bridge.get_discussion":
            let author = params["author"] as? String ?? ""
            let permlink = params["permlink"] as? String ?? ""
            result = Self.speakVideoPost(author: author, permlink: permlink).map { ["\(author)/\(permlink)": $0] as [String: Any] }
                ?? Self.moderatedThread(author: author, permlink: permlink)
                ?? demoThread(author: author, permlink: permlink).map { thread in
                Dictionary(uniqueKeysWithValues: thread.map { (key(of: $0), $0) })
            } ?? discussion(rootAuthor: author, rootPermlink: permlink)
        case "condenser_api.get_accounts":
            // the fake accounts for the login flows: every role derives from a public throwaway password
            let names = ((request["params"] as? [Any])?.first as? [String]) ?? []
            result = names.filter { authors.contains($0) }.map { account($0) }
        // ---- profile area: synthetic profiles, follows and resource credits for the fake accounts ----
        case "bridge.get_profile":
            let name = params["account"] as? String ?? "spike-alice"
            guard authors.contains(name) else { return HttpResult(status: 200, body: "{\"jsonrpc\":\"2.0\",\"result\":null,\"id\":\(id)}") }
            result = profile(name)
        case "bridge.get_profiles":
            result = ((params["accounts"] as? [String]) ?? []).filter { authors.contains($0) }.map { profile($0) }
        case "condenser_api.get_follow_count":
            result = ["account": "spike-alice", "follower_count": 1234, "following_count": 56]
        case "bridge.get_relationship_between_accounts":
            result = ["follows": false, "ignores": false, "blacklists": false, "follows_muted": false, "follows_blacklists": false]
        case "rc_api.find_rc_accounts":
            // 64% of a 100 billion maximum: the profile's bar, and 64 billion to delegate (Delegate RC), as DemoHiveTransport
            result = ["rc_accounts": [["account": "spike-alice", "max_rc": "100000000000", "received_delegated_rc": 0,
                                       "rc_manabar": ["current_mana": "64000000000", "last_update_time": Int(Date().timeIntervalSince1970)]]]]
        case "rc_api.list_rc_direct_delegations":
            result = ["rc_direct_delegations": [Any]()]
        case "condenser_api.get_followers", "condenser_api.get_following":
            let args = request["params"] as? [Any] ?? []
            let target = args.first as? String ?? "spike-alice"
            let following = method.hasSuffix("following")
            result = (args.count > 1 && !(args[1] is NSNull)) ? [] : authors.filter { $0 != target }.map {
                following ? ["follower": target, "following": $0, "what": ["blog"]] : ["follower": $0, "following": target, "what": ["blog"]]
            }
        // ---- communities and search: a fake community with spike-alice as its admin ----
        case "bridge.get_community":
            result = community(params["name"] as? String ?? "hive-100001")
        case "bridge.list_communities":
            result = [community("hive-100001"), community("hive-100002", title: "Spike Photos")]
        case "bridge.list_all_subscriptions":
            result = [["hive-100001", "Spike Community", "admin", ""]]
        case "bridge.list_subscribers":
            result = params["last"] == nil ? authors.map { [$0, $0 == "spike-bob" ? "member" : "guest", NSNull(), "2026-01-01T00:00:00"] } : []
        case "bridge.account_notifications":
            result = params["last_id"] == nil
                ? (1...(DemoRetry.shared.on ? 50 : 3)).map { ["id": "\(100 - $0)", "type": "subscribe", "msg": "@\(authors[$0 % authors.count]) subscribed to Spike Community",
                                 "date": String(format: "2026-10-01T10:%02d:00", $0), "score": 50, "url": "c/hive-100001"] as [String: Any] }
                : []
        case "condenser_api.lookup_accounts":
            let prefix = ((request["params"] as? [Any])?.first as? String) ?? ""
            result = authors.filter { $0 >= prefix }
        // ---- feed, posts and reading: synthetic answers for the menu, voters, reblogs and quick profile ----
        case "bridge.get_follow_list":
            // the moderation lists (#3799): hiveio's blacklist holds the lure of `moderatedThread`, ecency mutes nobody
            let list = "\(params["observer"] as? String ?? "")/\(params["follow_type"] as? String ?? "")"
            result = list == "hiveio/blacklisted" ? [["name": "spike-lure"]] : [[String: Any]]()
        case "bridge.list_votes":
            // the voters screen (HiveApi.entryVotes): one short page
            result = params["start"] == nil ? activeVotes() : []
        case "condenser_api.get_reblogged_by":
            result = ["spike-bob", "spike-carol", "spike-dave"]
        // the proposal card: one votable @ecency proposal nobody voted for (as DemoHiveTransport on Android)
        case "database_api.list_proposals":
            result = ["proposals": [["id": 1, "proposal_id": 342, "creator": "ecency", "status": "active"]]]
        case "database_api.list_proposal_votes":
            result = ["proposal_votes": [Any]()]
        default:
            // Account lookups and chain state: refused, like an unreachable node.
            return HttpResult(status: 503, body: "fake transport: \(method) is not available offline")
        }
        let reply: [String: Any] = ["jsonrpc": "2.0", "result": v2 ? voteFree(result) : result, "id": id]
        let json = (try? JSONSerialization.data(withJSONObject: reply)).flatMap { String(data: $0, encoding: .utf8) } ?? "{}"
        return HttpResult(status: 200, body: json)
    }

    static func community(_ name: String, title: String = "Spike Community") -> [String: Any] {
        ["id": 1, "name": name, "title": title, "about": "Synthetic community for the native app's tests.", "lang": "en",
         "description": "A made-up community: nothing here is real content.", "flag_text": "Be kind.", "is_nsfw": false, "type_id": 1,
         "team": [[name, "owner", ""], ["spike-alice", "admin", ""], ["spike-carol", "mod", "Helper"]], "context": [String: Any](),
         "subscribers": 1200, "num_authors": 40, "num_pending": 280, "created_at": "2020-01-01 00:00:00"]
    }

    /// A v1 answer (an entry, a list of them, or a discussion map) as v2 sends it: no voter list, no own vote.
    static func voteFree(_ result: Any) -> Any {
        if let list = result as? [Any] { return list.map { voteFree($0) } }
        guard var object = result as? [String: Any] else { return result }
        if object["permlink"] != nil {
            object["active_votes"] = nil
            object["observer_vote"] = NSNull()
            return object
        }
        return object.mapValues { voteFree($0) }
    }

    /// Eight synthetic votes, one of them a downvote.
    static func activeVotes() -> [[String: Any]] {
        var out: [[String: Any]] = []
        for i in 0..<8 {
            let suffix: String = i >= authors.count ? "-\(i)" : ""
            let voter: String = authors[i % authors.count] + suffix
            let rshares: Int = i == 7 ? -200 : (8 - i) * 1000
            let percent: Int = i == 7 ? -10000 : 10000 - i * 1000
            let time: String = "2026-10-0\(1 + i % 5)T12:00:00"
            out.append(["voter": voter, "rshares": rshares, "percent": percent, "weight": 8 - i, "time": time])
        }
        return out
    }

    /// The throwaway master password of every fake account (UI tests sign in with it; it controls nothing).
    static let password = "P5UiTestThrowawayPasswordNotReal"

    static func key(_ user: String, _ role: KeyRole) -> String {
        PrivateKey.companion.fromLogin(username: user, password: password, role: role).publicKey().description()
    }

    static func account(_ user: String) -> [String: Any] {
        func auth(_ role: KeyRole) -> [String: Any] { ["weight_threshold": 1, "account_auths": [], "key_auths": [[key(user, role), 1]]] }
        var fields: [String: Any] = ["name": user, "owner": auth(.owner), "active": auth(.active), "posting": auth(.posting), "memo_key": key(user, .memo),
                "json_metadata": "", "posting_json_metadata": metadata(user), "reputation": 0,
                "created": "2021-03-14T09:00:00", "vesting_shares": "1000.000000 VESTS", "delegated_vesting_shares": "0.000000 VESTS",
                "received_vesting_shares": "0.000000 VESTS", "vesting_withdraw_rate": "0.000000 VESTS", "to_withdraw": 0, "withdrawn": 0,
                "voting_manabar": ["current_mana": "873000000", "last_update_time": Int(Date().timeIntervalSince1970)],
                // the downvote mana is its own (max a quarter of the voting mana's): 64%, as the Android demo
                "downvote_manabar": ["current_mana": "160000000", "last_update_time": Int(Date().timeIntervalSince1970)]]
        // `-demoEstablished YES` (#3728): 50 posts, an established account (no Getting started card; the proposal card
        // asks at once); otherwise one post, a new account
        fields["post_count"] = UserDefaults.standard.bool(forKey: "demoEstablished") ? 50 : 1
        // wallet balances, rewards and savings of the demo accounts
        for (key, value) in DemoWallet.shared.accountFields() { fields[key] = value.content }
        // `-demoGovernance inactive` (#3724): the current account's governance votes expired, so the wallet shows its card
        if user == "spike-alice", UserDefaults.standard.string(forKey: "demoGovernance") == "inactive" {
            fields["proxy"] = ""
            fields["witness_votes"] = [String]()
            fields["governance_vote_expiration_ts"] = Governance.shared.EXPIRED_TS
        }
        return fields
    }

    /// Synthetic profile metadata of a fake account.
    static func metadata(_ user: String) -> String {
        let name = user.replacingOccurrences(of: "spike-", with: "Spike ").capitalized
        let profile: [String: Any] = ["profile": ["name": name, "about": "Synthetic test account for the native app.",
                                                  "location": "Testnet", "website": "example.com", "version": 2,
                                                  "tokens": [["symbol": "LEO", "type": "ENGINE", "meta": ["show": true]]]]]
        return (try? JSONSerialization.data(withJSONObject: profile)).flatMap { String(data: $0, encoding: .utf8) } ?? ""
    }

    static func profile(_ user: String) -> [String: Any] {
        ["name": user, "created": "2021-03-14T09:00:00", "active": "2026-10-01T10:00:00", "post_count": 6, "reputation": 64.5,
         "stats": ["followers": 1234, "following": 56], "metadata": ["profile": ["name": user]]]
    }

    /// Debug `-fakeFeedSize N`: a first page of N posts (at least 6), for the scroll tests that need a long list.
    static func feed(tag: String? = nil, author: String? = nil) -> [[String: Any]] {
        var posts: [[String: Any]] = (1...max(6, UserDefaults.standard.integer(forKey: "fakeFeedSize"))).map { i in
            let a = author ?? authors[(i - 1) % authors.count]
            // the second post lists three images: its card is a carousel (#3787)
            return entry(author: a, permlink: "fake-post-\(i)", title: "Fixture post number \(i)", children: 4, votes: i * 3,
                         images: i == 2 ? FakeHiveTransport.carouselImages : [])
        }
        if author == nil, UserDefaults.standard.bool(forKey: "demoCrossPost") { posts.insert(crossPost(), at: 0) }
        return posts
    }

    /// `-demoCrossPost YES`: the feeds start with `spike-erin` sharing `spike-bob/fake-post-2`, the post that
    /// `-demoTakedowns YES` takes down (as DemoHiveTransport).
    static func crossPost() -> [String: Any] {
        var e = entry(author: "spike-erin", permlink: "fake-cross-post", title: "Fixture cross post", body: "Shared by spike-erin.", votes: 1)
        e["json_metadata"] = ["tags": ["cross-post", "hive-100001"], "app": "ecency/4.0.0-mobile", "format": "markdown+html",
                              "original_author": "spike-bob", "original_permlink": "fake-post-2"] as [String: Any]
        e["max_accepted_payout"] = "0.000 HBD"
        return e
    }

    /// A profile's Comments tab (the account's comments on others' posts) or Replies tab (others' replies to its posts).
    static func comments(account: String, replies: Bool) -> [[String: Any]] {
        let others = authors.filter { $0 != account }
        return (1...3).map { i in
            let other = others[(i - 1) % others.count]
            return replies ? commentThread(author: other, parentAuthor: account, i: i)[0] : commentThread(author: account, parentAuthor: other, i: i)[0]
        }
    }

    /// A demo comment and its replies: `author`'s comment `re-<parentAuthor>-fake-post-<i>` on `parentAuthor`'s
    /// fake-post-<i>, with i - 1 replies; the second has no votes (a count that opens nothing), the third is gray (muted rows). The profile tabs list it, and opening it (get_post, get_discussion) reads the same one.
    static func commentThread(author: String, parentAuthor: String, i: Int) -> [[String: Any]] {
        let permlink = "re-\(parentAuthor)-fake-post-\(i)"
        let repliers = authors.filter { $0 != author }
        let replies = (1..<i).map { j in
            entry(author: repliers[j - 1], permlink: "re-\(author)-\(permlink)", parent: (author, permlink), depth: 2, body: "A reply to this comment.")
        }
        let comment = entry(author: author, permlink: permlink, parent: (parentAuthor, "fake-post-\(i)"), depth: 1,
                            body: commentBodies[i - 1], votes: i == 2 ? 0 : i * 2, replies: replies.map(key(of:)), gray: i == 3)
        return [comment] + replies
    }

    /// The comment thread a listed demo comment's key names, or nil for any other key (as DemoHiveTransport).
    static func commentThread(author: String, permlink: String) -> [[String: Any]]? {
        // DemoHiveTransport's `re-([a-z0-9.-]+)-fake-post-([1-3])`: a non-empty parent name and one digit 1 to 3
        guard permlink.hasPrefix("re-"), let tail = permlink.range(of: "-fake-post-", options: .backwards),
              tail.lowerBound > permlink.index(permlink.startIndex, offsetBy: 3),
              ["1", "2", "3"].contains(permlink[tail.upperBound...]), let i = Int(permlink[tail.upperBound...]) else { return nil }
        let parentAuthor = String(permlink[permlink.index(permlink.startIndex, offsetBy: 3)..<tail.lowerBound])
        guard authors.contains(author), authors.contains(parentAuthor), parentAuthor != author else { return nil }
        return commentThread(author: author, parentAuthor: parentAuthor, i: i)
    }

    /// A listed demo comment with its replies, or one of those replies alone; nil for any other key (as DemoHiveTransport).
    static func demoThread(author: String, permlink: String) -> [[String: Any]]? {
        if let thread = commentThread(author: author, permlink: permlink) { return thread }
        // a reply: re-<commenter>-<the comment's permlink>
        guard let commenter = authors.first(where: { permlink.hasPrefix("re-\($0)-re-") }),
              let thread = commentThread(author: commenter, permlink: String(permlink.dropFirst("re-\(commenter)-".count))),
              let reply = thread.dropFirst().first(where: { key(of: $0) == "\(author)/\(permlink)" }) else { return nil }
        return [reply]
    }

    static func key(of e: [String: Any]) -> String { "\(e["author"]!)/\(e["permlink"]!)" }

    static let commentBodies = [
        "Thanks for sharing this, the **second part** was the most useful for me.",
        "Good point about the fixtures. I tried the same steps and it worked.",
        "Following for the next post in the series.",
    ]

    /// Root plus comments: two top-level threads, one nested past level 3 (shows "more replies").
    static func discussion(rootAuthor: String, rootPermlink: String) -> [String: [String: Any]] {
        let root = (rootAuthor, rootPermlink)
        var all: [[String: Any]] = [
            entry(author: rootAuthor, permlink: rootPermlink, title: "Fixture post",
                  body: body(of: rootPermlink), children: 5, votes: 9,
                  replies: ["spike-bob/re-c1", "spike-carol/re-c2"]),
            entry(author: "spike-bob", permlink: "re-c1", parent: root, depth: 1, body: "First fixture comment.",
                  replies: ["spike-dave/re-r1"]),
            entry(author: "spike-dave", permlink: "re-r1", parent: ("spike-bob", "re-c1"), depth: 2, body: "A reply at level two.",
                  replies: ["spike-erin/re-r2"]),
            entry(author: "spike-erin", permlink: "re-r2", parent: ("spike-dave", "re-r1"), depth: 3, body: "A reply at level three.",
                  replies: ["spike-frank/re-r3"]),
            entry(author: "spike-frank", permlink: "re-r3", parent: ("spike-erin", "re-r2"), depth: 4, body: "Hidden below level three."),
            entry(author: "spike-carol", permlink: "re-c2", parent: root, depth: 1, body: "Second fixture comment.", votes: 2),
        ]
        if rootAuthor == "spike-bob" && rootPermlink == "re-c1" { all.removeFirst() }
        var map: [String: [String: Any]] = [:]
        for e in all { map[key(of: e)] = e }
        return map
    }

    /// `-openPost spike-bob/speak-video` (#3787): a 3Speak video linked as a bare player address, with no image in
    /// the body or metadata, so its thumbnail comes from 3Speak's watch API (`FakeRestHttp`).
    /// `-openPost spike-bob/moderated-thread` (#3799): a comment by `spike-lure`, which the fake's hiveio blacklist
    /// holds (`bridge.get_follow_list`), a gray comment and a plain one; one of its comments opened alone (Open thread)
    /// reads that comment with no replies, as Android's `DemoHiveTransport`. No other thread has `spike-lure`.
    static func moderatedThread(author: String, permlink: String) -> [String: [String: Any]]? {
        let root = ("spike-bob", "moderated-thread")
        let all = [
            entry(author: root.0, permlink: root.1, title: "A moderated thread", children: 3, votes: 2,
                  replies: ["spike-lure/re-lure", "spike-carol/re-gray", "spike-dave/re-plain"]),
            entry(author: "spike-lure", permlink: "re-lure", parent: root, depth: 1, body: "A lure comment."),
            entry(author: "spike-carol", permlink: "re-gray", parent: root, depth: 1, body: "A gray comment.", gray: true),
            entry(author: "spike-dave", permlink: "re-plain", parent: root, depth: 1, body: "A plain comment."),
        ]
        if author == root.0, permlink == root.1 { return Dictionary(uniqueKeysWithValues: all.map { (key(of: $0), $0) }) }
        guard let leaf = all.dropFirst().first(where: { key(of: $0) == "\(author)/\(permlink)" }) else { return nil }
        return [key(of: leaf): leaf]
    }

    static func speakVideoPost(author: String, permlink: String) -> [String: Any]? {
        guard author == "spike-bob", permlink == "speak-video" else { return nil }
        return entry(author: author, permlink: permlink, title: "A 3Speak video",
                     body: "A video:\n\nhttps://play.3speak.tv/watch?v=spike-bob/speakvid1")
    }

    static func entry(
        author: String, permlink: String, title: String = "", parent: (String, String)? = nil, depth: Int = 0,
        body: String = FakeHiveTransport.body, children: Int? = nil, votes: Int = 0, replies: [String] = [], gray: Bool = false,
        images: [String] = []
    ) -> [String: Any] {
        var e: [String: Any] = [
            "author": author, "permlink": permlink, "category": "hive-100001", "title": title, "body": body,
            "json_metadata": ["tags": ["hive-100001", "spike"], "app": "ecency/4.0.0-mobile", "format": "markdown+html"],
            "created": "2026-10-01T10:00:00", "updated": "2026-10-01T10:00:00", "depth": depth,
            "children": children ?? replies.count, "net_rshares": 1000, "author_reputation": 60.0, "payout": 1.234,
            "is_paidout": false, "payout_at": "2026-10-08T10:00:00", "pending_payout_value": "1.234 HBD",
            "author_payout_value": "0.000 HBD", "curator_payout_value": "0.000 HBD", "promoted": "0.000 HBD",
            "max_accepted_payout": "1000000.000 HBD", "percent_hbd": 10000, "replies": replies,
            "active_votes": (0..<votes).map { ["voter": "spike-voter\($0)", "rshares": 100] },
            "community": "hive-100001", "community_title": "Spike Community", "author_role": "guest", "author_title": "",
            "stats": ["hide": false, "gray": gray, "total_votes": votes, "flag_weight": 0.0],
            "reblogs": 0, "beneficiaries": [], "blacklists": [], "url": "/hive-100001/@\(author)/\(permlink)",
        ]
        // json_metadata.image: the card's images (#3787 carousel)
        if !images.isEmpty, var meta = e["json_metadata"] as? [String: Any] {
            meta["image"] = images
            e["json_metadata"] = meta
        }
        if let parent {
            e["parent_author"] = parent.0
            e["parent_permlink"] = parent.1
        }
        return e
    }
}

/// `-demoNetwork hold` keeps every fake Hive and REST call waiting (2 minutes), `-demoNetwork fail` answers each with a
/// 503: every screen's first load stays in its loading state, or shows its error state (ThemedBackgroundUITests).
/// `-demoNetwork retry` answers what follows a list's first page and the leaderboard with a 503 at first ([DemoRetry]).
enum DemoNetwork {
    static let mode: String? = {
        let mode = UserDefaults.standard.string(forKey: "demoNetwork")
        DemoRetry.shared.on = mode == "retry"
        return mode
    }()

    /// True when the mode answered (or will answer) the call instead of the fake data.
    static func intercept(_ url: String, _ body: String?, _ completionHandler: @escaping (HttpResult?, Error?) -> Void) -> Bool {
        switch mode {
        case "retry":
            guard let answer = DemoRetry.shared.answer(url: url, body: body, nowMillis: Int64(Date().timeIntervalSince1970 * 1000)) else { return false }
            completionHandler(answer, nil)
            return true
        case "hold":
            DispatchQueue.global().asyncAfter(deadline: .now() + 120) { completionHandler(HttpResult(status: 503, body: "offline"), nil) }
            return true
        case "fail":
            completionHandler(HttpResult(status: 503, body: "offline"), nil)
            return true
        default:
            return false
        }
    }
}

/// Debug-only Ecency REST answers for fake-data launches (edit history, translation, polls, bots, follow state);
/// anything else goes to [fallback]: the shared demo services, which answer the token endpoint, search and the
/// account's private API calls (bookmarks, favourites, followed tags).
final class FakeRestHttp: NSObject, AuthHttp {
    private let fallback: AuthHttp

    init(fallback: AuthHttp) { self.fallback = fallback }

    func send(request: AuthHttpRequest, completionHandler: @escaping (HttpResult?, Error?) -> Void) {
        if DemoNetwork.intercept(request.url, request.body, completionHandler) { return }
        if let body = Self.answer(request.url) {
            completionHandler(HttpResult(status: 200, body: body), nil)
        } else {
            fallback.send(request: request, completionHandler: completionHandler)
        }
    }

    private static func wave(author: String, permlink: String, body: String, votes: Int = 3, children: Int = 2, extra: String = "") -> String {
        #"{"id":1,"author":"\#(author)","permlink":"\#(permlink)","title":"","body":"\#(body)","json_metadata":{"app":"ecency/4.0.0-mobile","tags":["waves"]},"timestamp":"2026-10-06T11:00:00+00:00","pending_payout_value":"0.250 HBD","net_votes":\#(votes),"children":\#(children),"tip_count":0,"host":"ecency.waves","_cursor":"c-\#(permlink)"\#(extra)}"#
    }

    static func answer(_ url: String) -> String? {
        if url.hasSuffix("/private-api/comment-history") {
            return #"{"meta":{"count":2},"list":[{"v":1,"title":"Fixture post","body":"First version of the fixture body.","tags":["spike"],"timestamp":"2026-10-01T10:00:00"},{"v":2,"title":"Fixture post, edited","body":"Second version of the fixture body, now longer.","tags":["spike","native"],"timestamp":"2026-10-02T10:00:00"}]}"#
        }
        if url.hasSuffix("/private-api/public/bots") { return #"["spike-bot"]"# }
        // 3Speak's watch API in its info form (#3787), for the fake post with a bare 3Speak link
        if url.hasPrefix("https://play.3speak.tv/api/watch?v=spike-bob%2Fspeakvid1") {
            return #"{"thumbnail":"https://ecency.com/assets/ecency-wallet1.jpg"}"#
        }
        if url.hasSuffix("/private-api/promoted-entries") { return "[]" }
        // waves and shorts (synthetic rows, shaped like the combined feed's)
        if url.contains("/private-api/promoted-entries?short_content") { return "[]" }
        if url.contains("/private-api/waves/trending/tags") { return #"[{"tag":"hive","posts":12},{"tag":"art","posts":7},{"tag":"photography","posts":3}]"# }
        if url.contains("/private-api/waves/shorts") {
            if url.contains("cursor=") { return "[]" }
            return "[" + (["clip-one", "clip-two", "clip-three"].enumerated().map { i, p in
                wave(author: i == 1 ? "spike-bob" : "spike-carol", permlink: p, body: "Short number \(i + 1) https://play.3speak.tv/embed?v=spike-carol/\(p)",
                     extra: #","video":{"platform":"3speak","author":"spike-carol","permlink":"\#(p)","embed_url":"https://play.3speak.tv/embed?v=spike-carol/\#(p)","thumbnail_url":null,"duration_secs":20}"#
                         // the second one is marked as explicit: covered until it is tapped
                         + (i == 1 ? #","nsfw":true"# : ""))
            } + DemoRetry.shared.moreOfAPage(size: 20)).joined(separator: ",") + "]"
        }
        if url.contains("/private-api/waves/feed") {
            if url.contains("cursor=") { return "[]" }
            if let range = url.range(of: "author=") {
                let author = String(url[range.upperBound...].prefix { $0 != "&" })
                return "[" + wave(author: author, permlink: "wave-own", body: "A wave on the author's own profile") + "]"
            }
            if url.contains("following=") { return "[" + wave(author: "spike-bob", permlink: "wave-following", body: "A wave from someone you follow") + "]" }
            if url.contains("tag=hive") { return "[" + wave(author: "spike-carol", permlink: "wave-tagged", body: "Only waves tagged #hive show here") + "]" }
            return "[" + [
                wave(author: "spike-carol", permlink: "wave-one", body: "Good morning from the waves feed #hive"),
                wave(author: "spike-bob", permlink: "wave-two", body: "Second wave with a [link](https://ecency.com/@spike-alice/fake-post-1) inside"),
                // three pictures in a row: one image set, a carousel (#3787)
                wave(author: "spike-carol", permlink: "wave-three", body: "Third wave with three pictures" + FakeHiveTransport.carouselImages.map { "\\n\\n![picture](\($0))" }.joined()),
                // the seeded account's own wave, no votes and no replies yet: its footer offers Edit and Delete
                wave(author: "spike-alice", permlink: "wave-mine", body: "My own wave with a tpyo", votes: 0, children: 0),
            ].joined(separator: ",") + "]"
        }
        if url.contains("play.3speak.tv/api/embed") { return #"{"videoUrl":"https://play.3speak.tv/hls?u=fixture"}"# }
        if url.hasSuffix("/private-api/favorite-tags-check") { return "false" }
        if url.hasSuffix("/detect") { return #"[{"confidence":90,"language":"de"}]"# }
        if url.hasSuffix("/translate") { return #"{"translatedText":"Translated fixture text.","detectedLanguage":{"language":"de"}}"# }
        if url.contains("poll.ecency.com") { return "[]" }
        // promote's suggestions (SDK getSearchPathQueryOptions)
        if url.hasSuffix("/search-api/search-path") { return #"["spike-alice/fake-post-1","spike-alice/fake-post-2"]"# }
        // "Read next" only on request (-fakeSimilar YES), so the other screens and the screenshots keep their layout
        if url.contains("/search-api/similar") {
            guard UserDefaults.standard.bool(forKey: "fakeSimilar") else { return #"{"results":[]}"# }
            return #"{"results":[{"author":"spike-bob","permlink":"fake-post-2","title":"Fixture post number 2","tags":["hive"],"created_at":"2026-10-01T00:00:00"},{"author":"spike-carol","permlink":"fake-post-3","title":"Fixture post number 3","tags":["hive"],"created_at":"2026-10-01T00:00:00"}]}"#
        }
        return nil
    }
}
#endif
