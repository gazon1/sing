package com.singularity.todo.feature.notes

import androidx.compose.runtime.remember
import androidx.compose.ui.test.ExperimentalTestApi
import com.mohamedrejeb.richeditor.model.RichTextState
import com.singularity.todo.core.ids.ProposalId
import com.singularity.todo.core.ids.ProposalItemId
import com.singularity.todo.core.text.Revisioned
import com.singularity.todo.core.ui.DraftUiState
import com.singularity.todo.core.ui.rich.EditorSession
import com.singularity.todo.core.ui.textfields.TextFieldFlush
import com.singularity.todo.core.ui.theme.SingularityTheme
import com.singularity.todo.feature.notes.presentation.nav.NotesPreviewWrapper
import com.singularity.todo.feature.notes.presentation.screen.NoteEditorScreenContent
import com.singularity.todo.feature.proposals.domain.model.AiProposal
import com.singularity.todo.feature.proposals.domain.model.NoteValue
import com.singularity.todo.feature.proposals.domain.model.ProposalItem
import com.singularity.todo.feature.proposals.domain.model.ProposalItemKind
import com.singularity.todo.feature.proposals.domain.model.ProposalItemStatus
import com.singularity.todo.feature.proposals.domain.model.ProposalSource
import com.singularity.todo.feature.proposals.domain.model.ProposalTargetKind
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.TestUsers
import com.singularity.todo.test.helpers.assertButtonEnabled
import com.singularity.todo.test.helpers.assertButtonNotEnabled
import com.singularity.todo.test.helpers.clickText
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import kotlinx.collections.immutable.persistentListOf
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The note editor's proposal cards while the editor is on its way out.
 *
 * A card that applies a change writes the same note row the editor's closing write
 * writes. The editor's write is the last one — a change applied after it would put
 * the note back to what the card said, and the text the user just wrote would be
 * gone. So the card closes with the editor, the way the title field and the
 * formatting bar close.
 *
 * @see NoteEditorClosingInputTest — the editor's own input in the same window.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("slow")
@Tag("slow:compose")
class NoteEditorClosingProposalTest {
    @Test
    fun the_card_cannot_apply_a_change_while_the_editor_closes() =
        runIsolatedComposeTest {
            val confirmed = mutableListOf<ProposalItemId>()
            val confirmedAll = mutableListOf<ProposalId>()

            setContent {
                Editor(
                    proposalsEnabled = false,
                    onConfirm = { confirmed += it },
                    onConfirmAll = { confirmedAll += it },
                )
            }

            waitForIdle()

            assertButtonNotEnabled("✓")
            assertButtonNotEnabled("Accept all")

            // A closed card is off: the click lands on it and nothing happens.
            clickText("✓")
            clickText("Accept all")
            waitForIdle()

            assertTrue(confirmed.isEmpty(), "a closed card applies no change")
            assertTrue(confirmedAll.isEmpty(), "a closed card applies no change")
        }

    @Test
    fun the_card_still_applies_a_change_while_the_editor_is_open() =
        runIsolatedComposeTest {
            val confirmed = mutableListOf<ProposalItemId>()
            val confirmedAll = mutableListOf<ProposalId>()

            setContent {
                Editor(
                    proposalsEnabled = true,
                    onConfirm = { confirmed += it },
                    onConfirmAll = { confirmedAll += it },
                )
            }

            waitForIdle()

            assertButtonEnabled("✓")
            assertButtonEnabled("Accept all")

            clickText("✓")
            waitForIdle()

            assertTrue(confirmed.isNotEmpty(), "an open card applies the change the user asked for")
        }
}

/** The note editor's content, with the closing state the test asks for. */
@androidx.compose.runtime.Composable
private fun Editor(
    proposalsEnabled: Boolean,
    onConfirm: (ProposalItemId) -> Unit,
    onConfirmAll: (ProposalId) -> Unit,
) {
    val draft =
        EditorState.Editing(
            id = "n1",
            title = Revisioned.initial("Roadmap"),
            html = Revisioned.initial("<p>Discuss the roadmap</p>"),
        )
    SingularityTheme {
        NotesPreviewWrapper {
            val richTextState =
                remember {
                    RichTextState().also { it.setHtml(draft.bodySource.text) }
                }
            val editorSession =
                remember(richTextState) {
                    EditorSession(
                        richTextState = richTextState,
                        lastDispatchedHtml = richTextState.toHtml(),
                        onBodyChange = { _, _ -> },
                        id = draft.id,
                    )
                }
            NoteEditorScreenContent(
                editorState = DraftUiState(draft = draft),
                session = editorSession,
                titleFlush = remember { TextFieldFlush() },
                onTitleChange = {},
                onSaveNow = {},
                onBack = {},
                pendingProposals = persistentListOf(theProposal()),
                proposalsEnabled = proposalsEnabled,
                onConfirmProposal = onConfirm,
                onConfirmAllProposals = onConfirmAll,
            )
        }
    }
}

/** One proposal with one waiting change: the AI's rewrite of the body. */
private fun theProposal(): AiProposal {
    val clock = FakeClock()
    val proposalId = ProposalId.fromString("prop-1")
    return AiProposal(
        id = proposalId,
        targetKind = ProposalTargetKind.Note,
        targetId = "n1",
        userId = TestUsers.DEFAULT,
        source = ProposalSource.Detail,
        createdAt = clock.now(),
        updatedAt = clock.now(),
        items =
            listOf(
                ProposalItem(
                    id = ProposalItemId.fromString("item-1"),
                    proposalId = proposalId,
                    kind = ProposalItemKind.SetNoteField(NoteValue.Body("a shorter body")),
                    targetId = "n1",
                    humanSummary = "Rewrite the body",
                    status = ProposalItemStatus.Pending,
                    fingerprint = "note-body-1",
                ),
            ),
    )
}
