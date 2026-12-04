package com.ecency.core.app

import com.ecency.core.render.ThreeSpeakThumbnail
import com.ecency.core.render.blocks.SafeTarget
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch

/**
 * 3Speak thumbnails for video blocks that have none (#3787, render-helper 2.6.0 as the web): asked from 3Speak's
 * watch API, one request per video at a time; a thumbnail is kept for the session, a failed or unusable answer is
 * forgotten so a later showing asks again. Main thread ([AppDispatchers.main]), as the models that use it.
 */
class SpeakThumbnails internal constructor(private val env: AppEnvironment) {
    private val found = mutableMapOf<String, String>()
    private val pending = mutableMapOf<String, Deferred<String?>>()

    /**
     * The video's thumbnail through the image proxy, like every other image in a post; an answer the proxy refuses
     * is not kept. The request runs in the app's own scope, not the asking model's: a block leaving the screen
     * mid-request (its model closed) only stops waiting; another block showing the same video still gets the answer.
     */
    internal suspend fun thumbnail(videoId: String): String? {
        found[videoId]?.let { return it }
        val request = pending.getOrPut(videoId) {
            env.background.async {
                val proxied = SafeTarget.proxify(env.waves.api.threeSpeakThumbnail(videoId), env.proxyBase)
                pending.remove(videoId)
                if (proxied != null) found[videoId] = proxied
                proxied
            }
        }
        return request.await()
    }
}

data class SpeakThumbnailState(
    /** The video's thumbnail through the image proxy, once 3Speak gave one. */
    val thumbnail: String? = null,
)

/**
 * The thumbnail of one 3Speak video block with none (#3787): the apps start it when the block shows and draw
 * [SpeakThumbnailState.thumbnail] once it comes; anything but a 3Speak player address asks nothing.
 */
class SpeakThumbnailModel internal constructor(private val env: AppEnvironment, val embedUrl: String) :
    StateModel<SpeakThumbnailState>(SpeakThumbnailState(), env.dispatchers) {
    private var started = false

    fun start() {
        if (started) return
        started = true
        val videoId = ThreeSpeakThumbnail.videoId(embedUrl) ?: return
        scope.launch {
            val proxied = env.speakThumbnails.thumbnail(videoId) ?: return@launch
            setState { it.copy(thumbnail = proxied) }
        }
    }
}
