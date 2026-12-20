
package com.singularity.todo.feature.agenda.data

import com.singularity.todo.core.database.AgendaViewDao
import com.singularity.todo.core.database.AgendaViewEntity
import com.singularity.todo.core.database.UnitOfWork
import com.singularity.todo.core.database.toEpochMillis
import com.singularity.todo.core.database.toInstant
import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.repository.assertCanWrite
import com.singularity.todo.core.repository.assertScopeAlive
import com.singularity.todo.core.repository.observeForCurrentUser
import com.singularity.todo.feature.agenda.SavedAgendaViewId
import com.singularity.todo.feature.agenda.domain.model.SavedAgendaView
import com.singularity.todo.feature.agenda.domain.model.decodeSavedSections
import com.singularity.todo.feature.agenda.domain.port.SavedAgendaViewsRepository
import com.singularity.todo.feature.profile.ProfileAwareCurrentUser
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlin.time.Clock

class SavedAgendaViewsRepositoryImpl(
    private val agendaViewDao: AgendaViewDao,
    private val currentUser: ProfileAwareCurrentUser,
    private val unitOfWork: UnitOfWork,
    private val clock: Clock = Clock.System,
) : SavedAgendaViewsRepository {
    // ─── GenericUserScopedRepository ──────────────────────────────────────────

    override suspend fun currentUserId(): String = currentUser.scopedUserId.value.value

    override fun observeAll(): Flow<List<SavedAgendaView>> =
        currentUser.observeForCurrentUser { uid ->
            agendaViewDao.watchAll(uid.value).map { entities ->
                entities.map { it.toDomain() }.filter { it.isDecodable() }
            }
        }

    override fun observe(id: SavedAgendaViewId): Flow<SavedAgendaView?> =
        currentUser.observeForCurrentUser { uid ->
            agendaViewDao.watchById(uid.value, id.raw).map { it?.toDomain()?.takeIf { it.isDecodable() } }
        }

    override suspend fun get(id: SavedAgendaViewId): SavedAgendaView? {
        val uid = currentUser.scopedUserId.value
        return agendaViewDao.getById(uid.value, id.raw)?.toDomain()?.takeIf { it.isDecodable() }
    }

    /**
     * Whether the stored blob still decodes.
     *
     * The read drops what it cannot decode instead of handing the screen a view it
     * will render empty: one unknown `_type` takes the whole blob down, and a list
     * where the broken row is missing is more useful than a list where one row says
     * "no tasks" forever.
     */
    private fun SavedAgendaView.isDecodable(): Boolean = decodeSavedSections(sectionsJson) != null

    override suspend fun create(item: SavedAgendaView): Result<SavedAgendaView> = upsert(item)

    override suspend fun update(item: SavedAgendaView): Result<SavedAgendaView> = upsert(item)

    override suspend fun upsert(view: SavedAgendaView): Result<SavedAgendaView> =
        runCatchingCancellable {
            // The guard and the row are one transaction: the guard reads the
            // profile row, and a delete that commits between the read and the
            // write would leave the view in a profile that is gone.
            unitOfWork.write {
                val uid = currentUser.scopedUserId.value
                // Legacy rows may hold the "" sentinel; normalise to UserId.anonymous so
                // assertCanWrite treats both consistently with other repositories.
                val entityUserId = if (view.userId.value == "") UserId.anonymous else view.userId
                currentUser.assertCanWrite(entityId = view.id.raw, entityUserId = entityUserId)
                val toInsert = view.copy(userId = uid)
                agendaViewDao.upsert(toInsert.toEntity())
                toInsert
            }
        }

    /**
     * The one sanctioned cross-profile write: the copy is stamped with the
     * TARGET profile's scoped userId and lands in that profile's namespace.
     *
     * Deliberately bypasses [assertCanWrite] — the guard exists to catch
     * *accidental* cross-user writes, while this operation is cross-user by
     * definition. It must write through the DAO directly: `upsert` re-stamps
     * `userId` with the current scoped user, which would silently file the
     * copy under the source profile instead of the target one.
     *
     * The cross-user rule does not apply, but the stale-scope rule does: the
     * copy lands in the **target** profile, so the target is the scope that has
     * to be alive. A copy in a profile that is gone is a row nobody reads and no
     * sync cycle ever pushes — the same stranded row the guard refuses everywhere
     * else, reached by a different door. So the target is checked, inside the
     * write's own transaction, with the same rule
     * ([assertScopeAlive]). The deliberate bypass of [assertCanWrite] is
     * unchanged by it: this stays the one sanctioned cross-user write, and the
     * target scope is now the scope that has to be alive.
     */
    override suspend fun duplicateForProfile(
        view: SavedAgendaView,
        targetUserId: String,
    ): Result<SavedAgendaView> =
        runCatchingCancellable {
            unitOfWork.write {
                currentUser.assertScopeAlive(UserId(targetUserId))
                val now = clock.now()
                val copy =
                    view.copy(
                        id = SavedAgendaViewId.generate(),
                        userId = UserId(targetUserId),
                        createdAt = now,
                        updatedAt = now,
                    )
                agendaViewDao.upsert(copy.toEntity())
                copy
            }
        }

    override suspend fun delete(id: SavedAgendaViewId): Result<Unit> =
        runCatchingCancellable {
            val uid = currentUser.scopedUserId.value
            agendaViewDao.delete(uid.value, id.raw)
        }

    /**
     * Hard-deletes every saved view of the active profile.
     *
     * A saved view is profile content like any other: one left behind by an
     * earlier run is a view the next run sees, and it is what the agenda shows.
     * The scope is the current profile's scoped user id, so another profile's
     * views are untouched.
     *
     * The views are local content — they are not part of the sync protocol —
     * so nothing is pushed for them.
     */
    override suspend fun deleteAllForUser(userId: UserId): Result<Int> =
        runCatchingCancellable {
            val uid = userId.value
            agendaViewDao.deleteAllForUser(uid)
        }

    override suspend fun deleteAllForCurrentProfile(): Result<Int> = deleteAllForUser(currentUser.scopedUserId.value)

    // ─── Mapping ───────────────────────────────────────────────────────────────

    private fun AgendaViewEntity.toDomain(): SavedAgendaView =
        SavedAgendaView(
            id = SavedAgendaViewId.fromString(id),
            userId = UserId(userId),
            name = name,
            sectionsJson = sectionsJson,
            createdAt = createdAt.toInstant(),
            updatedAt = updatedAt.toInstant(),
        )

    private fun SavedAgendaView.toEntity(): AgendaViewEntity =
        AgendaViewEntity(
            id = id.raw,
            userId = userId.value,
            name = name,
            sectionsJson = sectionsJson,
            createdAt = createdAt.toEpochMillis(),
            updatedAt = updatedAt.toEpochMillis(),
        )
}
