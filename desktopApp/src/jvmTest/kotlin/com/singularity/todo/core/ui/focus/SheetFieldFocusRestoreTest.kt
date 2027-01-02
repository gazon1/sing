package com.singularity.todo.core.ui.focus

import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.performClick
import com.singularity.todo.feature.tasks.presentation.components.TaskEditorSheetHost
import com.singularity.todo.feature.tasks.presentation.components.detail.TaskEditorEstimateSheet
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The fields a sheet draws are restore targets, the same as the fields the
 * screen under the sheet draws.
 *
 * A sheet is a screen of its own: it has fields of its own, and a field that
 * owns the keyboard is a field the palette can be opened over. The palette
 * gives the focus back to the field it was opened from — and a field it does
 * not know about is a field the focus cannot go back to.
 *
 * The sheet is composed in a window of its own on the Desktop, and the window
 * that holds the focus is the sheet's: the palette cannot be closed while the
 * sheet is up. So the hand-back itself cannot be watched through the palette
 * on the Desktop, and what is watched here is the thing the hand-back is made
 * of — the field in the sheet is a target, and the target is that field.
 */
@OptIn(ExperimentalTestApi::class, ExperimentalMaterial3Api::class)
@Tag("slow")
@Tag("slow:compose")
class SheetFieldFocusRestoreTest {
    @Test
    @DisplayName("a field in a sheet is a target the focus can go back to")
    fun a_field_in_a_sheet_is_a_target_the_focus_can_go_back_to() =
        runIsolatedComposeTest {
            val registry = FocusRestoreRegistry()

            setContent {
                CompositionLocalProvider(LocalFocusRestoreRegistry provides registry) {
                    TaskEditorSheetHost(title = "Estimate", onClose = {}) {
                        TaskEditorEstimateSheet(selected = null, onSelect = {})
                    }
                }
            }

            // The sheet's own field: the one that writes a custom estimate.
            val field = onAllNodes(hasSetTextAction())[0]
            field.performClick()
            waitForIdle()

            // The field is a target the palette can give the focus back to.
            // A field the registry does not know about is a field the focus
            // goes to the floor when the palette closes.
            val target = registry.lastFocused
            assertNotNull(target, "the field in the sheet is not registered as a restore target")

            // And the target is that field and not a node that only looks like
            // it: asking the target for the focus gives the focus to the
            // field the person was typing in.
            target!!.requester.requestFocus()
            waitForIdle()
            assertTrue(
                onAllNodes(hasSetTextAction() and isFocused()).fetchSemanticsNodes().isNotEmpty(),
                "the restore target is not the field in the sheet",
            )
        }
}
