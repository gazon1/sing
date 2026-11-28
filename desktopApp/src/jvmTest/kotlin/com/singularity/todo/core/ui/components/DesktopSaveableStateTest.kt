package com.singularity.todo.core.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What `rememberSaveable` does on the desktop.
 *
 * ## What this pins
 *
 * Three separate facts, kept apart on purpose — an earlier ADR and the nav
 * KDoc collapsed them into "the desktop has no saved state", which was wrong.
 *
 * 1. **Availability.** The desktop window *does* get a saved-state registry: the
 *    skiko platform composition locals provide a
 *    `DisposableSaveableStateRegistry`
 *    (`androidx/compose/ui/platform/CompositionLocals.skiko.kt`), so
 *    `LocalSaveableStateRegistry.current` is not null.
 * 2. **Saving.** That registry works: `rememberSaveable` registers its value and
 *    `performSave()` returns it. The registry is backed by
 *    `androidx.savedstate:savedstate-desktop`, which is a real implementation
 *    (`savedstate-compose-desktop` is not the empty stub the old ADR called it).
 * 3. **Persistence.** Nothing in the desktop app drives a save-and-restore
 *    cycle. The AWT layer exposes `saveState()`/`savedState`, but the `Window`
 *    composable the app uses never wires them, so the saved values are dropped
 *    when the composition goes away. A saveable value therefore does not outlive
 *    the composition it was created in, and nothing at all survives a desktop
 *    restart except what was persisted.
 *
 * The test harness and the application window share the provider: the window
 * reaches it through `Window` → `ComposeWindow` → `ComposePanel` →
 * `ComposeContainer` → `ComposeScene` → `ProvidePlatformCompositionLocals`, and so
 * does the test composition. The assertion on the registry's own class below is what
 * keeps that claim honest — if the harness ever stopped using the platform registry,
 * this test would fail rather than quietly keep describing the app.
 *
 * That is the desktop boundary the state inventory
 * (`docs/architecture/state-restoration.md`) states: the domain data and the
 * drafts survive a restart, the rest does not.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("slow")
@Tag("slow:compose")
class DesktopSaveableStateTest {
    @Test
    fun `the desktop provides a saved state registry, and nothing restores into it`() =
        runIsolatedComposeTest {
            var registry: SaveableStateRegistry? = null
            var mounted by mutableStateOf(true)
            // The user raises the value once. The flag lives in the test, not in
            // the composition, so the rebuilt composition does not raise it again
            // behind the test's back.
            var raised by mutableStateOf(false)
            var value by mutableStateOf("initial")

            setContent {
                registry = LocalSaveableStateRegistry.current
                if (mounted) {
                    SaveableValue(
                        raised = raised,
                        onRaised = { raised = true },
                        onValue = { value = it },
                    )
                }
            }
            waitForIdle()

            // The user changed the value. That the value is "changed" also says
            // the composition ran, so the registry read below is a real read.
            assertEquals("changed", value, "the saveable value was not raised")

            val missing = "the desktop runtime has no saved-state registry"
            val desktopRegistry = requireNotNull(registry) { missing }

            // The registry is the platform's own, not a test-local provider: this is
            // the same object the application window gets, because the window reaches
            // the provider through ComposeWindow → ComposePanel → ComposeContainer →
            // ComposeScene → ProvidePlatformCompositionLocals.
            assertEquals(
                "DisposableSaveableStateRegistry",
                desktopRegistry::class.simpleName,
                "the desktop registry is not the platform one — the test harness and the " +
                    "application window do not share the provider, and the desktop " +
                    "boundary in the state inventory cannot be read off this test",
            )

            // The registry is functional: the value is saved into it.
            assertTrue(
                desktopRegistry.performSave().isNotEmpty(),
                "the saveable value was not saved into the desktop registry",
            )

            // The composition is rebuilt the way the platform rebuilds it: the
            // old one is gone, and a new one is built. Nothing in the desktop
            // app drives a save-and-restore cycle in between, so the value does
            // not come back — on the desktop, `rememberSaveable` is a plain
            // `remember` in practice.
            mounted = false
            waitForIdle()
            mounted = true
            waitForIdle()

            assertEquals(
                "initial",
                value,
                "the saveable value came back on the desktop — something now restores " +
                    "into the desktop registry, and the desktop boundary in the state " +
                    "inventory is wider than it says",
            )
        }

    /** A saveable value the test can read, and raise once. */
    @Composable
    private fun SaveableValue(
        raised: Boolean,
        onRaised: () -> Unit,
        onValue: (String) -> Unit,
    ) {
        var saved by rememberSaveable { mutableStateOf("initial") }
        val current = saved
        SideEffect { onValue(current) }
        LaunchedEffect(Unit) {
            if (!raised) {
                saved = "changed"
                onRaised()
            }
        }
    }
}
