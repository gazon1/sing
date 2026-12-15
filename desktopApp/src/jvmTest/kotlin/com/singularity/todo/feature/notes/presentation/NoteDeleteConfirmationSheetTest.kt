@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.singularity.todo.feature.notes.presentation

import com.singularity.todo.feature.notes.presentation.screen.NoteDeleteConfirmationSheet
import com.singularity.todo.test.helpers.assertTextDisplayed
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import org.junit.jupiter.api.Tag
import java.util.Locale
import kotlin.test.Test

/**
 * The note deletion confirmation says, in words, that the action cannot be
 * taken back.
 *
 * The question and the buttons were words of the bundle, but the line between
 * them was an English sentence written in the screen — so a Russian reader saw
 * "Удалить заметку?" above "This action cannot be undone." The warning is now
 * the one sentence every destructive confirmation in the app says, and it is
 * said in the app's language.
 */
@Tag("fast")
class NoteDeleteConfirmationSheetTest {
    @Test
    fun `the confirmation warns that the action cannot be undone`() =
        runIsolatedComposeTest {
            setContent {
                NoteDeleteConfirmationSheet(onConfirm = {}, onDismiss = {})
            }

            assertTextDisplayed("This action cannot be undone.")
        }

    @Test
    fun `the warning is in the app's language`() =
        runIsolatedComposeTest(locale = Locale.forLanguageTag("ru")) {
            setContent {
                NoteDeleteConfirmationSheet(onConfirm = {}, onDismiss = {})
            }

            assertTextDisplayed("Это действие нельзя отменить.")
        }
}
