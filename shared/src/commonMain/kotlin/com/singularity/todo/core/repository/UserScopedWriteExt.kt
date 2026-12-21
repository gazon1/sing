package com.singularity.todo.core.repository

import com.singularity.todo.core.ids.UserId

/**
 * Thrown when a repository write targets a different user than the currently
 * scoped profile.
 */
class CrossUserWriteException(message: String) : IllegalStateException(message)

/**
 * Thrown when a repository write targets a profile that is gone.
 *
 * The write is refused rather than redirected: the profile the caller named is
 * not there, and saving the row under an identity nobody holds any more would
 * strand the user's work where no reader and no sync cycle can reach it.
 */
class ProfileScopeGoneException(message: String) : IllegalStateException(message)

/**
 * Guards every repository write. Must be called as the first statement of
 * `create` / `update` before any Room write.
 *
 * Two guards in one: the stamp has to belong to the current scope, and the
 * scope has to still exist. The second one is a fact about the database — the
 * profile row — read inside the caller's transaction, so a profile that was
 * deleted a moment ago cannot be written to by a writer that still holds its
 * identity.
 *
 * Stamping `UserId.anonymous` entities with the current scoped user id is
 * the caller's responsibility — each entity has its own `copy` semantics.
 *
 * @param entityId Identifier used only in the error message when the guard
 *                 fails. Pass [com.singularity.todo.core.sync.SyncableEntity.syncId]
 *                 when available, or the entity's own id otherwise.
 * @param entityUserId The userId embedded in the entity being written.
 * @throws CrossUserWriteException when [entityUserId] is neither the current
 *         scoped user nor [UserId.anonymous].
 */
suspend fun CurrentUserContext.assertCanWrite(
    entityId: String,
    entityUserId: UserId,
) {
    val currentUid = scopedUserId.value
    if (entityUserId != currentUid && entityUserId != UserId.anonymous) {
        throw CrossUserWriteException(
            "Cross-user write attempted for $entityId: " +
                "entity.userId=$entityUserId, current=$currentUid",
        )
    }
    // An anonymous stamp is re-stamped with the current identity, so the scope
    // that has to be alive is the current one.
    val target = if (entityUserId == UserId.anonymous) currentUid else entityUserId
    assertScopeAlive(target)
}

/**
 * The stale-scope half of the guard, for the writes that name their own scope.
 *
 * ## Why it is separate
 *
 * [assertCanWrite] refuses a write that names somebody else's scope. That rule
 * does not apply to the writes that pass a user id *down* to a scoped DAO query:
 * passing a user id to `WHERE user_id = :userId` is not a cross-user write, and
 * the seven such methods are listed in
 * [com.singularity.todo.feature.agenda.data.CrossUserWriteRegistry]. What does
 * apply to them is the other half: the scope they write into may be gone.
 *
 * A row written into a scope that is gone is stranded: no reader holds that
 * scope any more, and no sync cycle will ever push it. So the check is the same
 * one, and it is the same kind of fact — the profile row, read inside the
 * caller's own transaction, so a delete that commits between the read and the
 * write cannot leave the row behind.
 *
 * @param scopedUserId the scope the write lands in.
 * @throws ProfileScopeGoneException when the scope is gone.
 */
suspend fun CurrentUserContext.assertScopeAlive(scopedUserId: UserId) {
    if (!isScopeAlive(scopedUserId)) {
        throw ProfileScopeGoneException(
            "The profile of the write is gone: the write would land in a namespace " +
                "nobody reads any more (scope $scopedUserId)",
        )
    }
}
