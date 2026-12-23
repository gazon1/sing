package com.singularity.todo.core.sync

import com.singularity.todo.core.database.RoomUnitOfWork
import com.singularity.todo.core.database.textIndex
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.tasks.data.TaskRepositoryImpl
import com.singularity.todo.feature.tasks.domain.logic.DependencyValidatorImpl
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import com.singularity.todo.test.helpers.MutableClock
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@Tag("slow")
@Tag("slow:data")
class SyncOutboxRestartTest {
    @Test
    fun `an offline edit survives restart and is delivered`() =
        runTest {
            SyncReliabilityFixture().use { fixture ->
                fixture.seed()
                val clock = MutableClock()
                val task =
                    Task(
                        id = TaskId("offline-task"),
                        title = "Offline edit",
                        userId = UserId(SyncReliabilitySeed.OWNER),
                        createdAt = clock.now(),
                        updatedAt = clock.now(),
                    )
                val active = SyncReliabilitySeed.defaultScope
                val offline = FakeSyncApiClient().apply { failWith = java.io.IOException("offline") }
                fixture.engine(this, offline, clock).use { engine ->
                    val db = fixture.db
                    val identity = FakeProfileAwareCurrentUser(initialUserId = task.userId)
                    // Only the scheduling surface is a fake: enqueuing runs through the real
                    // engine, and both the document and patch use the same Room transaction.
                    val sync =
                        object : FakeSyncRepository() {
                            override suspend fun enqueue(entity: SyncableEntity): Result<Unit> = engine.enqueue(entity)
                        }
                    val repository =
                        TaskRepositoryImpl(
                            taskDao = db.taskDao(),
                            textIndex = db.textIndex(identity),
                            clock = clock,
                            currentUser = identity,
                            syncRepository = sync,
                            dependencyValidator = DependencyValidatorImpl(db.taskDao(), identity),
                            unitOfWork = RoomUnitOfWork(db),
                        )
                    repository.create(task).getOrThrow()
                    assertTrue(engine.push().isFailure)
                    assertEquals(1, db.syncOutboxDao().countForScope(active.ownerId, active.profileId))
                }

                val restored = fixture.restart()
                val pending =
                    restored
                        .syncOutboxDao()
                        .getPending(
                            Long.MAX_VALUE,
                            active.ownerId,
                            active.profileId,
                        ).single()
                assertEquals(task.id.value, pending.entityId)
                assertEquals(
                    task.title,
                    restored
                        .taskDao()
                        .listAllForUser(task.userId.value)
                        .single()
                        .title,
                )
                val online =
                    FakeSyncApiClient(
                        pushResponse = BatchPushResponse(listOf(PatchResult(patchId = pending.patchId, ok = true))),
                    )
                fixture.engine(this, online, clock).use { engine ->
                    assertEquals(1, engine.push().getOrThrow().succeeded)
                }
                assertEquals(
                    pending.patchId,
                    online.pushCalls
                        .single()
                        .patches
                        .single()
                        .patchId,
                )
                assertEquals(0, restored.syncOutboxDao().countForScope(active.ownerId, active.profileId))
                assertEquals(
                    task.title,
                    restored
                        .taskDao()
                        .listAllForUser(task.userId.value)
                        .single()
                        .title,
                )
            }
        }
}
