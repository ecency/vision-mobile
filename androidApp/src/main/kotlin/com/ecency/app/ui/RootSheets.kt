package com.ecency.app.ui

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.ecency.core.api.model.Post
import com.ecency.core.api.model.PostKey
import com.ecency.core.app.AiAssistState
import com.ecency.core.app.ComposeReplyModel
import com.ecency.core.app.CrossPostModel
import com.ecency.core.app.DictationState
import com.ecency.core.app.PostCard
import com.ecency.core.app.PostMenuEffect
import com.ecency.core.app.Route
import com.ecency.core.app.StateModel
import com.ecency.core.app.TipModel
import com.ecency.core.app.VoteSheetState

/**
 * What is open over the whole app, whatever screen is in front, with what is chosen, typed or running in it. The
 * [Navigator] holds it: a recreated activity and the app lock change nothing about it. It is not in the saved state: a
 * new process starts with nothing open, so a video never starts by itself.
 */
@Stable
class RootSheets : AutoCloseable {
    val vote = OpenFor<PostCard>()
    val tip = OpenFor<PostKey>()
    val reply = OpenComposer<ComposeReplyModel>()
    val reading = FeedxSheets()
    var video by mutableStateOf<Route.VideoPlayer?>(null)
    /** The images and the one that was tapped. */
    var gallery by mutableStateOf<Pair<List<String>, Int>?>(null)
    /** The outside link whose actions are asked for. */
    var link by mutableStateOf<String?>(null)
    var confirmLogout by mutableStateOf(false)
    var accounts by mutableStateOf(false)

    /**
     * Something from outside (a notification, a link, a widget, a share) opens a screen: what would hide it closes, but
     * not a text nobody sent, a choice nobody applied, nor a payment. [chosen]: the user chose the screen at a question
     * of the app, so a reply whose text is kept goes too.
     */
    fun giveWay(chosen: Boolean = false) {
        if (!weightChosen) vote.close()
        if (tip.peekModel<TipModel>()?.current?.unsent != true) tip.close()
        if (!toolHolds && replying?.current?.let { !it.unsent || (chosen && it.isKept) } != false) reply.close()
        reading.giveWay()
        video = null
        gallery = null
        link = null
        confirmLogout = false
        accounts = false
    }

    private val replying by reply

    /** The vote sheet's direction and weight, and as it opened. */
    fun voteWeight(open: () -> VoteSheetState): MutableState<VoteSheetState> =
        vote.field("weight") { open().also { voteStart = it } }

    private var voteStart: VoteSheetState? = null

    private val weightChosen: Boolean
        get() = vote.isOpen && voteStart?.let { voteWeight { it }.value != it } == true

    /** The assistant or the dictation over the reply holds words, a request, an answer or a recording. */
    private val toolHolds: Boolean
        get() = when (val tool = reply.sheet.peekModel<StateModel<*>>()?.current) {
            is AiAssistState -> tool.unsent
            is DictationState -> tool.unsent
            else -> false
        }

    override fun close() {
        vote.close()
        tip.close()
        reply.close()
        reading.close()
        video = null
        gallery = null
        link = null
        confirmLogout = false
        accounts = false
    }
}

/** The part of [RootSheets] that [FeedxOverlays] draws: the post menu and what it leads to, translations, the quick profile. */
@Stable
class FeedxSheets : AutoCloseable {
    var menu by mutableStateOf<MenuRequest?>(null)
    var confirm by mutableStateOf<PostMenuEffect.Confirm?>(null)
    val notes = OpenFor<PostMenuEffect.AskNotes>()
    val crossPost = OpenFor<Post>()
    var translate by mutableStateOf<Post?>(null)
    /** Text selected in a body, in the translation sheet (#3699). */
    var translateText by mutableStateOf<String?>(null)
    /** The post menu's Select text (#3699): the post and the discussion its Quote replies in. */
    var selectText by mutableStateOf<MenuRequest?>(null)
    var quickProfile by mutableStateOf<String?>(null)
    var customise by mutableStateOf(false)
    /** The filters chosen in the [customise] sheet are not the ones it opened with. */
    var filtersChosen = false

    /** The reason typed in the [notes] sheet. */
    val notesText get() = notes.field("text") { "" }

    /** [RootSheets.giveWay]. */
    fun giveWay() {
        if (!notes.isOpen || notesText.value.isEmpty()) notes.close()
        if (crossPost.peekModel<CrossPostModel>()?.current?.unsent != true) crossPost.close()
        val choosing = customise && filtersChosen
        closeReading()
        customise = choosing
        filtersChosen = choosing
    }

    override fun close() {
        notes.close()
        crossPost.close()
        closeReading()
    }

    private fun closeReading() {
        menu = null
        confirm = null
        translate = null
        translateText = null
        selectText = null
        quickProfile = null
        customise = false
        filtersChosen = false
    }
}
