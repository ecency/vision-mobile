package com.ecency.core.render.methods

/**
 * render-helper `consts/`: the frontend whitelist, profile sections and the per-element regexes.
 * Sources are the JS literals verbatim, compiled through [JsRegex] (flags noted per pattern). The
 * hot patterns (linkify, IMG_REGEX, ENTITY_REGEX, YOUTUBE_REGEX) and the backtracking ones (VIMEO_REGEX,
 * TWITTER_REGEX, GONE_PLAYER_REGEX) are scanners in [Scanners]. The patterns for addresses are asked only about what
 * [Helper.isAddress] accepts.
 * Every regex is compiled once and is immutable, so it is safe to share across threads.
 */
internal object Consts {
    val WHITE_LIST = listOf(
        "ecency.com", "hive.blog", "peakd.com", "snapie.io", "hivesuite.app", "travelfeed.io", "dapplr.in", "leofinance.io",
        "inleo.io", "proofofbrain.io", "stemgeeks.net", "hiveblockexplorer.com", "proofofbrain.blog", "weedcash.network",
        "dapplr.in", "liketu.com", "bilpcoin.com", "inji.com",
        // WorldMapPin, the travel map (2.5.55, #2167): read like the other frontends here, so every route AMethod knows
        // becomes internal: /@user and /@user/permlink, but also a topic path (/trending/travel), as upstream does
        "worldmappin.com",
    )

    val SECTION_LIST = listOf(
        "wallet", "feed", "followers", "following", "points", "communities", "posts", "blog", "comments", "replies",
        "settings", "engine", "permissions", "referrals", "payout", "activities", "spk", "trail", "insights", "notifications",
    )

    /** The pages of a community, by the name before it in the path (`/trending/hive-125125`, 2.6.7). */
    val COMMUNITY_SECTION_LIST = listOf(
        "created", "trending", "hot", "payout", "promoted", "muted", "activities", "roles", "subscribers", "recap",
    )

    private fun i(src: String) = JsRegex.compile(src, ignoreCase = true)
    private fun cs(src: String) = JsRegex.compile(src, ignoreCase = false)

    val POST_REGEX by lazy { i("""^https?:\/\/([^/]+)\/([^/]+)\/(@[\w.\d-]+)\/(.+)$""") }
    val CCC_REGEX by lazy { i("""^https?:\/\/(.*)\/ccc\/([\w.\d-]+)\/(.*)""") }
    val MENTION_REGEX by lazy { i("""^https?:\/\/(.*)\/(@[\w.\d-]+)$""") }
    val TOPIC_REGEX by lazy { i("""^https?:\/\/(.*)\/(trending|hot|created|promoted|muted|payout)\/(.*)$""") }
    val INTERNAL_MENTION_REGEX by lazy { i("""^\/@[\w.\d-]+$""") }
    val INTERNAL_TOPIC_REGEX by lazy { i("""^\/(trending|hot|created|promoted|muted|payout)\/(.*)$""") }
    val INTERNAL_POST_TAG_REGEX by lazy { i("""^(.+?)\/(@[\w.\d-]+)\/(.*)$""") }
    val INTERNAL_POST_REGEX by lazy { i("""^\/(@[\w.\d-]+)\/(.*)$""") }
    val CUSTOM_COMMUNITY_REGEX by lazy { i("""^https?:\/\/(.*)\/c\/(hive-\d+)(.*)""") }
    val YOUTUBE_EMBED_REGEX by lazy { i("""^(https?:)?\/\/(?:www\.|m\.)?youtube\.com\/(embed|shorts)\/.*""") }

    /** The share address of a video that is not listed: its id, then the hash to play it with (2.6.7). */
    val VIMEO_UNLISTED_REGEX by lazy { i("""^https?:\/\/(?:www\.)?vimeo\.com\/(\d+)\/([\da-f]{6,})\/?(?:[?#]|$)""") }
    val VIMEO_EMBED_REGEX by lazy { cs("""https:\/\/player\.vimeo\.com\/video\/([0-9]+)(?:$|[?#])""") }
    val BITCHUTE_REGEX by lazy { i("""^(?:https?:\/\/)?(?:www\.)?bitchute\.com\/(?:video|embed)\/([a-z0-9_-]+)""") }

    /** A channel or a video. Not a clip of a channel, nor the directory, which are no players (2.6.7). */
    val TWITCH_REGEX by lazy {
        i("""https?:\/\/(?:www\.)?twitch\.tv\/(?!directory(?:[/?#]|$))(?:(videos)\/)?([a-zA-Z0-9][\w]{3,24})(?!\w|\/clip\/)""")
    }
    val TRUVVL_REGEX by lazy { i("""^https?:\/\/embed\.truvvl\.com\/(@[\w.\d-]+)\/(.*)""") }
    val LBRY_REGEX by lazy { i("""^(https?:)?\/\/lbry\.tv\/\$\/embed\/[^?#]+(?:$|[?#])""") }
    val ODYSEE_REGEX by lazy { i("""^(https?:)?\/\/odysee\.com\/(?:\$|%24)\/embed\/[^?#]+(?:$|[?#])""") }
    val ODYSEE_WATCH_REGEX by lazy {
        i(
            """^(?:https?:)?\/\/odysee\.com\/(@[^/?#\s:"'<>\\]+:[^/?#\s:"'<>\\]+\/[^/?#\s:"'<>\\]+:[^/?#\s:"'<>\\]+|[^@/?#\s:"'<>\\][^/?#\s:"'<>\\]*:[^/?#\s:"'<>\\]+)(?:$|[?#])""",
        )
    }
    val SKATEHIVE_IPFS_REGEX by lazy { i("""^https?:\/\/ipfs\.skatehive\.app\/ipfs\/([^/?#]+)""") }
    val SKATEHYPE_EMBED_REGEX by lazy { i("""^(https?:)?\/\/(www\.)?skatehype\.com\/ifplay\.php\?v=\d+(?:$|[&#])""") }
    val ARCH_REGEX by lazy { i("""^(https?:)?\/\/archive\.org\/embed\/[^/?#]+(?:$|[?#])""") }
    val SPEAK_REGEX by lazy {
        i("""(?:https?:\/\/(?:(?:play\.)?3speak\.([a-z]+)\/watch\?v=)|(?:(?:play\.)?3speak\.([a-z]+)\/embed\?v=))([A-Za-z0-9_\-\.\/]+)(&.*)?""")
    }
    val SPEAK_EMBED_REGEX by lazy { i("""^(https?:)?\/\/(?:play\.)?3speak\.([a-z]+)\/(?:embed|watch)\?.+$""") }
    val SPEAK_AUDIO_REGEX by lazy { i("""https?:\/\/audio\.3speak\.tv\/play\?[^\s]+""") }
    val SPEAK_AUDIO_EMBED_REGEX by lazy { i("""^https?:\/\/audio\.3speak\.tv\/play\?.+$""") }
    val LIKETU_AUDIO_REGEX by lazy { i("""^https?:\/\/cdn\.liketu\.com\/.+\.(?:webm|mp3|m4a|ogg|wav)(?:\?.*)?$""") }

    /** `/g` in JS; a.method resets lastIndex before exec. */
    val SPOTIFY_REGEX by lazy { i("""^https:\/\/open\.spotify\.com\/playlist\/(.*)?$""") }
    val RUMBLE_REGEX by lazy { cs("""^https:\/\/rumble\.com\/embed\/([a-zA-Z0-9-]+)\/\?pub=\w+""") }
    val BRIGHTEON_REGEX by lazy { i("""^https?:\/\/(www\.)?brighteon\.com\/(?:embed\/)?(.*[0-9].*)""") }
    val SPOTIFY_EMBED_REGEX by lazy {
        i("""^https:\/\/open\.spotify\.com\/(embed|embed-podcast)\/(playlist|show|episode|track|album)\/([^/?#]+)(?:$|[?#])""")
    }
    val SOUNDCLOUD_EMBED_REGEX by lazy { i("""^https:\/\/w\.soundcloud\.com\/player\/\?[^#]+$""") }
    val TWITCH_EMBED_REGEX by lazy { i("""^(https?:)?\/\/player\.twitch\.tv\/(?:\?[^/]+)?$""") }
    val BRAND_NEW_TUBE_REGEX by lazy { i("""^https:\/\/brandnewtube\.com\/embed\/[a-z0-9]+$""") }
    val LOOM_REGEX by lazy { i("""^(https?:)?\/\/www\.loom\.com\/share\/([^/?#]+)(?:$|[?#])""") }
    val LOOM_EMBED_REGEX by lazy { i("""^(https?:)?\/\/www\.loom\.com\/embed\/([^/?#]+)(?:$|[?#])""") }
    val AUREAL_EMBED_REGEX by lazy { i("""^(https?:)?\/\/(www\.)?(?:aureal-embed)\.web\.app\/([0-9]+)(?:$|[?#])""") }

    // Inline patterns from the methods.
    /**
     * A page of an account or of one of its posts, by its path or its full address (2.6.7). Nothing a browser drops from an
     * address may stand in it.
     */
    val OWN_PAGE_REGEX by lazy { i("""^(?:https:\/\/(?:www\.)?ecency\.com)?\/(?:[^/\\?#@\s]+\/)?@[^/\\?#\s]+\/[^/\\?#\s]""") }

    /** The page a community's address names behind it. */
    val COMMUNITY_SECTION by lazy { i("""^\/([a-z]+)(?=[/?#]|$)""") }
    val VIMEO_HASH by lazy { i("""[?&]h=([\da-f]{6,})(?:[&#]|$)""") }
    val NORMALIZE_DISPLAY_HOST by lazy { i("""^https?:\/\/(www\.)?(ecency\.com|peakd\.com|hive\.blog|leofinance\.io|inleo\.io|snapie\.io|hivesuite\.app)""") }
    val PROPOSAL_IDS by lazy { cs("""proposal_ids=\[(\d+)]""") }
    val SHORTS_ID by lazy { i("""\/shorts\/([A-Za-z0-9_-]{11})\/?(?=[?#]|$)""") }
    val SOUNDCLOUD_URL by lazy { cs("""url=(.+?)(?:&|$)""") }
    // 2.5.47 (#2107): tel: and web+ links kept as written, not `https://tel:...`
    val EXTERNAL_SCHEME by lazy { i("""^((#)|(mailto:)|(tel:)|(web\+[a-z0-9.+-]+:)|(\/(?!\/))|(((steem|hive|esteem|ecency|https?):)?\/\/))""") }
}
