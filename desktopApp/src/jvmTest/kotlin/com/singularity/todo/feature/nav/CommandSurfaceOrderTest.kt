@file:OptIn(ExperimentalTestApi::class)

package com.singularity.todo.feature.nav

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.scene.Scene
import androidx.navigation3.scene.SceneStrategy
import androidx.navigation3.scene.SceneStrategyScope
import androidx.navigation3.ui.NavDisplay
import com.singularity.todo.core.commands.CommandAction
import com.singularity.todo.core.commands.CommandId
import com.singularity.todo.core.commands.CommandKey
import com.singularity.todo.core.commands.CommandScopeHolder
import com.singularity.todo.core.commands.LocalCommandScope
import com.singularity.todo.core.commands.LocalScreenOrder
import com.singularity.todo.core.commands.PublishCommands
import com.singularity.todo.core.commands.ScreenOrder
import com.singularity.todo.core.commands.commandAction
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The commands on offer belong to the screen on top — measured on a real
 * Navigation 3 stack.
 *
 * ## What is under test
 *
 * The command scope takes the commands of the screen that is on top. "On top"
 * is a fact about the navigation: the screen whose place in the navigation is
 * the furthest along. The scope used to answer it by the order the screens
 * published in, and that answer is wrong the moment a screen below the top
 * one publishes later — a screen drawn again during a transition, a screen
 * whose entry was composed after the one above it. The commands on offer then
 * belonged to the screen underneath.
 *
 * ## The stack is a real one
 *
 * The test mounts a real `NavDisplay` over a real back stack and uses the
 * production provider that hands the screens their place, so the places the
 * screens are given are the places the navigation gives them — not numbers the
 * test made up. The screen reports the place it was given, and the test says
 * that the place of the screen above is further along: that is the
 * navigation's own order, read back from the screens themselves.
 *
 * ## The late composition is made, not waited for
 *
 * The screen underneath publishes only after its first composition, which is
 * what a screen that composes late looks like from the scope's side. Nothing
 * here sleeps: the test waits for the condition it is about to assert.
 */
@Tag("slow")
@Tag("slow:compose")
class CommandSurfaceOrderTest {
    /** A route of the stack under test. */
    private data class ProbeRoute(val id: String) : NavKey

    /** What the composed screens reported about themselves. */
    private class ScreenProbe {
        private val places = mutableMapOf<String, ScreenOrder>()
        private val published = mutableSetOf<String>()
        private val composed = mutableSetOf<String>()
        private val disposed = mutableSetOf<String>()

        /** The place the navigation gave the screen with this id. */
        fun place(id: String): ScreenOrder? = places[id]

        /** Whether the screen with this id has published its commands. */
        fun hasPublished(id: String): Boolean = published.contains(id)

        /** Whether the screen with this id is in the composition right now. */
        fun isComposed(id: String): Boolean = composed.contains(id) && !disposed.contains(id)

        /** Records the place a screen was given. */
        fun record(
            id: String,
            order: ScreenOrder,
        ) {
            places[id] = order
        }

        /** Records that a screen published its commands. */
        fun markPublished(id: String) {
            published.add(id)
        }

        /** Records that a screen is in the composition. */
        fun markComposed(id: String) {
            composed.add(id)
        }

        /** Records that a screen left the composition. */
        fun markDisposed(id: String) {
            disposed.add(id)
        }
    }

    /** A scene that draws every entry of the stack — the transition case. */
    private class AllEntriesSceneStrategy<T : NavKey> : SceneStrategy<T> {
        override fun SceneStrategyScope<T>.calculateScene(entries: List<NavEntry<T>>): Scene<T> =
            AllEntriesScene(entries)
    }

    /** The scene of [AllEntriesSceneStrategy]: every entry, drawn together. */
    private class AllEntriesScene<T : NavKey>(private val drawn: List<NavEntry<T>>) : Scene<T> {
        override val key: Any = drawn.map { it.contentKey }

        override val entries: List<NavEntry<T>> = drawn

        override val previousEntries: List<NavEntry<T>> = emptyList()

        override val content: @Composable () -> Unit = {
            drawn.forEach { entry -> entry.Content() }
        }
    }

    @Test
    fun the_screen_on_top_keeps_the_commands_when_the_screen_below_composes_later() =
        runIsolatedComposeTest {
            val scope = CommandScopeHolder()
            val probe = ScreenProbe()
            val stack = NavBackStack(ProbeRoute("below"), ProbeRoute("above"))

            setContent {
                CompositionLocalProvider(LocalCommandScope provides scope) {
                    NavDisplay(
                        backStack = stack,
                        sceneStrategies = listOf(AllEntriesSceneStrategy()),
                        entryProvider =
                            screenOrderEntryProvider(
                                stack = stack,
                                entryProvider =
                                    entryProvider {
                                        entry<ProbeRoute>(clazzContentKey = { it.id }) { route ->
                                            if (route.id == "below") {
                                                LateScreen(route.id, probe)
                                            } else {
                                                Screen(route.id, probe)
                                            }
                                        }
                                    },
                            ),
                    )
                }
            }
            waitForIdle()

            val below = probe.place("below")
            val above = probe.place("above")
            assertTrue(below != null && above != null, "both screens must have composed")
            assertTrue(
                above > below,
                "the navigation's own order must put the screen above further along: " +
                    "above=$above below=$below",
            )

            // The screen underneath has published by now: it published after the
            // screen above, which is the whole point of the case.
            waitUntil { probe.hasPublished("below") }
            waitForIdle()

            assertEquals(
                listOf("probe.above"),
                scope.surface.map { it.id.value },
                "the commands on offer must belong to the screen on top, even when the " +
                    "screen below publishes after it",
            )
        }

    @Test
    fun removing_the_screen_on_top_brings_the_commands_of_the_one_below_back() =
        runIsolatedComposeTest {
            val scope = CommandScopeHolder()
            val probe = ScreenProbe()
            val stack = NavBackStack(ProbeRoute("below"), ProbeRoute("above"))

            setContent {
                CompositionLocalProvider(LocalCommandScope provides scope) {
                    NavDisplay(
                        backStack = stack,
                        sceneStrategies = listOf(AllEntriesSceneStrategy()),
                        entryProvider =
                            screenOrderEntryProvider(
                                stack = stack,
                                entryProvider =
                                    entryProvider {
                                        entry<ProbeRoute>(clazzContentKey = { it.id }) { route ->
                                            Screen(route.id, probe)
                                        }
                                    },
                            ),
                    )
                }
            }
            waitForIdle()

            assertEquals(
                listOf("probe.above"),
                scope.surface.map { it.id.value },
                "the screen on top is the one the navigation draws last",
            )

            // The screen on top leaves the stack: the screen under it takes the
            // commands back.
            stack.remove(ProbeRoute("above"))
            waitForIdle()

            assertEquals(
                listOf("probe.below"),
                scope.surface.map { it.id.value },
                "the screen under the one that left must take the commands back",
            )
        }

    /**
     * The screen that left the stack stops offering its commands while the
     * navigation is still drawing it.
     *
     * A pop does not take the screen away at once: Navigation 3 keeps the
     * outgoing scene in the composition for the length of the transition, so
     * the screen that left is drawn, composed, and publishing. The commands it
     * publishes are the commands of a screen that is no longer in the
     * navigation, and a shortcut or a palette row must not run them.
     *
     * The display here is the production one: the production scene strategy
     * and the production transition. The clock is held so the transition
     * cannot run to its end — nothing here sleeps, and no wall-clock time is
     * waited for.
     */
    @Test
    fun the_screen_that_left_the_stack_stops_offering_its_commands_while_the_transition_draws_it() =
        runIsolatedComposeTest {
            val scope = CommandScopeHolder()
            val probe = ScreenProbe()
            val stack = NavBackStack(ProbeRoute("below"), ProbeRoute("above"))

            setContent {
                CompositionLocalProvider(LocalCommandScope provides scope) {
                    NavDisplay(
                        backStack = stack,
                        entryProvider =
                            screenOrderEntryProvider(
                                stack = stack,
                                entryProvider =
                                    entryProvider {
                                        entry<ProbeRoute>(clazzContentKey = { it.id }) { route ->
                                            Screen(route.id, probe)
                                        }
                                    },
                            ),
                    )
                }
            }
            waitForIdle()

            assertEquals(
                listOf("probe.above"),
                scope.surface.map { it.id.value },
                "the screen the navigation draws on top is the one whose commands are on offer",
            )

            // The clock is held: the transition that follows the pop cannot run
            // to its end, so the navigation keeps drawing the screen that left.
            mainClock.autoAdvance = false
            stack.remove(ProbeRoute("above"))
            // A few frames: the navigation composes the screen it draws now, and
            // the transition is a long way from its end.
            repeat(3) { mainClock.advanceTimeByFrame() }

            assertTrue(
                probe.isComposed("above"),
                "the transition must still be drawing the screen that left the stack",
            )
            assertTrue(
                probe.hasPublished("below"),
                "the screen the navigation draws now must be publishing its commands",
            )
            assertEquals(
                listOf("probe.below"),
                scope.surface.map { it.id.value },
                "the screen that left the stack must not offer its commands, not even while " +
                    "the transition is still drawing it",
            )

            // The transition ends: the screen that left leaves the composition,
            // and its commands do not come back with it.
            mainClock.advanceTimeBy(1_000)

            assertFalse(
                probe.isComposed("above"),
                "the transition must have ended: the screen that left is gone",
            )
            assertEquals(
                listOf("probe.below"),
                scope.surface.map { it.id.value },
                "the commands of the screen that left must not come back",
            )
        }

    /**
     * A screen that left a nested stack does not outrank the screen that holds
     * the graph.
     *
     * The place of a screen is a path, and the path of a screen in a nested
     * graph continues the path of the screen that holds the graph: the screen
     * inside the graph is deeper, and is drawn over the one that holds it.
     * That is the answer while both of them are there. A screen that has left
     * the nested stack has left the navigation, and the screen that holds the
     * graph is still in it — so the one that left must be below it, and must
     * not keep the commands of the navigation while the transition is still
     * drawing it.
     *
     * This is the case the plain "position minus one" cannot answer: the
     * screen that left would sit one level below the screen that holds the
     * graph — deeper, and therefore on top of it.
     */
    @Test
    fun a_screen_that_left_a_nested_stack_does_not_outrank_the_screen_that_holds_the_graph() =
        runIsolatedComposeTest {
            val scope = CommandScopeHolder()
            val probe = ScreenProbe()
            val nested = NavBackStack(ProbeRoute("silent"), ProbeRoute("inner"))
            val outer = NavBackStack(ProbeRoute("host"))

            setContent {
                CompositionLocalProvider(LocalCommandScope provides scope) {
                    NavDisplay(
                        backStack = outer,
                        entryProvider =
                            screenOrderEntryProvider(
                                stack = outer,
                                entryProvider =
                                    entryProvider {
                                        entry<ProbeRoute>(clazzContentKey = { it.id }) { route ->
                                            // The screen that holds the graph, and the
                                            // graph inside it.
                                            Screen(route.id, probe)
                                            NestedGraph(nested, probe)
                                        }
                                    },
                            ),
                    )
                }
            }
            waitForIdle()

            assertEquals(
                listOf("probe.inner"),
                scope.surface.map { it.id.value },
                "the screen inside the graph is drawn over the screen that holds it",
            )

            // The screen inside the graph leaves the nested stack. The clock is
            // held, so the transition that follows is still drawing it.
            mainClock.autoAdvance = false
            nested.remove(ProbeRoute("inner"))
            repeat(3) { mainClock.advanceTimeByFrame() }

            assertTrue(
                probe.isComposed("inner"),
                "the transition must still be drawing the screen that left the nested stack",
            )
            assertEquals(
                listOf("probe.host"),
                scope.surface.map { it.id.value },
                "the screen that left the nested stack must not outrank the screen that holds " +
                    "the graph, and must not keep the commands of the navigation",
            )
        }

    /** The graph the screen that holds it draws. */
    @Composable
    private fun NestedGraph(
        nested: NavBackStack<ProbeRoute>,
        probe: ScreenProbe,
    ) {
        NavDisplay(
            backStack = nested,
            entryProvider =
                screenOrderEntryProvider(
                    stack = nested,
                    entryProvider =
                        entryProvider {
                            entry<ProbeRoute>(clazzContentKey = { it.id }) { inner ->
                                Screen(inner.id, probe, publishes = inner.id != "silent")
                            }
                        },
                ),
        )
    }

    /** A screen that publishes as soon as it is composed. */
    @Composable
    private fun Screen(
        id: String,
        probe: ScreenProbe,
        publishes: Boolean = true,
    ) {
        probe.record(id, LocalScreenOrder.current)
        probe.markComposed(id)
        DisposableEffect(id) {
            onDispose { probe.markDisposed(id) }
        }
        if (publishes) {
            probe.markPublished(id)
            PublishCommands(actionsOf(id))
        }
    }

    /**
     * A screen that composes late: it publishes only after its first
     * composition, which is what the scope sees when a screen under the top
     * one is drawn again.
     */
    @Composable
    private fun LateScreen(
        id: String,
        probe: ScreenProbe,
    ) {
        probe.record(id, LocalScreenOrder.current)
        var composed by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) { composed = true }
        if (composed) {
            probe.markPublished(id)
            PublishCommands(actionsOf(id))
        }
    }

    /** The commands a probe screen offers. */
    private fun actionsOf(id: String): ImmutableList<CommandAction<*>> =
        persistentListOf(
            commandAction(
                key = CommandKey(CommandId("probe.$id")),
                title = id,
                handler = {},
            ),
        )
}
