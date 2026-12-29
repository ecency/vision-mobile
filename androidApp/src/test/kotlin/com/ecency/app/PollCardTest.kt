package com.ecency.app

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.core.graphics.ColorUtils
import com.ecency.app.ui.EcencyColors
import com.ecency.app.ui.LocalEcencyColors
import com.ecency.app.ui.PollCard
import com.ecency.core.api.model.Post
import com.ecency.core.api.model.PostMetadata
import com.ecency.core.api.rpc.HttpResult
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** RN postPoll and pollChoices: the choices and the vote button follow only whether the reader may vote. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class PollCardTest {
    @get:Rule
    val compose = createComposeRule()

    private val results = """[{"poll_trx_id":"trx1","poll_choices":[
        {"choice_num":1,"choice_text":"Lake","votes":{"total_votes":3,"hive_hp":10}},
        {"choice_num":2,"choice_text":"Hills","votes":{"total_votes":1,"hive_hp":4}}],
        "poll_voters":[{"name":"tester","choices":[1]}]}]"""

    private fun shown(metadata: String, author: String = "alice", colors: EcencyColors = EcencyColors.Light): TestNode {
        val node = TestNode().also { it.signIn() }
        node.auth.rest = { r -> if (r.url.startsWith("https://poll.ecency.com/rpc/poll")) HttpResult(200, results) else null }
        val env = node.env()
        env.session.start()
        compose.await("the account") { env.session.current.username == "tester" }
        val meta = Json.parseToJsonElement("""{"content_type":"poll","question":"Where to?","choices":["Lake","Hills"],"end_time":1893456000$metadata}""")
        val model = env.pollModel(Post(author = author, permlink = "where-to", body = "", metadata = PostMetadata.parse(meta)))!!
        compose.setContent { CompositionLocalProvider(LocalEcencyColors provides colors) { PollCard(model) {} } }
        compose.await("the results with the reader's vote") { model.current.showResults && compose.onAllNodes(hasText("3 voted")).fetchSemanticsNodes().isNotEmpty() }
        return node
    }

    @Test
    fun aVoteIsChangedWhileTheResultsShow() {
        val node = shown("")
        compose.onNodeWithTag("choice:2").performClick()
        compose.onNodeWithTag("pollVote").performClick()
        compose.await("the new vote is sent") { node.broadcasts().isNotEmpty() }
        val vote = """{\"poll\":\"trx1\",\"action\":\"vote\",\"choices\":[2]}"""
        assertTrue(node.broadcasts().single(), vote in node.broadcasts().single())
    }

    /** The author's row also holds the two result links: on a narrow phone they wrap, the button keeps its width. */
    @Test
    @Config(sdk = [35], qualifiers = "w320dp", fontScale = 1.3f)
    fun theVoteButtonKeepsItsWidthBesideTheAuthorsLinks() {
        shown("", author = "tester")
        fun width(tag: String) = compose.onNodeWithTag(tag).fetchSemanticsNode().size.width
        assertTrue("the button is ${width("pollVote")} wide", width("pollVote") >= 72)
        assertTrue("the first link is ${width("pollStats")} wide", width("pollStats") >= 40)
    }

    /** Before an answer is tapped the button is off, and says still what it is for. */
    @Test
    fun theVoteButtonCanBeReadWhileItIsOff() = voteButtonCanBeRead(EcencyColors.Light)

    @Test
    fun theVoteButtonCanBeReadWhileItIsOffAtNight() = voteButtonCanBeRead(EcencyColors.Dark)

    private fun voteButtonCanBeRead(colors: EcencyColors) {
        shown("", colors = colors)
        val image = compose.onNodeWithTag("pollVote").assertIsNotEnabled().captureToImage().asAndroidBitmap()
        val fill = image.getPixel(image.width / 2, image.height / 6)
        val best = (0 until image.width / 2).maxOf { x -> (image.height / 3 until image.height * 2 / 3).maxOf { y -> ColorUtils.calculateContrast(image.getPixel(x + image.width / 4, y) or (0xFF shl 24), fill or (0xFF shl 24)) } }
        assertTrue("the text stands out $best to 1", best >= 3)
    }

    @Test
    fun aPollWithoutVoteChangesStaysClosedAfterAVote() {
        val node = shown(""","allow_vote_changes":false""")
        compose.onNodeWithTag("choice:2").performClick()
        assertEquals(0, compose.onAllNodes(hasTestTag("pollVote")).fetchSemanticsNodes().size)
        assertTrue(node.broadcasts().isEmpty())
    }
}
