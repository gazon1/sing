package com.singularity.todo.core.sync

import com.singularity.todo.core.auth.CurrentUser
import com.singularity.todo.core.auth.Session
import com.singularity.todo.core.database.RoomUnitOfWork
import com.singularity.todo.core.ids.TimeEntryId
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.profile.ProfileAwareCurrentUser
import com.singularity.todo.feature.profile.ProfileId
import com.singularity.todo.feature.profile.ProfileRepositoryImpl
import com.singularity.todo.feature.profile.scopedUserIdFor
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.timetracking.data.TimeTrackingRepositoryImpl
import com.singularity.todo.feature.timetracking.domain.TimeEntry
import com.singularity.todo.feature.timetracking.domain.TimeEntryKind
import com.singularity.todo.feature.timetracking.domain.TimeEntrySource
import com.singularity.todo.test.helpers.MutableClock
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Tag("slow")
@Tag("slow:data")
class SyncPullDeletedProfileApplyTest {
    @Test
    fun `a time entry delivered while its profile is deleted does not resurrect it`() =
        runTest {
            SyncReliabilityFixture().use { fixture ->
                fixture.seed()
                val active = SyncReliabilitySeed.liveScope
                val deletingDb = fixture.anotherInstance()
                val outcome =
                    applyTimeEntry(fixture, active, active) {
                        // The pull has captured its scope and cursor when the request is made.
                        deletingDb.profileDao().deleteById(active.profileId)
                    }

                assertNull(fixture.db.profileDao().getById(active.profileId))
                assertRefused(fixture, active, active, outcome)
            }
        }

    @Test
    fun `a failed document write holds the live pull cursor even when its own scope still exists`() =
        runTest {
            SyncReliabilityFixture().use { fixture ->
                fixture.seed()
                val active = SyncReliabilitySeed.liveScope
                val target = SyncReliabilitySeed.deletedScope
                val outcome = applyTimeEntry(fixture, active, target)

                assertRefused(fixture, active, target, outcome)
            }
        }

    @Test
    fun `a live document target still accepts the time entry`() =
        runTest {
            SyncReliabilityFixture().use { fixture ->
                fixture.seed()
                val active = SyncReliabilitySeed.liveScope
                val outcome = applyTimeEntry(fixture, active, active)

                assertEquals(1, outcome.pull.getOrThrow().applied)
                assertEquals(
                    "remote-entry",
                    fixture.db
                        .timeEntryDao()
                        .listAllForUser(scopedOwner(active).value)
                        .single()
                        .id,
                )
                assertEquals(
                    10L,
                    fixture.db
                        .syncStateDao()
                        .get(active.ownerId, active.profileId)
                        ?.lastLsn,
                )
            }
        }

    private suspend fun assertRefused(
        fixture: SyncReliabilityFixture,
        active: SyncScope,
        target: SyncScope,
        outcome: SyncOutcome.Completed,
    ) {
        val db = fixture.db
        assertTrue(outcome.pull.isFailure)
        assertTrue(db.timeEntryDao().listAllForUser(scopedOwner(target).value).isEmpty())
        assertEquals(0L, db.syncStateDao().get(active.ownerId, active.profileId)?.lastLsn)
        assertNull(db.syncStateDao().get(active.ownerId, active.profileId)?.lastSuccessfulSyncAt)
        assertNull(db.syncShadowDao().get(active.ownerId, active.profileId, DocType.TimeEntry.key, "remote-entry"))
    }

    private suspend fun TestScope.applyTimeEntry(
        fixture: SyncReliabilityFixture,
        active: SyncScope,
        target: SyncScope,
        beforeDelivery: suspend () -> Unit = {},
    ): SyncOutcome.Completed {
        val db = fixture.db
        val clock = MutableClock()
        val profileId = ProfileId.fromString(active.profileId)
        val owner = UserId(active.ownerId)
        val profiles = ProfileRepositoryImpl(db.profileDao(), null, clock, backgroundScope, fixedProfileId = profileId)
        val auth = FakeSyncAuthRepository(Session.SignedIn(owner, "t@x.com", "access", "refresh"))
        val identity = ProfileAwareCurrentUser(CurrentUser(auth, backgroundScope), profiles, backgroundScope)
        val time = TimeTrackingRepositoryImpl(db.timeEntryDao(), clock, identity, RoomUnitOfWork(db))
        val writer = fakeSyncDocumentWriter(timeTracking = time, currentUser = identity)
        val entry =
            TimeEntry(
                id = TimeEntryId("remote-entry"),
                taskId = TaskId("remote-task"),
                userId = scopedOwner(target),
                startedAt = clock.now(),
                endedAt = null,
                kind = TimeEntryKind.Work,
                source = TimeEntrySource.Timer,
                createdAt = clock.now(),
                updatedAt = clock.now(),
            )
        val event =
            syncEvent {
                serverLsn = 10
                entityType = DocType.TimeEntry
                entityId = entry.id.value
                this.profileId = active.profileId
                data = entry.toJson()
            }
        val api =
            object : FakeSyncApiClient(pullEvents = listOf(event)) {
                override suspend fun getEventsSince(
                    sinceLsn: Long,
                    limit: Int,
                ): List<SyncEvent> {
                    beforeDelivery()
                    return super.getEventsSince(sinceLsn, limit)
                }
            }
        return fixture.engine(this, api, clock, active) { writer }.use { engine ->
            engine.registerApplyingHandler(DocType.TimeEntry, PullEventHandler(writer)) { data ->
                writer.upsert(DocType.TimeEntry, data)
            }
            engine.syncOnce() as SyncOutcome.Completed
        }
    }

    private fun scopedOwner(scope: SyncScope): UserId =
        scopedUserIdFor(ProfileId.fromString(scope.profileId), UserId(scope.ownerId))
}
