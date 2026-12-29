package com.ecency.core.app

import com.ecency.core.api.FakeTransport
import com.ecency.core.api.model.Post
import com.ecency.core.editor.TextSelection
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** Every screen that draws a body gets a long list of it in parts ([com.ecency.core.render.blocks.BlockParts]). */
class LongBodyTest {
    private val body = (1..500).joinToString("\n") { "- Item $it" }

    @Test
    fun aLongListReachesEveryScreenInParts() = runTest {
        val app = TestApp(this, bodyRenderer = PostBodyRenderer.default()) { FakeTransport.result(it, "{}") }
        val editor = app.env.editorModel(EditorArgs(EditorKind.NEW_POST))
        editor.setBody(body, TextSelection(0))
        editor.setPreview(true)
        advanceUntilIdle()
        val post = Post(author = "alice", permlink = "one", body = body)
        val drawn = mapOf(
            "post or comment" to app.env.renderBody(post),
            "wave" to app.env.renderBody(post, wave = true),
            "preview" to editor.state.value.preview.orEmpty(),
        )
        assertEquals(emptyMap(), drawn.mapValues { it.value.size }.filterValues { it < 5 })
    }
}
