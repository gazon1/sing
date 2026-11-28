package com.singularity.todo.core.ui.components

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The overlay holder keeps its sheet across a configuration change, and keeps
 * its promises about the rest.
 *
 * ## What this pins
 *
 * [rememberOverlayState] has its own saver — it is not the same object as
 * [rememberDialogState]'s — so the restoration needs its own test: the two
 * savers are near-identical now, and nothing but a test keeps them that way.
 *
 * Three things are pinned:
 *
 * - a sheet that is an object comes back;
 * - a sheet that carries a payload cannot be rebuilt from a name, so it comes
 *   back as no sheet;
 * - the overflow menu is not restored: a menu that was open when the screen
 *   went away is not a menu the user came back to.
 *
 * The harness is the one from [DialogStateRestorationTest]: a real saved-state
 * registry, and a composition that is thrown away and built again the way a
 * rotation does it.
 *
 * @see rememberOverlayState
 */
@OptIn(ExperimentalTestApi::class)
@Tag("slow")
@Tag("slow:compose")
class OverlayStateRestorationTest {
    @Test
    fun `the open sheet comes back after the composition is rebuilt`() {
        var savedEntries = 0

        restoreAfterRebuild(
            open = { it.show(Sheet.Recurrence) },
            verify = { overlay, saved ->
                savedEntries = saved
                assertTrue(savedEntries > 0, "the sheet was not saved")
                assertEquals(
                    Sheet.Recurrence,
                    overlay.sheet,
                    "the open sheet did not come back — the holder saves itself now",
                )
            },
        )
    }

    @Test
    fun `a sheet this build cannot decode comes back as no sheet`() {
        restoreAfterRebuild(
            open = { it.show(Sheet.Copy("recurrence")) },
            verify = { overlay, _ ->
                assertNull(
                    overlay.sheet,
                    "the sheet came back, but its payload could not have been rebuilt",
                )
            },
        )
    }

    @Test
    fun `the overflow menu stays closed after the composition is rebuilt`() {
        restoreAfterRebuild(
            open = { it.toggleOverflow() },
            verify = { overlay, _ ->
                assertFalse(
                    overlay.isOverflowOpen,
                    "the overflow menu came back — a menu that was open is not a menu the user came back to",
                )
                assertNull(overlay.sheet, "the overflow menu left a sheet behind")
            },
        )
    }

    /**
     * Opens the overlay, rebuilds the composition from what was saved, and hands
     * the rebuilt holder to [verify] together with the number of entries the
     * registry saved.
     *
     * The verification runs inside the mount: the holder is a value of the
     * composition, and a composition that is gone cannot be inspected.
     */
    private fun restoreAfterRebuild(
        open: (OverlayState<Sheet>) -> Unit,
        verify: (overlay: OverlayState<Sheet>, savedEntries: Int) -> Unit,
    ) {
        var registry by
            mutableStateOf(SaveableStateRegistry(restoredValues = null, canBeSaved = { true }))
        var mounted by mutableStateOf(true)
        // The user opens the overlay once. The flag lives in the test, not in
        // the composition, so the rebuilt composition does not open it again
        // behind the test's back.
        var opened by mutableStateOf(false)
        var overlay: OverlayState<Sheet>? = null

        runIsolatedComposeTest {
            setContent {
                CompositionLocalProvider(LocalSaveableStateRegistry provides registry) {
                    if (mounted) {
                        val current = rememberOverlayState<Sheet>()
                        SideEffect { overlay = current }
                        LaunchedEffect(Unit) {
                            if (!opened) {
                                open(current)
                                opened = true
                            }
                        }
                    }
                }
            }
            waitForIdle()

            // What a rotation hands to the next composition.
            val saved = registry.performSave()

            // The composition is rebuilt from nothing, the way a rotation
            // rebuilds it: the old one is gone before the new one is built, so
            // the holder is created again and has to ask the registry for its
            // value.
            mounted = false
            waitForIdle()
            registry = SaveableStateRegistry(restoredValues = saved, canBeSaved = { true })
            mounted = true
            waitForIdle()

            verify(requireNotNull(overlay), saved.size)
        }
    }

    /**
     * The sheets a screen opens, in the shape the task editor has them: a
     * sealed interface of objects, plus one that carries a payload.
     */
    private sealed interface Sheet {
        data object Recurrence : Sheet

        data class Copy(val rule: String) : Sheet
    }
}
