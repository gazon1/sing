package com.singularity.todo.feature.profile

import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakeProfileRepository
import com.singularity.todo.test.helpers.testVm
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Instant

/**
 * A warning that names a number that is no longer true is not a permission.
 *
 * The count a warning stands on is a claim about the queue at the moment it was
 * read. The queue does not stop: a change can be queued while the user reads
 * the warning, and one can be queued in the window between the count and the
 * delete. A delete that acts on the old number takes changes the user was never
 * told about, and the changes go with the profile - the queue is per profile,
 * so nothing ever sends them.
 *
 * So the number is read again where the delete happens, and a number that moved
 * is answered with the number that is actually at stake: the profile stays, and
 * the user answers again.
 */
@Tag("fast")
class ProfileSwitcherStaleWarningTest {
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

    /**
     * A warning that names a number that is no longer true is not a permission.
     *
     * The warning is shown when the queue holds two changes. While the user is
     * reading it, a third change is queued. The number the user was shown is
     * now a number that does not hold, so the confirmation cannot delete on the
     * strength of it: the profile stays, and the warning names the number that
     * is actually at stake.
     */
    @Test
    fun `a queue that grew while the warning stood is warned about again`() =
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
            assertEquals(
                2,
                ctx.state.value.deleteWarning
                    ?.unsentChanges,
                "the warning names the two changes that are queued",
            )

            // The queue grows while the user reads the warning.
            profiles.unsentChangeCounts = mapOf(work.id to 3)

            ctx.act { onIntent(ProfileSwitcherIntent.ConfirmDelete(work.id)) }

            val warning = ctx.state.value.deleteWarning
            assertNotNull(warning, "the stale warning is not a permission to delete")
            assertEquals(
                3,
                warning.unsentChanges,
                "the warning names the number that is actually at stake",
            )
            assertNotNull(profiles.get(work.id), "the profile is still there")
            assertEquals(
                0,
                profiles.deleteAttempts,
                "the repository was never asked to delete on the stale number",
            )
        }

    /**
     * A change that is queued between the count and the delete is not lost quietly.
     *
     * The queue is empty when the delete is asked for, so there is nothing to
     * warn about. Then a change is queued - in the window between the count and
     * the moment the profile is deleted. The delete must not take that change
     * with it: the repository checks the queue where the delete happens, and a
     * queue that moved is a warning, not a deletion.
     */
    @Test
    fun `a change that is queued after the count is not lost without a warning`() =
        runTest {
            val profiles =
                FakeProfileRepository().apply {
                    create(work)
                    // The change lands in the window between the count and the delete.
                    deleteCheckHook = { id -> unsentChangeCounts = mapOf(id to 1) }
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
            assertNotNull(warning, "the change that appeared is warned about")
            assertEquals(
                1,
                warning.unsentChanges,
                "the warning names the change that is queued now",
            )
            assertNotNull(profiles.get(work.id), "the profile is still there")
        }

    /**
     * The warning that is current is the one the user can answer.
     *
     * The queue moved, the warning was replaced, and the user answers the
     * warning they are looking at now. That answer deletes the profile - a
     * warning that can never be answered would leave the profile stuck for
     * good.
     */
    @Test
    fun `the user can confirm the warning that is current`() =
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
            profiles.unsentChangeCounts = mapOf(work.id to 3)
            ctx.act { onIntent(ProfileSwitcherIntent.ConfirmDelete(work.id)) }
            assertEquals(
                3,
                ctx.state.value.deleteWarning
                    ?.unsentChanges,
                "the current warning is the one that stands",
            )

            ctx.act { onIntent(ProfileSwitcherIntent.ConfirmDelete(work.id)) }

            assertNull(profiles.get(work.id), "the profile went")
            assertNull(ctx.state.value.deleteWarning, "the warning is gone once it is answered")
            assertEquals(1, profiles.deleteAttempts, "the repository was asked once")
        }

    /**
     * A count that cannot be read the second time does not delete anything.
     *
     * The confirmation counts the queue again before it deletes. A queue that
     * cannot be counted makes no claim, so the delete does not go: the profile
     * stays, and the user is told why.
     */
    @Test
    fun `a count that cannot be read again does not delete the profile`() =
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
            assertNotNull(ctx.state.value.deleteWarning, "the warning stands")

            profiles.unsentChangeCountFailure = IllegalStateException("the queue is not readable")
            ctx.act { onIntent(ProfileSwitcherIntent.ConfirmDelete(work.id)) }

            assertNotNull(profiles.get(work.id), "the profile stays")
            assertEquals(
                0,
                profiles.deleteAttempts,
                "the repository was never asked to delete",
            )
            assertNotNull(
                ctx.state.value.errorMessage,
                "the user is told that the profile was not deleted",
            )
        }
}
