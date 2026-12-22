@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.feature.notes.presentation.viewmodel

import com.singularity.todo.core.ids.ProposalId
import com.singularity.todo.core.ids.ProposalItemId
import com.singularity.todo.feature.notes.Note
import com.singularity.todo.feature.notes.NoteId
import com.singularity.todo.feature.notes.NotesUiEvent
import com.singularity.todo.feature.projects.domain.port.ProjectsRepository
import com.singularity.todo.feature.projects.domain.usecase.DeleteProjectUseCase
import com.singularity.todo.feature.proposals.domain.model.AiProposal
import com.singularity.todo.feature.proposals.domain.model.NoteValue
import com.singularity.todo.feature.proposals.domain.model.ProposalItem
import com.singularity.todo.feature.proposals.domain.model.ProposalItemKind
import com.singularity.todo.feature.proposals.domain.model.ProposalItemStatus
import com.singularity.todo.feature.proposals.domain.model.ProposalSource
import com.singularity.todo.feature.proposals.domain.model.ProposalTargetKind
import com.singularity.todo.feature.proposals.domain.model.TaskValue
import com.singularity.todo.feature.proposals.domain.usecase.ApplyProposalItemUseCase
import com.singularity.todo.feature.proposals.domain.usecase.EditProposalItemUseCase
import com.singularity.todo.feature.proposals.domain.usecase.ProposalDispatch
import com.singularity.todo.feature.proposals.domain.usecase.ProposalPlanner
import com.singularity.todo.feature.tasks.domain.model.TaskPriority
import com.singularity.todo.test.fakes.FakeChecklistRepository
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakeNotesRepository
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import com.singularity.todo.test.fakes.FakeProjectsRepository
import com.singularity.todo.test.fakes.FakeProposalRepository
import com.singularity.todo.test.fakes.FakeTagsRepository
import com.singularity.todo.test.fakes.FakeTaskRepository
import com.singularity.todo.test.fakes.FakeTimeTrackingRepository
import com.singularity.todo.test.fakes.TestUsers
import com.singularity.todo.test.fakes.testReminderCleanup
import com.singularity.todo.test.helpers.TestVmContext
import com.singularity.todo.test.helpers.VmScope
import com.singularity.todo.test.helpers.testVm
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The note editor's proposal ViewModel.
 *
 * The note's own proposed changes, and the user's word on them.
 */
@Tag("fast")
class NoteProposalsViewModelTest {
    private val clock = FakeClock()

    // The fakes scope every read to their own current user, which defaults to
    // TestUsers.DEFAULT. Fixtures must be stamped with the same id or they seed
    // successfully and are then invisible to the code under test.
    private val user = TestUsers.DEFAULT
    private val noteId = NoteId.fromString("n1")
    private val proposalId = ProposalId.fromString("prop-1")

    private val proposals = FakeProposalRepository(clock)
    private val tasks = FakeTaskRepository()
    private val tags = FakeTagsRepository()
    private val checklist = FakeChecklistRepository()
    private val timeTracking = FakeTimeTrackingRepository(clock)
    private val notes = FakeNotesRepository()
    private val projects: ProjectsRepository = FakeProjectsRepository(FakeProfileAwareCurrentUser(user))
    private val deleteProject = DeleteProjectUseCase(projects, tasks)

    private val useCase =
        ApplyProposalItemUseCase(
            proposals = proposals,
            tasks = tasks,
            notes = notes,
            projects = projects,
            tags = tags,
            planner = ProposalPlanner(clock),
            dispatch =
                ProposalDispatch(
                    tasks,
                    tags,
                    checklist,
                    timeTracking,
                    notes,
                    projects,
                    deleteProject,
                    clock,
                    testReminderCleanup(),
                ),
        )

    /**
     * The ViewModel under test.
     *
     * Its scope is a child of the background scope: the collector it starts never
     * ends, and a collector on the test's own scope would keep the test from
     * finishing. The work the intents start still runs on the test scheduler.
     */
    private fun TestScope.viewModel(): TestVmContext<NoteProposalsViewModel, NoteProposalsUiState> =
        testVm(stateAccessor = { vm: NoteProposalsViewModel -> vm.state }, vmScope = VmScope.Background) { scope ->
            NoteProposalsViewModel(
                noteId = noteId,
                proposals = proposals,
                applyProposalItem = useCase,
                editProposalItem = EditProposalItemUseCase(proposals),
                currentUser = FakeProfileAwareCurrentUser(user),
                scope = scope,
            )
        }

    /**
     * The ViewModel under test, with a listener on its events.
     *
     * The listener is what the editor's notification stream is: the editor
     * collects these events and shows them as a notification.
     */
    private fun TestScope.viewModel(
        events: MutableList<NoteProposalsUiEvent>,
    ): TestVmContext<NoteProposalsViewModel, NoteProposalsUiState> =
        testVm(
            stateAccessor = { vm: NoteProposalsViewModel -> vm.state },
            vmScope = VmScope.Background,
            afterInit = { vm, bgScope ->
                bgScope.launch { vm.events.collect { events += it } }
            },
        ) { scope ->
            NoteProposalsViewModel(
                noteId = noteId,
                proposals = proposals,
                applyProposalItem = useCase,
                editProposalItem = EditProposalItemUseCase(proposals),
                currentUser = FakeProfileAwareCurrentUser(user),
                scope = scope,
            )
        }

    @Test
    fun `the proposed changes are shown`() =
        runTest {
            seedProposal()

            val ctx = viewModel()

            val state = ctx.state.value
            assertEquals(1, state.proposals.size, "the proposal is there")
            assertEquals(
                1,
                state.proposals
                    .first()
                    .pendingItems.size,
                "with its change",
            )
        }

    @Test
    fun `the user applies the change`() =
        runTest {
            val itemId = seedProposal()

            val ctx = viewModel()

            ctx.act { onIntent(NoteProposalsIntent.Confirm(itemId)) }

            val items = proposals.watchProposal(proposalId).first()!!.items
            assertEquals(ProposalItemStatus.Confirmed, items.first().status, "the change is applied")
        }

    @Test
    fun `the user turns the change down`() =
        runTest {
            val itemId = seedProposal()

            val ctx = viewModel()

            ctx.act { onIntent(NoteProposalsIntent.Reject(itemId, null)) }

            val items = proposals.watchProposal(proposalId).first()!!.items
            assertEquals(ProposalItemStatus.Rejected, items.first().status, "nothing is applied")
        }

    @Test
    fun `the reason the user typed is not kept here`() =
        runTest {
            val itemId = seedProposal()

            val ctx = viewModel()

            ctx.act { onIntent(NoteProposalsIntent.Reject(itemId, "the body is right already")) }

            val items = proposals.watchProposal(proposalId).first()!!.items
            assertNull(
                items.first().rejectionReason,
                "this editor has always dropped the reason the user typed",
            )
        }

    @Test
    fun `a decided change is no longer waiting`() =
        runTest {
            val itemId = seedProposal()

            val ctx = viewModel()

            ctx.act { onIntent(NoteProposalsIntent.Confirm(itemId)) }

            assertTrue(
                ctx.state.value.proposals
                    .isEmpty(),
                "the decided change is gone",
            )
        }

    @Test
    fun `a refused change keeps its reason next to it`() =
        runTest {
            // The value the user typed does not read, so the change is refused — and the
            // reason has to be visible. A refusal the user cannot see is a refusal the
            // user can only guess at.
            val itemId =
                seedProposal(
                    kind = ProposalItemKind.SetTaskField(TaskValue.Priority(TaskPriority.High)),
                )

            val ctx = viewModel()

            ctx.act { onIntent(NoteProposalsIntent.Edit(itemId, "whenever")) }

            val failure = ctx.state.value.failures[itemId]
            assertTrue(
                failure != null && failure.contains("whenever"),
                "the reason sits next to the change: ${ctx.state.value.failures}",
            )
        }

    @Test
    fun `a refused change is announced`() =
        runTest {
            // The note is not seeded, so the change cannot be applied — and the
            // failure is both kept next to the change and announced.
            val itemId = seedProposal(seedNote = false)

            val events = mutableListOf<NoteProposalsUiEvent>()
            val ctx = viewModel(events)

            ctx.act { onIntent(NoteProposalsIntent.Confirm(itemId)) }

            val announced = events.filterIsInstance<NoteProposalsUiEvent.ShowError>()
            assertTrue(
                announced.isNotEmpty(),
                "the failure is announced: $events",
            )
            assertEquals(
                ctx.state.value.failures[itemId],
                announced.first().message,
                "the announcement says what the reason next to the change says",
            )
        }

    @Test
    fun `a change that goes through leaves no reason behind`() =
        runTest {
            val itemId =
                seedProposal(
                    kind = ProposalItemKind.SetTaskField(TaskValue.Priority(TaskPriority.High)),
                )

            val ctx = viewModel()

            // A refused change leaves its reason behind; a change that goes through takes it away.
            ctx.act { onIntent(NoteProposalsIntent.Edit(itemId, "whenever")) }
            assertTrue(
                ctx.state.value.failures
                    .isNotEmpty(),
                "the refusal left its reason",
            )

            ctx.act { onIntent(NoteProposalsIntent.Edit(itemId, "high")) }

            assertTrue(
                ctx.state.value.failures
                    .isEmpty(),
                "there is nothing to explain: ${ctx.state.value.failures}",
            )
        }

    @Test
    fun `the user turns the whole proposal down`() =
        runTest {
            seedProposal()

            val ctx = viewModel()

            ctx.act { onIntent(NoteProposalsIntent.Dismiss(proposalId)) }

            val items = proposals.watchProposal(proposalId).first()!!.items
            assertEquals(ProposalItemStatus.Rejected, items.first().status, "every change is turned down")
        }

    @Test
    fun `a turned down change leaves no reason behind`() =
        runTest {
            // The note is not seeded, so the change cannot be applied — and the reason
            // sits next to it. Turning the proposal down answers the change, so the
            // reason has nothing left to explain.
            val itemId = seedProposal(seedNote = false)

            val ctx = viewModel()

            ctx.act { onIntent(NoteProposalsIntent.Confirm(itemId)) }
            assertNotNull(ctx.state.value.failures[itemId], "the refusal left its reason")

            ctx.act { onIntent(NoteProposalsIntent.Dismiss(proposalId)) }

            assertTrue(
                ctx.state.value.failures
                    .isEmpty(),
                "there is nothing left to explain: ${ctx.state.value.failures}",
            )
        }

    @Test
    fun `the card stops applying when the editor closes`() =
        runTest {
            val itemId = seedProposal()

            val ctx = viewModel()

            // The editor is on its way out: the card closes with it.
            ctx.vm.freeze()
            ctx.act { onIntent(NoteProposalsIntent.Confirm(itemId)) }

            val items = proposals.watchProposal(proposalId).first()!!.items
            assertEquals(
                ProposalItemStatus.Pending,
                items.first().status,
                "a closed card applies nothing",
            )
        }

    @Test
    fun `the card opens again when the editor's close failed`() =
        runTest {
            val itemId = seedProposal()

            val ctx = viewModel()

            // The editor closes, the closing write fails, and the editor stays open.
            ctx.vm.freeze()
            ctx.vm.onEditorEvent(NotesUiEvent.CloseFailed("storage is full"))

            ctx.act { onIntent(NoteProposalsIntent.Confirm(itemId)) }

            val items = proposals.watchProposal(proposalId).first()!!.items
            assertEquals(
                ProposalItemStatus.Confirmed,
                items.first().status,
                "an open card applies the change the user asked for",
            )
        }

    @Test
    fun `a failed autosave does not open the card while the editor closes`() =
        runTest {
            val itemId = seedProposal()

            val ctx = viewModel()

            // The close is still running: an autosave failed, but the editor is on
            // its way out. A change applied now would race the closing write.
            ctx.vm.freeze()
            ctx.vm.onEditorEvent(NotesUiEvent.SaveFailed("db is down"))

            ctx.act { onIntent(NoteProposalsIntent.Confirm(itemId)) }

            val items = proposals.watchProposal(proposalId).first()!!.items
            assertEquals(
                ProposalItemStatus.Pending,
                items.first().status,
                "the card stays closed while the editor closes",
            )
        }

    @Test
    fun `the close waits for a write that is already running`() =
        runTest {
            val itemId = seedProposal()
            // The write stops between the claim and the write of the note row: the
            // change is claimed, the row is not written yet.
            val gate = CompletableDeferred<Unit>()
            proposals.afterClaim = { gate.await() }

            val ctx = viewModel()

            ctx.act { onIntent(NoteProposalsIntent.Confirm(itemId)) }

            // The editor closes while the write is still running.
            ctx.vm.freeze()
            var settled = false
            val waiter =
                launch {
                    ctx.vm.settle()
                    settled = true
                }
            advanceUntilIdle()

            assertFalse(
                settled,
                "the close waits for the write that is running — the editor's write has to be the last one",
            )

            gate.complete(Unit)
            // The write runs in the ViewModel's background scope. runCurrent() is what
            // drives it: advanceUntilIdle() stops as soon as no *foreground* work is
            // left, and a background write that is released would never be picked up.
            runCurrent()
            advanceUntilIdle()

            assertTrue(settled, "the close goes on when the write is done")
            assertEquals(
                "a shorter body",
                notes.notes[noteId.value]?.bodyHtml,
                "the write that was running did land",
            )
            waiter.join()
        }

    /** Seeds the note the proposal is about, and a one-item proposal for it. */
    private suspend fun seedProposal(
        kind: ProposalItemKind = ProposalItemKind.SetNoteField(NoteValue.Body("a shorter body")),
        seedNote: Boolean = true,
    ): ProposalItemId {
        if (seedNote) {
            notes.seed(
                Note(
                    id = noteId,
                    userId = user,
                    title = "Original",
                    createdAt = clock.now(),
                    updatedAt = clock.now(),
                ),
            )
        }
        val item =
            ProposalItem(
                id = ProposalItemId.fromString("item-1"),
                proposalId = proposalId,
                kind = kind,
                targetId = noteId.value,
                humanSummary = "Rewrite the body",
                status = ProposalItemStatus.Pending,
                fingerprint = "note-body-1",
            )
        proposals.save(
            AiProposal(
                id = proposalId,
                targetKind = ProposalTargetKind.Note,
                targetId = noteId.value,
                userId = user,
                source = ProposalSource.Detail,
                createdAt = clock.now(),
                updatedAt = clock.now(),
                items = listOf(item),
            ),
        )
        return item.id
    }
}
