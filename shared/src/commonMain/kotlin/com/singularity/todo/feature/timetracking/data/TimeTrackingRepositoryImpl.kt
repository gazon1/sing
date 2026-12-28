package com.singularity.todo.feature.timetracking.data

import com.singularity.todo.core.database.SyncColumns
import com.singularity.todo.core.database.UnitOfWork
import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.core.ids.TimeEntryId
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.repository.assertScopeAlive
import com.singularity.todo.feature.profile.ProfileAwareCurrentUser
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.timetracking.domain.TimeEntry
import com.singularity.todo.feature.timetracking.domain.TimeEntryKind
import com.singularity.todo.feature.timetracking.domain.TimeEntrySource
import com.singularity.todo.feature.timetracking.domain.port.TimeTrackingRepository
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlin.time.Clock

/**
 * Room-backed implementation of [TimeTrackingRepository].
 *
 * Enforces single-open-entry invariant: [startEntry] fails if the user
 * already has a running entry.
 *
 * ## The scope of every write
 *
 * The writes that name their own user id are the ones the stale-writer guard
 * has to cover, and the guard is the same one everywhere: the scope has to be
 * alive, read inside the write's own transaction
 * ([assertScopeAlive]).
 *
 * - [startEntry] and [createManualEntry] **create a row**, so they check the
 *   scope first: a new row in a profile that is gone is a row nobody reads and
 *   no sync cycle ever pushes.
 * - [stopEntry] and [updateNote] change a row that is **already there**. A row
 *   that exists in a profile that is gone was already unreachable; changing it
 *   strands nothing new, and refusing it would leave an entry open that the
 *   user has stopped.
 * - [delete] soft-deletes under the *current* scope. [upsert] is the sync
 *   apply path: it validates the liveness of the scope the document names.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TimeTrackingRepositoryImpl(
    private val dao: TimeEntryDao,
    private val clock: Clock,
    private val currentUser: ProfileAwareCurrentUser,
    private val unitOfWork: UnitOfWork,
) : TimeTrackingRepository {
    override fun watchEntries(taskId: TaskId): Flow<List<TimeEntry>> =
        dao.watchForTask(taskId.value).map { list -> list.map { it.toDomain() } }

    override suspend fun getOpenEntry(userId: UserId): TimeEntry? = dao.getOpenEntry(userId.value)?.toDomain()

    override suspend fun get(
        entryId: TimeEntryId,
        userId: UserId,
    ): TimeEntry? = dao.getByIdForUser(entryId.value, userId.value)?.toDomain()

    override suspend fun startEntry(
        taskId: TaskId,
        userId: UserId,
        kind: TimeEntryKind,
        source: TimeEntrySource,
    ): Result<TimeEntryId> =
        runCatchingCancellable {
            // The guard and the row are one transaction: the guard reads the
            // profile row, and a delete that commits between the read and the
            // write would leave the entry in a profile that is gone — a row
            // nobody reads and no sync cycle ever pushes.
            unitOfWork.write {
                currentUser.assertScopeAlive(userId)

                // Reject if user already has an open entry
                val existing = dao.getOpenEntry(userId.value)
                require(existing == null) { "User ${userId.value} already has an open time entry" }

                val now = clock.now()
                val id = TimeEntryId.generate()
                val entity =
                    TimeEntryEntity(
                        id = id.value,
                        taskId = taskId.value,
                        userId = userId.value,
                        startedAt = now.toEpochMilliseconds(),
                        endedAt = null,
                        kind = kind.name,
                        source = source.name,
                        note = null,
                        createdAt = now.toEpochMilliseconds(),
                        updatedAt = now.toEpochMilliseconds(),
                        deletedAt = null,
                        sync = SyncColumns(),
                    )
                dao.upsert(entity)
                id
            }
        }

    override suspend fun stopEntry(userId: UserId): Result<TimeEntry?> =
        runCatchingCancellable {
            val now = clock.now()
            val open =
                dao.getOpenEntry(userId.value)
                    ?: return@runCatchingCancellable null
            val rows = dao.stopEntry(open.id, now.toEpochMilliseconds(), now.toEpochMilliseconds(), userId.value)
            require(rows > 0) { "Failed to stop entry ${open.id}" }
            dao
                .getOpenEntry(userId.value) // re-fetch with endedAt set
                ?.copy(endedAt = now.toEpochMilliseconds())
                ?.toDomain()
        }

    override suspend fun createManualEntry(
        taskId: TaskId,
        userId: UserId,
        startedAt: Long,
        endedAt: Long,
        kind: TimeEntryKind,
        note: String?,
        source: TimeEntrySource,
        id: TimeEntryId,
    ): Result<TimeEntryId> =
        runCatchingCancellable {
            require(endedAt > startedAt) { "endedAt ($endedAt) must be after startedAt ($startedAt)" }

            // The guard and the row are one transaction, for the same reason as
            // in [startEntry]: a manual entry is a new row, and a new row in a
            // profile that is gone is a row nobody reads.
            unitOfWork.write {
                currentUser.assertScopeAlive(userId)
                val now = clock.now().toEpochMilliseconds()
                val entity =
                    TimeEntryEntity(
                        id = id.value,
                        taskId = taskId.value,
                        userId = userId.value,
                        startedAt = startedAt,
                        endedAt = endedAt,
                        kind = kind.name,
                        source = source.name,
                        note = note,
                        createdAt = now,
                        updatedAt = now,
                        deletedAt = null,
                        sync = SyncColumns(),
                    )
                dao.upsert(entity)
                id
            }
        }

    override suspend fun updateNote(
        entryId: TimeEntryId,
        userId: UserId,
        note: String?,
    ): Result<Unit> =
        runCatchingCancellable {
            val now = clock.now().toEpochMilliseconds()
            val rows = dao.updateNote(entryId.value, note, now, userId.value)
            require(rows > 0) { "Entry $entryId not found or not owned by $userId" }
        }

    override suspend fun delete(entryId: TimeEntryId): Result<Unit> =
        runCatchingCancellable {
            val uid = currentUser.scopedUserId.value
            val now = clock.now().toEpochMilliseconds()
            unitOfWork.write {
                currentUser.assertScopeAlive(uid)
                val rows = dao.softDelete(entryId.value, now, uid.value)
                require(rows > 0) { "Entry $entryId not found or not owned" }
            }
        }

    /**
     * Deletes the entry of [entryId] in the namespace of [owner].
     *
     * The owner is named rather than read: the ordinary delete resolves the
     * namespace from the ambient identity at the moment of the call, and the profile
     * can change between the moment the caller decided which namespace it was
     * talking about and the moment the row is found. Here the row is found by
     * [owner] itself, so the delete either takes the row of the namespace it names
     * or changes nothing.
     *
     * ## Nothing is queued here
     *
     * This is the apply of a delete that **arrived**: the server's own event, and
     * not the user's action. The server already holds the delete, so a patch queued
     * here would travel back as an echo of it under a new identity, and the account
     * would see a change that nobody asked for. So the namespace-bound delete
     * changes the local state of the namespace and stops there.
     *
     * The user's own delete is a different operation: it announces itself to the
     * server, and it queues its patch exactly as it always did.
     */
    override suspend fun deleteInNamespace(
        entryId: TimeEntryId,
        owner: UserId,
    ): Result<Unit> =
        runCatchingCancellable {
            val now = clock.now().toEpochMilliseconds()
            unitOfWork.write {
                currentUser.assertScopeAlive(owner)
                val rows = dao.softDelete(entryId.value, now, owner.value)
                require(rows > 0) { "Entry $entryId not found or not owned by $owner" }
            }
        }

    /**
     * The sync apply path's write. See the port for why it is not a command.
     *
     * The entry's `userId` comes from the document. The liveness check uses this
     * explicit target so a valid document for another live scope can still land.
     */
    override suspend fun upsert(entry: TimeEntry): Result<Unit> =
        runCatchingCancellable {
            unitOfWork.write {
                currentUser.assertScopeAlive(entry.userId)
                dao.upsert(entry.toEntity())
            }
        }

    override fun watchEntriesInRange(
        startMs: Long,
        endMs: Long,
    ): Flow<List<TimeEntry>> =
        currentUser.scopedUserId.flatMapLatest { userId ->
            dao.watchForUserInRange(userId.value, startMs, endMs).map { list -> list.map { it.toDomain() } }
        }
}
