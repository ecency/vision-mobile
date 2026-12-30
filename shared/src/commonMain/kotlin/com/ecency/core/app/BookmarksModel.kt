package com.ecency.core.app

import com.ecency.core.api.ecency.Bookmark
import com.ecency.core.api.ecency.Favorite
import com.ecency.core.api.ecency.FavoriteTag
import com.ecency.core.api.ecency.WrappedPage
import com.ecency.core.l10n.L
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.cancellation.CancellationException

/** RN bookmarks screen tabs, in order. */
enum class BookmarksTab(private val labelText: () -> String) {
    BOOKMARKS({ L.sideMenu.bookmarks }),
    FAVORITES({ L.sideMenu.favorites }),
    TAGS({ L.notification.filters.tags }),
    ;

    val label: String get() = labelText()
}

/** One paged list of the bookmarks screen. */
data class PagedList<T>(
    val items: List<T> = emptyList(),
    val isLoading: Boolean = false,
    val isLoadingMore: Boolean = false,
    val loaded: Boolean = false,
    val error: AppError? = null,
    val nextOffset: Int? = null,
    val pages: Int = 0,
) {
    val hasMore: Boolean get() = nextOffset != null
    val isEmpty: Boolean get() = loaded && !isLoading && items.isEmpty() && error == null
}

data class BookmarksState(
    val selected: Int = 0,
    val bookmarks: PagedList<Bookmark> = PagedList(),
    val favorites: PagedList<Favorite> = PagedList(),
    val tags: PagedList<FavoriteTag> = PagedList(),
) {
    val tab: BookmarksTab get() = BookmarksTab.entries[selected.coerceIn(0, BookmarksTab.entries.size - 1)]

    /** RN shows its placeholder while the bookmarks or favourites load; the tags tab has its own flag. */
    fun isLoading(tab: BookmarksTab): Boolean = when (tab) {
        BookmarksTab.TAGS -> tags.isLoading
        else -> bookmarks.isLoading || favorites.isLoading
    }

    /** More is on its way below [tab]'s rows. */
    fun isLoadingMore(tab: BookmarksTab): Boolean = list(tab).isLoadingMore

    /** A page follows [tab]'s last row; not known while the list is read from its start. */
    fun hasMore(tab: BookmarksTab): Boolean = list(tab).hasMore

    /** Why [tab] did not load; without rows only once its placeholder is gone. */
    fun error(tab: BookmarksTab): AppError? = list(tab).let { if (it.items.isEmpty() && isLoading(tab)) null else it.error }

    /** RN "Nothing here" when a loaded list is empty, once the placeholder is gone. */
    fun isEmpty(tab: BookmarksTab): Boolean = list(tab).isEmpty && !isLoading(tab)

    internal fun list(tab: BookmarksTab): PagedList<*> = when (tab) {
        BookmarksTab.BOOKMARKS -> bookmarks
        BookmarksTab.FAVORITES -> favorites
        BookmarksTab.TAGS -> tags
    }
}

/**
 * The signed-in account's bookmarks, favourite accounts and followed tags (RN bookmarksContainer over the
 * SDK's wrapped infinite queries). Bookmarks and favourites are shown newest first across loaded pages (RN
 * sorts the flattened pages by timestamp); a long press removes an entry after the UI confirmed.
 */
class BookmarksModel internal constructor(private val env: AppEnvironment, initialTab: Int) :
    StateModel<BookmarksState>(BookmarksState(selected = initialTab.coerceIn(0, BookmarksTab.entries.size - 1)), env.dispatchers) {

    private val jobs = mutableMapOf<BookmarksTab, Job>()
    private val nextPages = BookmarksTab.entries.associateWith { NextPage(scope) { loadMore(it) } }

    /** Pages and removals of a list, one after the other: a removal moves the place of the next page ([removed]). */
    private val turns = BookmarksTab.entries.associateWith { Mutex() }

    fun select(index: Int) {
        if (index in BookmarksTab.entries.indices) setState { it.copy(selected = index) }
    }

    /** Loads the three lists unless already loaded. */
    fun start() = BookmarksTab.entries.forEach { if (!current.list(it).loaded && jobs[it]?.isActive != true) load(it, reset = true) }

    fun refresh() = BookmarksTab.entries.forEach { load(it, reset = true) }

    fun loadMore(tab: BookmarksTab) {
        val l = current.list(tab)
        // a read of the start has no place of the next page yet
        if (nextPages.getValue(tab).mustWait(jobs[tab], reload = !l.hasMore && l.items.isNotEmpty()) || !l.loaded || !l.hasMore || l.error != null) return
        load(tab, reset = false)
    }

    /** Asks again for what failed: the next page, or the list from its start (a refresh drops the place of the next page). */
    fun retry(tab: BookmarksTab) {
        if (jobs[tab]?.isActive == true) return
        val l = current.list(tab)
        load(tab, reset = l.items.isEmpty() || !l.hasMore, below = l.items.isNotEmpty())
    }

    /** [below]: the wait shows below the rows. */
    private fun load(tab: BookmarksTab, reset: Boolean, below: Boolean = !reset) {
        jobs[tab]?.cancel()
        if (!reset && !current.list(tab).hasMore) return
        update(tab) { it.copy(isLoading = !below, isLoadingMore = below, error = null, nextOffset = if (reset) null else it.nextOffset) }
        jobs[tab] = scope.launch {
            try {
                env.session.awaitLoaded()
                val user = env.session.current.username ?: throw AppException(AppError(ErrorKind.AUTH, L.native.bookmarks.pleaseSignInFirst, false))
                turns.getValue(tab).withLock {
                    val offset = if (reset) 0 else current.list(tab).nextOffset ?: 0
                    when (tab) {
                        BookmarksTab.BOOKMARKS -> {
                            val page = env.accountApi.bookmarks(user, offset)
                            setState { s -> s.copy(bookmarks = merge(s.bookmarks, page, reset, ::bookmarkKey) { it.sortedByDescending { b -> b.timestamp } }) }
                        }
                        BookmarksTab.FAVORITES -> {
                            val page = env.accountApi.favorites(user, offset)
                            setState { s -> s.copy(favorites = merge(s.favorites, page, reset, { it.account }) { it.sortedByDescending { f -> f.timestamp } }) }
                        }
                        BookmarksTab.TAGS -> {
                            val page = env.accountApi.favoriteTags(user, offset)
                            setState { s -> s.copy(tags = merge(s.tags, page, reset, { it.tag }) { it }) }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                update(tab) { it.copy(isLoading = false, isLoadingMore = false, loaded = true, error = AppError.from(e, "bookmarks.load")) }
            }
        }
    }

    private fun <T> merge(
        old: PagedList<T>,
        page: WrappedPage<T>,
        reset: Boolean,
        key: (T) -> String,
        order: (List<T>) -> List<T>,
    ): PagedList<T> {
        val items = ((if (reset) emptyList() else old.items) + page.items).distinctBy(key)
        return PagedList(order(items), isLoading = false, isLoadingMore = false, loaded = true, error = null, nextOffset = page.nextOffset, pages = if (reset) 1 else old.pages + 1)
    }

    @Suppress("UNCHECKED_CAST")
    private fun update(tab: BookmarksTab, change: (PagedList<Any?>) -> PagedList<Any?>) = setState { s ->
        when (tab) {
            BookmarksTab.BOOKMARKS -> s.copy(bookmarks = change(s.bookmarks as PagedList<Any?>) as PagedList<Bookmark>)
            BookmarksTab.FAVORITES -> s.copy(favorites = change(s.favorites as PagedList<Any?>) as PagedList<Favorite>)
            BookmarksTab.TAGS -> s.copy(tags = change(s.tags as PagedList<Any?>) as PagedList<FavoriteTag>)
        }
    }

    /** Removes a bookmark (after the UI's "Are you sure you want to remove?"). */
    fun removeBookmark(bookmark: Bookmark) {
        // the API deletes by id: a row without one cannot be removed (and must not take other id-less rows with it)
        if (bookmark.id.isEmpty()) return
        remove(BookmarksTab.BOOKMARKS, L.alert.success) { user ->
            env.accountApi.deleteBookmark(user, bookmark.id)
            val key = bookmarkKey(bookmark)
            setState { s -> s.copy(bookmarks = removed(s.bookmarks) { bookmarkKey(it) == key }) }
        }
    }

    /** One bookmark row: its id, else the post (the same key the paging dedupe uses). */
    private fun bookmarkKey(b: Bookmark): String = b.id.ifEmpty { "${b.author}/${b.permlink}" }

    fun removeFavorite(favorite: Favorite) = remove(BookmarksTab.FAVORITES, L.alert.success) { user ->
        env.accountApi.deleteFavorite(user, favorite.account)
        setState { s -> s.copy(favorites = removed(s.favorites) { it.account == favorite.account }) }
    }

    fun removeTag(tag: FavoriteTag) = remove(BookmarksTab.TAGS, L.favoriteTags.removed) { user ->
        env.accountApi.deleteFavoriteTag(user, tag.tag)
        setState { s -> s.copy(tags = removed(s.tags) { it.tag == tag.tag }) }
    }

    /** [list] without a row the server has dropped: every row behind it moved up by one there, the next page too (SDK nextOffset). */
    private fun <T> removed(list: PagedList<T>, isIt: (T) -> Boolean): PagedList<T> =
        list.copy(items = list.items.filterNot(isIt), nextOffset = list.nextOffset?.let { (it - 1).coerceAtLeast(0) })

    /** RN mutation hooks: "Success!" (or the tag message) when it went through, "Fail!" otherwise; also once the screen is left. */
    private fun remove(tab: BookmarksTab, success: String, block: suspend (String) -> Unit) {
        val user = env.session.current.username ?: return
        finish(env) {
            try {
                turns.getValue(tab).withLock { block(user) }
                tell(env, user, success)
                // every row shown was removed and there are more: none is left whose end would ask for them
                if (current.list(tab).let { it.items.isEmpty() && it.hasMore } && jobs[tab]?.isActive != true) load(tab, reset = false, below = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ErrorReports.handled(e, "bookmarks.write")
                tell(env, user, L.alert.fail)
            }
        }
    }
}
