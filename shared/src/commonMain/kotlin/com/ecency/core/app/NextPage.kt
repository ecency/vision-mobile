package com.ecency.core.app

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * The next page of a list that is asked for while the list is being read. The screens ask once, when the last rows come
 * into view: when the list was read from its start again and has the same rows, nothing would ask a second time, and it
 * would seem to end there. So [loadMore] is asked once more when that read is over, however it ended.
 *
 * Not after the read of a next page: its rows ask for the page after it, and to keep what is asked meanwhile would read
 * page after page for as long as the end of the list is on screen.
 */
internal class NextPage(private val scope: CoroutineScope, private val loadMore: () -> Unit) {
    private var waiting: Job? = null

    /** [read] is on its way, so no page can be asked for now; [reload]: it reads the start of a list whose rows are on screen. */
    fun mustWait(read: Job?, reload: Boolean): Boolean {
        if (read?.isActive != true) return false
        if (reload && waiting == null) {
            waiting = scope.launch {
                read.join()
                waiting = null
                loadMore()
            }
        }
        return true
    }
}
