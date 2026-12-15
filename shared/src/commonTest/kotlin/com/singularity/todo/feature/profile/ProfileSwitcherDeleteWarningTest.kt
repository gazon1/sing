package com.singularity.todo.feature.profile

import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakeProfileRepository
import com.singularity.todo.test.helpers.testVm
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * The delete that is held back until the user has seen what it would cost.
 *
 * A profile's changes are queued per profile, and a deleted profile is never
 * the active one again — so a profile that goes while its changes are queued
 * takes them with it, and nothing ever sends them. The delete therefore stops
 * at a warning that names how many changes are at stake.
 *
 * The three cases are the whole contract: changes queued, no changes queued,
 * and the user who has seen the warning and says delete anyway.
 */
@Tag("fast")
class ProfileSwitcherDeleteWarningTest {
    private val work =
        Profile(
            id = ProfileId.fromString("work-1"),
            name = "Work",
            emoji = "💼",
            colorIdx = 1,
            isDefault = false,
            createdAt = Instant.fromEpochMilliseconds(0),
            updatedAt = Instant.fromEpochMilliseconds(0),
        )

    private val personal =
        Profile(
            id = ProfileId.fromString("personal-1"),
            name = "Personal",
            emoji = "🏠",
            colorIdx = 2,
            isDefault = false,
            createdAt = Instant.fromEpochMilliseconds(0),
            updatedAt = Instant.fromEpochMilliseconds(0),
        )

    @Test
    fun `a profile with unsent changes is not deleted before the user agrees`() =
        runTest {
            val profiles =
                FakeProfileRepository().apply {
                    create(work)
                    unsentChangeCounts = mapOf(work.id to 2)
                }
            val ctx =
                testVm(stateAccessor = { vm: ProfileSwitcherViewModel -> vm.stateFlow }) { scope ->
                    ProfileSwitcherViewModel(
                        profileRepository = profiles,
                        clock = FakeClock(),
                        scope = scope,
                    )
                }

            ctx.act { onIntent(ProfileSwitcherIntent.Delete(work.id)) }

            val warning = ctx.state.value.deleteWarning
            assertNotNull(warning, "the delete waits for the user to see the warning")
            assertEquals(2, warning.unsentChanges, "the warning names how many changes are at stake")
            assertEquals("Work", warning.profileName, "the warning names the profile")
            assertNotNull(profiles.get(work.id), "the profile is still there while the warning stands")
        }

    @Test
    fun `a profile without unsent changes is deleted without a warning`() =
        runTest {
            val profiles = FakeProfileRepository().apply { create(work) }
            val ctx =
                testVm(stateAccessor = { vm: ProfileSwitcherViewModel -> vm.stateFlow }) { scope ->
                    ProfileSwitcherViewModel(
                        profileRepository = profiles,
                        clock = FakeClock(),
                        scope = scope,
                    )
                }

            ctx.act { onIntent(ProfileSwitcherIntent.Delete(work.id)) }

            assertNull(ctx.state.value.deleteWarning, "there is nothing to warn about")
            assertNull(profiles.get(work.id), "the profile is gone")
        }

    @Test
    fun `the user can confirm the warning and the profile goes`() =
        runTest {
            val profiles =
                FakeProfileRepository().apply {
                    create(work)
                    unsentChangeCounts = mapOf(work.id to 1)
                }
            val ctx =
                testVm(stateAccessor = { vm: ProfileSwitcherViewModel -> vm.stateFlow }) { scope ->
                    ProfileSwitcherViewModel(
                        profileRepository = profiles,
                        clock = FakeClock(),
                        scope = scope,
                    )
                }

            ctx.act { onIntent(ProfileSwitcherIntent.Delete(work.id)) }
            ctx.act { onIntent(ProfileSwitcherIntent.ConfirmDelete(work.id)) }

            assertNull(ctx.state.value.deleteWarning, "the warning is gone once the user has answered")
            assertNull(profiles.get(work.id), "the profile went")
        }

    @Test
    fun `the user can dismiss the warning and the profile stays`() =
        runTest {
            val profiles =
                FakeProfileRepository().apply {
                    create(work)
                    unsentChangeCounts = mapOf(work.id to 1)
                }
            val ctx =
                testVm(stateAccessor = { vm: ProfileSwitcherViewModel -> vm.stateFlow }) { scope ->
                    ProfileSwitcherViewModel(
                        profileRepository = profiles,
                        clock = FakeClock(),
                        scope = scope,
                    )
                }

            ctx.act { onIntent(ProfileSwitcherIntent.Delete(work.id)) }
            ctx.act { onIntent(ProfileSwitcherIntent.DismissDeleteWarning) }

            assertNull(ctx.state.value.deleteWarning, "the warning is gone")
            assertNotNull(profiles.get(work.id), "the profile kept everything it held")
        }

    /**
     * A queue that cannot be read is not an empty queue.
     *
     * The count is what the delete stands on: the profile's queued changes go
     * with it, and the scope they belong to is never active again, so nothing
     * ever sends them. A count that could not be read says nothing about that —
     * and a delete that treats it as "zero" takes the changes with it on the
     * strength of a number nobody produced.
     */
    @Test
    fun `a profile whose queue cannot be counted is not deleted`() =
        runTest {
            val profiles =
                FakeProfileRepository().apply {
                    create(work)
                    unsentChangeCounts = mapOf(work.id to 2)
                    unsentChangeCountFailure = IllegalStateException("the queue is not readable")
                }
            val ctx =
                testVm(stateAccessor = { vm: ProfileSwitcherViewModel -> vm.stateFlow }) { scope ->
                    ProfileSwitcherViewModel(
                        profileRepository = profiles,
                        clock = FakeClock(),
                        scope = scope,
                    )
                }

            ctx.act { onIntent(ProfileSwitcherIntent.Delete(work.id)) }

            assertNotNull(
                profiles.get(work.id),
                "the profile must stay: its changes could not be counted, and they go with it",
            )
            assertNull(
                ctx.state.value.deleteWarning,
                "there is no count to warn about — the count itself failed",
            )
            assertNotNull(
                ctx.state.value.errorMessage,
                "the user is told that the check failed, rather than nothing at all",
            )
        }

    /**
     * A delete that is refused is a delete the user is told about.
     *
     * The profile stays, and the refusal is not swallowed — a caller that
     * reports "deleted" for a delete that failed has thrown the profile away in
     * its own head while the row is still there.
     */
    @Test
    fun `a delete that fails is shown to the user and the profile stays`() =
        runTest {
            val profiles =
                FakeProfileRepository().apply {
                    create(work)
                    deleteFailure = IllegalStateException("the delete was refused")
                }
            val ctx =
                testVm(stateAccessor = { vm: ProfileSwitcherViewModel -> vm.stateFlow }) { scope ->
                    ProfileSwitcherViewModel(
                        profileRepository = profiles,
                        clock = FakeClock(),
                        scope = scope,
                    )
                }

            ctx.act { onIntent(ProfileSwitcherIntent.Delete(work.id)) }

            assertNotNull(profiles.get(work.id), "a refused delete leaves the profile alone")
            assertNotNull(ctx.state.value.errorMessage, "the refusal reaches the user")
        }

    /**
     * A confirmation without a warning is not an answer to anything.
     *
     * The warning is what the delete stands on: it says how many changes the
     * profile still holds. A confirmation that arrives without one would
     * delete the profile on the strength of a question nobody was asked —
     * and the check the warning exists for would be skipped by an intent that
     * costs nothing to send.
     */
    @Test
    fun `a confirmation without a warning deletes nothing`() =
        runTest {
            val profiles = FakeProfileRepository().apply { create(work) }
            val ctx =
                testVm(stateAccessor = { vm: ProfileSwitcherViewModel -> vm.stateFlow }) { scope ->
                    ProfileSwitcherViewModel(
                        profileRepository = profiles,
                        clock = FakeClock(),
                        scope = scope,
                    )
                }

            ctx.act { onIntent(ProfileSwitcherIntent.ConfirmDelete(work.id)) }

            assertNotNull(
                profiles.get(work.id),
                "a confirmation with no warning behind it deletes nothing",
            )
            assertEquals(
                0,
                profiles.deleteAttempts,
                "the repository was never asked to delete",
            )
            assertNull(
                ctx.state.value.deleteWarning,
                "there was no warning to answer",
            )
        }

    /**
     * A confirmation answers the warning that is on screen, and no other.
     *
     * The warning names one profile. A confirmation about another one is not
     * an answer to it — it is a delete of a profile the user was never told
     * anything about, and that profile may hold changes nobody counted.
     */
    @Test
    fun `a confirmation for another profile deletes nothing`() =
        runTest {
            val profiles =
                FakeProfileRepository().apply {
                    create(work)
                    create(personal)
                    unsentChangeCounts = mapOf(work.id to 2)
                }
            val ctx =
                testVm(stateAccessor = { vm: ProfileSwitcherViewModel -> vm.stateFlow }) { scope ->
                    ProfileSwitcherViewModel(
                        profileRepository = profiles,
                        clock = FakeClock(),
                        scope = scope,
                    )
                }

            ctx.act { onIntent(ProfileSwitcherIntent.Delete(work.id)) }
            assertNotNull(
                ctx.state.value.deleteWarning,
                "the warning about the profile with unsent changes stands",
            )

            ctx.act { onIntent(ProfileSwitcherIntent.ConfirmDelete(personal.id)) }

            assertNotNull(
                profiles.get(work.id),
                "the profile the warning was about is not deleted by a confirmation about another one",
            )
            assertNotNull(
                profiles.get(personal.id),
                "the profile the confirmation named is not deleted without a warning of its own",
            )
            assertEquals(
                0,
                profiles.deleteAttempts,
                "no profile was deleted",
            )
        }

    /**
     * A confirmation after the warning was dismissed deletes nothing.
     *
     * The user has already answered: they chose to keep the profile. A
     * confirmation that arrives afterwards is a leftover, and it must not
     * undo the answer.
     */
    @Test
    fun `a confirmation after the warning was dismissed deletes nothing`() =
        runTest {
            val profiles =
                FakeProfileRepository().apply {
                    create(work)
                    unsentChangeCounts = mapOf(work.id to 2)
                }
            val ctx =
                testVm(stateAccessor = { vm: ProfileSwitcherViewModel -> vm.stateFlow }) { scope ->
                    ProfileSwitcherViewModel(
                        profileRepository = profiles,
                        clock = FakeClock(),
                        scope = scope,
                    )
                }

            ctx.act { onIntent(ProfileSwitcherIntent.Delete(work.id)) }
            ctx.act { onIntent(ProfileSwitcherIntent.DismissDeleteWarning) }
            ctx.act { onIntent(ProfileSwitcherIntent.ConfirmDelete(work.id)) }

            assertNotNull(
                profiles.get(work.id),
                "the user chose to keep the profile, and it is kept",
            )
            assertEquals(
                0,
                profiles.deleteAttempts,
                "the repository was never asked to delete",
            )
        }

    /**
     * The warning is consumed once: a second confirmation deletes nothing.
     *
     * The warning is one slot, and a confirmation that has already been
     * answered has nothing left to answer. A delete that ran twice would
     * fail the second time — against a profile that is already gone — and the
     * user would be shown that failure for a request they made once.
     */
    @Test
    fun `a second confirmation does not delete the profile twice`() =
        runTest {
            val profiles =
                FakeProfileRepository().apply {
                    create(work)
                    unsentChangeCounts = mapOf(work.id to 1)
                }
            val ctx =
                testVm(stateAccessor = { vm: ProfileSwitcherViewModel -> vm.stateFlow }) { scope ->
                    ProfileSwitcherViewModel(
                        profileRepository = profiles,
                        clock = FakeClock(),
                        scope = scope,
                    )
                }

            ctx.act { onIntent(ProfileSwitcherIntent.Delete(work.id)) }
            ctx.act { onIntent(ProfileSwitcherIntent.ConfirmDelete(work.id)) }
            ctx.act { onIntent(ProfileSwitcherIntent.ConfirmDelete(work.id)) }

            assertNull(profiles.get(work.id), "the profile the user confirmed is gone")
            assertEquals(
                1,
                profiles.deleteAttempts,
                "one confirmation is one delete, however many times it arrives",
            )
            assertNull(
                ctx.state.value.errorMessage,
                "a repeated confirmation is not a failure the user has to be told about",
            )
        }

    /**
     * Two delete requests for one profile are one delete.
     *
     * The count takes time, and a request that arrives while the first is
     * still counting is the same request, not a second one: the second count
     * would find the same queue, and the second delete would fail against a
     * profile that is already gone.
     */
    @Test
    fun `two delete requests for one profile delete it once`() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val profiles =
                FakeProfileRepository().apply {
                    create(work)
                    unsentChangeCountGate = gate
                }
            val ctx =
                testVm(stateAccessor = { vm: ProfileSwitcherViewModel -> vm.stateFlow }) { scope ->
                    ProfileSwitcherViewModel(
                        profileRepository = profiles,
                        clock = FakeClock(),
                        scope = scope,
                    )
                }

            // Both requests are sent before either of them is handled.
            ctx.vm.onIntent(ProfileSwitcherIntent.Delete(work.id))
            ctx.vm.onIntent(ProfileSwitcherIntent.Delete(work.id))
            ctx.act { }

            gate.complete(Unit)
            ctx.act { }

            assertNull(profiles.get(work.id), "the profile is gone")
            assertEquals(
                1,
                profiles.deleteAttempts,
                "the second request was the same delete, not a second one",
            )
            assertNull(
                ctx.state.value.errorMessage,
                "the request that was dropped is not a failure the user has to be told about",
            )
        }

    /**
     * A cancelled count is a cancellation, not a failure the user must see.
     *
     * Cancellation is structured concurrency working: it is not a defect, it is
     * not reported to the user, and — above all — it is not a count of zero. The
     * delete does not happen, and no error banner appears over it.
     */
    @Test
    fun `a cancelled count neither deletes the profile nor reports an error`() =
        runTest {
            val profiles =
                FakeProfileRepository().apply {
                    create(work)
                    unsentChangeCountFailure = CancellationException("the count was cancelled")
                }
            val ctx =
                testVm(stateAccessor = { vm: ProfileSwitcherViewModel -> vm.stateFlow }) { scope ->
                    ProfileSwitcherViewModel(
                        profileRepository = profiles,
                        clock = FakeClock(),
                        scope = scope,
                    )
                }

            ctx.act { onIntent(ProfileSwitcherIntent.Delete(work.id)) }

            assertNotNull(profiles.get(work.id), "the profile stays: the count never answered")
            assertNull(
                ctx.state.value.errorMessage,
                "a cancellation is not a failure the user has to be told about",
            )
        }

    /**
     * A request that arrives while the profile is being deleted is the same request.
     *
     * The delete takes time in the repository, and the registration of the
     * request that started it is still held while it runs: a second request
     * that arrives in that window is the same request, not a second one. The
     * profile is deleted once — a delete that ran twice would fail against a
     * profile that is already gone, and the user would be shown that failure
     * for a request they made once.
     */
    @Test
    fun `a delete request that arrives while the profile is being deleted does not delete it twice`() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val entered = CompletableDeferred<Unit>()
            val profiles =
                FakeProfileRepository().apply {
                    create(work)
                    deleteGate = gate
                    deleteEntered = entered
                }
            val ctx =
                testVm(stateAccessor = { vm: ProfileSwitcherViewModel -> vm.stateFlow }) { scope ->
                    ProfileSwitcherViewModel(
                        profileRepository = profiles,
                        clock = FakeClock(),
                        scope = scope,
                    )
                }

            ctx.act { onIntent(ProfileSwitcherIntent.Delete(work.id)) }

            assertTrue(
                entered.isCompleted,
                "the delete is in the repository — the test holds it there",
            )
            assertEquals(1, profiles.deleteAttempts, "the repository was asked once")

            // The delete is running; a second request arrives.
            ctx.act { onIntent(ProfileSwitcherIntent.Delete(work.id)) }

            gate.complete(Unit)
            ctx.act { }

            assertEquals(
                1,
                profiles.deleteAttempts,
                "the request that arrived during the delete is the same delete, not a second one",
            )
            assertNull(profiles.get(work.id), "the profile is gone")
        }

    /**
     * A request that arrives while a confirmed delete is running is the same request.
     *
     * The answer to the warning is what deletes the profile, and the delete
     * that follows it is still the delete: the registration is held until the
     * profile is gone. A new request in that window must not start a second
     * delete — and must not put a warning back either, because the user has
     * already answered.
     */
    @Test
    fun `a delete request that arrives while a confirmed delete is running does not delete it twice`() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val entered = CompletableDeferred<Unit>()
            val profiles =
                FakeProfileRepository().apply {
                    create(work)
                    unsentChangeCounts = mapOf(work.id to 1)
                    deleteGate = gate
                    deleteEntered = entered
                }
            val ctx =
                testVm(stateAccessor = { vm: ProfileSwitcherViewModel -> vm.stateFlow }) { scope ->
                    ProfileSwitcherViewModel(
                        profileRepository = profiles,
                        clock = FakeClock(),
                        scope = scope,
                    )
                }

            ctx.act { onIntent(ProfileSwitcherIntent.Delete(work.id)) }
            assertNotNull(ctx.state.value.deleteWarning, "the warning stands")

            ctx.act { onIntent(ProfileSwitcherIntent.ConfirmDelete(work.id)) }

            assertTrue(
                entered.isCompleted,
                "the confirmed delete is in the repository — the test holds it there",
            )
            assertEquals(1, profiles.deleteAttempts, "the repository was asked once")

            // The confirmed delete is running; a new request arrives.
            ctx.act { onIntent(ProfileSwitcherIntent.Delete(work.id)) }

            assertNull(
                ctx.state.value.deleteWarning,
                "the user has already answered — the warning does not come back",
            )
            assertEquals(
                1,
                profiles.deleteAttempts,
                "the request that arrived during the delete is the same delete, not a second one",
            )

            gate.complete(Unit)
            ctx.act { }

            assertEquals(1, profiles.deleteAttempts, "the profile is deleted once")
            assertNull(profiles.get(work.id), "the profile is gone")
        }

    /**
     * A cancelled count leaves the profile open to another attempt.
     *
     * The cancellation ends the request that was counting — and it ends it
     * completely: the registration it held goes with it. A profile whose count
     * was cancelled is not a profile that may not be deleted any more; the
     * next attempt has to be able to run.
     */
    @Test
    fun `a cancelled count leaves the profile open to another attempt`() =
        runTest {
            val profiles =
                FakeProfileRepository().apply {
                    create(work)
                    unsentChangeCountFailure = CancellationException("the count was cancelled")
                }
            val ctx =
                testVm(stateAccessor = { vm: ProfileSwitcherViewModel -> vm.stateFlow }) { scope ->
                    ProfileSwitcherViewModel(
                        profileRepository = profiles,
                        clock = FakeClock(),
                        scope = scope,
                    )
                }

            ctx.act { onIntent(ProfileSwitcherIntent.Delete(work.id)) }

            assertNotNull(profiles.get(work.id), "the profile stays: the count never answered")
            assertNull(
                ctx.state.value.errorMessage,
                "a cancellation is not a failure the user has to be told about",
            )

            // The queue is readable again; the profile must not stay blocked.
            profiles.unsentChangeCountFailure = null
            profiles.unsentChangeCounts = mapOf(work.id to 0)
            ctx.act { onIntent(ProfileSwitcherIntent.Delete(work.id)) }

            assertNull(
                profiles.get(work.id),
                "the attempt after a cancelled count is a new attempt, and it runs",
            )
            assertEquals(1, profiles.deleteAttempts, "the profile is deleted once")
        }

    /**
     * A refused delete leaves the profile open to another attempt.
     *
     * A delete the repository refused is over: the profile is still there,
     * and the user is told why. The registration it held goes with it, so the
     * next attempt is a new attempt and not a request that is silently
     * dropped.
     */
    @Test
    fun `a refused delete leaves the profile open to another attempt`() =
        runTest {
            val profiles =
                FakeProfileRepository().apply {
                    create(work)
                    deleteFailure = IllegalStateException("the delete was refused")
                }
            val ctx =
                testVm(stateAccessor = { vm: ProfileSwitcherViewModel -> vm.stateFlow }) { scope ->
                    ProfileSwitcherViewModel(
                        profileRepository = profiles,
                        clock = FakeClock(),
                        scope = scope,
                    )
                }

            ctx.act { onIntent(ProfileSwitcherIntent.Delete(work.id)) }

            assertNotNull(profiles.get(work.id), "a refused delete leaves the profile alone")
            assertNotNull(ctx.state.value.errorMessage, "the refusal reaches the user")

            profiles.deleteFailure = null
            ctx.act { onIntent(ProfileSwitcherIntent.Delete(work.id)) }

            assertNull(
                profiles.get(work.id),
                "the attempt after a refused delete is a new attempt, and it runs",
            )
            assertEquals(2, profiles.deleteAttempts, "both attempts reached the repository")
        }

    /**
     * A delete that finishes late does not take the newer request's place.
     *
     * One profile's delete is still running while another profile's request
     * comes in. The first delete finishes afterwards, and the release it
     * carries belongs to the first profile only: the second profile's request
     * is still the one in flight, and it can still be answered.
     */
    @Test
    fun `a delete that finishes late does not take the newer request's place`() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val entered = CompletableDeferred<Unit>()
            val profiles =
                FakeProfileRepository().apply {
                    create(work)
                    create(personal)
                    unsentChangeCounts = mapOf(work.id to 1, personal.id to 1)
                    deleteGate = gate
                    deleteEntered = entered
                }
            val ctx =
                testVm(stateAccessor = { vm: ProfileSwitcherViewModel -> vm.stateFlow }) { scope ->
                    ProfileSwitcherViewModel(
                        profileRepository = profiles,
                        clock = FakeClock(),
                        scope = scope,
                    )
                }

            ctx.act { onIntent(ProfileSwitcherIntent.Delete(work.id)) }
            ctx.act { onIntent(ProfileSwitcherIntent.ConfirmDelete(work.id)) }
            assertTrue(entered.isCompleted, "the first delete is in the repository")

            // The first delete is still running; the second profile asks too.
            ctx.act { onIntent(ProfileSwitcherIntent.Delete(personal.id)) }
            assertNotNull(ctx.state.value.deleteWarning, "the second profile's warning stands")

            // The first delete finishes late.
            gate.complete(Unit)
            ctx.act { }

            ctx.act { onIntent(ProfileSwitcherIntent.ConfirmDelete(personal.id)) }

            assertNull(
                profiles.get(personal.id),
                "the second profile's request survived the first delete's late release",
            )
            assertEquals(2, profiles.deleteAttempts, "each profile was deleted once")
        }
}
