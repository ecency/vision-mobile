package com.ecency.core.api.model

/**
 * The `posting_json_metadata` a profile edit writes, ported from @ecency/sdk `profile-metadata.ts`
 * (`buildPostingJsonMetadata`, `buildProfileMetadata`, `parseProfileMetadata`). The output must equal the
 * SDK's byte for byte (golden fixtures from the SDK itself), since it replaces the whole on-chain value:
 * existing top-level keys and profile fields survive, edited fields are deep-merged in, `tokens` are cleaned of
 * private fields and `version` is 2.
 */
object ProfileMetadata {
    private val DENIED_KEYS = setOf("__proto__", "constructor", "prototype")

    /**
     * SDK parseProfileMetadata: the `profile` object of [postingJsonMetadata], or an empty object. A text field that holds
     * something else stays (the SDK drops it): an edit starts from this and keeps it, and what is shown reads text only.
     */
    fun parseProfile(postingJsonMetadata: String?): JsValue.Obj {
        if (postingJsonMetadata.isNullOrEmpty()) return JsValue.Obj()
        val parsed = JsValue.parse(postingJsonMetadata) ?: return JsValue.Obj()
        // `parsed.profile && typeof parsed.profile === "object"`: arrays count as objects there
        val profile = (parsed as? JsValue.Obj)?.get("profile")
        return when (profile) {
            is JsValue.Obj -> profile.copy()
            is JsValue.Arr -> arrayAsObject(profile)
            else -> JsValue.Obj()
        }
    }

    /** SDK parsePostingMetadataRoot: the whole metadata object, or an empty object. */
    private fun parseRoot(postingJsonMetadata: String?): JsValue.Obj {
        if (postingJsonMetadata.isNullOrEmpty()) return JsValue.Obj()
        return (JsValue.parse(postingJsonMetadata) as? JsValue.Obj)?.copy() ?: JsValue.Obj()
    }

    /**
     * SDK buildPostingJsonMetadata with `tokens` undefined (the app's profile edit): [profile] is merged over
     * the existing profile of [existingPostingJsonMetadata], every other top-level key is kept.
     */
    fun buildPostingJsonMetadata(existingPostingJsonMetadata: String?, profile: JsValue.Obj): String {
        val root = parseRoot(existingPostingJsonMetadata)
        val existing = root["profile"] as? JsValue.Obj ?: JsValue.Obj()
        val merged = buildProfile(existing, profile)
        root["profile"] = merged
        return JsValue.stringify(root)!!
    }

    /** SDK buildProfileMetadata(existingProfile, profile, tokens = undefined). */
    fun buildProfile(existing: JsValue.Obj, profile: JsValue.Obj): JsValue.Obj {
        // const { tokens: profileTokens, version, ...profileRest } = profile
        val profileTokens = profile["tokens"] ?: JsValue.Undefined
        val rest = JsValue.Obj()
        for (k in profile.keys) if (k != "tokens" && k != "version") rest[k] = profile[k]!!
        val metadata = deepMerge(existing, rest)
        val current = metadata["tokens"]
        if (current != null && current.truthy && current !is JsValue.Arr) metadata["tokens"] = JsValue.Undefined
        if (profileTokens !is JsValue.Undefined) metadata["tokens"] = profileTokens
        val sanitized = sanitizeTokens(metadata["tokens"] ?: JsValue.Undefined)
        metadata["tokens"] = sanitized
        metadata["version"] = JsValue.Num(2.0)
        return metadata
    }

    private fun isPlainObject(v: JsValue?) = v is JsValue.Obj

    private fun deepMerge(target: JsValue.Obj, source: JsValue.Obj): JsValue.Obj {
        val result = target.copy()
        for (key in source.keys) {
            if (key in DENIED_KEYS) continue
            val src = source[key]!!
            val tgt = result[key]
            result[key] = if (isPlainObject(src) && isPlainObject(tgt)) deepMerge(tgt as JsValue.Obj, src as JsValue.Obj) else src
        }
        return result
    }

    /**
     * SDK sanitizeTokens: drops `privateKey` and `username` from each token's `meta`; anything but an array is undefined. The
     * account's owner can write anything there: an entry that is none (null, a number, a text) is left out.
     */
    private fun sanitizeTokens(tokens: JsValue): JsValue {
        if (tokens !is JsValue.Arr) return JsValue.Undefined
        return JsValue.Arr(
            tokens.items.filter { it is JsValue.Obj || it is JsValue.Arr }.map { token ->
                // ({ meta, ...rest }) => ... destructures the element
                val (meta, rest) = destructure(token, "meta")
                if (meta == null || !meta.truthy || (meta !is JsValue.Obj && meta !is JsValue.Arr)) {
                    rest.also { it["meta"] = meta ?: JsValue.Undefined }
                } else {
                    val (_, safeMeta) = destructure(meta, "privateKey", "username")
                    rest.also { it["meta"] = safeMeta }
                }
            },
        )
    }

    /**
     * `const { a, b, ...rest } = value` for a JSON object or array (its elements become index keys): the first picked
     * property and the rest as a new object.
     */
    private fun destructure(value: JsValue, vararg picked: String): Pair<JsValue?, JsValue.Obj> {
        val source = value as? JsValue.Obj ?: arrayAsObject(value as JsValue.Arr)
        val rest = JsValue.Obj()
        for (k in source.keys) if (k !in picked) rest[k] = source[k]!!
        return source[picked.first()] to rest
    }

    private fun arrayAsObject(a: JsValue.Arr) = JsValue.Obj().also { o -> a.items.forEachIndexed { i, v -> o[i.toString()] = v } }
}
