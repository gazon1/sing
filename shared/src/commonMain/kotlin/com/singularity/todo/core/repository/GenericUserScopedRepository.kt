package com.singularity.todo.core.repository

import kotlinx.coroutines.flow.Flow

/**
 * Generic CRUD base for user-scoped entities. The current user is resolved from the
 * ambient [CurrentUserContext]; do NOT pass userId explicitly.
 *
 * ## Canonical write pipeline
 *
 * Every `create` / `update` implementation follows this exact sequence:
 *
 * ```
 * 1. currentUser.assertCanWrite(entitySyncId, entity.userId)  // cross-user guard
 * 2. dao.upsert(item.toEntity())                             // local write (Room = SoT)
 * 3. syncRepository.enqueue(item)                           // schedules remote push
 * ```
 *
 * Domain-specific side effects (outgoing links, cross-refs, counter updates) are
 * applied **between step 2 and step 3**. `restore` follows the same pattern.
 *
 * The `assertCanWrite` extension is defined in [assertCanWrite]
 * ([com.singularity.todo.core.repository.assertCanWrite]).
 *
 * ## What is enforced, and by whom
 *
 * The contract below says who guards an operation. Seven repositories extend this
 * interface, and they do not all enforce the same things — so the list below says
 * what each one does. A contract that describes a stronger guarantee than the code
 * enforces is worse than no contract: it tells a caller that the repository will
 * refuse a foreign write when it will not.
 *
 * - **Observations** are scoped to the current identity and re-subscribe when it
 *   changes, so a switch of profile or user shows the other namespace's rows.
 * - **Reads** (`get`) are scoped in the query: a row owned by another identity is
 *   not found, and the caller sees `null`.
 * - **Writes** (`create`, `update`) are guarded, and the guard is inside the
 *   repository rather than in the caller's discipline. An entity stamped with
 *   another identity is refused; an entity stamped `UserId.anonymous` is
 *   accepted, because an unstamped entity is what a caller that does not know the
 *   identity yet holds.
 * - **Deletes and restores** are scoped in the query as well: the DAO deletes
 *   `WHERE id = ? AND user_id = ?`, and a row owned by another identity is not
 *   deleted.
 * - **Remote apply** (`upsert`, the pull path) writes the entity it is given. It is
 *   the server's copy arriving, not a local decision, and it carries its own
 *   identity.
 *
 * Where the implementations differ:
 *
 * | Repository | Writes | Deletes |
 * |---|---|---|
 * | Tasks, Notes, Projects | guarded by [assertCanWrite]: a foreign stamp is refused with [CrossUserWriteException]. An anonymous stamp is re-stamped with the current identity — Tasks on create *and* on update, Notes and Projects on update; on create those two write the stamp they were given, because the caller owns the stamp there | scoped in the query and row-counted: a row that is not there, or not the caller's, fails loudly rather than reporting a delete that did not happen |
 * | Tags | guarded by [assertCanWrite], and the entity is written under the stamp it was given | scoped in the query and row-counted: fails loudly |
 * | Saved agenda views | guarded by [assertCanWrite] and stamped with the current identity | scoped in the query, and **idempotent**: deleting a row that is not there succeeds |
 * | Saved searches | guarded by the repository's own check: a foreign stamp is refused with [IllegalStateException] rather than [CrossUserWriteException], and an anonymous stamp is re-stamped | scoped in the query, and **idempotent** |
 * | Profiles | not guarded at all: a profile is not user-scoped content, it is the scope itself | not scoped |
 *
 * So the write pipeline above is not a convention the caller must uphold: the
 * guard is inside the repository. What the caller *does* own is the stamp: an
 * entity that already carries a foreign identity is refused rather than
 * silently re-stamped, because that would move a row between namespaces, and an
 * anonymous entity is written under the stamp it was given unless the
 * repository says otherwise in the table above.
 *
 * ## Contract
 *
 * - **Observations** are scoped to [CurrentUserContext.liveScopedUserId].
 *   They automatically re-subscribe when the active user changes.
 * - **Mutations** use the imperative read of the current identity to stamp
 *   `entity.userId` on update, and on create as well where the repository says
 *   so (Tasks; Notes, Projects and Tags create under the stamp they are given).
 * - **create / update** return `Result<E>` — the saved entity with assigned id
 *   and timestamps. Spring Data / Django ORM convention.
 *
 * ## Design: composition over inheritance
 *
 * Each repository owns its own data source and [CurrentUserContext] instance
 * internally. Domain-specific operations (search, archive, parent-child links,
 * sync fan-out) belong on entity-specific interfaces that extend this base.
 *
 * ## Extension helpers
 *
 * [exists] is provided as an extension. Domain-specific helpers that
 * appear in two or more repositories should be promoted from extension to
 * default interface method.
 *
 * @param E The entity type (e.g., [Task][com.singularity.todo.feature.tasks.domain.model.Task],
 *           [Note][com.singularity.todo.feature.notes.domain.model.Note],
 *           [Project][com.singularity.todo.feature.projects.domain.model.Project]).
 * @param ID The entity's ID type (e.g., [TaskId][com.singularity.todo.core.ids.TaskId],
 *           [NoteId][com.singularity.todo.core.ids.NoteId],
 *           [ProjectId][com.singularity.todo.core.ids.ProjectId]).
 */
interface GenericUserScopedRepository<E, ID> {
    /**
     * Observes all entities for the currently authenticated user.
     * Re-subscribes automatically when the user changes.
     */
    fun observeAll(): Flow<List<E>>

    /**
     * Observes a single entity by [id] for the currently authenticated user.
     *
     * - **null emission** = entity was soft/hard deleted
     * - **no emission** = entity never existed (cold start before first observation)
     *
     * Use [exists] to distinguish "never existed" from "was deleted".
     */
    fun observe(id: ID): Flow<E?>

    /**
     * Retrieves a single entity by [id] for the current user.
     * Returns `null` if not found or the entity belongs to another user.
     */
    suspend fun get(id: ID): E?

    /**
     * Creates a new entity. The entity should already have `userId` set
     * (typically via [CurrentUserContext.current] in the caller); an entity stamped
     * with a foreign identity is refused, and an anonymous one is accepted - the
     * repository stamps it with the current identity where it says so (Tasks, the
     * saved agenda views), and otherwise writes it under the stamp it was given
     * (Notes, Projects, Tags). See the table above.
     * Returns the saved entity with assigned id and timestamps.
     */
    suspend fun create(item: E): Result<E>

    /**
     * Updates an existing entity. The write is guarded inside the implementation:
     * an entity stamped with a foreign identity is refused, and one stamped
     * `UserId.anonymous` is re-stamped with the current identity.
     * Returns the updated entity.
     */
    suspend fun update(item: E): Result<E>

    /**
     * Deletes an entity by [id]. The delete is scoped to the current identity in
     * the query, so an entity owned by another identity is not deleted. Whether a
     * row that is not there is an error is the repository's own business: the
     * content repositories count the rows they deleted and fail loudly, and the
     * saved views and saved searches are idempotent. See the table above.
     * Soft-delete is implied when the entity supports [SoftDeletable]; hard-delete
     * when it does not.
     */
    suspend fun delete(id: ID): Result<Unit>
}

/**
 * Soft-delete reversal. Implementations decide whether [delete][GenericUserScopedRepository.delete]
 * is hard or soft; [restore] undoes a soft-delete.
 *
 * Used by [Task][com.singularity.todo.feature.tasks.domain.model.Task],
 * [Project][com.singularity.todo.feature.projects.domain.model.Project], and
 * [Note][com.singularity.todo.feature.notes.domain.model.Note].
 */
interface SoftDeletable<E, ID> {
    /**
     * Restores a soft-deleted entity by [id].
     * No-op if the entity does not support soft-delete or is not deleted.
     */
    suspend fun restore(id: ID): Result<Unit>
}

/**
 * Returns `true` if an entity with the given [id] exists for the current user.
 */
suspend fun <E, ID> GenericUserScopedRepository<E, ID>.exists(id: ID): Boolean = get(id) != null
