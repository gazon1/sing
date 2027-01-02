package com.singularity.todo.core.ui.focus

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged

/**
 * A control the focus can go back to.
 *
 * The registry is what lets a transient overlay — the command palette — give
 * the focus back to the control the person came from, instead of dropping it
 * on the floor.
 */
class FocusRestoreTarget(val requester: FocusRequester) {
    /** Whether the control is still on screen. */
    var attached: Boolean by mutableStateOf(true)
        internal set

    /**
     * Whether the control held the focus at some point since it was registered.
     *
     * A control that has never held the focus has not given it up either: it
     * only ever reported that it does not hold it, which is what every newly
     * composed control reports. Without this fact a control that merely
     * appeared would look like a control that lost the focus.
     */
    internal var hasHeldFocus: Boolean = false
}

/**
 * The controls that can be given the focus back, and the one that had it.
 *
 * A control opts in by carrying the modifier; it is then a target the palette
 * can restore the focus to. The registry remembers the target that holds the
 * focus now, and forgets a target that loses it or leaves the screen — so the
 * palette never asks for the focus of a control that is gone, and never asks
 * for the focus of a control that gave it up a while ago.
 */
class FocusRestoreRegistry {
    private val targets = mutableStateListOf<FocusRestoreTarget>()

    /** The target that held the focus last, or null when none did. */
    var lastFocused: FocusRestoreTarget? by mutableStateOf(null)
        private set

    /** Whether the target is still on screen and can take the focus back. */
    fun isAttached(target: FocusRestoreTarget): Boolean = target.attached && targets.contains(target)

    internal fun register(target: FocusRestoreTarget) {
        target.attached = true
        if (target !in targets) targets.add(target)
    }

    internal fun unregister(target: FocusRestoreTarget) {
        target.attached = false
        target.hasHeldFocus = false
        targets.remove(target)
        if (lastFocused === target) lastFocused = null
    }

    internal fun onFocused(target: FocusRestoreTarget) {
        target.hasHeldFocus = true
        lastFocused = target
    }

    /**
     * The target that gave the focus up is not the target to give it back to.
     *
     * A target that keeps its place in the registry after it loses the focus
     * is a target that merely stayed registered: the person has moved on to
     * another control, and a palette that gave the focus back to the old one
     * would take it away from the control the person is on.
     *
     * The focus can move in either order — the old target can lose it before
     * the new one takes it, or after — so the target that lost it is only
     * forgotten while the registry still points at it. A loss that arrives
     * after a newer target took the focus must not take that target away.
     */
    internal fun onFocusLost(target: FocusRestoreTarget) {
        // A control that never held the focus did not give it up: it only
        // reported that it does not have it, which is what every control that
        // has just been composed says.
        if (!target.hasHeldFocus) return
        target.hasHeldFocus = false
        if (lastFocused === target) lastFocused = null
    }
}

/**
 * The registry a shell provides to the screens it draws.
 *
 * null everywhere else: without a shell there is no overlay to give the focus
 * back to.
 */
val LocalFocusRestoreRegistry = androidx.compose.runtime.compositionLocalOf<FocusRestoreRegistry?> { null }

/**
 * Makes this control one the focus can be restored to.
 *
 * The modifier is a no-op where there is no registry — on Android, and in a
 * preview or a test that mounts a screen without a shell around it.
 */
@Composable
fun Modifier.restorableFocus(): Modifier {
    // The registry is what the overload below registers the target with; the
    // value itself is not needed here. The modifier is a no-op where there
    // is no registry, and that is the whole answer this function gives.
    if (LocalFocusRestoreRegistry.current == null) return this
    val requester = remember { FocusRequester() }
    return this
        .focusRequester(requester)
        .restorableFocus(requester)
}

/**
 * Makes this control one the focus can be restored to, using a requester the
 * control already carries.
 *
 * A control that already asks for the focus (see [RequestPrimaryInputFocus])
 * has a requester of its own, and a second one would take its place: the
 * screen would ask for the focus of a requester that is not on the node.
 */
@Composable
fun Modifier.restorableFocus(requester: FocusRequester): Modifier {
    val registry = LocalFocusRestoreRegistry.current ?: return this
    val target = remember(requester) { FocusRestoreTarget(requester) }
    DisposableEffect(registry, target) {
        registry.register(target)
        onDispose { registry.unregister(target) }
    }
    return this.onFocusChanged { state ->
        if (state.isFocused) {
            registry.onFocused(target)
        } else {
            registry.onFocusLost(target)
        }
    }
}
