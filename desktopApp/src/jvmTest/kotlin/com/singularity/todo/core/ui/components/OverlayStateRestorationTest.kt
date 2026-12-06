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
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The overlay holder keeps its sheet across a configuration change, and keeps
 * its promises about the rest.
 *
 * ## What this pins
 *
 * Four things are pinned:
 *
 * - a sheet that is an object comes back;
 * - a sheet that carries a payload cannot be rebuilt from a name, so it comes
 *   back as no sheet;
 * - a name that resolves to a sheet of *another* hierarchy comes back as no
 *   sheet: the class exists, the name is a name of a sheet all the same, and
 *   the holder still has to refuse it;
 * - a name this build does not know at all comes back as no sheet, and the
 *   holder does not throw while it says so.
 *
 * The harness is a real saved-state registry, and a composition that is thrown
 * away and built again the way a rotation does it.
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
    fun `a sheet of another hierarchy comes back as no sheet`() {
        var registry by mutableStateOf(SaveableStateRegistry(restoredValues = null, canBeSaved = { true }))
        var mounted by mutableStateOf(true)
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
                                current.show(Sheet.Recurrence)
                                opened = true
                            }
                        }
                    }
                }
            }
            waitForIdle()

            val saved = registry.performSave()
            assertEquals(1, saved.size, "the sheet was not saved")

            // The control: this holder restores the sheet it saved. Without it
            // the case below would pass for the wrong reason — a registry that
            // restores nothing at all.
            mounted = false
            waitForIdle()
            registry = SaveableStateRegistry(restoredValues = saved, canBeSaved = { true })
            mounted = true
            waitForIdle()
            assertEquals(Sheet.Recurrence, overlay?.sheet, "the open sheet did not come back")

            // The saved value now names a sheet of another hierarchy: the class
            // exists, it is a sheet all the same, and the name is a name of a
            // sheet. The holder still has to refuse it, the way it refuses a
            // name it cannot decode — the type it expects is checked, not
            // assumed.
            mounted = false
            waitForIdle()
            registry =
                SaveableStateRegistry(
                    restoredValues =
                        mapOf(
                            saved.keys.first() to
                                listOf(OtherSheet.Recurrence::class.java.name),
                        ),
                    canBeSaved = { true },
                )
            mounted = true
            waitForIdle()

            assertNull(
                overlay?.sheet,
                "a sheet of another hierarchy came back — the holder did not check the hierarchy",
            )
        }
    }

    @Test
    fun `a name this build does not know comes back as no sheet`() {
        var registry by mutableStateOf(SaveableStateRegistry(restoredValues = null, canBeSaved = { true }))
        var mounted by mutableStateOf(true)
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
                                current.show(Sheet.Recurrence)
                                opened = true
                            }
                        }
                    }
                }
            }
            waitForIdle()

            val saved = registry.performSave()
            assertEquals(1, saved.size, "the sheet was not saved")

            // The saved value now names a class this build does not have: a
            // sheet that was renamed away, or one that belongs to a build the
            // person never installed. The holder has to say "no sheet", and it
            // has to say it without throwing while it says it.
            mounted = false
            waitForIdle()
            registry =
                SaveableStateRegistry(
                    restoredValues =
                        mapOf(
                            saved.keys.first() to
                                listOf(UNKNOWN_SHEET_NAME),
                        ),
                    canBeSaved = { true },
                )
            mounted = true
            waitForIdle()

            assertNull(
                overlay?.sheet,
                "a name this build does not know came back as a sheet",
            )
        }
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

    /**
     * Another sheet hierarchy — a sheet of this one exists, and its name is a
     * name of a sheet all the same, but it is not a [Sheet].
     */
    private sealed interface OtherSheet {
        data object Recurrence : OtherSheet
    }

    private companion object {
        /**
         * The name of a sheet this build does not have.
         *
         * A name of a class that is not on the classpath at all: the sheet it
         * named was renamed away, or it belongs to a build the person never
         * installed.
         */
        const val UNKNOWN_SHEET_NAME = "com.singularity.todo.core.ui.components.SheetThisBuildDoesNotHave"
    }
}
