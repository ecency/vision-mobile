package com.ecency.core.render

import com.ecency.core.api.EcencyRestApi
import com.ecency.core.render.url.WebUrl
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * render-helper 2.6.0 `three-speak.ts` (vision-web#2232, #3787): a 3Speak video linked as a bare player address has
 * no image in the body, so its video block has no thumbnail. The post's `json_metadata.image` is asked first
 * ([pick]), then 3Speak's watch API ([watchApiUrl], [readThumbnail]). Pure rules, pinned by
 * `ThreeSpeakFixtures` from the published package; the request is the app's.
 */
object ThreeSpeakThumbnail {
    private const val PLAYER_HOST = "play.3speak.tv"
    private val PLAYER_PATHS = setOf("/watch", "/embed")

    // the account, then the video's permlink: as loose as the ids render-helper writes into data-embed-src, one slash
    private val VIDEO_ID = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,15}/[A-Za-z0-9_.-]{1,255}$")
    private val CDN_PATTERNS = listOf("3speakcontent", "threespeakvideo", "3speak.tv", "3speak.co")
    private val HTTP_PREFIX = Regex("^https?://", RegexOption.IGNORE_CASE)

    /** `getThreeSpeakVideoId`: `<author>/<permlink>` of a 3Speak player address, else null. */
    fun videoId(embedSrc: String?): String? {
        if (embedSrc.isNullOrEmpty()) return null
        val url = WebUrl.parse(embedSrc) ?: return null
        if (url.protocol != "https:" || url.hostname != PLAYER_HOST || url.pathname !in PLAYER_PATHS) return null
        // URLSearchParams.get: the first `v`
        var id = url.searchParams.firstOrNull { it.first == "v" }?.second ?: ""
        // a trailing slash is the author's paste (`v=alice/abc/`)
        while (id.endsWith("/")) id = id.dropLast(1)
        return id.takeIf { VIDEO_ID.matches(it) }
    }

    /**
     * `pickThreeSpeakThumbnail`: from `json_metadata.image` ([images]: the list as read, an entry that is not a string
     * as null; null when the value is not a list), an image naming the video's permlink, then a 3Speak CDN image, then
     * the first image. Absolute http(s) addresses only, trimmed.
     */
    fun pick(images: List<String?>?, embedSrc: String?): String? {
        val candidates = images.orEmpty().filterNotNull().map { it.trimJs() }.filter { HTTP_PREFIX.containsMatchIn(it) }
        if (candidates.isEmpty()) return null
        val permlink = videoId(embedSrc)?.substringAfter('/').orEmpty()
        if (permlink.isNotEmpty()) candidates.firstOrNull { permlink in it }?.let { return it }
        return candidates.firstOrNull { c -> CDN_PATTERNS.any { it in c } } ?: candidates.first()
    }

    /** `getThreeSpeakWatchApiUrl`: the watch API in its info form, whose `thumbnail` is always an https address. */
    fun watchApiUrl(videoId: String): String = "https://$PLAYER_HOST/api/watch?v=${EcencyRestApi.encode(videoId)}&info=true"

    /** `readThreeSpeakThumbnail`: the answer's `thumbnail` as the URL parser writes it, when it is https with a host. */
    fun readThumbnail(answer: JsonElement?): String? {
        val value = ((answer as? JsonObject)?.get("thumbnail") as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        val url = WebUrl.parse(value.trimJs()) ?: return null
        return url.href.takeIf { url.protocol == "https:" && url.hostname.isNotEmpty() }
    }

    /** JS `String.prototype.trim`: whitespace and line terminators, as JS counts them. */
    private fun String.trimJs(): String = trim { it.isWhitespace() || it == '﻿' }
}
