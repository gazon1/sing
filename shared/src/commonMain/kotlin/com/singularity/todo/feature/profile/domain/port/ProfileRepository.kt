package com.singularity.todo.feature.profile.domain.port

import com.singularity.todo.core.repository.GenericUserScopedRepository
import com.singularity.todo.core.repository.NamespaceBoundDeletable
import com.singularity.todo.core.sync.DEFAULT_PROFILE_ID
import com.singularity.todo.core.sync.SyncScope
import com.singularity.todo.feature.profile.Profile
import com.singularity.todo.feature.profile.ProfileDocument
import com.singularity.todo.feature.profile.ProfileId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * What a guarded delete did.
 *
 * The guard is the point of the type: a delete that is refused because the queue
 * moved is not a failure — it is an answer, and the answer is the number the
 * caller has to warn about.
 */
sealed interface ProfileDeleteOutcome {
    /** The profile is gone. */
    data object Deleted : ProfileDeleteOutcome

    /**
     * The profile is gone — the delete **committed** — but the work that waits for
     * the commit failed and is still owed.
     *
     * ## Why this is not a failure of the delete
     *
     * The delete is one transaction and it committed: the profile's rows are gone
     * and the profile itself is gone. What failed is the work that lives *outside*
     * the transaction — the attachment files, the editor drafts — because a file is
     * not a row and cannot be rolled back with one. That work is owed, and the
     * journal keeps it, so a later run can finish it.
     *
     * Reporting this as a failed delete would be two lies at once: the user would be
     * told the profile is still there, and the next attempt would try to delete it
     * again — over content that is already gone.
     *
     * @property failure what the post-commit work failed with. The cause is kept, so
     *   the failure is not swallowed.
     */
    data class DeletedWithPendingCleanup(val failure: Throwable) : ProfileDeleteOutcome

    /**
     * The profile is still there, because its queue holds a different number of
     * changes than the caller expected.
     *
     * @property unsentChanges how many changes the profile holds now.
     */
    data class UnsentChangesChanged(val unsentChanges: Int) : ProfileDeleteOutcome
}

/**
 * Repository for profile CRUD and active-profile selection.
 *
 * Profile records live in Room (durable, syncable), while the active-profile
 * key lives in DataStore (survives DB resets and wipes).
 */
interface ProfileRepository :
    GenericUserScopedRepository<Profile, ProfileId>,
    NamespaceBoundDeletable<Profile, ProfileId> {
    suspend fun isScopeAlive(scope: SyncScope): Boolean =
        scope.isAccountScoped || scope.profileId == DEFAULT_PROFILE_ID ||
            get(ProfileId.fromString(scope.profileId)) != null

    /** Watch the currently active profile. Emits the default if none selected. */
    fun activeProfile(): Flow<Profile>

    /** The active profile ID as a StateFlow for cheap reads. */
    val activeProfileId: StateFlow<ProfileId>

    /** Switch the active profile. Not part of generic CRUD. */
    suspend fun switchTo(id: ProfileId): Result<Unit>

    /**
     * Case-insensitive lookup by name.
     * Returns `null` if no profile with that name exists.
     */
    suspend fun findByName(name: String): Profile?

    /**
     * Idempotent first-run seed. If the profiles table is empty, inserts the
     * default 'Personal' profile (and on CLI/MCP hosts also the 'AI Agent'
     * profile used by `--profile=ai-agent`). Safe to call repeatedly.
     */
    suspend fun ensureDefaults(extraProfiles: List<Triple<String, String, Int>> = emptyList())

    /**
     * How many of the profile's changes are still waiting to be sent.
     *
     * Zero means the server has seen everything the profile changed; a
     * positive number means the profile holds changes that are still queued.
     * The queue is per scope — the push path sends the *active* profile's rows
     * — so a profile that is deleted while its changes are queued strands
     * them: the scope they belong to is never active again, and nothing sends
     * them. That is what the delete warning is about.
     */
    suspend fun unsentChangeCount(profileId: ProfileId): Int

    /**
     * Deletes the profile — but only while its queue still holds exactly
     * [expectedUnsentChanges] changes.
     *
     * The check and the delete are one step, not two: a count that is read now
     * and a delete that happens later are two moments, and a change that lands
     * between them is a change the user was never warned about. So the queue is
     * counted where the delete happens, and a queue that moved in between is
     * reported instead of acted upon.
     *
     * @param expectedUnsentChanges the number of changes the user has been shown,
     *   or acknowledged. Zero is the safe default: nothing queued, nothing lost.
     * @return [ProfileDeleteOutcome.Deleted] when the profile is gone, and
     *   [ProfileDeleteOutcome.UnsentChangesChanged] when the queue moved — the
     *   profile is still there, and the caller decides what to warn about.
     */
    suspend fun deleteWithUnsentChanges(
        profileId: ProfileId,
        expectedUnsentChanges: Int,
    ): Result<ProfileDeleteOutcome>

    /**
     * Applies a profile document that arrived from the server.
     *
     * A document without a tombstone creates or updates the profile; a document with
     * one removes the profile **and its content** — a profile is a namespace, and a
     * deleted namespace that came back would be a namespace whose rows are gone.
     *
     * The decision is the repository's, because the removal of a namespace is not a
     * row write: it is the wipe of the content under it, and the local delete knows
     * how that is done.
     *
     * The default profile does not travel and is not applied: it is a per-device
     * sentinel with a fixed id, and the server's copy of it is not this device's
     * business.
     */
    suspend fun applyRemote(document: ProfileDocument): Result<Unit>
}
