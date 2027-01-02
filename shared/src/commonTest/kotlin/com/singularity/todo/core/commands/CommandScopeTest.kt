package com.singularity.todo.core.commands

import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Which screen's commands the scope offers.
 *
 * The scope holds the commands of the app and the commands of the screen on
 * top. "On top" is a fact about the navigation: the screen whose place in
 * the navigation is the furthest along. It is not the screen that published
 * last — a screen below the one on top can publish later, and the commands on
 * offer must not follow it.
 *
 * The places here are the paths the navigation hands out: one number per
 * level, from the outermost stack down to the screen. The test that walks a
 * real Navigation 3 stack and reads the places from it lives with the
 * desktop tests, where a display can be mounted.
 */
@Tag("fast")
class CommandScopeTest {
    @Test
    fun the_screen_on_top_keeps_its_commands_when_the_screen_below_publishes_later() {
        val scope = CommandScopeHolder()
        val above = Any()
        val below = Any()

        scope.publish(above, listOf(action("above")), ScreenOrder(listOf(0, 1)))

        // The screen below composes later and publishes for the first time: it
        // is under the screen on top, and it says so by the place it was given.
        scope.publish(below, listOf(action("below")), ScreenOrder(listOf(0, 0)))

        assertEquals(
            listOf("above"),
            scope.surface.map { it.key.id.value },
            "the commands on offer must belong to the screen on top — the order in " +
                "which the screens published is not the order of the navigation",
        )
    }

    @Test
    fun removing_the_screen_on_top_brings_the_commands_of_the_one_below_back() {
        val scope = CommandScopeHolder()
        val above = Any()
        val below = Any()

        scope.publish(above, listOf(action("above")), ScreenOrder(listOf(0, 1)))
        scope.publish(below, listOf(action("below")), ScreenOrder(listOf(0, 0)))
        scope.release(above)

        assertEquals(
            listOf("below"),
            scope.surface.map { it.key.id.value },
            "the screen under the one that left must take the commands back",
        )
    }

    @Test
    fun publishing_again_updates_the_commands_and_keeps_the_place() {
        val scope = CommandScopeHolder()
        val above = Any()
        val below = Any()

        scope.publish(above, listOf(action("above")), ScreenOrder(listOf(0, 1)))
        scope.publish(below, listOf(action("below")), ScreenOrder(listOf(0, 0)))

        // The screen on top changes what it offers — and says so again. It
        // publishes after the screen below did, and it must still be the screen
        // on top.
        scope.publish(above, listOf(action("above.new")), ScreenOrder(listOf(0, 1)))

        assertEquals(
            listOf("above.new"),
            scope.surface.map { it.key.id.value },
            "the commands on offer must be the ones the screen offers now, and they " +
                "must belong to the screen that is still on top",
        )
    }

    @Test
    fun releasing_one_publisher_leaves_the_others_alone() {
        val scope = CommandScopeHolder()
        val above = Any()
        val below = Any()

        scope.publish(above, listOf(action("above")), ScreenOrder(listOf(0, 1)))
        scope.publish(below, listOf(action("below")), ScreenOrder(listOf(0, 0)))
        scope.release(below)

        assertEquals(
            listOf("above"),
            scope.surface.map { it.key.id.value },
            "a screen that left must not take the commands of the screen on top with it",
        )

        scope.release(above)

        assertTrue(
            scope.surface.isEmpty(),
            "the last screen that left leaves no commands of its own behind",
        )
    }

    @Test
    fun releasing_a_publisher_twice_is_safe() {
        val scope = CommandScopeHolder()
        val above = Any()

        scope.publish(above, listOf(action("above")), ScreenOrder(listOf(0, 0)))
        scope.release(above)
        scope.release(above)

        assertTrue(scope.surface.isEmpty(), "a publisher that is released twice is released once")
    }

    @Test
    fun the_screen_on_top_that_offers_nothing_shows_nothing_of_itself() {
        val scope = CommandScopeHolder()
        val above = Any()
        val below = Any()

        scope.publish(above, listOf(action("above")), ScreenOrder(listOf(0, 1)))
        scope.publish(below, listOf(action("below")), ScreenOrder(listOf(0, 0)))

        // The screen on top stops offering anything — a task that was closed
        // is no longer a task its commands act on.
        scope.publish(above, emptyList(), ScreenOrder(listOf(0, 1)))

        assertTrue(
            scope.surface.isEmpty(),
            "the commands of a screen that offers nothing must not stay on offer",
        )
    }

    @Test
    fun the_commands_of_the_app_survive_every_change_of_the_surface() {
        val scope = CommandScopeHolder()
        val above = Any()

        scope.publishGlobal(listOf(action("palette.open")))
        scope.publish(above, listOf(action("above")), ScreenOrder(listOf(0, 0)))

        assertEquals(
            listOf("palette.open", "above"),
            scope.actions.map { it.id.value },
            "the commands of the app come first, and they come with the screen's",
        )

        scope.release(above)

        assertEquals(
            listOf("palette.open"),
            scope.actions.map { it.id.value },
            "the commands of the app do not depend on the screen on top",
        )

        scope.publish(above, listOf(action("above")), ScreenOrder(listOf(0, 0)))

        assertEquals(
            listOf("palette.open", "above"),
            scope.actions.map { it.id.value },
            "the commands of the app are still there when a screen comes back",
        )
    }

    @Test
    fun the_only_screen_that_publishes_is_the_screen_on_top() {
        val scope = CommandScopeHolder()
        val below = Any()

        scope.publish(below, listOf(action("below")), ScreenOrder(listOf(0, 0)))

        assertEquals(
            listOf("below"),
            scope.surface.map { it.key.id.value },
            "the only screen that publishes is the screen on top",
        )
    }

    @Test
    fun a_screen_deeper_in_the_navigation_is_on_top_of_the_one_that_holds_it() {
        val scope = CommandScopeHolder()
        val outer = Any()
        val inner = Any()

        // The outer screen, and the screen of a nested graph inside it: the
        // path of the inner one continues the path of the outer one.
        scope.publish(outer, listOf(action("outer")), ScreenOrder(listOf(1, 0)))
        scope.publish(inner, listOf(action("inner")), ScreenOrder(listOf(1, 0, 2)))

        assertEquals(
            listOf("inner"),
            scope.surface.map { it.key.id.value },
            "a screen of a nested graph is drawn over the screen that holds it",
        )
    }

    /** A command that does nothing when it runs — the scope does not run it. */
    private fun action(id: String): CommandAction<*> =
        commandAction(
            key = CommandKey(CommandId(id)),
            title = id,
            handler = {},
        )
}
