package com.singularity.todo.core.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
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
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The sheet state the task editor keeps does not survive a configuration change.
 *
 * ## What this pins
 *
 * The task detail and the task create screen open their editor sheets through
 * [rememberDialogState] — `TaskDetailContent.kt:169`, `TaskCreateScreen.kt:99` —
 * and that holder is a plain `remember`, so a rotation closes the sheet the user
 * is working in. The two sheet flags on the same screen (`TaskDetailContent.kt:160`
 * and `:168`) are `rememberSaveable`, and they survive.
 *
 * The test drives the real holder against a real saved-state registry and
 * rebuilds the composition the way a rotation does: the composition is thrown
 * away, and a new one is built from what was saved.
 *
 * ## Why the registry is the test's own
 *
 * `StateRestorationTester` cannot do this on the desktop: its save and restore
 * step is a `TODO` on this platform, and the desktop test framework provides no
 * saved-state registry of its own. The registry is a public API of the runtime,
 * and a test that owns one gets the real thing: the same `consumeRestored` the
 * screen relies on, and the same `performSave` a rotation performs.
 *
 * ## What a fixed holder changes here
 *
 * When the holder learns to save itself, the sheet comes back and the first
 * assertion below fails. That is the signal that the gap is closed; the test
 * then asserts the sheet is back instead. Until then this file is the
 * reproducer the follow-up issue points at.
 *
 * @see rememberDialogState
 * @see TaskOptionalPropertyRestorationTest
 */
@OptIn(ExperimentalTestApi::class)
@Tag("slow")
@Tag("slow:compose")
class DialogStateRestorationTest {
    @Test
    fun `the open sheet is gone after the composition is rebuilt`() =
        runIsolatedComposeTest {
            var registry by
                mutableStateOf(SaveableStateRegistry(restoredValues = null, canBeSaved = { true }))
            var mounted by mutableStateOf(true)
            // The user opens the sheet once. The flag lives in the test, not in
            // the composition, so the rebuilt composition does not open it again
            // behind the test's back.
            var opened by mutableStateOf(false)
            var active: String? = null
            var saveableFlag: Boolean? = null

            setContent {
                CompositionLocalProvider(LocalSaveableStateRegistry provides registry) {
                    if (mounted) {
                        SheetAndFlag(
                            opened = opened,
                            onOpened = { opened = true },
                            onState = { sheet, flag ->
                                active = sheet
                                saveableFlag = flag
                            },
                        )
                    }
                }
            }
            waitForIdle()

            assertEquals("Recurrence", active, "the sheet did not open")
            assertEquals(true, saveableFlag, "the saveable flag was not raised")

            // What a rotation hands to the next composition.
            val saved = registry.performSave()
            assertTrue(saved.isNotEmpty(), "the saveable flag was not saved")

            // The composition is rebuilt from nothing, the way a rotation rebuilds
            // it: the old one is gone before the new one is built, so the holder
            // is created again and has to ask the registry for its value.
            mounted = false
            waitForIdle()
            registry = SaveableStateRegistry(restoredValues = saved, canBeSaved = { true })
            mounted = true
            waitForIdle()

            // The gap: the sheet is gone, because the holder never saved itself.
            assertNull(
                active,
                "the open sheet came back — the holder saves itself now, and this " +
                    "reproducer has to assert the opposite",
            )
            // The control: the saveable flag next to it came back. Without this
            // the test would pass for the wrong reason — a broken registry
            // restores nothing at all.
            assertEquals(
                true,
                saveableFlag,
                "the saveable flag did not come back, so the registry restores nothing",
            )
        }

    /**
     * A sheet holder and a saveable flag, side by side.
     *
     * The sheet is opened once — the [opened] flag says whether that already
     * happened — and the flag is raised with it, so the test has something the
     * registry can save.
     */
    @Composable
    private fun SheetAndFlag(
        opened: Boolean,
        onOpened: () -> Unit,
        onState: (sheet: String?, flag: Boolean) -> Unit,
    ) {
        val sheets = rememberDialogState<String>()
        var flag by rememberSaveable { mutableStateOf(false) }
        // Read in the composition, so the composition observes both holders.
        val active = sheets.active
        val currentFlag = flag
        SideEffect { onState(active, currentFlag) }
        LaunchedEffect(Unit) {
            if (!opened) {
                sheets.show("Recurrence")
                flag = true
                onOpened()
            }
        }
    }
}
