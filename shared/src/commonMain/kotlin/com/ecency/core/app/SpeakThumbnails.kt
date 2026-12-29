package com.ecency.core.app

import com.ecency.core.render.ThreeSpeakThumbnail
import com.ecency.core.render.blocks.SafeTarget
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore

/**
 * 3Speak thumbnails for video blocks that have none (#3787, render-helper 2.6.0 as the web): asked from 3Speak's
 * watch API, one request per video and [MAX_REQUESTS] in all at a time; a thumbnail is kept for the session, a failed
 * or unusable answer is forgotten so a later showing asks again. Main thread ([AppDispatchers.main]), as the models that use it.
 */
class SpeakThumbnails internal constructor(private val env: AppEnvironment) {
    private val found = mutableMapOf<String, String>()
    private val pending = mutableMapOf<String, Deferred<String?>>()
    private val requests = Semaphore(MAX_REQUESTS)

    /**
     * The video's thumbnail through the image proxy, like every other image in a post; an answer the proxy refuses
     * is not kept. 3Speak's address is kept, so a changed image server ([AppEnvironment.setImageServer]) applies.
     * The request runs in the app's own scope, not the asking model's: a block leaving the screen mid-request (its
     * model closed) only stops waiting; another block showing the same video still gets the answer. One that leaves
     * before its turn asks for nothing.
     */
    internal suspend fun thumbnail(videoId: String): String? {
        if (videoId !in found && videoId !in pending) {
            requests.acquire()
            // asked or answered for another block meanwhile: the turn goes to the next video
            if (videoId in found || videoId in pending) requests.release() else pending[videoId] = ask(videoId)
        }
        return SafeTarget.proxify(found[videoId] ?: pending[videoId]?.await(), env.proxyBase)
    }

    /** One request, which gives its turn back when it ends. */
    private fun ask(videoId: String): Deferred<String?> = env.background.async {
        try {
            env.waves.api.threeSpeakThumbnail(videoId)?.takeIf { SafeTarget.proxify(it, env.proxyBase) != null }?.also { found[videoId] = it }
        } finally {
            pending.remove(videoId)
            requests.release()
        }
    }

    companion object {
        const val MAX_REQUESTS = 3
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
    private var request: Job? = null

    /**
     * Each showing: asks unless a request is under way or the thumbnail came, so a view that keeps its model (iOS)
     * asks again after a failure. Both checks only save work: [SpeakThumbnails] already shares a request in flight
     * and keeps a thumbnail it found.
     */
    fun start() {
        if (current.thumbnail != null || request?.isActive == true) return
        val videoId = ThreeSpeakThumbnail.videoId(embedUrl) ?: return
        request = scope.launch {
            val proxied = env.speakThumbnails.thumbnail(videoId) ?: return@launch
            setState { it.copy(thumbnail = proxied) }
        }
    }
}
