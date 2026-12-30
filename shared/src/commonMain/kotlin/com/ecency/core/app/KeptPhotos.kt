package com.ecency.core.app

import com.ecency.core.api.model.int
import com.ecency.core.api.model.obj
import com.ecency.core.api.model.str
import com.ecency.core.secure.secureRandomBytes
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.io.encoding.Base64

/**
 * Photos taken with the app's camera that are not in their text yet. Such a photo is in no library: it stays on the
 * device until its address is in the text and the text is kept (a wave: until it is out), or until its writer gave it
 * up, and whatever opens that text next offers it again; one left out of a post that went out waits for the next new
 * post. Kept as prepared for the upload, beside the drafts and under
 * their rules ([LocalDrafts]): private, per account, gone with its sign-out, in no backup. Main thread only.
 */
internal class KeptPhotos(private val env: AppEnvironment) {
    /** One change at a time: a photo that is being stored while its text moves goes with it. */
    private val gate = Mutex()

    /** Given up, and not off the device yet: offered no more. */
    private val givenUp = mutableSetOf<String>()

    /** [image] is one to keep from now on: its id ([PickedImage.kept]). In time order, so the last one taken is the last. */
    fun mark(image: PickedImage): String {
        val id = "${env.nowMillis()}-" + secureRandomBytes(4).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
        image.kept = id
        return id
    }

    /**
     * Stores a [mark]ed photo for the text at [scope] ([AiTextTarget.paidScope]), read when it is written. One that is
     * stored already stays as it is, or comes along when its text has another place by now; one the device refuses lives
     * in memory only, as long as its composer.
     */
    suspend fun keep(owner: String, image: PickedImage, scope: () -> String) {
        val id = image.kept ?: return
        gate.withLock {
            val old = places(owner).firstOrNull { idOf(it) == id }
            val place = LocalDrafts.photo(id, scope())
            if (old == place) return
            val text = withContext(env.dispatchers.io) { encode(image) }
            if (env.localDrafts.saveRaw(owner, place, text) && old != null) env.localDrafts.delete(owner, old)
        }
    }

    /** The photos that wait for the text at [scope], the last one taken last. */
    suspend fun of(owner: String, scope: String): List<PickedImage> = gate.withLock {
        places(owner).filter { scopeOf(it) == scope && idOf(it) !in givenUp }.sorted().mapNotNull { at ->
            val text = env.localDrafts.readRaw(owner, at).getOrNull() ?: return@mapNotNull null
            withContext(env.dispatchers.io) { decode(text) }?.also { it.kept = idOf(at) }
        }
    }

    /** These are in their text, or were given up. */
    suspend fun drop(owner: String, ids: Collection<String>) = remove(owner) { idOf(it) in ids }

    /** The text at [scope] was deleted: nothing waits for it. */
    suspend fun dropAll(owner: String, scope: String) = remove(owner) { scopeOf(it) == scope }

    /** [drop] for a screen that may close with it. */
    fun dropLater(owner: String, ids: Collection<String>) {
        if (ids.isEmpty()) return
        givenUp += ids
        env.background.launch { drop(owner, ids) }
    }

    /** The post written in [from] is kept as [to] from now on, as [PaidIntents.move]. */
    suspend fun move(owner: String, from: String, to: String) {
        if (from == to) return
        gate.withLock {
            for (old in places(owner).filter { scopeOf(it) == from }) {
                val text = env.localDrafts.readRaw(owner, old).getOrNull() ?: continue
                // a move the device refused keeps the old copy
                if (env.localDrafts.saveRaw(owner, LocalDrafts.photo(idOf(old), to), text)) env.localDrafts.delete(owner, old)
            }
        }
    }

    private suspend fun remove(owner: String, which: (String) -> Boolean) = gate.withLock {
        places(owner).filter(which).forEach { env.localDrafts.delete(owner, it) }
    }

    private suspend fun places(owner: String): List<String> = env.localDrafts.photoSlots(owner)

    private fun idOf(place: String) = place.removePrefix(LocalDrafts.PHOTO).substringBefore(':')

    private fun scopeOf(place: String) = place.removePrefix(LocalDrafts.PHOTO).substringAfter(':')

    private fun encode(image: PickedImage): String = buildJsonObject {
        put("name", image.name)
        put("mime", image.mime)
        put("width", image.width)
        put("height", image.height)
        put("data", Base64.encode(image.bytes))
    }.toString()

    private fun decode(text: String): PickedImage? = runCatching {
        val o = Json.parseToJsonElement(text).obj()!!
        PickedImage(Base64.decode(o.str("data")!!), o.str("name")!!, o.str("mime")!!, o.int("width") ?: 0, o.int("height") ?: 0)
    }.getOrNull()
}
