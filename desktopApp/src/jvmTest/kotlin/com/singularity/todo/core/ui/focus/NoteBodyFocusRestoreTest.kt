package com.singularity.todo.core.ui.focus

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.performClick
import com.singularity.todo.core.text.Revisioned
import com.singularity.todo.core.ui.DraftUiState
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.core.ui.rich.rememberRichTextSession
import com.singularity.todo.core.ui.textfields.TextFieldFlush
import com.singularity.todo.core.ui.theme.SingularityTheme
import com.singularity.todo.feature.notes.EditorState
import com.singularity.todo.feature.notes.presentation.nav.NotesPreviewWrapper
import com.singularity.todo.feature.notes.presentation.screen.NoteEditorScreenContent
import com.singularity.todo.test.helpers.awaitTag
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The body of a note is a restore target, the same as the fields of the task
 * screen.
 *
 * The body owns the keyboard while the caret is in it, and the palette is
 * allowed to open over it. A field the registry does not know about is a field
 * the focus cannot go back to: the palette would give the focus to the shell's
 * own control instead of to the field the person was typing in.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("slow")
@Tag("slow:compose")
class NoteBodyFocusRestoreTest {
    @Test
    @DisplayName("the body of a note is a target the focus can go back to")
    fun the_body_of_a_note_is_a_target_the_focus_can_go_back_to() =
        runIsolatedComposeTest {
            val registry = FocusRestoreRegistry()

            setContent {
                val draft =
                    EditorState.Editing(
                        id = "n1",
                        title = Revisioned.initial("Roadmap"),
                        html = Revisioned.initial("<p>The roadmap</p>"),
                    )
                SingularityTheme {
                    NotesPreviewWrapper {
                        CompositionLocalProvider(LocalFocusRestoreRegistry provides registry) {
                            val session =
                                rememberRichTextSession(
                                    key = draft.id,
                                    initialHtml = draft.bodySource.text,
                                ) { }
                            NoteEditorScreenContent(
                                editorState = DraftUiState(draft = draft),
                                session = session,
                                titleFlush = remember { TextFieldFlush() },
                                onTitleChange = {},
                                onSaveNow = {},
                                onBack = {},
                            )
                        }
                    }
                }
            }
            waitForIdle()

            // The caret goes into the body: the body is a field like any other.
            awaitTag(TestTags.NOTE_EDITOR_BODY).performClick()
            waitForIdle()

            // The body is a target the palette can give the focus back to.
            val target = registry.lastFocused
            assertNotNull(target, "the body of the note is not registered as a restore target")

            // And the target is the body and not a node that only looks like
            // it: asking the target for the focus gives the focus to the body
            // the person was typing in.
            target!!.requester.requestFocus()
            waitForIdle()
            assertTrue(
                onAllNodes(hasTestTag(TestTags.NOTE_EDITOR_BODY) and isFocused())
                    .fetchSemanticsNodes()
                    .isNotEmpty(),
                "the restore target is not the body of the note",
            )
        }
}
