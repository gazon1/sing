@file:OptIn(ExperimentalTestApi::class)

package com.singularity.todo.feature.nav

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.scene.Scene
import androidx.navigation3.scene.SceneStrategy
import androidx.navigation3.scene.SceneStrategyScope
import androidx.navigation3.ui.NavDisplay
import com.singularity.todo.test.helpers.TestViewModelStoreOwner
import com.singularity.todo.test.helpers.assertTextDisplayed
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import org.junit.jupiter.api.Tag
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The per-entry ViewModel store contract, measured.
 *
 * ## What is under test
 *
 * A Navigation 3 entry owns a ViewModel store; two entries own two stores. That is
 * the whole contract, and it is the contract that decides whether two screens of the
 * same type can live at the same time: a ViewModel is keyed by its class, so two
 * entries sharing a store share the ViewModel — with the first entry's arguments.
 *
 * The mechanism under test is the maintained AndroidX one: the decorator list the
 * production code hands to every `NavDisplay` (`rememberAppEntryDecorators()`), which
 * delegates to `rememberViewModelStoreNavEntryDecorator()`. The test uses that list as
 * it is — no copy of it, no replacement owner registry.
 *
 * ## Two entries at once
 *
 * The production display draws one screen at a time (`SinglePaneSceneStrategy`), so a
 * second entry would never compose and the test would measure nothing. The test
 * therefore brings its own [SceneStrategy] that renders every entry of the stack.
 * That changes WHAT is on screen; it does not change WHO owns the store — the
 * store is created by the decorator, before the scene strategy ever sees the entry.
 *
 * ## What the probe is
 *
 * The ViewModel is a minimal probe rather than a Koin-resolved ViewModel: Koin would
 * add a Koin graph to a test about the navigation decorator, and the property under
 * test — "the entry owns a store, and the store owns the ViewModel" — is the
 * same either way. The probe is created through the very owner the decorator
 * provides (`LocalViewModelStoreOwner`), so the store it lands in is the entry's.
 *
 * ## What is observable, and what is not
 *
 * The disposal of an entry's store is observed through [ProbeViewModel.onCleared] —
 * the public lifecycle signal, not an internal of the decorator. The decorator does
 * not publish the store itself, and the store it hands out is keyed by the entry's
 * CONTENT key: two entries with the same content key share one store, and two entries
 * with different content keys do not. That is why the probe entries carry a content
 * key of their own (`probe:&lt;id&gt;`), the way the production entries carry
 * `stableContentKey()` — and why "two entries of the same route type" has to mean
 * two entries with different arguments.
 */
@Tag("slow")
@Tag("slow:compose")
class NavEntryViewModelStoreIsolationTest {
    /** A route type WITH an argument: two of them are two entries of the same type. */
    private data class ProbeRoute(val id: String) : NavKey

    /** The ViewModel an entry owns: it knows its argument and whether it was cleared. */
    private class ProbeViewModel(val id: String) : ViewModel() {
        /** Set by [onCleared] — the public signal that the store was released. */
        var cleared: Boolean = false

        override fun onCleared() {
            cleared = true
        }
    }

    /** What one composed entry reported about itself. */
    private class EntryProbe(val id: String, val store: ViewModelStore, val viewModel: ProbeViewModel)

    /**
     * Where the composed entries report what they saw.
     *
     * A holder rather than a bare map: the composable that records into it takes it
     * as a parameter, and a `MutableMap` parameter makes that composable unstable — the
     * Compose compiler cannot tell that the map itself did not change.
     */
    private class ProbeSink {
        private val probes = mutableMapOf<String, EntryProbe>()

        /** The ids of the entries that composed. */
        val ids: Set<String> get() = probes.keys

        /** What the entry with this id saw. */
        operator fun get(id: String): EntryProbe = requireNotNull(probes[id]) { "no entry composed for $id" }

        /** Records what an entry saw. */
        fun record(probe: EntryProbe) {
            probes[probe.id] = probe
        }
    }

    /**
     * A scene that renders every entry of the stack at the same time.
     *
     * The production scene strategy composes the top entry only; a test about two
     * entries needs both of them composed, or it measures one entry twice.
     */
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

    /**
     * Mounts the production decorators over a two-entry stack and reports what each
     * entry saw.
     */
    private fun mountTwoEntries(): Pair<NavBackStack<ProbeRoute>, ProbeSink> {
        val backStack = NavBackStack(ProbeRoute("first"), ProbeRoute("second"))
        return backStack to ProbeSink()
    }

    @Test
    fun `two entries of the same route type own different view model stores`() =
        runIsolatedComposeTest {
            val (backStack, probes) = mountTwoEntries()

            setContent {
                CompositionLocalProvider(LocalViewModelStoreOwner provides TestViewModelStoreOwner()) {
                    NavDisplay(
                        backStack = backStack,
                        entryDecorators = rememberAppEntryDecorators(),
                        sceneStrategies = listOf(AllEntriesSceneStrategy()),
                        entryProvider =
                            entryProvider {
                                entry<ProbeRoute>(clazzContentKey = { "probe:${it.id}" }) { route ->
                                    ProbeEntry(route, probes)
                                }
                            },
                    )
                }
            }
            waitForIdle()

            assertEquals(
                setOf("first", "second"),
                probes.ids,
                "both entries must compose for the isolation to be measurable",
            )
            assertNotSame(
                probes["first"].store,
                probes["second"].store,
                "two live entries of the same route type shared a ViewModel store — " +
                    "the second screen would reuse the first one's ViewModel",
            )
            assertNotSame(
                probes["first"].viewModel,
                probes["second"].viewModel,
                "two live entries shared one ViewModel instance",
            )
            assertEquals(
                "first",
                probes["first"].viewModel.id,
                "the first entry's ViewModel must carry the first entry's argument",
            )
            assertEquals(
                "second",
                probes["second"].viewModel.id,
                "the second entry's ViewModel must carry the second entry's argument",
            )
            assertTextDisplayed("probe first")
            assertTextDisplayed("probe second")
        }

    @Test
    fun `removing one entry clears only that entry's view model`() =
        runIsolatedComposeTest {
            val (backStack, probes) = mountTwoEntries()

            setContent {
                CompositionLocalProvider(LocalViewModelStoreOwner provides TestViewModelStoreOwner()) {
                    NavDisplay(
                        backStack = backStack,
                        entryDecorators = rememberAppEntryDecorators(),
                        sceneStrategies = listOf(AllEntriesSceneStrategy()),
                        entryProvider =
                            entryProvider {
                                entry<ProbeRoute>(clazzContentKey = { "probe:${it.id}" }) { route ->
                                    ProbeEntry(route, probes)
                                }
                            },
                    )
                }
            }
            waitForIdle()

            val removed = probes["second"]
            val kept = probes["first"]

            // The entry leaves the stack: the display stops drawing it, and the store
            // the decorator gave it is released with it.
            backStack.remove(ProbeRoute("second"))
            waitForIdle()

            assertTrue(
                removed.viewModel.cleared,
                "the removed entry's ViewModel was not cleared — its store outlived the entry",
            )
            assertFalse(
                kept.viewModel.cleared,
                "the surviving entry's ViewModel was cleared — removing one entry " +
                    "released a sibling's store",
            )
            assertEquals(
                "first",
                kept.viewModel.id,
                "the surviving ViewModel must still be the one the surviving entry owns",
            )
            // The surviving entry's store still holds its ViewModel: resolving it
            // again from that store gives the very same instance.
            val resolvedAgain =
                ViewModelProvider.create(kept.store, probeFactory("first"))[ProbeViewModel::class]
            assertSame(
                kept.viewModel,
                resolvedAgain,
                "the surviving entry must still resolve its own ViewModel from its own store",
            )
            assertTextDisplayed("probe first")
        }

    /** The factory a probe entry resolves its ViewModel with. */
    private fun probeFactory(id: String): ViewModelProvider.Factory =
        object : ViewModelProvider.Factory {
            override fun <T : ViewModel> create(
                modelClass: KClass<T>,
                extras: CreationExtras,
            ): T = ProbeViewModel(id) as T
        }

    /**
     * The body of a probe entry: it resolves the ViewModel from the owner the
     * decorator provided, and reports both the store and the ViewModel it got.
     */
    @Composable
    private fun ProbeEntry(
        route: ProbeRoute,
        probes: ProbeSink,
    ) {
        val owner = requireNotNull(LocalViewModelStoreOwner.current)
        val factory = remember(route.id) { probeFactory(route.id) }
        val viewModel = remember { ViewModelProvider.create(owner, factory)[ProbeViewModel::class] }
        probes.record(EntryProbe(route.id, owner.viewModelStore, viewModel))
        Text("probe ${route.id}")
    }
}
