package com.singularity.todo.feature.flows.sync

import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.profile.Profile
import com.singularity.todo.feature.profile.ProfileId
import com.singularity.todo.feature.profile.ProfileSwitcherIntent
import com.singularity.todo.feature.profile.ProfileSwitcherViewModel
import com.singularity.todo.feature.profile.scopedUserIdFor
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.port.TaskRepository
import com.singularity.todo.test.helpers.TwoInstanceHarness
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

/**
 * Covers `SYNC-PROFILES-01` — see
 * `scripts/src/traceability/scenarios/sync/profiles/SYNC-PROFILES-01.yaml`.
 *
 * The scenario is about a profile: it follows the account to the other device,
 * a switch to it while a sync is running does not let the other profile's data
 * through, each profile keeps its own place in the feed, and a profile that
 * still holds unsent changes is not deleted before the user has been told.
 *
 * ## What the pause is for
 *
 * A profile switch *during* a pull cannot be expressed by switching between
 * two pulls: the switch has to happen while the pull is in flight, or the
 * pull is simply over by the time the switch happens. The server therefore has
 * a gate — `SharedSyncServer.pausePulls()` — that holds a pull inside the
 * server until the test releases it. The switch runs while the pull waits,
 * and the release decides which of the two the pull answers to.
 *
 * The gate is armed *after* the change it is about to swallow has reached the
 * server. A pull that finds nothing new proves nothing: the switch would be
 * tested against an empty page, and an empty page is skipped by every filter
 * there is.
 *
 * ## What the profile's arrival is
 *
 * The profile is a document now (`DocType.Profile`), queued in the **account**
 * scope — the profile list is one list per account — so the profile reaches the
 * other device in the feed, like every other document. See the ADR
 * `2026-12-16-the-profile-deletion-travels-as-a-document-at-account-scope`.
 */
@Tag("slow")
class SyncProfiles01ScenarioTest {
    @Test
    @DisplayName("SYNC-PROFILES-01 A profile follows the account to the other device")
    fun a_profile_follows_the_account_to_the_other_device() =
        runTest {
            TwoInstanceHarness.start().use { harness ->
                val deviceA = harness.instanceA
                val deviceB = harness.instanceB

                // ── The default profile's own task ────────────────────────
                val personal = createTask(deviceA.tasks, "personal-task")
                deviceA.pull()

                // ── A creates a profile and works in it ───────────────────
                val work = deviceA.createProfile("Work")
                val workTask = createTask(deviceA.tasks, "work-task")
                deviceA.pull()

                // ── B hears of the profile: once, under the same name ────
                theProfileArrivesOnTheOtherDevice(deviceB, work, personal, workTask)

                // ── a switch during a pull keeps the profiles apart ───────
                val secondWorkTask =
                    aSwitchDuringAPullDoesNotLeakTheOtherProfilesData(
                        harness,
                        deviceA,
                        deviceB,
                        work,
                        personal,
                        workTask,
                    )

                // ── and each profile keeps its own place in the feed ─────
                eachProfileKeepsItsOwnPosition(deviceB, work, personal, workTask, secondWorkTask)

                // ── coming back does not reload everything ────────────────
                comingBackDoesNotReloadEverything(deviceB, personal, workTask, secondWorkTask)

                // ── another account is delivered nothing of this one ─────
                anotherAccountIsDeliveredNothing(harness, deviceB)

                // ── a profile with unsent changes is not deleted silently ─
                aProfileWithUnsentChangesIsNotDeletedSilently(deviceA, work)
            }
        }

    /**
     * The profile reaches the other device — once, under the same name.
     *
     * The other device does not know the profile before it syncs, and a second
     * sync does not make a second copy of it. The default profile's task
     * reached the other device; the new profile's task did not, because the
     * other device is working as the default profile.
     */
    private suspend fun theProfileArrivesOnTheOtherDevice(
        deviceB: TwoInstanceHarness.InstanceHandle,
        work: Profile,
        personal: TaskId,
        workTask: TaskId,
    ) {
        assertTrue(
            deviceB.profiles
                .observeAll()
                .first()
                .none { it.name == "Work" },
            "the other device does not know the profile before it syncs",
        )

        // ── B pulls: the profile arrives, once, under the same name ──
        deviceB.pull()
        val arrived =
            deviceB.profiles
                .observeAll()
                .first()
                .filter { it.name == "Work" }
        assertEquals(1, arrived.size, "the profile arrives once")
        assertEquals(work.id, arrived.single().id, "the profile arrives with the same id")
        assertEquals("Work", arrived.single().name, "the profile arrives under the same name")

        // ── and it does not arrive a second time ───────────────────────
        deviceB.pull()
        assertEquals(
            1,
            deviceB.profiles
                .observeAll()
                .first()
                .count { it.name == "Work" },
            "a second pull does not make a second copy of the profile",
        )

        // ── B holds the default profile's task, and not the other's ────
        assertEquals(
            "personal-task",
            deviceB.tasks.get(personal)?.title,
            "the default profile's task reached the other device",
        )
        assertNull(
            deviceB.tasks.get(workTask),
            "the other profile's task did not arrive in the default profile",
        )
    }

    /**
     * A switch while a pull is in flight does not let the other profile's data through.
     *
     * The gate below is only meaningful if the pull it holds has something to
     * swallow. So the change reaches the server first, and only then is the
     * pull paused.
     *
     * @return the task that arrived while the pull was in flight.
     */
    private suspend fun aSwitchDuringAPullDoesNotLeakTheOtherProfilesData(
        harness: TwoInstanceHarness,
        deviceA: TwoInstanceHarness.InstanceHandle,
        deviceB: TwoInstanceHarness.InstanceHandle,
        work: Profile,
        personal: TaskId,
        workTask: TaskId,
    ): TaskId {
        val secondWorkTask = createTask(deviceA.tasks, "work-task-2")
        deviceA.pull()

        // ── B switches profile while a pull is in flight ──────────────
        coroutineScope {
            val gate = harness.server.pausePulls()
            val pulling = async { deviceB.pull() }
            try {
                gate.awaitPull()
                deviceB.switchToProfile(work.id)
            } finally {
                // The gate is released whatever happened above: a switch that
                // failed must not leave the pull waiting for ever.
                gate.release()
            }
            pulling.await()
        }

        // ── the other profile's data did not follow the switch ────────
        assertNull(
            deviceB.tasks.get(personal),
            "the profile that was left behind does not follow the switch",
        )
        assertNull(
            deviceB.tasks.get(workTask),
            "the pull that was in flight was scoped to the profile that was left behind",
        )
        assertNull(
            deviceB.tasks.get(secondWorkTask),
            "the event the in-flight pull skipped arrives only to the profile it belongs to",
        )

        // ── the new profile's own data arrives ─────────────────────────
        deviceB.pull()
        assertEquals(
            "work-task",
            deviceB.tasks.get(workTask)?.title,
            "the profile's own task arrives once the device syncs as that profile",
        )
        assertEquals(
            "work-task-2",
            deviceB.tasks.get(secondWorkTask)?.title,
            "the task that arrived while the pull was in flight arrives in its own profile",
        )
        assertNull(
            deviceB.tasks.get(personal),
            "the profile that was left behind is not here",
        )
        return secondWorkTask
    }

    /**
     * The rows are owned by the profile they belong to, and each profile has a position of its own.
     */
    private suspend fun eachProfileKeepsItsOwnPosition(
        deviceB: TwoInstanceHarness.InstanceHandle,
        work: Profile,
        personal: TaskId,
        workTask: TaskId,
        secondWorkTask: TaskId,
    ) {
        assertEquals(
            scopeOf(deviceB, ProfileId.default),
            ownerOf(deviceB, personal.value),
            "the default profile's task is owned by the default profile",
        )
        assertEquals(
            scopeOf(deviceB, work.id),
            ownerOf(deviceB, workTask.value),
            "the other profile's task is owned by that profile, not by this one",
        )
        assertEquals(
            scopeOf(deviceB, work.id),
            ownerOf(deviceB, secondWorkTask.value),
            "the task that arrived while the pull was in flight is owned by its own profile",
        )

        val defaultState = deviceB.database.syncStateDao().get(deviceB.account, ProfileId.default.value)
        val workState = deviceB.database.syncStateDao().get(deviceB.account, work.id.value)
        assertNotNull(defaultState, "the default profile has a position of its own")
        assertNotNull(workState, "the new profile has a position of its own")
        assertEquals(ProfileId.default.value, defaultState.profileId)
        assertEquals(work.id.value, workState.profileId)
        assertTrue(workState.lastLsn > 0L, "the new profile's position moved")
    }

    /** Coming back to a profile brings that profile's own rows, and nothing else. */
    private suspend fun comingBackDoesNotReloadEverything(
        deviceB: TwoInstanceHarness.InstanceHandle,
        personal: TaskId,
        workTask: TaskId,
        secondWorkTask: TaskId,
    ) {
        deviceB.switchToProfile(ProfileId.default)
        deviceB.pull()
        assertEquals(
            "personal-task",
            deviceB.tasks.get(personal)?.title,
            "the profile that was left behind still holds its own task",
        )
        assertNull(
            deviceB.tasks.get(workTask),
            "the profile that was left behind holds nothing of the other profile",
        )
        assertNull(
            deviceB.tasks.get(secondWorkTask),
            "the profile that was left behind holds nothing of the other profile",
        )
    }

    /**
     * Another account is delivered nothing of this account's.
     *
     * The seam the harness offers: the session and the transport move
     * together, so an instance that signs in as another account asks the
     * server for that account's feed — and the feed it gets holds nothing of
     * the account it was before.
     */
    private suspend fun anotherAccountIsDeliveredNothing(
        harness: TwoInstanceHarness,
        deviceB: TwoInstanceHarness.InstanceHandle,
    ) {
        val otherAccount = harness.server.client("another-account")
        assertTrue(
            otherAccount.getEventsSince(0L, 100).isEmpty(),
            "a client of another account is delivered nothing of this account's",
        )

        deviceB.signIn("another-account")
        deviceB.pull()
        val otherScope = scopedUserIdFor(ProfileId.default, UserId.fromString("another-account")).value
        assertTrue(
            deviceB.database
                .taskDao()
                .watchActive(otherScope)
                .first()
                .isEmpty(),
            "an instance signed in as another account holds none of the first account's tasks",
        )
    }

    /**
     * A profile that holds unsent changes is not deleted before the user has been told.
     *
     * The connection goes, the change stays in the queue, and the queue is per
     * profile: the profile now holds something the server has not seen, and
     * deleting it would take that with it.
     */
    private suspend fun aProfileWithUnsentChangesIsNotDeletedSilently(
        deviceA: TwoInstanceHarness.InstanceHandle,
        work: Profile,
    ) {
        deviceA.connection.online = false
        createTask(deviceA.tasks, "work-queued")
        assertTrue(
            deviceA.pendingChanges() > 0,
            "the change is waiting to be sent",
        )

        // The user is back in the first profile when the second one goes.
        deviceA.switchToProfile(ProfileId.default)

        val viewModel = deviceA.koin.get<ProfileSwitcherViewModel>()
        viewModel.onIntent(ProfileSwitcherIntent.Delete(work.id))
        val warning =
            withContext(Dispatchers.Default) {
                withTimeout(30.seconds) {
                    viewModel.stateFlow.first { it.deleteWarning != null }
                }
            }.deleteWarning

        assertNotNull(warning, "the delete waits for the user to see what it would cost")
        assertTrue(
            warning.unsentChanges >= 1,
            "the warning names how many changes are at stake",
        )
        assertNotNull(
            deviceA.profiles.get(work.id),
            "the profile is still there while the warning stands",
        )
    }

    /** The owner a row of [id] is held under, or null when the row is not there. */
    private suspend fun ownerOf(
        device: TwoInstanceHarness.InstanceHandle,
        id: String,
    ): String? =
        device.database
            .taskDao()
            .getById(id)
            ?.userId

    /** The scoped owner the rows of [profileId] are held under. */
    private fun scopeOf(
        device: TwoInstanceHarness.InstanceHandle,
        profileId: ProfileId,
    ): String = scopedUserIdFor(profileId, UserId.fromString(device.account)).value

    /** Creates a task under the instance's own user and returns its id. */
    private suspend fun createTask(
        repository: TaskRepository,
        title: String,
    ): TaskId {
        val id = TaskId("sync-profiles-01-$title")
        repository
            .create(
                Task(
                    id = id,
                    title = title,
                    description = null,
                    userId = repository.currentUserId(),
                    createdAt = Clock.System.now(),
                    updatedAt = Clock.System.now(),
                ),
            ).getOrThrow()
        return id
    }
}
