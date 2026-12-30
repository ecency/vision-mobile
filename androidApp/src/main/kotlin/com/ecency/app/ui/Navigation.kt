package com.ecency.app.ui

import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.SeekableTransitionState
import androidx.compose.animation.core.rememberTransition
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import com.ecency.core.app.PageMotion
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ecency.core.app.AppScreen
import com.ecency.core.app.AppTab
import com.ecency.core.app.EditorArgs
import com.ecency.core.app.NavEntry
import com.ecency.core.app.NavState
import com.ecency.core.app.StateModel

/**
 * The models and list positions of one back stack entry (or of the tabs, [screen] null). They live here
 * rather than in composition, so a screen under another keeps its data and scroll position; they are closed
 * when the entry is popped.
 */
class StackEntry internal constructor(val id: Long, val screen: AppScreen?) {
    private val bag = mutableMapOf<String, Any>()

    @Suppress("UNCHECKED_CAST")
    fun <T : Any> get(key: String, create: () -> T): T = bag.getOrPut(key, create) as T

    /** What is held under [key], if it was created (tests). */
    @Suppress("UNCHECKED_CAST")
    fun <T : Any> peek(key: String): T? = bag[key] as T?

    internal fun close() {
        bag.values.forEach { (it as? StateModel<*>)?.close() ?: (it as? AutoCloseable)?.close() }
        bag.clear()
    }
}

/** A sheet over an editor or a composer, by name: `var sheet by entry.get("sheet") { OpenSheet() }`. */
typealias OpenSheet = OpenFor<String>

/**
 * What a sheet is open for (its name, a post) and the model it works on. Kept in the [StackEntry], not in composition: a
 * recreated activity and the app lock take the composition away, and the recording, the paid answer or the text typed in
 * the sheet must not go with it. The model closes when the sheet is closed, or gives way to another one. Main thread.
 */
@Stable
class OpenFor<K : Any> : AutoCloseable {
    private var what: K? by mutableStateOf(null)
    private var model: StateModel<*>? = null
    private val fields = mutableMapOf<String, MutableState<*>>()

    operator fun getValue(owner: Any?, property: kotlin.reflect.KProperty<*>): K? = what

    operator fun setValue(owner: Any?, property: kotlin.reflect.KProperty<*>, next: K?) = show(next)

    val isOpen: Boolean get() = what != null

    private fun show(next: K?) {
        if (next == what) return
        model?.close()
        model = null
        fields.clear()
        what = next
    }

    /** What is typed or chosen in the open sheet, for as long as it is open: `var url by form.field("url") { "" }`. */
    @Suppress("UNCHECKED_CAST")
    fun <T> field(name: String, initial: () -> T): MutableState<T> = fields.getOrPut(name) { mutableStateOf(initial()) } as MutableState<T>

    /** The open sheet's model, made when it is first shown. */
    @Suppress("UNCHECKED_CAST")
    fun <T : StateModel<*>> model(create: () -> T): T = (model ?: create().also { model = it }) as T

    /** The open sheet's model, if it was made. */
    @Suppress("UNCHECKED_CAST")
    fun <T : StateModel<*>> peekModel(): T? = model as T?

    override fun close() = show(null)
}

/** The quick composer that is open (a wave's, a reply's) with the [sheet] over it, kept as an [OpenSheet] is. */
@Stable
class OpenComposer<M : Any> : AutoCloseable {
    val sheet = OpenSheet()
    private var model: M? by mutableStateOf(null)

    operator fun getValue(owner: Any?, property: kotlin.reflect.KProperty<*>): M? = model

    operator fun setValue(owner: Any?, property: kotlin.reflect.KProperty<*>, next: M?) {
        if (next !== model) sheet.close()
        model = next
    }

    override fun close() {
        sheet.close()
        model = null
    }
}

/**
 * Compose side of the shared [NavState]: holds the state as snapshot state, one [StackEntry] per pushed
 * screen (plus [root] for the tabs), and reports every change to [onChange], which [NavigationViewModel]
 * writes to the saved state.
 */
@Stable
class Navigator(
    initial: NavState = NavState(),
    private val onChange: (NavState) -> Unit = {},
    /** The account signed in when [initial] was saved (null: none, or not recorded). */
    savedOwner: String? = null,
    private val onOwner: (String?) -> Unit = {},
    /** [initial] came back from saved state after process death (not built by this run of the app). */
    private var restored: Boolean = false,
) {
    var state: NavState by mutableStateOf(initial)
        private set

    private var owner = savedOwner
    private var accountKnown = false

    /** What an account change adds to the navigation it leaves (the reply editor's account tile, ReplyAccountHandoff). */
    var reopenAfterChange: (NavState, String?) -> NavState = { s, _ -> s }

    /**
     * The accounts were read, or the account changed: [current] is signed in now (null: nobody). A restored
     * navigation keeps its gated screens only for the account that had them open; any later change (sign-out,
     * switch, a logout that moved to the next account, a link login as someone else) drops them.
     */
    fun accountIs(current: String?) {
        if (!accountKnown) {
            accountKnown = true
            // judged as the saved stack (pane folded in), then beside the list again: a public post restored on a wide
            // window keeps its place, as on a phone
            if (restored) update(state.fitTo(false).restoredFor(owner, current).fitTo(wide))
        } else if (current != owner) {
            // a link that opened the login screen (NavState.afterLogin) opens now for whoever signed in
            // (beside the list on a wide window, as any link)
            update(reopenAfterChange(state.afterAccountChange(signedIn = current != null), current).fitTo(wide))
        }
        restored = false
        owner = current
        onOwner(current)
    }

    /** The tabs' models (home feeds and their list positions). */
    val root = StackEntry(0, null)

    /** What is open over the screens. */
    val sheets = RootSheets()
    private val entries = mutableMapOf<Long, StackEntry>()

    /** The entry on top: the last pushed screen, or [root]. */
    val top: StackEntry get() = state.stack.lastOrNull()?.let { entry(it.id, it.screen) } ?: root

    /**
     * Whether the window has room for two panes (README "Android tablets", [NavState.hasRoomForPanes]): a tablet held
     * sideways, never a phone. Set by [fit] from the window's width.
     */
    var wide: Boolean by mutableStateOf(false)
        private set

    /** The pane's entries beside the list (bottom first); empty on a phone-sized window. Their models live as the stack's do. */
    val pane: List<StackEntry> get() = state.pane.map { entry(it.id, it.screen) }

    /**
     * The window is [widthDp] wide (the first frame, a turn, a fold, a resize): narrower than two panes need, the
     * pane's screens go on top of the stack (the same screen in front); wide again, they move back beside the list
     * ([NavState.fitTo]). Their entries keep their ids, so their models and scroll positions stay.
     */
    fun fit(widthDp: Float) {
        val next = NavState.hasRoomForPanes(widthDp.toDouble())
        if (next == wide) return
        wide = next
        val top = state.stack.lastOrNull()?.id
        update(state.fitTo(next))
        // the screen in front moved between the stack and the pane: shown there at once, never drawn in both places
        // during a page transition (one entry, one composition)
        if (state.stack.lastOrNull()?.id != top) snapNext = true
    }

    /** The next change of [top] is shown without a page transition ([fit]); read once by the animated host. */
    internal var snapNext = false
        private set

    internal fun consumeSnap(): Boolean = snapNext.also { snapNext = false }

    val screens: List<AppScreen> get() = state.screens

    private fun entry(id: Long, screen: AppScreen) = entries.getOrPut(id) { StackEntry(id, screen) }

    private fun update(next: NavState) {
        if (next == state) return
        // only the screen that was on top is drawn leaving; entries dropped below it (an account change taking
        // gated screens out under an unchanged top, a pop of several) are never shown again and close now
        // (known gap: such an entry may still be drawn as the start of a push transition that is running; rare, left)
        val leaving = state.stack.lastOrNull()?.id
        state = next
        val live = (next.stack + next.pane).map { it.id }.toSet()
        entries.keys.filter { it !in live }.forEach { id ->
            entries.remove(id)?.let { if (holdsPopped && id == leaving) popped += it else it.close() }
        }
        onChange(next)
    }

    /**
     * Set by the animated host while it is composed: the popped top entry keeps its models until the page transition
     * that shows it leaving has finished ([settle]), so the outgoing screen never draws from closed models.
     */
    internal var holdsPopped = false
    private val popped = mutableListOf<StackEntry>()

    /** The page transition finished: closes the models of the entries that left the stack. */
    internal fun settle() {
        if (popped.isEmpty()) return
        val gone = popped.toList()
        popped.clear()
        gone.forEach { it.close() }
    }

    /**
     * The entry a back would show by popping a screen (what a predictive back gesture previews); null when back
     * closes the side menu, returns to the Feed tab or leaves the app.
     */
    fun backTarget(): StackEntry? {
        if (state.drawerOpen || state.stack.isEmpty()) return null
        val below = state.stack.dropLast(1).lastOrNull() ?: return root
        return entry(below.id, below.screen)
    }

    /**
     * Pushes [screen] as it is (no sign-in check). On a wide window a screen that fits a pane goes on in the pane
     * while one shows ([NavState.pushIn]); otherwise it covers the window, as on a phone.
     */
    fun push(screen: AppScreen) = update(state.pushIn(screen, loggedIn = true, wide = wide))

    /** [push], or the login screen when [screen] needs an account and nobody is signed in. */
    fun pushGated(screen: AppScreen, loggedIn: Boolean) = update(state.pushIn(screen, loggedIn, wide))

    /**
     * A tap in a tab's list (a post card, a wave, a chat, an asset, a notification): on a wide window what the list
     * opens takes the pane's place, as in Mail ([NavState.pushIn] `fromList`); on a phone a plain [pushGated].
     */
    fun pushFromList(screen: AppScreen, loggedIn: Boolean) = update(state.pushIn(screen, loggedIn, wide, fromList = true))

    /** The side menu's places: they cover the window on a wide one too, and the panes are there again after them. */
    fun cover(screen: AppScreen, loggedIn: Boolean) = update(state.pushIn(screen, loggedIn, wide, cover = true))

    /** The system back action; false when nothing is left (the system then leaves the app). */
    fun back(): Boolean {
        val next = state.back() ?: return false
        update(next)
        return true
    }

    /**
     * Pops one screen (a screen's own back arrow): the top of the stack, or, with nothing pushed, the top of the pane
     * (a pane screen is only drawn while nothing covers it). The pane's first screen popped gives its place back to
     * the side menu ([NavState.menuBesideList]).
     */
    fun pop(): Boolean {
        if (state.stack.isNotEmpty()) update(state.popTo(state.stack.size - 1))
        else if (state.pane.isNotEmpty()) update(state.popPaneTo(state.pane.size - 1))
        else return false
        return true
    }

    fun selectTab(tab: AppTab) = update(state.selectTab(tab))

    fun openDrawer() = update(state.openDrawer())

    fun closeDrawer() = update(state.closeDrawer())

    /**
     * A link, a notification or a banner. On a wide window a single screen opens as a push does ([fromList]: from a
     * tab's list, e.g. a notification row, it takes the pane's place), and the latest link wins as in [NavState.open];
     * a screen that asks for the sign-in first goes through [NavState.open], which keeps it for after the sign-in. The
     * rest lands beside the list where it fits ([NavState.fitTo]), as iOS does.
     */
    fun open(entry: NavEntry, loggedIn: Boolean, fromList: Boolean = false) {
        val single = entry.screens.singleOrNull()
        if (wide && entry.tab == null && single != null && (loggedIn || !single.route.requiresLogin)) {
            update(state.dropAfterLogin().pushIn(single, loggedIn, wide = true, fromList = fromList))
        } else {
            update(state.open(entry, loggedIn).fitTo(wide))
        }
    }

    /** [open] for what comes from outside the app (a notification, a link, a widget): it shows in front ([RootSheets.giveWay]). */
    fun openArrived(entry: NavEntry, loggedIn: Boolean, chosen: Boolean = false) {
        sheets.giveWay(chosen)
        open(entry, loggedIn)
    }

    /** The editor [id] works on another post's [args] now: the saved navigation opens it there, its entry and models stay. */
    fun editorIs(id: Long, args: EditorArgs) = update(state.withEditor(id, args))

    /** The login screen left with nobody signed in: the link that waited for it ([NavState.afterLogin]) goes. */
    fun dropAfterLogin() = update(state.dropAfterLogin())

    /** Another account (or none): same tab, gated screens leave the stack (their models close). */
    fun afterAccountChange() = update(state.afterAccountChange())

    /** Drops every pushed entry's models (after a wipe) and returns to the Feed tab. */
    fun reset() {
        sheets.close()
        root.close()
        update(state.reset())
    }

    /** Closes every entry's models; nothing is pushed afterwards. */
    internal fun closeAll() {
        settle()
        entries.values.forEach { it.close() }
        entries.clear()
        sheets.close()
        root.close()
        state = state.reset()
    }
}

/**
 * Keeps the [Navigator] (and with it every screen's models and list state) across configuration changes,
 * closes all models when the activity finishes for good, and saves the navigation so a process killed in the
 * background comes back on the same tab and screens (models are created again).
 */
class NavigationViewModel(handle: SavedStateHandle) : ViewModel() {
    val navigator = Navigator(
        initial = NavState.decode(handle.get<ArrayList<String>>(KEY).orEmpty()),
        onChange = { state -> handle[KEY] = ArrayList(state.encode()) },
        savedOwner = handle.get<String>(KEY_OWNER),
        onOwner = { handle[KEY_OWNER] = it },
        restored = handle.contains(KEY),
    )

    public override fun onCleared() = navigator.closeAll()

    /**
     * Opens [entry] (a launch link, a widget shortcut) once [env]'s accounts were read. In this view model's scope, not
     * the activity's: the activity may be recreated before the accounts are read, and the link must still open.
     */
    fun openWhenAccountsRead(env: com.ecency.core.app.AppEnvironment, entry: NavEntry) {
        viewModelScope.launch {
            env.session.state.first { !it.isLoading }
            navigator.openArrived(entry, env.session.current.isLoggedIn)
            env.entryOpened()
        }
    }

    companion object {
        const val KEY = "ecency.navigation"
        const val KEY_OWNER = "ecency.navigation.owner"
    }
}

/** Whether the screen composed here is the navigator's top entry (true outside an [AnimatedNavHost]). */
val LocalOnTop = compositionLocalOf { true }

/**
 * A screen's own back handler (a guard while a send runs, the editor's leave check, a page's own history): on only
 * while the screen is the top entry, so a screen still drawn in its 300 ms exit never takes the next back.
 */
@Composable
fun ScreenBackHandler(enabled: Boolean = true, onBack: () -> Unit) {
    androidx.activity.compose.BackHandler(enabled = enabled && LocalOnTop.current, onBack = onBack)
}

/**
 * The stack's screens with Material motion: shared axis X on push and pop ([Motion.pageTransform]), a crossfade
 * under reduce motion, a plain swap when animations are off. Back that pops a screen is predictive: the gesture
 * seeks the pop transition (the screen below shows as the user drags), letting go finishes it, cancelling springs
 * back. Other backs (closing the side menu, returning to the Feed tab) stay with the app's plain back handler.
 *
 * Input is never held: the new screen takes taps as soon as it is composed, and a push during a running transition
 * retargets it.
 */
@Composable
fun AnimatedNavHost(
    navigator: Navigator,
    modifier: Modifier = Modifier,
    backEnabled: Boolean = true,
    content: @Composable (StackEntry) -> Unit,
) {
    val motion = LocalMotion.current
    val density = LocalDensity.current
    val top = navigator.top
    val state = remember(navigator) { SeekableTransitionState(top) }
    val scope = rememberCoroutineScope()
    DisposableEffect(navigator) {
        navigator.holdsPopped = true
        onDispose {
            navigator.holdsPopped = false
            navigator.settle()
        }
    }
    LaunchedEffect(top, motion) {
        // read on every change of the front screen, so a snap a turn asked for never outlives that change
        val snap = navigator.consumeSnap()
        if (state.currentState === top && state.targetState === top) return@LaunchedEffect
        if (motion.page == PageMotion.NONE || snap) state.snapTo(top) else state.animateTo(top)
    }
    val transition = rememberTransition(state, label = "nav")
    // the outgoing screen is gone: its models close now
    LaunchedEffect(transition.currentState, transition.isRunning) {
        if (!transition.isRunning && transition.currentState === transition.targetState) navigator.settle()
    }
    PredictiveBackHandler(enabled = backEnabled && navigator.backTarget() != null) { progress ->
        val target = navigator.backTarget()
        try {
            if (target != null && motion.page != PageMotion.NONE) {
                progress.collect { event -> state.seekTo(event.progress.coerceIn(0f, 1f), target) }
            } else {
                progress.collect {}
            }
            navigator.back()
        } catch (e: CancellationException) {
            // the gesture was cancelled: back to the screen on top
            scope.launch { state.animateTo(navigator.top) }
            throw e
        }
    }
    transition.AnimatedContent(
        modifier = modifier,
        contentKey = { it.id },
        transitionSpec = { motion.pageTransform(forward = targetState.id > initialState.id, density) },
    ) { entry ->
        // a screen drawn leaving (or entering under a retargeted push) is not on top: its own back handlers are off
        CompositionLocalProvider(LocalOnTop provides (entry === navigator.top)) { content(entry) }
    }
}
