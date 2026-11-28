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
 * The sheet state the task editor keeps survives a configuration change.
 *
 * ## What this pins
 *
 * The task detail and the task create screen open their editor sheets through
 * [rememberDialogState] — `TaskDetailContent.kt:169`, `TaskCreateScreen.kt:99` —
 * and that holder used to be a plain `remember`, so a rotation closed the sheet
 * the user was working in. The two sheet flags on the same screen
 * (`TaskDetailContent.kt:160` and `:168`) are `rememberSaveable`, and they
 * survived.
 *
 * The test drives the real holder against a real saved-state registry and
 * rebuilds the composition the way a rotation does: the composition is thrown
 * away, and a new one is built from what was saved.
 *
 * The sheet type here is a sealed interface of data objects, the shape the task
 * editor's sheets have (`TaskEditorSheet`): the holder saves the sheet by the
 * name of its class, and a sheet that is not an object — one that carries a
 * payload — cannot be decoded and comes back as no sheet at all.
 *
 * The third case is the one the name alone cannot catch: a saved name that
 * resolves to a class of *another* sheet hierarchy. The class exists, the name
 * is a name of a sheet all the same, and the holder must still refuse it.
 *
 * ## Why the registry is the test's own
 *
 * `StateRestorationTester` cannot do this on the desktop: its save and restore
 * step is a `TODO` on this platform, and the desktop test framework provides no
 * saved-state registry of its own. The registry is a public API of the runtime,
 * and a test that owns one gets the real thing: the same `consumeRestored` the
 * screen relies on, and the same `performSave` a rotation performs.
 *
 * @see rememberDialogState
 * @see TaskOptionalPropertyRestorationTest
 */
@OptIn(ExperimentalTestApi::class)
@Tag("slow")
@Tag("slow:compose")
class DialogStateRestorationTest {
    @Test
    fun `the open sheet comes back after the composition is rebuilt`() =
        runIsolatedComposeTest {
            var registry by
                mutableStateOf(SaveableStateRegistry(restoredValues = null, canBeSaved = { true }))
            var mounted by mutableStateOf(true)
            // The user opens the sheet once. The flag lives in the test, not in
            // the composition, so the rebuilt composition does not open it again
            // behind the test's back.
            var opened by mutableStateOf(false)
            var active: Sheet? = null
            var saveableFlag: Boolean? = null

            setContent {
                CompositionLocalProvider(LocalSaveableStateRegistry provides registry) {
                    if (mounted) {
                        SheetAndFlag(
                            sheet = Sheet.Recurrence,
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

            assertEquals(Sheet.Recurrence, active, "the sheet did not open")
            assertEquals(true, saveableFlag, "the saveable flag was not raised")

            // What a rotation hands to the next composition.
            val saved = registry.performSave()
            assertTrue(saved.isNotEmpty(), "the sheet was not saved")

            // The composition is rebuilt from nothing, the way a rotation rebuilds
            // it: the old one is gone before the new one is built, so the holder
            // is created again and has to ask the registry for its value.
            mounted = false
            waitForIdle()
            registry = SaveableStateRegistry(restoredValues = saved, canBeSaved = { true })
            mounted = true
            waitForIdle()

            assertEquals(
                Sheet.Recurrence,
                active,
                "the open sheet did not come back — the holder saves itself now",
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

    @Test
    fun `a sheet this build cannot decode comes back as no sheet`() =
        runIsolatedComposeTest {
            var registry by
                mutableStateOf(SaveableStateRegistry(restoredValues = null, canBeSaved = { true }))
            var mounted by mutableStateOf(true)
            var opened by mutableStateOf(false)
            var active: Sheet? = null

            setContent {
                CompositionLocalProvider(LocalSaveableStateRegistry provides registry) {
                    if (mounted) {
                        SheetAndFlag(
                            sheet = Sheet.Copy("recurrence"),
                            opened = opened,
                            onOpened = { opened = true },
                            onState = { sheet, _ -> active = sheet },
                        )
                    }
                }
            }
            waitForIdle()

            assertEquals(Sheet.Copy("recurrence"), active, "the sheet did not open")

            val saved = registry.performSave()

            mounted = false
            waitForIdle()
            registry = SaveableStateRegistry(restoredValues = saved, canBeSaved = { true })
            mounted = true
            waitForIdle()

            // A sheet that carries a payload cannot be rebuilt from a name, and
            // a holder that cannot decode its sheet shows no sheet — it does not
            // throw, and it does not show a sheet with an empty payload.
            assertNull(
                active,
                "the sheet came back, but its payload could not have been rebuilt",
            )
        }

    @Test
    fun `a sheet of another hierarchy comes back as no sheet`() =
        runIsolatedComposeTest {
            var registry by
                mutableStateOf(SaveableStateRegistry(restoredValues = null, canBeSaved = { true }))
            var mounted by mutableStateOf(true)
            var opened by mutableStateOf(false)
            var active: Sheet? = null

            setContent {
                CompositionLocalProvider(LocalSaveableStateRegistry provides registry) {
                    if (mounted) {
                        SheetOnly(
                            sheet = Sheet.Recurrence,
                            opened = opened,
                            onOpened = { opened = true },
                            onState = { sheet -> active = sheet },
                        )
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
            assertEquals(Sheet.Recurrence, active, "the open sheet did not come back")

            // The saved value now names a sheet of another hierarchy: the class
            // exists, it is a sheet all the same, and the name is a name of a
            // sheet. The holder still has to refuse it, the way it refuses a
            // name it cannot decode — the type it expects is checked, not
            // assumed.
            mounted = false
            waitForIdle()
            registry =
                SaveableStateRegistry(
                    restoredValues = mapOf(saved.keys.first() to listOf(OtherSheet.Recurrence::class.java.name)),
                    canBeSaved = { true },
                )
            mounted = true
            waitForIdle()

            assertNull(
                active,
                "a sheet of another hierarchy came back — the holder did not check the hierarchy",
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
        sheet: Sheet,
        opened: Boolean,
        onOpened: () -> Unit,
        onState: (sheet: Sheet?, flag: Boolean) -> Unit,
    ) {
        val sheets = rememberDialogState<Sheet>()
        var flag by rememberSaveable { mutableStateOf(false) }
        // Read in the composition, so the composition observes both holders.
        val active = sheets.active
        val currentFlag = flag
        SideEffect { onState(active, currentFlag) }
        LaunchedEffect(Unit) {
            if (!opened) {
                sheets.show(sheet)
                flag = true
                onOpened()
            }
        }
    }

    /**
     * A sheet holder on its own: the sheet is opened once, and the holder
     * reports what it holds on every composition.
     */
    @Composable
    private fun SheetOnly(
        sheet: Sheet,
        opened: Boolean,
        onOpened: () -> Unit,
        onState: (sheet: Sheet?) -> Unit,
    ) {
        val sheets = rememberDialogState<Sheet>()
        // Read in the composition, so the composition observes the holder.
        val active = sheets.active
        SideEffect { onState(active) }
        LaunchedEffect(Unit) {
            if (!opened) {
                sheets.show(sheet)
                onOpened()
            }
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
}
