@file:OptIn(ExperimentalTestApi::class)

package com.singularity.todo.feature.nav

import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.ui.NavDisplay
import com.singularity.todo.test.helpers.TestViewModelStoreOwner
import com.singularity.todo.test.helpers.assertTagDisplayed
import com.singularity.todo.test.helpers.awaitTagGone
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The shell's rendering invariant: the tab the user is on is the tab the display shows.
 *
 * ## What is under test
 *
 * [Nav3State.toDecoratedEntries] flattens the stacks that are in use into the entry list
 * [NavDisplay] draws from. Two states break that flattening:
 *
 *  - every stack is empty — the list is empty, and `NavDisplay` throws
 *    "NavDisplay entries cannot be empty";
 *  - the ACTIVE tab's stack is empty while the start stack still holds entries — the list
 *    is not empty, but it ends with the START tab's entries, so the display draws the
 *    start tab while the user is on another one.
 *
 * The tests below drive the production conversion and the production display: the state
 * is the one [rememberNav3State] builds, the entries are the ones the conversion
 * returns, and the display is the real `NavDisplay` with the production decorators.
 *
 * ## Why the production state
 *
 * The state is the one the desktop shell builds, not a hand-made one: the constructor of
 * [Nav3State] is `internal` to the library module, and a test in another module cannot
 * spell a state of its own. The production state also gives the test the real topology —
 * one stack per top-level route, each seeded with its own route — and the test empties
 * the stacks it needs through the public API.
 */
@Tag("slow")
@Tag("slow:compose")
class Nav3StateEntryConversionTest {
    /** The start tab of the production state. */
    private val today: AppNavKey = AppDestination.AgendaGraph(AgendaStartRoute.Today)

    /** Another tab of the production state — the one the user switches to. */
    private val upcoming: AppNavKey = AppDestination.AgendaGraph(AgendaStartRoute.Upcoming)

    /** The state under test, and the entries the conversion handed to the display. */
    private class Shell {
        lateinit var state: Nav3State
        var entries: List<NavEntry<NavKey>> = emptyList()
    }

    /**
     * Every route becomes a screen that carries the route's own identity as its tag —
     * so an assertion can name the screen and not merely count nodes.
     */
    private fun screenTag(destination: AppNavKey): String = "nav3-screen:$destination"

    /**
     * The entry provider the display draws from: one screen per route, named after it.
     *
     * The provider is the test's own — the production one renders the whole application,
     * with Koin and a database behind it — but the DECORATORS are the production ones:
     * [Nav3State.toDecoratedEntries] applies them itself.
     */
    private val provider: (AppDestination) -> NavEntry<AppDestination> = { destination ->
        NavEntry(
            key = destination,
            contentKey = screenTag(destination),
            metadata = emptyMap(),
        ) {
            Text(destination.toString(), modifier = Modifier.testTag(screenTag(destination)))
        }
    }

    @Test
    fun `an empty tree still gives the display a screen`() =
        runIsolatedComposeTest {
            val shell = Shell()
            setContent {
                CompositionLocalProvider(LocalViewModelStoreOwner provides TestViewModelStoreOwner()) {
                    val state = rememberNav3State()
                    val entries = state.toDecoratedEntries(provider)
                    shell.state = state
                    shell.entries = entries
                    NavDisplay(entries = entries, onBack = {})
                }
            }
            waitForIdle()

            // Every stack empty: the state the shell has to recover.
            shell.state.topLevelRoutes.forEach { route ->
                shell.state.requireBackStackFor(route).clear()
            }
            waitForIdle()

            assertEquals(
                listOf(today),
                shell.state.requireBackStackFor(today).toList(),
                "the start stack must be reseeded with its own route",
            )
            assertTrue(shell.entries.isNotEmpty(), "the display must get a non-empty entry list")
            assertTagDisplayed(screenTag(today))
        }

    @Test
    fun `an empty active tab is reseeded to the tab the user is on`() =
        runIsolatedComposeTest {
            val shell = Shell()
            setContent {
                CompositionLocalProvider(LocalViewModelStoreOwner provides TestViewModelStoreOwner()) {
                    val state = rememberNav3State()
                    val entries = state.toDecoratedEntries(provider)
                    shell.state = state
                    shell.entries = entries
                    NavDisplay(entries = entries, onBack = {})
                }
            }
            waitForIdle()

            // The user switches to another tab, and that tab's stack is empty.
            shell.state.topLevelRoute = upcoming
            shell.state.requireBackStackFor(upcoming).clear()
            waitForIdle()

            assertEquals(
                listOf(upcoming),
                shell.state.requireBackStackFor(upcoming).toList(),
                "the active tab's stack must be reseeded with its own route",
            )
            assertEquals(upcoming, shell.state.topLevelRoute, "the active tab did not change")
            assertTagDisplayed(screenTag(upcoming))
            awaitTagGone(screenTag(today))
        }

    @Test
    fun `an empty start stack does not take the tab away from the user`() =
        runIsolatedComposeTest {
            val shell = Shell()
            setContent {
                CompositionLocalProvider(LocalViewModelStoreOwner provides TestViewModelStoreOwner()) {
                    val state = rememberNav3State()
                    val entries = state.toDecoratedEntries(provider)
                    shell.state = state
                    shell.entries = entries
                    NavDisplay(entries = entries, onBack = {})
                }
            }
            waitForIdle()

            // The inverse: the start stack is empty, the active tab's stack is not.
            shell.state.topLevelRoute = upcoming
            shell.state.requireBackStackFor(today).clear()
            waitForIdle()

            assertEquals(
                emptyList(),
                shell.state.requireBackStackFor(today).toList(),
                "the start stack is not the one in use, so it stays as it is",
            )
            assertTagDisplayed(screenTag(upcoming))
        }

    @Test
    fun `a malformed active stack is left alone`() =
        runIsolatedComposeTest {
            val shell = Shell()
            setContent {
                CompositionLocalProvider(LocalViewModelStoreOwner provides TestViewModelStoreOwner()) {
                    val state = rememberNav3State()
                    val entries = state.toDecoratedEntries(provider)
                    shell.state = state
                    shell.entries = entries
                    NavDisplay(entries = entries, onBack = {})
                }
            }
            waitForIdle()

            // The malformed stack: it holds a route that is not the tab's own.
            shell.state.topLevelRoute = upcoming
            shell.state.requireBackStackFor(upcoming).clear()
            shell.state.requireBackStackFor(upcoming).add(AppDestination.Settings)
            waitForIdle()

            assertEquals(
                listOf(AppDestination.Settings),
                shell.state.requireBackStackFor(upcoming).toList(),
                "a stack that is not empty is not the recovery's business",
            )
            assertEquals(upcoming, shell.state.topLevelRoute, "the active tab did not change")
            assertTagDisplayed(screenTag(AppDestination.Settings))
        }
}
