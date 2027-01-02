package com.singularity.todo.core.ui.focus

import androidx.compose.ui.focus.FocusRequester
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertNull
import kotlin.test.assertSame

/**
 * What the registry offers back to the palette.
 *
 * The registry answers one question: which control can the focus be given
 * back to. The answer is the control that holds the focus now — not the one
 * that held it once and gave it up, and not the one that left the screen.
 *
 * The order of the focus callbacks is the part that is easy to get wrong: the
 * focus can move from one control to another, and the control that lost it
 * can report that either before or after the control that took it. Both
 * orders are pinned down here.
 */
@Tag("fast")
class FocusRestoreRegistryTest {
    @Test
    fun `a target that took the focus is the target to give it back to`() {
        val registry = FocusRestoreRegistry()
        val target = FocusRestoreTarget(FocusRequester())
        registry.register(target)

        registry.onFocused(target)

        assertSame(target, registry.lastFocused)
    }

    @Test
    fun `a target that gave the focus up is not the target to give it back to`() {
        val registry = FocusRestoreRegistry()
        val target = FocusRestoreTarget(FocusRequester())
        registry.register(target)
        registry.onFocused(target)

        registry.onFocusLost(target)

        assertNull(registry.lastFocused, "the target that gave the focus up must not stay the one to give it back to")
    }

    @Test
    fun `a target that left the screen is not the target to give the focus back to`() {
        val registry = FocusRestoreRegistry()
        val target = FocusRestoreTarget(FocusRequester())
        registry.register(target)
        registry.onFocused(target)

        registry.unregister(target)

        assertNull(registry.lastFocused, "a target that left the screen must not stay the one to give it back to")
    }

    @Test
    fun `the old target losing the focus after the new one took it does not take the new one away`() {
        val registry = FocusRestoreRegistry()
        val old = FocusRestoreTarget(FocusRequester())
        val new = FocusRestoreTarget(FocusRequester())
        registry.register(old)
        registry.register(new)
        registry.onFocused(new)

        registry.onFocusLost(old)

        assertSame(new, registry.lastFocused, "the target that took the focus must stay the one to give it back to")
    }

    @Test
    fun `the old target losing the focus before the new one takes it leaves the new one in place`() {
        val registry = FocusRestoreRegistry()
        val old = FocusRestoreTarget(FocusRequester())
        val new = FocusRestoreTarget(FocusRequester())
        registry.register(old)
        registry.register(new)
        registry.onFocused(old)

        registry.onFocusLost(old)
        registry.onFocused(new)

        assertSame(new, registry.lastFocused, "the target that took the focus must be the one to give it back to")
    }

    @Test
    fun `registering the same target twice keeps one entry`() {
        val registry = FocusRestoreRegistry()
        val target = FocusRestoreTarget(FocusRequester())

        registry.register(target)
        registry.register(target)
        registry.onFocused(target)

        assertSame(target, registry.lastFocused)
        registry.unregister(target)
        assertNull(registry.lastFocused, "one unregister must be enough to take the target out")
        check(!registry.isAttached(target)) { "a target that was unregistered must not be attached any more" }
    }

    @Test
    fun `a control that has just appeared does not take the current target away`() {
        val registry = FocusRestoreRegistry()
        val current = FocusRestoreTarget(FocusRequester())
        val appeared = FocusRestoreTarget(FocusRequester())
        registry.register(current)
        registry.onFocused(current)

        // A control that has just been composed says that it does not hold
        // the focus. It never held it, so it did not give it up either, and
        // the control that holds the focus now must stay the one to give it
        // back to.
        registry.register(appeared)
        registry.onFocusLost(appeared)

        assertSame(
            current,
            registry.lastFocused,
            "a control that never held the focus must not take the current one away",
        )
    }

    @Test
    fun `a target that gave the focus up stays forgotten when it says so again`() {
        val registry = FocusRestoreRegistry()
        val target = FocusRestoreTarget(FocusRequester())
        registry.register(target)
        registry.onFocused(target)

        registry.onFocusLost(target)
        registry.onFocusLost(target)

        assertNull(registry.lastFocused, "a repeated loss must not bring a forgotten target back")
    }

    @Test
    fun `a target that takes the focus again becomes the target to give it back to`() {
        val registry = FocusRestoreRegistry()
        val target = FocusRestoreTarget(FocusRequester())
        registry.register(target)
        registry.onFocused(target)
        registry.onFocusLost(target)

        registry.onFocused(target)

        assertSame(target, registry.lastFocused, "a target that holds the focus again is the target to give it back to")
    }
}
